package chat.haydn.shared

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Without a step for this long, the phone's own video parts hang. */
private const val STUCK_MS = 15_000L
/** After so many pictures it is clear how quick HEVC is here. */
private const val TRIED_PICTURES = 60
/** A minute of video takes a minute then, and with H.264 most phones are much quicker. */
private const val FEWEST_A_SECOND = 30

/** False after it was too slow or didn't work. It is tried again when the app starts anew. */
@Volatile private var mayUseHevc = true

/**
 * The video as it goes out, without anything hidden. Unless the user wants the [original], it is made smaller first, and
 * where the phone can't do that, or it wouldn't help, it is the original anyway, but never one that was trimmed. [progress] goes from 0 to 1.
 * Whoever called this closes it.
 */
suspend fun videoToSend(context: Context, video: Uri, name: String, mimeType: String, original: Boolean, room: VideoRoom? = null, progress: (Float) -> Unit = {}): VideoFile =
    withContext(Dispatchers.IO) {
        val smaller = if (original) null else smallerVideo(context, video, name, room, progress)
        // The original still has what was cut off. Whoever wants to send that says so.
        require(original || smaller != null || context.trimOf(video) == null) { HaydnErrorCopy.TRIMMED_VIDEO }
        smaller ?: originalVideo(context, video, name, mimeType)
    }

/** Null if it is small already, or this phone can't do it. */
internal suspend fun smallerVideo(context: Context, video: Uri, name: String, room: VideoRoom?, progress: (Float) -> Unit): VideoFile? = withContext(Dispatchers.IO) {
    try {
        if (mayUseHevc) try {
            return@withContext smallerVideo(context, video, name, room, true, progress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.message == HaydnErrorCopy.PHONE_FULL) throw e
            if (e !is HevcException) return@withContext null
            // It could also be the video, but then this fails as well.
            return@withContext smallerVideo(context, video, name, room, false, progress).also { mayUseHevc = false }
        }
        smallerVideo(context, video, name, room, false, progress)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e.message == HaydnErrorCopy.PHONE_FULL) throw e
        null
    }
}

/** This phone can't write HEVC well enough, but maybe H.264. */
private class HevcException(message: String, cause: Exception? = null) : IOException(message, cause)

private suspend fun smallerVideo(context: Context, video: Uri, name: String, room: VideoRoom?, mayUseHevc: Boolean, progress: (Float) -> Unit): VideoFile? {
    val before = context.sizeOf(video)
    // What somebody cut off isn't sent, and the original still has it.
    val trim = context.trimOf(video)
    val made = VideoFile.create(context, "${name.substringBeforeLast('.')}.mp4", "video/mp4")
    var isDone = false
    try {
        if (!shrink(context, video, before, trim, made, room, mayUseHevc, progress) || trim == null && before > 0 && made.size >= before) return null
        // Android writes the time and its own version into it.
        VideoCleaner.cleanFile(made.file)
        made.isSmaller = true
        isDone = true
        return made
    } finally {
        if (!isDone) made.close()
    }
}

private suspend fun originalVideo(context: Context, video: Uri, name: String, mimeType: String): VideoFile {
    val said = context.sizeOf(video)
    require(said <= LargeFileFormat.MOST_BYTES) { HaydnErrorCopy.TOO_LARGE_FILE }
    VideoFile.requireRoom(context, maxOf(0, said))
    val copy = VideoFile.create(context, name, mimeType)
    try {
        val buffer = ByteArray(256 * 1024)
        (context.contentResolver.openInputStream(video) ?: throw IOException("The video can't be opened")).use { from ->
            var size = 0L
            while (true) {
                coroutineContext.ensureActive()
                val count = from.read(buffer)
                if (count < 0) break
                size += count
                require(size <= LargeFileFormat.MOST_BYTES) { HaydnErrorCopy.TOO_LARGE_FILE }
                if (said <= 0 && size % (32L * 1024 * 1024) < count) VideoFile.requireRoom(context, 0)
                copy.file.write(buffer, 0, count)
            }
            require(size > 0) { HaydnErrorCopy.EMPTY_FILE }
        }
        buffer.fill(0)
        VideoCleaner.cleanFile(copy.file)
        return copy
    } catch (e: Throwable) {
        copy.close()
        throw e
    }
}

