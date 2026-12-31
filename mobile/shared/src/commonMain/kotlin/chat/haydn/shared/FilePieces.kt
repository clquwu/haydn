package chat.haydn.shared

/**
 * Files up to [LargeFileFormat.MOST_ON_SERVERS], in chats, groups and Spaces. A file consists of slots of 64 KiB. Each
 * holds one piece that is encrypted by itself, and the first one begins with the list: the SHA-256 of every encrypted
 * piece. The message has the SHA-256 of that list.
 *
 * So a phone can check each piece before it decrypts it, and show the beginning of a photo while the rest still comes.
 * Somebody who changes, swaps, repeats or leaves out a piece, or takes one from another file, is always noticed. That is
 * also true for a member of a group, who has the key of the file.
 *
 * Phones send and load whole parts, the same for everybody: first 256 KiB, then 1 MiB each. After a break they go on
 * with the next one.
 */
class FilePieces private constructor(val sizeBytes: Long, val total: Int) : FileParts {
    private val slots = total / SLOT
    private val listBytes = HASH * slots
    private val inFirst = SLOT - listBytes - SEALED

    override val count: Int = partsIn(total.toLong())

    fun offsetOf(part: Int): Int = if (part == 0) 0 else FIRST_PART + (part - 1) * PART

    override fun sealedLengthOf(index: Int): Int {
        require(index in 0 until count) { "No such part" }
        return minOf(if (index == 0) FIRST_PART else PART, total - offsetOf(index))
    }

    /** How many bytes of the file are in the slots before this one. */
    private fun before(slot: Int): Long = if (slot == 0) 0 else minOf(sizeBytes, inFirst + (slot - 1).toLong() * IN_SLOT)

    private fun slotsOf(part: Int): IntRange = offsetOf(part) / SLOT until (offsetOf(part) + sealedLengthOf(part)) / SLOT

    override fun startOf(index: Int): Long = before(slotsOf(index).first)
    override fun lengthOf(index: Int): Int = (before(slotsOf(index).last + 1) - startOf(index)).toInt()

    /** Where the encrypted piece of a slot begins, seen from the beginning of the slot. */
    private fun startIn(slot: Int) = if (slot == 0) listBytes else 0

    private fun about(place: String, fileId: String, slot: Int) = "haydn.file.v1|$place|$fileId|$slot|$slots|$sizeBytes".encodeToByteArray()

    /**
     * Encrypts the file that [read] gives, and hands each part to [keep]. The first one comes last, because the list is in
     * it. Returns the SHA-256 of the list.
     */
    suspend fun seal(key: ByteArray, place: String, fileId: String, read: suspend (ByteArray) -> Unit, keep: suspend (Int, ByteArray) -> Unit): String {
        val list = ByteArray(listBytes)
        val first = ByteArray(sealedLengthOf(0))
        for (part in 0 until count) {
            val sealed = if (part == 0) first else ByteArray(sealedLengthOf(part))
            slotsOf(part).forEachIndexed { at, slot ->
                // What is behind the end of the file stays empty.
                val plain = ByteArray(if (slot == 0) inFirst else IN_SLOT)
                val piece = try {
                    val length = (before(slot + 1) - before(slot)).toInt()
                    if (length == plain.size) read(plain) else if (length > 0) ByteArray(length).let { end -> read(end); end.copyInto(plain); end.fill(0) }
                    PlatformCrypto.aes256GcmEncrypt(key, plain, about(place, fileId, slot))
                } finally {
                    plain.fill(0)
                }
                PlatformCrypto.sha256(piece).copyInto(list, slot * HASH)
                piece.copyInto(sealed, at * SLOT + startIn(slot))
            }
            if (part > 0) keep(part, sealed)
        }
        list.copyInto(first)
        keep(0, first)
        return PlatformCrypto.sha256(list).toHexLower()
    }

    /** The list from the first part. Null if it isn't the one that the message names, or if a piece of this part is wrong. */
    fun listIn(firstPart: ByteArray, sha256Hex: String): PieceList? {
        if (firstPart.size != sealedLengthOf(0)) return null
        val list = firstPart.copyOf(listBytes)
        if (PlatformCrypto.sha256(list).toHexLower() != sha256Hex) return null
        return PieceList(list).takeIf { it.has(0, firstPart) }
    }

    /** The fingerprints of all pieces, once they were checked against the message. */
    inner class PieceList internal constructor(private val list: ByteArray) {
        /** Whether [sealed] is this part of this file. */
        fun has(part: Int, sealed: ByteArray): Boolean {
            if (part !in 0 until count || sealed.size != sealedLengthOf(part)) return false
            val slots = slotsOf(part)
            return slots.all { slot ->
                val at = (slot - slots.first) * SLOT
                val hash = PlatformCrypto.sha256(sealed.copyOfRange(at + startIn(slot), at + SLOT))
                (0 until HASH).all { hash[it] == list[slot * HASH + it] }
            }
        }

        /** What is in this part of the file. Null if it isn't this part, and then nothing of it was decrypted. */
        fun open(key: ByteArray, place: String, fileId: String, part: Int, sealed: ByteArray): ByteArray? {
            if (!has(part, sealed)) return null
            val out = ByteArray(lengthOf(part))
            val slots = slotsOf(part)
            for (slot in slots) {
                val at = (slot - slots.first) * SLOT
                val plain = runCatching {
                    PlatformCrypto.aes256GcmDecrypt(key, sealed.copyOfRange(at + startIn(slot), at + SLOT), about(place, fileId, slot))
                }.getOrNull()
                if (plain == null) {
                    out.fill(0)
                    return null
                }
                plain.copyInto(out, (before(slot) - startOf(part)).toInt(), 0, (before(slot + 1) - before(slot)).toInt())
                plain.fill(0)
            }
            return out
        }
    }

