package chat.haydn.shared

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Accessible tap-to-record voice note controller (no hold gesture required):
 * Tap Record -> Pause -> Resume -> Review (Play/Pause) -> Send or Discard.
 * Stores draft audio strictly inside `noBackupFilesDir/haydn-voice-drafts` and wipes on discard/send.
 *
 * Hardening (Audit H-08, R3-L03, R4-M15):
 * - Releases `MediaRecorder` in every startup error path.
 * - Handles `MEDIA_RECORDER_INFO_MAX_DURATION_REACHED` and `MAX_FILESIZE_REACHED` cleanly into Review.
 * - Discards draft on `stop()` failure instead of entering Review with corrupt media.
 * - Exposes non-destructive [readFinalizedBytes] so caller discards draft ONLY after durable enqueue!
 */
data class VoiceDraftState(
    val recordingId: Long = 0L,
    val phase: Phase = Phase.IDLE,
    val elapsedMs: Int = 0,
    val filePath: String? = null,
    val waveform: List<Int> = emptyList(),
    val isPlayingReview: Boolean = false,
    val error: String? = null,
) {
    enum class Phase { IDLE, RECORDING, PAUSED, REVIEW }
}

/** The recorder says a little late that the longest note is full, and a longer one can't be sent. */
internal fun recordedMs(before: Int, startedAtMs: Long, nowMs: Long): Int =
    (before + (nowMs - startedAtMs)).coerceIn(0L, MAX_VOICE_NOTE_MS.toLong()).toInt()

private val emptied = AtomicBoolean()

class AndroidVoiceRecorder(context: Context) {
    private val appContext = context.applicationContext
    private val draftDir = File(appContext.noBackupFilesDir, "haydn-voice-drafts").apply {
        mkdirs()
        // From an app that was ended while recording. Nothing shows them any more. A second window must not delete the first one's.
        if (emptied.compareAndSet(false, true)) listFiles()?.forEach { it.delete() }
    }
    private val stateLock = Any()
    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var activeFile: File? = null
    @Volatile
    private var activeRecordingId: Long = 0L
    private var nextRecordingSeq: Long = 1L
    private var startedAtMs: Long = 0L
    private var accumulatedMs: Int = 0

    private val _state = MutableStateFlow(VoiceDraftState())
    val state: StateFlow<VoiceDraftState> = _state.asStateFlow()