/** 0 if nobody says. */
private fun Context.sizeOf(file: Uri): Long = runCatching { contentResolver.openAssetFileDescriptor(file, "r")?.use { it.length } }.getOrNull()?.coerceAtLeast(0) ?: 0

private fun Context.trimOf(video: Uri): TrimmedVideo? =
    runCatching { contentResolver.openFileDescriptor(video, "r")?.use { FileInputStream(it.fileDescriptor).channel.use { file -> VideoCleaner.trimOf(VideoOnDisk(file)) } } }.getOrNull()

private fun MediaFormat.int(key: String, otherwise: Int = 0) = if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(otherwise) else otherwise
private fun MediaFormat.long(key: String) = if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(0L) else 0L
private val MediaFormat.mime get() = getString(MediaFormat.KEY_MIME).orEmpty()
private fun MediaExtractor.track(kind: String) = (0 until trackCount).firstOrNull { getTrackFormat(it).mime.startsWith(kind) }

private inline fun <T : Any> T.closing(close: T.() -> Unit) { runCatching { close() } }

/** False if there is nothing to gain. */
private suspend fun shrink(context: Context, video: Uri, fileBytes: Long, trim: TrimmedVideo?, out: VideoFile, room: VideoRoom?, mayUseHevc: Boolean, progress: (Float) -> Unit): Boolean = coroutineScope {
    val watch = Watch()
    val watching = launch(Dispatchers.Default) {
        while (true) {
            delay(1_000)
            // Android's own code can wait for ever, and nothing else ends that.
            if (watch.isStuck()) watch.giveUp()
        }
    }
    try {
        // Doesn't leave its thread, because drawing belongs to one.
        val job = coroutineContext.job
        shrink(context, video, fileBytes, trim, out, room, mayUseHevc, progress, watch) { job.ensureActive() }
    } finally {
        watching.cancel()
    }
}

/** Notices when nothing goes on any more. */
private class Watch {
    @Volatile private var movedAtMs = now()
    @Volatile var encoder: MediaCodec? = null
    @Volatile var decoder: MediaCodec? = null
    private fun now() = System.nanoTime() / 1_000_000
    fun moved() { movedAtMs = now() }
    fun isStuck() = now() - movedAtMs > STUCK_MS
    /** Whoever waits for one of them gets an error then. */
    fun giveUp() {
        encoder?.closing { release() }
        decoder?.closing { release() }
    }
}

/**
 * Takes what the encoder finished, on a thread of its own. It only takes the next picture when it can get rid of the
 * last ones, and the thread that draws them waits for that.
 */
private class EncoderOutput(private val encoder: MediaCodec, private val to: Muxing, private val watch: Watch) : MediaCodec.Callback() {
    private val thread = HandlerThread("haydn-video-out").apply { start() }
    @Volatile var done = false
        private set
    @Volatile var problem: Exception? = null
        private set

    init { encoder.setCallback(this, Handler(thread.looper)) }

