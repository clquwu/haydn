package chat.haydn.shared

/**
 * Removes what a video says about where, when and with what it was filmed. Only pictures and sound stay.
 *
 * Nothing moves inside the file, because both formats point to the pictures by their place in it. What has to go is turned
 * into empty filler of the same length. A video that this can't read to its end isn't sent.
 */
internal object VideoCleaner {
    private val VIDEO_NAMES = setOf(
        "mp4", "m4v", "mov", "qt", "3gp", "3g2", "webm", "mkv", "avi", "wmv", "asf", "flv", "f4v", "mpg", "mpeg", "mts", "m2ts", "ts", "ogv", "vob", "insv", "lrv", "360",
    )

    fun isVideo(bytes: ByteArray, mime: String, extension: String): Boolean =
        !mime.startsWith("audio/") && (mime.startsWith("video/") || extension in VIDEO_NAMES || isMatroska(bytes) || (isMp4(bytes) && brand(bytes) !in setOf("M4A ", "M4B ", "M4P ")))

    fun clean(bytes: ByteArray): ByteArray {
        val out = bytes.copyOf()
        try {
            when {
                isMp4(out) -> Mp4(out).clean()
                isMatroska(out) -> Matroska(out).clean()
                else -> unreadable()
            }
        } catch (e: IndexOutOfBoundsException) {
            unreadable()
        }
        return out
    }

    private fun unreadable(): Nothing = throw IllegalArgumentException(HaydnErrorCopy.UNREADABLE_VIDEO)

    private fun brand(bytes: ByteArray) = if (bytes.size >= 12) bytes.copyOfRange(8, 12).decodeToString() else ""

    /** Old QuickTime files begin without `ftyp`. */
    private fun isMp4(bytes: ByteArray): Boolean = bytes.size >= 12 && bytes.copyOfRange(4, 8).decodeToString() in setOf("ftyp", "moov", "mdat", "wide")

    private fun isMatroska(bytes: ByteArray): Boolean =
        bytes.size >= 12 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()

    private class Box(val type: String, val start: Int, val body: Int, val end: Int)

    private class Mp4(private val file: ByteArray) {
        private var inParts = false
        private var otherTracks = false
        /** Where the pictures and the sound lie. */
        private val used = ArrayList<IntArray>()
        private val media = ArrayList<Box>()

        fun clean() {
            var hasTracks = false
            for (box in boxes(0, file.size)) when (box.type) {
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
            file.fill(0, handler.body + 24, handler.end)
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
                for (kind in boxes(list.body + 8, list.end)) if (kind.end - kind.start >= 86) file.fill(0, kind.start + 50, kind.start + 82)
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
            var run = 0
            for (chunk in 0 until chunks.toInt()) {
                while (run + 1 < runCount && number(runs.body + 8 + (run + 1) * 12) <= chunk + 1) run++
                val from = if (wide != null) long(places.body + 8 + chunk * 8) else number(places.body + 8 + chunk * 4)
                val here = minOf(number(runs.body + 8 + run * 12 + 4), count - sample)
                var bytes = 0L
                if (same != 0L) bytes = same * here
                else for (i in 0 until here) bytes += number(sizes.body + 12 + ((sample + i) * 4).toInt())
                sample += here
                if (from < 0 || bytes < 0 || from > file.size || from + bytes > file.size) unreadable()
                if (bytes > 0) used += intArrayOf(from.toInt(), (from + bytes).toInt())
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
                    if (from > at) file.fill(0, at, from)
                    at = to
                }
                if (at < box.end) file.fill(0, at, box.end)
            }
        }

        private fun eraseTimes(box: Box) {
            need(box, 4)
            val length = if (file[box.body].toInt() == 1) 16 else 8
            need(box, 4 + length)
            file.fill(0, box.body + 4, box.body + 4 + length)
        }

        private fun erase(box: Box) {
            "free".encodeToByteArray().copyInto(file, box.start + 4)
            file.fill(0, box.body, box.end)
        }

        private fun boxes(from: Int, end: Int): List<Box> = buildList {
            var at = from
            while (at < end) {
                // QuickTime ends some lists with four zeros.
                if (end - at < 8) { if ((at until end).all { file[it].toInt() == 0 }) return@buildList else unreadable() }
                val size = number(at)
                val body = if (size == 1L) 16 else 8
                val length = when (size) { 1L -> long(at + 8); 0L -> (end - at).toLong(); else -> size }
                if (length < body || length > end - at) unreadable()
                add(Box(text(at + 4), at, at + body, at + length.toInt()))
                at += length.toInt()
            }
        }

        private fun need(box: Box, bytes: Int) { if (box.end - box.body < bytes) unreadable() }
        private fun text(at: Int) = CharArray(4) { (file[at + it].toInt() and 0xFF).toChar() }.concatToString()
        private fun number(at: Int): Long = (0..3).fold(0L) { all, i -> (all shl 8) or (file[at + i].toLong() and 0xFF) }
        private fun long(at: Int): Long = (number(at) shl 32) or number(at + 4)
    }

    /** WebM and MKV. */
    private class Matroska(private val file: ByteArray) {
        /** Where it ends is null if the file doesn't say, as in a live recording. */
        private class Part(val id: Long, val start: Int, val body: Int, val end: Int?)

        fun clean() {
            val head = part(0, file.size)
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
                0x4D80L, 0x5741L -> file.fill(0, it.body, it.end!!)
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
            file.fill(0, part.start, end)
            file[part.start] = 0xEC.toByte()
            if (length < 128) file[part.start + 1] = (0x80 or (length - 2)).toByte()
            else {
                file[part.start + 1] = 0x01
                for (i in 0..3) file[part.start + 8 - i] = ((length - 9) ushr (8 * i)).toByte()
            }
        }

        private fun part(at: Int, limit: Int): Part {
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
            return Part(id, at, body, if (open) null else body + size.toInt())
        }

        /** The zeros in front say how many bytes a number has. */
        private fun lengthOf(at: Int, most: Int): Int {
            val first = file[at].toInt() and 0xFF
            val length = if (first == 0) 9 else first.countLeadingZeroBits() - 23
            return if (length <= most) length else unreadable()
        }
    }
}