    fun startRecording() {
        synchronized(stateLock) {
            if (_state.value.phase != VoiceDraftState.Phase.IDLE) return
            var outFile: File? = null
            var mr: MediaRecorder? = null
            try {
                outFile = File.createTempFile("draft-", ".m4a", draftDir)
                mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(appContext)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                mr.setAudioSource(MediaRecorder.AudioSource.MIC)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(32_000)
                mr.setAudioSamplingRate(24_000)
                // Audit H-08 & R3-L03: enforce hard capture size (7 MiB) and duration (30 min) ceilings!
                mr.setMaxFileSize(7L * 1024 * 1024)
                mr.setMaxDuration(MAX_VOICE_NOTE_MS)
                mr.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
                    ) {
                        stopForReview()
                    }
                }
                mr.setOnErrorListener { _, _, _ ->
                    synchronized(stateLock) {
                        // What was recorded until then can often still be saved.
                        stopForReviewUnlocked()
                        if (_state.value.phase == VoiceDraftState.Phase.REVIEW) {
                            _state.value = _state.value.copy(error = "Recording stopped early. Listen to it before you send it.")
                        }
                    }
                }
                mr.setOutputFile(outFile.absolutePath)
                mr.prepare()
                mr.start()
                recorder = mr
                activeFile = outFile
                val recId = nextRecordingSeq++
                activeRecordingId = recId
                startedAtMs = SystemClock.elapsedRealtime()
                accumulatedMs = 0
                _state.value = VoiceDraftState(
                    recordingId = recId,
                    phase = VoiceDraftState.Phase.RECORDING,
                    filePath = outFile.absolutePath,
                )
            } catch (t: Throwable) {
                runCatching { mr?.release() }
                recorder = null
                outFile?.delete()
                _state.value = VoiceDraftState(error = "Can’t record. Check microphone access.")
            }
        }
    }

    fun sampleAmplitudeTick() {
        synchronized(stateLock) {
            val mr = recorder ?: return
            val cur = _state.value
            if (cur.phase != VoiceDraftState.Phase.RECORDING) return
            val amp = try {
                (mr.maxAmplitude / 328).coerceIn(5, 100)
            } catch (_: Throwable) {
                15
            }
            val elapsed = recordedMs(accumulatedMs, startedAtMs, SystemClock.elapsedRealtime())
            val nextWave = (cur.waveform + amp).takeLast(32)
            _state.value = cur.copy(elapsedMs = elapsed, waveform = nextWave)
        }
    }

    fun pauseRecording() {
        synchronized(stateLock) {
            val mr = recorder ?: return
            if (_state.value.phase != VoiceDraftState.Phase.RECORDING) return
            try {
                mr.pause()
                accumulatedMs = recordedMs(accumulatedMs, startedAtMs, SystemClock.elapsedRealtime())
                _state.value = _state.value.copy(
                    phase = VoiceDraftState.Phase.PAUSED,
                    elapsedMs = accumulatedMs,
                )
            } catch (t: Throwable) {
                _state.value = _state.value.copy(error = "Couldn’t pause. Recording may still be on.")
            }
        }
    }

    fun resumeRecording() {
        synchronized(stateLock) {
            val mr = recorder ?: return
            if (_state.value.phase != VoiceDraftState.Phase.PAUSED) return
            try {
                mr.resume()
                startedAtMs = SystemClock.elapsedRealtime()
                _state.value = _state.value.copy(phase = VoiceDraftState.Phase.RECORDING)
            } catch (t: Throwable) {
                _state.value = _state.value.copy(error = "Couldn’t resume recording. Try again.")
            }
        }
    }

    fun stopForReview() {
        synchronized(stateLock) {
            stopForReviewUnlocked()
        }
    }

    private fun stopForReviewUnlocked() {
        val mr = recorder ?: return
        val finalElapsed = if (_state.value.phase == VoiceDraftState.Phase.RECORDING) {
            recordedMs(accumulatedMs, startedAtMs, SystemClock.elapsedRealtime())
        } else {
            accumulatedMs
        }
        var stopFailed = false
        try {
            mr.stop()
        } catch (_: Throwable) {
            stopFailed = true
        } finally {
            runCatching { mr.release() }
            recorder = null
        }
        val f = activeFile
        // Audit R4-M15: fail closed & discard on stop() failure or empty file instead of entering Review!
        if (stopFailed || f == null || !f.exists() || f.length() <= 0L) {
            discardUnlocked()
            _state.value = VoiceDraftState(error = "Couldn’t save this voice note. Record it again.")
            return
        }
        _state.value = _state.value.copy(
            phase = VoiceDraftState.Phase.REVIEW,
            elapsedMs = finalElapsed.coerceAtLeast(500),
            isPlayingReview = false,
            error = null,
        )
    }

    /** Stops playing the draft, which stays. */
    fun pauseReview() {
        synchronized(stateLock) {
            if (_state.value.isPlayingReview) toggleReviewPlayback()
        }
    }

    fun toggleReviewPlayback() {
        synchronized(stateLock) {
            val file = activeFile ?: return
            if (!file.exists()) return
            var createdMp: MediaPlayer? = null
            try {
                val currentPlayer = player
                if (currentPlayer != null && currentPlayer.isPlaying) {
                    currentPlayer.pause()
                    _state.value = _state.value.copy(isPlayingReview = false)
                    return
                }
                val mp = currentPlayer ?: MediaPlayer().also { createdMp = it }.apply {
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        synchronized(stateLock) {
                            _state.value = _state.value.copy(isPlayingReview = false)
                        }
                    }
                    prepare()
                }
                // Audit Codex R11-L04: start() BEFORE assigning `player`, and keep `isPlaying`/`pause()` inside try/catch!
                mp.start()
                createdMp = null
                player = mp
                _state.value = _state.value.copy(isPlayingReview = true, error = null)
            } catch (t: Throwable) {
                // Audit Codex R10-L02 / R11-L04: release newly created OR broken MediaPlayer cleanly on any failure!
                runCatching { createdMp?.release() }
                if (createdMp == null) {
                    runCatching { player?.release() }
                    player = null
                }
                _state.value = _state.value.copy(isPlayingReview = false, error = "Couldn’t play this voice note. Try again.")
            }
        }
    }

    /**
     * Audit R4-M15: finalize & read audio bytes WITHOUT deleting the draft yet — caller MUST invoke
     * [discard] ONLY after `controller.sendVoiceNote(...)` returns success (or user cancels)!
     */
    fun readFinalizedBytes(): Triple<ByteArray, Int, List<Int>>? = synchronized(stateLock) {
        if (_state.value.phase == VoiceDraftState.Phase.RECORDING ||
            _state.value.phase == VoiceDraftState.Phase.PAUSED
        ) {
            stopForReviewUnlocked()
        }
        stopPlayback()
        val file = activeFile ?: return null
        if (!file.exists() || file.length() <= 0L || file.length() > 7L * 1024 * 1024) return null
        val bytes = file.readBytes()
        val duration = _state.value.elapsedMs.coerceAtLeast(500)
        val wave = _state.value.waveform.ifEmpty { listOf(20, 40, 65, 50, 30, 55, 35, 25) }
        Triple(bytes, duration, wave)
    }

    /**
     * Audit R4-M15 / R7-M21 / R8-M16 / Codex R9-L03: serialize finalization vs discard under [stateLock],
     * read bytes defensively on [Dispatchers.IO], recheck [expectedRecordingId] AFTER suspension, and
     * zeroize unconsumed buffers on cancellation or discard!
     */
    suspend fun readFinalizedBytesAsync(expectedRecordingId: Long): Triple<ByteArray, Int, List<Int>>? {
        val snapshot = synchronized(stateLock) {
            if (expectedRecordingId <= 0L || activeRecordingId != expectedRecordingId) return@synchronized null
            if (_state.value.phase == VoiceDraftState.Phase.RECORDING ||
                _state.value.phase == VoiceDraftState.Phase.PAUSED
            ) {
                stopForReviewUnlocked()
            }
            stopPlayback()
            if (activeRecordingId != expectedRecordingId) return@synchronized null
            if (_state.value.error != null) _state.value = _state.value.copy(error = null)
            val file = activeFile ?: return@synchronized null
            val duration = _state.value.elapsedMs.coerceAtLeast(500)
            val wave = _state.value.waveform.ifEmpty { listOf(20, 40, 65, 50, 30, 55, 35, 25) }
            Triple(file, duration, wave)
        } ?: return null

        // Audit Codex R10-L01: hold buffer ownership in an AtomicReference BEFORE crossing dispatcher boundary
        // so cancellation between IO read completion and caller resumption ALWAYS zeroizes unconsumed bytes!
        val bufferOwner = AtomicReference<ByteArray?>(null)
        try {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val f = snapshot.first
                    if (!f.exists() || f.length() <= 0L || f.length() > 7L * 1024 * 1024) return@runCatching false
                    val buf = f.readBytes()
                    bufferOwner.set(buf)
                    true
                }.getOrDefault(false)
            }
            if (!loaded) {
                synchronized(stateLock) {
                    if (activeRecordingId == expectedRecordingId) {
                        _state.value = _state.value.copy(error = "Couldn’t read this voice note. Try again, or record it again.")
                    }
                }
                return null
            }

            // Audit R8-M16: re-verify recording identity AFTER suspension; zeroize stale bytes if discarded mid-read!
            val stillValid = synchronized(stateLock) { activeRecordingId == expectedRecordingId }
            if (!stillValid) {
                return null
            }
            val transferred = bufferOwner.getAndSet(null) ?: return null
            return Triple(transferred, snapshot.second, snapshot.third)
        } finally {
            bufferOwner.getAndSet(null)?.fill(0)
        }
    }

    /** Legacy helper retained for callers that consume immediately. */
    fun consumeRecordedBytes(): Triple<ByteArray, Int, List<Int>>? =
        readFinalizedBytes()?.also { discard() }

    fun discard() {
        synchronized(stateLock) {
            discardUnlocked()
        }
    }

    private fun discardUnlocked() {
        stopPlayback()
        recorder?.let {
            try { it.stop() } catch (_: Throwable) {}
            runCatching { it.release() }
        }
        recorder = null
        activeFile?.delete()
        activeFile = null
        activeRecordingId = 0L
        accumulatedMs = 0
        _state.value = VoiceDraftState()
    }

    private fun stopPlayback() {
        player?.let {
            try { it.stop() } catch (_: Throwable) {}
            runCatching { it.release() }
        }
        player = null
        if (_state.value.isPlayingReview) _state.value = _state.value.copy(isPlayingReview = false)
    }
}