    private inline fun trying(work: () -> Unit) {
        if (problem == null) try { work() } catch (e: Exception) { problem = e }
        watch.moved()
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = trying {
        // With another kind of HEVC, some phones couldn't play the video.
        if (format.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            val start = format.getByteBuffer("csd-0")?.duplicate()?.let { bytes -> ByteArray(bytes.remaining()).also { bytes.get(it) } }
            if (start == null || hevcProfile(start) != 1) throw HevcException("Not the usual HEVC")
        }
        to.format(0, format)
    }
    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = trying { throw e }
    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = trying {
        codec.getOutputBuffer(index)?.let { to.write(0, it, info) }
        codec.releaseOutputBuffer(index, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
    }

    fun close() {
        thread.quit()
        thread.join(2_000)
    }
}

/** The times of one track, and what of it is left out. */
private class Shown(private val part: ShownPart?, firstUs: Long) {
    private val shiftUs = part?.shift(firstUs) ?: 0
    fun time(saidUs: Long) = saidUs + shiftUs
    /** What lies before the beginning was cut off. */
    fun has(atUs: Long) = if (part == null) atUs >= 0 else part.shows(atUs)
    /** Pictures can come in another order, but not by this much. */
    fun isOver(atUs: Long) = part != null && atUs > part.untilUs + 2_000_000
}

private fun shrink(context: Context, video: Uri, fileBytes: Long, trim: TrimmedVideo?, out: VideoFile, room: VideoRoom?, mayUseHevc: Boolean, progress: (Float) -> Unit, watch: Watch, ensureActive: () -> Unit): Boolean {
    val pictures = MediaExtractor()
    val sounds = MediaExtractor()
    var muxer: MediaMuxer? = null
    var decoder: MediaCodec? = null
    var encoder: MediaCodec? = null
    var frames: VideoFrames? = null
    var audio: AudioWay? = null
    var output: EncoderOutput? = null
    var isHevc = false
    try {
        pictures.setDataSource(context, video, null)
        val track = pictures.track("video/") ?: return false
        pictures.selectTrack(track)
        val from = pictures.getTrackFormat(track)
        val durationUs = from.long(MediaFormat.KEY_DURATION)
        val lengthUs = trim?.pictures?.untilUs ?: durationUs
        val shown = Shown(trim?.pictures, pictures.sampleTime)
        val (width, height) = from.shownSize()
        fun planFor(kind: VideoKind) =
            videoPlan(width, height, if (durationUs > 0) fileBytes * 8_000_000 / durationUs else 0, if (trim == null) from.kind else from.kind.rewritten, lengthUs / 1e6, room, kind)
        val hevcPlan = if (mayUseHevc) planFor(VideoKind.HEVC) else null
        val hevc = hevcPlan?.let(::hardwareForHevc)
        val plan = (if (hevc != null) hevcPlan else planFor(VideoKind.H264)) ?: return false
        VideoFile.requireRoom(context, lengthUs / 1_000_000 * (plan.bitsPerSecond + 200_000) / 8)

        val muxing = MediaMuxer(out.descriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
        // The pictures stay as they lie, and the player turns them, as with the original.
        muxing.setOrientationHint(Math.floorMod(from.int(MediaFormat.KEY_ROTATION), 360))

        sounds.setDataSource(context, video, null)
        val soundTrack = sounds.track("audio/")
        val joined = Muxing(muxing, if (soundTrack == null) 1 else 2)
        if (soundTrack != null) {
            sounds.selectTrack(soundTrack)
            audio = AudioWay.of(sounds, sounds.getTrackFormat(soundTrack), Shown(trim?.sound, sounds.sampleTime), joined)
        }

        isHevc = hevc != null
        val encoding = (if (hevc != null) MediaCodec.createByCodecName(hevc) else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)).also { encoder = it; watch.encoder = it }
        val made = EncoderOutput(encoding, joined, watch).also { output = it }
        val size = encoding.begin(plan, if (hevc != null) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC)
        val surface = VideoFrames(encoding.createInputSurface(), size.width, size.height).also { frames = it }
        encoding.start()
        val decoding = decoderFor(from, surface).also { decoder = it; watch.decoder = it }
        decoding.start()

        val choice = FrameChoice()
        val info = MediaCodec.BufferInfo()
        var fed = false
        var decoded = false
        var frameCount = 0
        var firstAtMs = 0L
        var atUs = 0L
        while (!made.done || audio?.done == false) {
            ensureActive()
            made.problem?.let { throw it }
            var moved = false
            if (!fed) {
                val index = decoding.dequeueInputBuffer(0)
                if (index >= 0) {
                    val count = pictures.readSampleData(requireNotNull(decoding.getInputBuffer(index)), 0)
                    val dueUs = shown.time(pictures.sampleTime)
                    if (count < 0 || shown.isOver(dueUs)) {
                        decoding.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        fed = true
                    } else {
                        decoding.queueInputBuffer(index, 0, count, dueUs, 0)
                        pictures.advance()
                    }
                    moved = true
                }
            }
            if (!decoded) {
                val index = decoding.dequeueOutputBuffer(info, 0)
                if (index >= 0) {
                    val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val keep = info.size > 0 && shown.has(info.presentationTimeUs) && choice.keeps(info.presentationTimeUs)
                    decoding.releaseOutputBuffer(index, keep)
                    if (keep) {
                        surface.pass(info.presentationTimeUs)
                        atUs = info.presentationTimeUs
                        frameCount++
                        if (frameCount == 1) firstAtMs = SystemClock.elapsedRealtime()
                        else if (isHevc && frameCount == TRIED_PICTURES && SystemClock.elapsedRealtime() - firstAtMs > TRIED_PICTURES * 1_000L / FEWEST_A_SECOND) throw HevcException("HEVC is slow here")
                        if (lengthUs > 0) progress((atUs.toFloat() / lengthUs).coerceIn(0f, 1f))
                    }
                    if (last) {
                        encoding.signalEndOfInputStream()
                        decoded = true
                    }
                    moved = true
                }
            }
            // The sound follows closely, so a player finds both in the same place.
            audio?.let { while (!it.done && (decoded || it.atUs <= atUs + 500_000) && it.step()) moved = true }
            if (moved) watch.moved() else if (watch.isStuck()) throw IOException("The video doesn't go on") else Thread.sleep(3)
        }
        if (frameCount == 0) throw IOException("The video has no pictures")
        joined.finish()
        muxer = null
        muxing.release()
        return true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw if (isHevc && e !is HevcException && e.message != HaydnErrorCopy.PHONE_FULL) HevcException("HEVC doesn't work here", e) else e
    } finally {
        decoder?.closing { release() }
        encoder?.closing { stop() }
        output?.closing { close() }
        encoder?.closing { release() }
        frames?.closing { close() }
        audio?.closing { close() }
        muxer?.closing { release() }
        pictures.release()
        sounds.release()
    }
}

/** Without borders that the camera added, and with square pixels. */
private fun MediaFormat.shownSize(): Pair<Int, Int> {
    var width = int(MediaFormat.KEY_WIDTH)
    val height = if (containsKey("crop-bottom") && containsKey("crop-top")) int("crop-bottom") - int("crop-top") + 1 else int(MediaFormat.KEY_HEIGHT)
    if (containsKey("crop-right") && containsKey("crop-left")) width = int("crop-right") - int("crop-left") + 1
    val (wide, high) = int("sar-width") to int("sar-height")
    if (wide in 1..1000 && high in 1..1000) width = (width.toLong() * wide / high).toInt()
    if (width !in 1..16_384 || height !in 1..16_384) throw IOException("The video has no size")
    return width to height
}

private val MediaFormat.kind: VideoKind get() = when (mime) {
    MediaFormat.MIMETYPE_VIDEO_AVC -> VideoKind.H264
    MediaFormat.MIMETYPE_VIDEO_HEVC -> {
        val isMain = int(MediaFormat.KEY_PROFILE) == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        if (isMain && int(MediaFormat.KEY_COLOR_TRANSFER) !in listOf(MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_TRANSFER_ST2084)) VideoKind.HEVC else VideoKind.HEVC_OTHER
    }
    else -> VideoKind.OTHER
}

/** The part of the phone that writes HEVC. Null if only a program does it, which is slow and takes much battery. */
private fun hardwareForHevc(plan: VideoPlan): String? = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { codec ->
        val isHardware = if (Build.VERSION.SDK_INT >= 29) codec.isHardwareAccelerated && !codec.isSoftwareOnly
            else !codec.name.startsWith("OMX.google.") && !codec.name.startsWith("c2.android.") && ".sw." !in codec.name.lowercase()
        codec.isEncoder && isHardware && codec.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) } &&
            codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).let {
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in it.colorFormats && it.videoCapabilities?.areSizeAndRateSupported(plan.width, plan.height, 30.0) == true
            }
    }?.name
}.getOrNull()

