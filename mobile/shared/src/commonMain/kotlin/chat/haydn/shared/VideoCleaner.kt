package chat.haydn.shared

/** The bytes of a video, in memory or in a file. */
internal interface VideoBytes {
    val size: Long
    operator fun get(at: Long): Byte
    operator fun set(at: Long, value: Byte)
    /** Zeros from [from] up to [to]. */
    fun clear(from: Long, to: Long)
}

private class VideoInMemory(private val bytes: ByteArray) : VideoBytes {
    override val size get() = bytes.size.toLong()
    private fun place(at: Long) = if (at in 0 until size) at.toInt() else throw IndexOutOfBoundsException()
    override fun get(at: Long) = bytes[place(at)]
    override fun set(at: Long, value: Byte) { bytes[place(at)] = value }
    override fun clear(from: Long, to: Long) {
        if (from < 0 || from > to || to > size) throw IndexOutOfBoundsException()
        bytes.fill(0, from.toInt(), to.toInt())
    }
}

/**
 * What a track of a trimmed video still shows. Many apps only note where to begin and to end, and leave the rest in the
 * file. All in microseconds: [firstUs] is when its first sample is due on its own clock, [fromUs] where the shown part
 * begins there, and [delayUs] when that is on the clock of the video.
 */
internal class ShownPart(private val firstUs: Long, private val fromUs: Long, private val lengthUs: Long, private val delayUs: Long) {
    val untilUs get() = delayUs + lengthUs
    /** What to add to the times that Android says, which begin somewhere else in each version. [saidUs] is the first of them. */
    fun shift(saidUs: Long) = firstUs - fromUs + delayUs - saidUs
    /** With the shift. */
    fun shows(atUs: Long) = atUs in delayUs until untilUs
}

/** Null for a track that it doesn't have. */
internal class TrimmedVideo(val pictures: ShownPart?, val sound: ShownPart?)

/** From its [start], because other apps don't always say that a file is a video. */
fun isVideoFile(start: ByteArray, mime: String, name: String): Boolean = VideoCleaner.isVideo(start, mime, name.substringAfterLast('.', "").lowercase())

/**
 * Removes what a video says about where, when and with what it was filmed. Only pictures and sound stay.
 *
 * Nothing moves inside the file, because both formats point to the pictures by their place in it. What has to go is turned
 * into empty filler of the same length. A video that this can't read to its end isn't sent.
 */
internal object VideoCleaner {
    /** One with more pieces than this isn't a video. Each takes memory. */
    private const val MOST_PIECES = 2_000_000
    private const val MOST_EDITS = 1_000
    /** Every encoder leaves out a little at the beginning and at the end. */
    private const val MOST_UNTRIMMED_US = 500_000L
    private const val MOST_STEPS = 1L shl 42

    private val VIDEO_NAMES = setOf(
        "mp4", "m4v", "mov", "qt", "3gp", "3g2", "webm", "mkv", "avi", "wmv", "asf", "flv", "f4v", "mpg", "mpeg", "mts", "m2ts", "ts", "ogv", "vob", "insv", "lrv", "360",
    )

    fun isVideo(bytes: ByteArray, mime: String, extension: String): Boolean =
        !mime.startsWith("audio/") && (mime.startsWith("video/") || extension in VIDEO_NAMES || isMatroska(bytes) || (isMp4(bytes) && brand(bytes) !in setOf("M4A ", "M4B ", "M4P ")))

    fun clean(bytes: ByteArray): ByteArray = bytes.copyOf().also { clean(VideoInMemory(it)) }

    /** The same for one that is too large for the memory. If this fails, some of it is still in [file]. */
    fun clean(file: VideoBytes) {
        val start = ByteArray(minOf(12L, file.size).toInt()) { file[it.toLong()] }
        try {
            when {
                isMp4(start) -> Mp4(file).clean()
                isMatroska(start) -> Matroska(file).clean()
                else -> unreadable()
            }
        } catch (e: IndexOutOfBoundsException) {
            unreadable()
        }
    }