    companion object {
        const val SLOT = 64 * 1024
        const val FIRST_PART = 256 * 1024
        const val PART = 1024 * 1024
        private const val HASH = 32
        private const val SEALED = 12 + 16
        private const val IN_SLOT = SLOT - SEALED
        private const val STEP = 4 * PART
        private val SMALL = sequenceOf(SLOT, FIRST_PART, PART)

        /** A hub has the same list. */
        private val IN_SPACES = SMALL.toList() + listOf(STEP, 2 * STEP, 3 * STEP, MAX_SPACE_FILE_BYTES + SLOT)

        private fun room(total: Int): Long = total.toLong() - total / SLOT * (HASH + SEALED)

        /** Filled up, so that only a few sizes are ever seen. Null if a file can't have this one. */
        fun of(sizeBytes: Long, inSpace: Boolean = false): FilePieces? {
            if (sizeBytes < 1 || sizeBytes > if (inSpace) MAX_SPACE_FILE_BYTES.toLong() else LargeFileFormat.MOST_ON_SERVERS) return null
            val totals = if (inSpace) IN_SPACES.asSequence() else SMALL + generateSequence(STEP) { it + STEP }
            return FilePieces(sizeBytes, totals.first { room(it) >= sizeBytes })
        }

        /** How many parts a file of [total] encrypted bytes has. */
        fun partsIn(total: Long): Int = if (total <= FIRST_PART) 1 else (1 + (total - FIRST_PART + PART - 1) / PART).toInt()

        /** What a server calls a part. Only who has the key knows which ones belong together. */
        fun nameOf(key: ByteArray, part: Int): String = name(key, "haydn.file.part.v1|$part")

        private fun name(key: ByteArray, about: String) = RecoveryBackupCrypto.hkdfSha256(key, ByteArray(32), about.encodeToByteArray(), 32).toHexLower()
    }
}

/** How a file is cut into what is sent and kept by itself. */
interface FileParts {
    val count: Int
    /** Encrypted, as servers and other phones have it. */
    fun sealedLengthOf(index: Int): Int
    /** Where this part begins in the file, and how much of the file is in it. */
    fun startOf(index: Int): Long
    fun lengthOf(index: Int): Int
}

/** Reads somewhere in a file that is kept in parts. Holds the last two, because a player reads pictures and sound in small steps by turns. */
class PieceReader(val size: Long, private val parts: FileParts, private val part: (Int) -> ByteArray?) {
    /** One that is in memory as a whole. */
    constructor(whole: ByteArray) : this(whole.size.toLong(), InOne(whole.size), { whole })

    private class InOne(private val size: Int) : FileParts {
        override val count = 1
        override fun sealedLengthOf(index: Int) = size
        override fun startOf(index: Int) = 0L
        override fun lengthOf(index: Int) = size
    }

    private class Held(val start: Long, val bytes: ByteArray) {
        fun has(at: Long) = at in start until start + bytes.size
    }

    private var held = emptyList<Held>()

    /** How many bytes it put into [buffer], or -1 at the end of the file or if a part is gone. */
    fun read(at: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (at !in 0 until size) return -1
        if (count <= 0) return 0
        val now = held.firstOrNull { it.has(at) } ?: run {
            // Its place is needed first, so there are never three.
            held.drop(1).forEach { it.bytes.fill(0) }
            held = held.take(1)
            val index = (0 until parts.count).last { parts.startOf(it) <= at }
            Held(parts.startOf(index), part(index) ?: return -1).takeIf { it.has(at) } ?: return -1
        }
        held = listOf(now) + held.filter { it !== now }
        val from = (at - now.start).toInt()
        val here = minOf(count, now.bytes.size - from)
        now.bytes.copyInto(buffer, offset, from, from + here)
        return here
    }

    fun close() {
        held.forEach { it.bytes.fill(0) }
        held = emptyList()
    }
}

/** A photo while it loads. [bytes] is null if nothing can be shown before all of it is there. */
class PhotoNow(val bytes: ByteArray?, val isWhole: Boolean)

/** A photo that is only here in part ends in the middle. With this, Android draws what there is. */
object PhotoSoFar {
    /**
     * What can be shown from the first [bytes] of a photo, or null if that needs the whole file. This is where another
     * photo format that loads step by step would be added.
     */
    fun showable(bytes: ByteArray): ByteArray? =
        if (isStepwiseJpeg(bytes)) bytes + byteArrayOf(0xff.toByte(), 0xd9.toByte()) else null

    /** A JPEG that has the whole picture at once, first blurry and then sharper. Others begin with their upper part. */
    private fun isStepwiseJpeg(bytes: ByteArray): Boolean {
        fun at(i: Int) = bytes[i].toInt() and 0xff
        if (bytes.size < 4 || at(0) != 0xff || at(1) != 0xd8) return false
        var i = 2
        while (i + 3 < bytes.size) {
            if (at(i) != 0xff) return false
            when (at(i + 1)) {
                0xff -> { i++; continue }
                0xc2 -> return true
                // Another kind, or the picture itself.
                0xc0, 0xc1, 0xc3, 0xda, 0xd9 -> return false
            }
            i += 2 + (at(i + 2) shl 8 or at(i + 3))
        }
        return false
    }
}