/** The size it really makes: some encoders only take multiples of 16. */
private fun MediaCodec.begin(wanted: VideoPlan, mimeType: String): VideoPlan {
    val sizes = codecInfo.getCapabilitiesForType(mimeType).videoCapabilities
    fun round(side: Int) = maxOf(16, (side + 8) / 16 * 16)
    val plan = if (sizes == null || sizes.isSizeSupported(wanted.width, wanted.height)) wanted else VideoPlan(round(wanted.width), round(wanted.height), wanted.bitsPerSecond)
    configure(
        MediaFormat.createVideoFormat(mimeType, plan.width, plan.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, plan.bitsPerSecond)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        },
        null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
    )
    return plan
}

private fun decoderFor(from: MediaFormat, frames: VideoFrames): MediaCodec {
    // Otherwise some phones turn the pictures already here, and the player once more.
    from.setInteger(MediaFormat.KEY_ROTATION, 0)
    val transfer = from.int(MediaFormat.KEY_COLOR_TRANSFER)
    val isHdr = transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084 || from.mime == "video/dolby-vision"
    if (isHdr && Build.VERSION.SDK_INT >= 31) from.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    var name = list.findDecoderForFormat(from)
    if (name == null && from.mime == "video/dolby-vision") {
        // What most phones film under this name is also an ordinary HEVC video.
        from.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
        from.removeProfile()
        name = list.findDecoderForFormat(from)
    }
    val decoder = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(from.mime)
    try {
        decoder.configure(from, frames.input, null, 0)
        if (isHdr) {
            val done = Build.VERSION.SDK_INT >= 31 &&
                runCatching { decoder.inputFormat.int(MediaFormat.KEY_COLOR_TRANSFER_REQUEST) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO }.getOrDefault(false)
            if (!done) frames.brightness = if (transfer == MediaFormat.COLOR_TRANSFER_ST2084) VideoFrames.Brightness.PQ else VideoFrames.Brightness.HLG
        }
    } catch (e: Exception) {
        decoder.release()
        throw e
    }
    return decoder
}