    /** Null if nothing was cut off, or this can't tell. */
    fun trimOf(file: VideoBytes): TrimmedVideo? = try {
        if (isMp4(ByteArray(minOf(12L, file.size).toInt()) { file[it.toLong()] })) Mp4(file).trim() else null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private fun unreadable(): Nothing = throw IllegalArgumentException(HaydnErrorCopy.UNREADABLE_VIDEO)

    private fun brand(bytes: ByteArray) = if (bytes.size >= 12) bytes.copyOfRange(8, 12).decodeToString() else ""

    /** Old QuickTime files begin without `ftyp`. */
    private fun isMp4(bytes: ByteArray): Boolean = bytes.size >= 12 && bytes.copyOfRange(4, 8).decodeToString() in setOf("ftyp", "moov", "mdat", "wide")

    private fun isMatroska(bytes: ByteArray): Boolean =
        bytes.size >= 12 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()

    private class Box(val type: String, val start: Long, val body: Long, val end: Long)

    private class Mp4(private val file: VideoBytes) {
        private var inParts = false
        private var otherTracks = false
        /** Where the pictures and the sound lie. */
        private val used = ArrayList<LongArray>()
        private val media = ArrayList<Box>()

        fun clean() {
            var hasTracks = false
            for (box in boxes(0L, file.size)) when (box.type) {
                "ftyp", "styp", "sidx", "ssix", "mfra", "pdin" -> Unit
                "mdat" -> media += box
                "moof" -> { inParts = true; part(box) }
                "moov" -> { movie(box); hasTracks = true }
                else -> erase(box)
            }
            if (!hasTracks) unreadable()
            // In such a file it is hard to tell which bytes belong to a hidden track.
            if (inParts) { if (otherTracks) unreadable() else return }
            eraseUnused()
        }

        private fun movie(movie: Box) {
            for (box in boxes(movie.body, movie.end)) when (box.type) {
                "mvhd" -> eraseTimes(box)
                "trak" -> track(box)
                "mvex", "iods" -> Unit
                "cmov" -> unreadable()
                else -> erase(box)
            }
        }

        private fun track(track: Box) {
            val media = boxes(track.body, track.end).firstOrNull { it.type == "mdia" } ?: unreadable()
            val inside = boxes(media.body, media.end)
            val handler = inside.firstOrNull { it.type == "hdlr" }?.also { need(it, 24) } ?: unreadable()
            val kind = text(handler.body + 8)
            // Cameras and drones write the way they took into tracks of their own, also as subtitles.
            if (kind != "vide" && kind != "soun") {
                otherTracks = true
                return erase(track)
            }
            for (box in boxes(track.body, track.end)) when (box.type) {
                "tkhd" -> eraseTimes(box)
                "mdia", "edts" -> Unit
                else -> erase(box)
            }
            // The name of the program that made it.
            file.clear(handler.body + 24, handler.end)
            for (box in inside) when (box.type) {
                "mdhd" -> eraseTimes(box)
                "minf" -> for (part in boxes(box.body, box.end)) when (part.type) {
                    "stbl" -> samples(part, isVideo = kind == "vide")
                    "udta", "meta", "uuid", "free", "skip" -> erase(part)
                }
                "hdlr", "elng" -> Unit
                else -> erase(box)
            }
        }

        fun trim(): TrimmedVideo? {
            val movie = boxes(0L, file.size).firstOrNull { it.type == "moov" } ?: return null
            val inside = boxes(movie.body, movie.end)
            val (clock, _) = clock(inside.firstOrNull { it.type == "mvhd" } ?: return null)
            val parts = HashMap<String, ShownPart?>()
            var hidesSome = false
            for (track in inside) if (track.type == "trak") {
                val media = boxes(track.body, track.end).firstOrNull { it.type == "mdia" } ?: continue
                val kind = text((boxes(media.body, media.end).firstOrNull { it.type == "hdlr" } ?: continue).also { need(it, 12) }.body + 8)
                // Whoever makes the video smaller takes the first of each.
                if (kind != "vide" && kind != "soun" || kind in parts) continue
                val (part, hidden) = shown(track, media, clock) ?: (null to 0L)
                parts[kind] = part
                if (hidden > MOST_UNTRIMMED_US) hidesSome = true
            }
            return if (hidesSome) TrimmedVideo(parts["vide"], parts["soun"]) else null
        }

        /** Its shown part, and how much isn't shown. */
        private fun shown(track: Box, media: Box, movieClock: Long): Pair<ShownPart, Long>? {
            val list = boxes(track.body, track.end).firstOrNull { it.type == "edts" }?.let { boxes(it.body, it.end) }?.firstOrNull { it.type == "elst" } ?: return null
            val (clock, duration) = clock(boxes(media.body, media.end).firstOrNull { it.type == "mdhd" } ?: return null)
            need(list, 8)
            val wide = file[list.body].toInt() == 1
            val each = if (wide) 20 else 12
            val count = number(list.body + 4)
            if (count !in 1..MOST_EDITS || count * each > list.end - list.body - 8) return null
            var delay = 0L
            var from = Long.MAX_VALUE
            var until = 0L
            for (i in 0 until count) {
                val at = list.body + 8 + i * each
                val length = (if (wide) long(at) else number(at)).inUs(movieClock)
                val begin = if (wide) long(at + 8) else number(at + 4).toInt().toLong()
                if (begin < 0) { if (from == Long.MAX_VALUE) delay += length; continue }
                // With several parts, what lies between them stays.
                from = minOf(from, begin.inUs(clock))
                until = maxOf(until, begin.inUs(clock) + length)
            }
            // Without a length, as in a live recording, it goes to the end.
            if (from == Long.MAX_VALUE || until <= from) return null
            return ShownPart(firstDue(media).inUs(clock), from, until - from, delay) to duration.inUs(clock) - (until - from)
        }

        /** When the first picture is due: with some kinds, others that come later in the file are shown before it. */
        private fun firstDue(media: Box): Long {
            val table = boxes(media.body, media.end).firstOrNull { it.type == "minf" }?.let { boxes(it.body, it.end) }?.firstOrNull { it.type == "stbl" } ?: return 0
            val offsets = boxes(table.body, table.end).firstOrNull { it.type == "ctts" } ?: return 0
            return if (offsets.end - offsets.body < 16 || number(offsets.body + 4) == 0L) 0 else number(offsets.body + 12).toInt().toLong()
        }

        /** How many steps a second has, and how many steps it takes. */
        private fun clock(head: Box): Pair<Long, Long> {
            need(head, 20)
            val wide = file[head.body].toInt() == 1
            if (wide) need(head, 32)
            val clock = number(head.body + if (wide) 20 else 12)
            if (clock == 0L) unreadable()
            return clock to if (wide) long(head.body + 24) else number(head.body + 16)
        }

        private fun Long.inUs(clock: Long) = if (this !in 0..MOST_STEPS && this !in -MOST_STEPS..0) unreadable() else this / clock * 1_000_000 + this % clock * 1_000_000 / clock

        private fun part(part: Box) {
            for (box in boxes(part.body, part.end)) when (box.type) {
                "mfhd" -> Unit
                "traf" -> for (inner in boxes(box.body, box.end)) if (inner.type in setOf("udta", "meta", "uuid", "free", "skip")) erase(inner)
                else -> erase(box)
            }
        }

        private fun samples(table: Box, isVideo: Boolean) {
            val parts = boxes(table.body, table.end).onEach { if (it.type in setOf("udta", "meta", "uuid", "free", "skip")) erase(it) }.associateBy { it.type }
            if (isVideo) parts["stsd"]?.let { list ->
                need(list, 8)
                // Often the name of the camera.
                for (kind in boxes(list.body + 8, list.end)) if (kind.end - kind.start >= 86) file.clear(kind.start + 50, kind.start + 82)
            }
            val sizes = parts["stsz"] ?: parts["stz2"]?.let { unreadable() } ?: return
            need(sizes, 12)
            val same = number(sizes.body + 4)
            val count = number(sizes.body + 8)
            if (count == 0L) return
            if (same == 0L && count * 4 > sizes.end - sizes.body - 12) unreadable()
            val wide = parts["co64"]
            val places = wide ?: parts["stco"] ?: unreadable()
            val runs = parts["stsc"] ?: unreadable()
            need(places, 8)
            need(runs, 8)
            val chunks = number(places.body + 4)
            val runCount = number(runs.body + 4)
            if (chunks * (if (wide != null) 8 else 4) > places.end - places.body - 8 || runCount * 12 > runs.end - runs.body - 8 || runCount == 0L) unreadable()
            var sample = 0L
            var run = 0L
            if (chunks + used.size > MOST_PIECES) unreadable()
            for (chunk in 0L until chunks) {
                while (run + 1 < runCount && number(runs.body + 8 + (run + 1) * 12) <= chunk + 1) run++
                val from = if (wide != null) long(places.body + 8 + chunk * 8) else number(places.body + 8 + chunk * 4)
                val here = minOf(number(runs.body + 8 + run * 12 + 4), count - sample)
                var bytes = 0L
                if (same != 0L) bytes = same * here
                else for (i in 0 until here) bytes += number(sizes.body + 12 + (sample + i) * 4)
                sample += here
                if (from < 0 || bytes < 0 || from > file.size || from + bytes > file.size) unreadable()
                if (bytes > 0) used += longArrayOf(from, from + bytes)
            }
            if (sample < count) unreadable()
        }

        /** What no track points to can be anything, for example what a removed track pointed to. */
        private fun eraseUnused() {
            used.sortBy { it[0] }
            for (box in media) {
                var at = box.body
                for ((from, to) in used) {
                    if (to <= at) continue
                    if (from >= box.end) break
                    if (from > at) file.clear(at, from)
                    at = to
                }
                if (at < box.end) file.clear(at, box.end)
            }
        }

        private fun eraseTimes(box: Box) {
            need(box, 4)
            val length = if (file[box.body].toInt() == 1) 16 else 8
            need(box, 4 + length)
            file.clear(box.body + 4, box.body + 4 + length)
        }

        private fun erase(box: Box) {
            "free".forEachIndexed { i, letter -> file[box.start + 4 + i] = letter.code.toByte() }
            file.clear(box.body, box.end)
        }

        private fun boxes(from: Long, end: Long): List<Box> = buildList {
            var at = from
            while (at < end) {
                // QuickTime ends some lists with four zeros.
                if (end - at < 8) { if ((at until end).all { file[it].toInt() == 0 }) return@buildList else unreadable() }
                val said = number(at)
                val body = if (said == 1L) 16 else 8
                val length = when (said) { 1L -> long(at + 8); 0L -> end - at; else -> said }
                if (length < body || length > end - at) unreadable()
                if (size == MOST_PIECES) unreadable()
                add(Box(text(at + 4), at, at + body, at + length))
                at += length
            }
        }

        private fun need(box: Box, bytes: Int) { if (box.end - box.body < bytes) unreadable() }
        private fun text(at: Long) = CharArray(4) { (file[at + it].toInt() and 0xFF).toChar() }.concatToString()
        private fun number(at: Long): Long = (0..3).fold(0L) { all, i -> (all shl 8) or (file[at + i].toLong() and 0xFF) }
        private fun long(at: Long): Long = (number(at) shl 32) or number(at + 4)
    }

    /** WebM and MKV. */
    private class Matroska(private val file: VideoBytes) {
        /** Where it ends is null if the file doesn't say, as in a live recording. */
        private class Part(val id: Long, val start: Long, val body: Long, val end: Long?)

        fun clean() {
            val head = part(0L, file.size)
            var hasTracks = false
            var at = head.end ?: unreadable()
            while (at < file.size) {
                val segment = part(at, file.size)
                if (segment.id != 0x18538067L) { erase(segment); at = segment.end ?: unreadable(); continue }
                val end = segment.end ?: file.size
                at = segment.body
                while (at < end) {
                    val part = part(at, end)
                    // What is inside follows as if it weren't. Only these may leave their length open.
                    if (part.end == null) { if (part.id != 0x1F43B675L) unreadable(); at = part.body; continue }
                    when (part.id) {
                        0x1F43B675L, 0x1C53BB6BL, 0x114D9B74L -> Unit // pictures and sound, and where they are
                        0xE7L, 0xA3L, 0xA0L, 0xA7L, 0xABL -> Unit // inside of an open cluster
                        0x1549A966L -> about(part)
                        0x1654AE6BL -> { tracks(part); hasTracks = true }
                        else -> erase(part)
                    }
                    at = part.end
                }
            }
            if (!hasTracks) unreadable()
        }

        private fun about(info: Part) = each(info) {
            when (it.id) {
                0x2AD7B1L, 0x4489L -> Unit // how long it is
                // A file has to name programs, but these can be empty.
                0x4D80L, 0x5741L -> file.clear(it.body, it.end!!)
                else -> erase(it)
            }
        }

        private fun tracks(tracks: Part) = each(tracks) { track ->
            if (track.id != 0xAEL) return@each erase(track)
            var kind = -1
            each(track) {
                if (it.id == 0x83L && it.end!! > it.body) kind = file[it.end - 1].toInt()
                if (it.id == 0x536EL) erase(it)
            }
            if (kind != 1 && kind != 2) unreadable()
        }

        private fun each(parent: Part, act: (Part) -> Unit) {
            val end = parent.end ?: unreadable()
            var at = parent.body
            while (at < end) {
                val part = part(at, end)
                val next = part.end ?: unreadable()
                act(part)
                at = next
            }
        }

        private fun erase(part: Part) {
            val end = part.end ?: unreadable()
            val length = end - part.start
            // Filler: its name, then its length in one byte or in eight.
            file.clear(part.start, end)
            file[part.start] = 0xEC.toByte()
            if (length < 128) file[part.start + 1] = (0x80L or (length - 2)).toByte()
            else {
                file[part.start + 1] = 0x01
                for (i in 0..3) file[part.start + 8 - i] = ((length - 9) ushr (8 * i)).toByte()
            }
        }

        private fun part(at: Long, limit: Long): Part {
            val nameBytes = lengthOf(at, 4)
            var id = 0L
            for (i in 0 until nameBytes) id = (id shl 8) or (file[at + i].toLong() and 0xFF)
            val sizeAt = at + nameBytes
            val sizeBytes = lengthOf(sizeAt, 8)
            var size = file[sizeAt].toLong() and (0xFFL shr sizeBytes)
            var open = size == (0xFFL shr sizeBytes)
            for (i in 1 until sizeBytes) {
                val next = file[sizeAt + i].toLong() and 0xFF
                open = open && next == 0xFFL
                size = (size shl 8) or next
            }
            val body = sizeAt + sizeBytes
            if (body > limit || (!open && (size < 0 || size > limit - body))) unreadable()
            return Part(id, at, body, if (open) null else body + size)
        }

        /** The zeros in front say how many bytes a number has. */
        private fun lengthOf(at: Long, most: Int): Int {
            val first = file[at].toInt() and 0xFF
            val length = if (first == 0) 9 else first.countLeadingZeroBits() - 23
            return if (length <= most) length else unreadable()
        }
    }
}
