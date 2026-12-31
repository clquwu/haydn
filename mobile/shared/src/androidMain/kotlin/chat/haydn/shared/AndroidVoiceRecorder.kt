package chat.haydn.shared

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Accessible tap-to-record voice note controller (no hold gesture required):
 * Tap Record -> Pause -> Resume -> Review (Play/Pause) -> Send or Discard.
 * Android can only record into a file, which is in `noBackupFilesDir/haydn-voice-drafts`. As soon as the recording stops, that file is
 * deleted and the voice note is only in memory, until it is sent or discarded.
 *
 * Hardening (Audit H-08, R3-L03, R4-M15):
 * - Releases `MediaRecorder` in every startup error path.
 * - Handles `MEDIA_RECORDER_INFO_MAX_DURATION_REACHED` and `MAX_FILESIZE_REACHED` cleanly into Review.
 * - Discards draft on `stop()` failure instead of entering Review with corrupt media.
 * - [readFinalizedBytesAsync] leaves the draft there, so that the caller can discard it only after the message is saved.
 */
data class VoiceDraftState(
    val recordingId: Long = 0L,
    val phase: Phase = Phase.IDLE,
    val elapsedMs: Int = 0,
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

/** Starting, stopping and playing can take long, so all of it happens on [worker], one after the other in the order it was asked for. */
class AndroidVoiceRecorder(context: Context, private val worker: Executor) {
    private val appContext = context.applicationContext
    private val draftDir = File(appContext.noBackupFilesDir, "haydn-voice-drafts").apply {
        mkdirs()
        // From an app that was ended while recording. Nothing shows them any more. A second window must not delete the first one's.
        if (emptied.compareAndSet(false, true)) listFiles()?.forEach { it.delete() }
    }
    private val stateLock = Any()
    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    /** Only while it is being recorded. */
    private var activeFile: File? = null
    /** Once it has stopped. */
    private var recorded: ByteArray? = null
    @Volatile
    private var activeRecordingId: Long = 0L
    private var nextRecordingSeq: Long = 1L
    private var startedAtMs: Long = 0L
    private var accumulatedMs: Int = 0

    private val _state = MutableStateFlow(VoiceDraftState())
    val state: StateFlow<VoiceDraftState> = _state.asStateFlow()

    private fun inOrder(action: () -> Unit) = worker.execute { synchronized(stateLock, action) }

    fun startRecording() {
        inOrder {
            if (_state.value.phase != VoiceDraftState.Phase.IDLE) return@inOrder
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
                mr.setMaxFileSize(MAX_FILE_BYTES.toLong())
                mr.setMaxDuration(MAX_VOICE_NOTE_MS)
                mr.setOnInfoListener { full, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
                    ) {
                        inOrder { if (recorder === full) stopForReviewUnlocked() }
                    }
                }
                mr.setOnErrorListener { broken, _, _ ->
                    inOrder {
                        if (recorder !== broken) return@inOrder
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
        inOrder {
            val mr = recorder ?: return@inOrder
            val cur = _state.value
            if (cur.phase != VoiceDraftState.Phase.RECORDING) return@inOrder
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
        inOrder {
            val mr = recorder ?: return@inOrder
            if (_state.value.phase != VoiceDraftState.Phase.RECORDING) return@inOrder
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
        inOrder {
            val mr = recorder ?: return@inOrder
            if (_state.value.phase != VoiceDraftState.Phase.PAUSED) return@inOrder
            try {
                mr.resume()
                startedAtMs = SystemClock.elapsedRealtime()
                _state.value = _state.value.copy(phase = VoiceDraftState.Phase.RECORDING)
            } catch (t: Throwable) {
                _state.value = _state.value.copy(error = "Couldn’t resume recording. Try again.")
            }
        }
    }

    fun stopForReview() = inOrder { stopForReviewUnlocked() }

    /** Forgets why the last try failed. */
    fun clearError() = inOrder { if (_state.value.phase == VoiceDraftState.Phase.IDLE) _state.value = VoiceDraftState() }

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
        val bytes = activeFile?.takeIf { !stopFailed && it.length() in 1..MAX_FILE_BYTES }?.let { runCatching { it.readBytes() }.getOrNull() }
        activeFile?.delete()
        activeFile = null
        recorded = bytes
        // Audit R4-M15: discard instead of entering Review with something that nobody can listen to.
        if (bytes == null) {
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

    /** Stops playing the draft, which stays. It never starts, also when the end was reached a moment ago. */
    fun stopReview() = inOrder { stopPlayback() }

    fun toggleReviewPlayback() {
        inOrder {
            val bytes = recorded ?: return@inOrder
            var createdMp: MediaPlayer? = null
            try {
                val currentPlayer = player
                if (currentPlayer != null && _state.value.isPlayingReview) {
                    currentPlayer.pause()
                    _state.value = _state.value.copy(isPlayingReview = false)
                    return@inOrder
                }
                val mp = currentPlayer ?: MediaPlayer().also { createdMp = it }.apply {
                    setDataSource(LentBytes(bytes))
                    setOnCompletionListener { done -> inOrder { if (player === done) stopPlayback() } }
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
     * What was recorded, its length and its waveform. Stops the recording if it still goes on. Null if it isn't
     * [expectedRecordingId] any more. The bytes are a copy, which the caller wipes.
     */
    suspend fun readFinalizedBytesAsync(expectedRecordingId: Long): Triple<ByteArray, Int, List<Int>>? {
        // The caller can be gone by the time the copy is there. Then nobody else would wipe it.
        val copy = AtomicReference<ByteArray?>(null)
        try {
            val (duration, wave) = withContext(worker.asCoroutineDispatcher()) { synchronized(stateLock) {
                if (expectedRecordingId <= 0L || activeRecordingId != expectedRecordingId) return@synchronized null
                stopForReviewUnlocked()
                stopPlayback()
                if (activeRecordingId != expectedRecordingId) return@synchronized null
                if (_state.value.error != null) _state.value = _state.value.copy(error = null)
                copy.set(recorded?.copyOf() ?: return@synchronized null)
                _state.value.elapsedMs.coerceAtLeast(500) to _state.value.waveform.ifEmpty { listOf(20, 40, 65, 50, 30, 55, 35, 25) }
            } } ?: return null
            return Triple(copy.getAndSet(null) ?: return null, duration, wave)
        } finally {
            copy.getAndSet(null)?.fill(0)
        }
    }

    fun discard() = inOrder { discardUnlocked() }

    private fun discardUnlocked() {
        stopPlayback()
        recorder?.let {
            try { it.stop() } catch (_: Throwable) {}
            runCatching { it.release() }
        }
        recorder = null
        activeFile?.delete()
        activeFile = null
        recorded?.fill(0)
        recorded = null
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