private fun MediaFormat.removeProfile() {
    if (Build.VERSION.SDK_INT >= 29) {
        removeKey(MediaFormat.KEY_PROFILE)
        removeKey(MediaFormat.KEY_LEVEL)
    }
}

/** Android's writer wants to know all tracks before the first bytes, so what comes earlier waits here. */
private class Muxing(private val muxer: MediaMuxer, private val tracks: Int) {
    private class Waiting(val kind: Int, val bytes: ByteBuffer, val info: MediaCodec.BufferInfo)

    private val numbers = HashMap<Int, Int>()
    private val waiting = ArrayList<Waiting>()
    private var started = false

    @Synchronized
    fun format(kind: Int, format: MediaFormat) {
        if (kind in numbers) return
        numbers[kind] = muxer.addTrack(format)
        if (numbers.size < tracks) return
        muxer.start()
        started = true
        waiting.forEach { muxer.writeSampleData(numbers.getValue(it.kind), it.bytes, it.info) }
        waiting.clear()
    }

    @Synchronized
    fun write(kind: Int, bytes: ByteBuffer, info: MediaCodec.BufferInfo) {
        // Part of the format already.
        if (info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        bytes.position(info.offset).limit(info.offset + info.size)
        if (started) return muxer.writeSampleData(numbers.getValue(kind), bytes, info)
        if (waiting.sumOf { it.info.size } > 32 * 1024 * 1024) throw IOException("One track never starts")
        val copy = ByteBuffer.allocateDirect(info.size).also { it.put(bytes); it.flip() }
        waiting += Waiting(kind, copy, MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) })
    }

    @Synchronized
    fun finish() {
        if (!started) throw IOException("Nothing was written")
        muxer.stop()
    }
}

private interface AudioWay {
    val done: Boolean
    val atUs: Long
    /** False if it has to wait. */
    fun step(): Boolean
    fun close()

    companion object {
        fun of(from: MediaExtractor, format: MediaFormat, shown: Shown, to: Muxing): AudioWay =
            if (format.mime == MediaFormat.MIMETYPE_AUDIO_AAC && format.int(MediaFormat.KEY_BIT_RATE) <= 330_000) AudioCopy(from, format, shown, to) else AudioAgain(from, format, shown, to)
    }
}

/** Nearly every phone writes AAC, which can stay as it is. */
private class AudioCopy(private val from: MediaExtractor, format: MediaFormat, private val shown: Shown, private val to: Muxing) : AudioWay {
    override var done = false
    override var atUs = 0L
    private val buffer = ByteBuffer.allocateDirect(maxOf(format.int(MediaFormat.KEY_MAX_INPUT_SIZE), 256 * 1024))
    private val info = MediaCodec.BufferInfo()

    init { to.format(1, format) }

    override fun step(): Boolean {
        buffer.clear()
        val count = from.readSampleData(buffer, 0)
        val dueUs = shown.time(from.sampleTime)
        if (count < 0 || shown.isOver(dueUs)) {
            done = true
            return true
        }
        atUs = dueUs
        info.set(0, count, atUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        if (shown.has(atUs)) to.write(1, buffer, info)
        from.advance()
        return true
    }

    override fun close() = Unit
}

/** Anything else becomes AAC. */
private class AudioAgain(private val from: MediaExtractor, format: MediaFormat, private val shown: Shown, private val to: Muxing) : AudioWay {
    override var done = false
    override var atUs = 0L
    private val decoder = MediaCodec.createDecoderByType(format.mime)
    private var encoder: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private var fed = false
    private var decoded = false
    private var rate = 0
    private var channels = 0
    private var firstUs = Long.MIN_VALUE
    private var framesOut = 0L
    /** 16-bit sound that the encoder has no room for yet. */
    private var sound: ByteBuffer = ByteBuffer.allocate(0)
    private var ended = false

    init {
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
        } catch (e: Exception) {
            decoder.release()
            throw e
        }
    }

    override fun step(): Boolean {
        var moved = false
        if (!fed) {
            val index = decoder.dequeueInputBuffer(0)
            if (index >= 0) {
                val count = from.readSampleData(requireNotNull(decoder.getInputBuffer(index)), 0)
                val dueUs = shown.time(from.sampleTime)
                if (count < 0 || shown.isOver(dueUs)) decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM).also { fed = true }
                else decoder.queueInputBuffer(index, 0, count, dueUs, 0).also { from.advance() }
                moved = true
            }
        }
        if (!decoded && !sound.hasRemaining()) {
            val index = decoder.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                if (encoder == null) begin(decoder.outputFormat)
                if (info.size > 0 && shown.has(info.presentationTimeUs)) {
                    if (firstUs == Long.MIN_VALUE) firstUs = info.presentationTimeUs
                    val bytes = requireNotNull(decoder.getOutputBuffer(index))
                    bytes.position(info.offset).limit(info.offset + info.size)
                    sound = bytes.order(ByteOrder.nativeOrder()).atMostTwoChannels()
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoded = true
                decoder.releaseOutputBuffer(index, false)
                moved = true
            }
        }
        val encoder = encoder ?: return moved
        if (sound.hasRemaining() || decoded && !ended) {
            val index = encoder.dequeueInputBuffer(0)
            if (index >= 0) {
                val room = requireNotNull(encoder.getInputBuffer(index)).order(ByteOrder.nativeOrder())
                val frame = 2 * minOf(channels, 2)
                val timeUs = maxOf(firstUs, 0) + framesOut * 1_000_000 / rate
                val count = minOf(room.remaining(), sound.remaining()) / frame * frame
                if (count == 0) {
                    // At the very end, half a frame may be left over.
                    sound = ByteBuffer.allocate(0)
                    encoder.queueInputBuffer(index, 0, 0, timeUs, if (decoded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    ended = decoded
                } else {
                    val end = sound.limit()
                    sound.limit(sound.position() + count)
                    room.put(sound)
                    sound.limit(end)
                    encoder.queueInputBuffer(index, 0, count, timeUs, 0)
                    framesOut += count / frame
                }
                moved = true
            }
        }
        val index = encoder.dequeueOutputBuffer(info, 0)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) to.format(1, encoder.outputFormat)
        else if (index >= 0) {
            if (info.size > 0) atUs = maxOf(atUs, info.presentationTimeUs)
            to.write(1, requireNotNull(encoder.getOutputBuffer(index)), info)
            encoder.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
            moved = true
        }
        return moved
    }

    private fun begin(format: MediaFormat) {
        rate = format.int(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.int(MediaFormat.KEY_CHANNEL_COUNT)
        val is16Bit = format.int(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT) == android.media.AudioFormat.ENCODING_PCM_16BIT
        if (rate !in 7_350..48_000 || channels !in 1..16 || !is16Bit) throw IOException("This sound can't be made smaller")
        val mixed = minOf(channels, 2)
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
            encoder = it
            it.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, mixed).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 64_000 * mixed)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            it.start()
        }
    }

    /** From more than two speakers, the even ones go left and the odd ones right. */
    private fun ByteBuffer.atMostTwoChannels(): ByteBuffer {
        val samples = asShortBuffer()
        val frames = samples.remaining() / channels
        val mixed = minOf(channels, 2)
        val out = ByteBuffer.allocate(frames * mixed * 2).order(ByteOrder.nativeOrder())
        for (frame in 0 until frames) for (side in 0 until mixed) {
            if (channels <= 2) out.putShort(samples[frame * channels + side])
            else {
                var sum = 0
                var count = 0
                for (channel in side until channels step 2) { sum += samples[frame * channels + channel]; count++ }
                out.putShort((sum / count).toShort())
            }
        }
        out.flip()
        return out
    }

    override fun close() {
        runCatching { decoder.release() }
        runCatching { encoder?.release() }
    }
}
