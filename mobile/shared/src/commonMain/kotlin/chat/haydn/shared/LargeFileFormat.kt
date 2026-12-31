package chat.haydn.shared

/** Up to here a phone has a file, photo or voice note of a chat in memory as a whole. */
const val MAX_FILE_BYTES = 7 * 1024 * 1024

/**
 * Files over 50 MB, which only go from phone to phone, in a chat between two people. Smaller ones are cut as in
 * `FilePieces.kt`. Each piece is encrypted by itself, so a transfer goes on where it stopped, and no phone needs the whole
 * file in memory.
 *
 * The piece's number, the number of pieces and the file's size are part of what is checked. So nobody can leave one out,
 * swap two, or cut the file short.
 */
object LargeFileFormat {
    private const val SEALED = 12 + 16

    /** Encrypted, a full piece is exactly 4 MiB. */
    const val PIECE_BYTES = 4 * 1024 * 1024 - SEALED
    const val MOST_SEALED = PIECE_BYTES + SEALED
    const val MOST_BYTES = 2L * 1024 * 1024 * 1024
    /** Anything larger only goes from phone to phone. */
    const val MOST_ON_SERVERS = 50L * 1024 * 1024
    private val LAST = intArrayOf(64 * 1024, 256 * 1024, 1024 * 1024)

    fun pieces(size: Long): Int {
        require(size in 1..MOST_BYTES) { "Not the size of a large file" }
        return ((size + PIECE_BYTES - 1) / PIECE_BYTES).toInt()
    }

    /** How much of the file is in this piece. */
    fun lengthOf(index: Int, size: Long): Int {
        require(index in 0 until pieces(size)) { "No such piece" }
        return minOf(PIECE_BYTES.toLong(), size - index.toLong() * PIECE_BYTES).toInt()
    }

    /** The last piece is filled up, so that its length says little about the file. */
    fun sealedLengthOf(index: Int, size: Long): Int {
        val length = lengthOf(index, size)
        return SEALED + (LAST.firstOrNull { it - SEALED >= length }?.let { it - SEALED } ?: PIECE_BYTES)
    }

    fun partsOf(size: Long): FileParts = object : FileParts {
        override val count = pieces(size)
        override fun sealedLengthOf(index: Int) = LargeFileFormat.sealedLengthOf(index, size)
        override fun startOf(index: Int) = index.toLong() * PIECE_BYTES
        override fun lengthOf(index: Int) = LargeFileFormat.lengthOf(index, size)
    }

    private fun about(chat: String, fileId: String, index: Int, size: Long) =
        "haydn.large.v1|$chat|$fileId|$index|${pieces(size)}|$size".encodeToByteArray()

    /** [piece] has to be exactly as long as [lengthOf] says. */
    fun seal(key: ByteArray, chat: String, fileId: String, index: Int, size: Long, piece: ByteArray): ByteArray {
        require(piece.size == lengthOf(index, size)) { "Not the length of this piece" }
        val filled = piece.copyOf(sealedLengthOf(index, size) - SEALED)
        try {
            return PlatformCrypto.aes256GcmEncrypt(key, filled, about(chat, fileId, index, size))
        } finally {
            filled.fill(0)
        }
    }

    /** Null if it isn't this piece of this file. */
    fun open(key: ByteArray, chat: String, fileId: String, index: Int, size: Long, sealed: ByteArray): ByteArray? {
        if (sealed.size != sealedLengthOf(index, size)) return null
        val filled = runCatching { PlatformCrypto.aes256GcmDecrypt(key, sealed, about(chat, fileId, index, size)) }.getOrNull() ?: return null
        val length = lengthOf(index, size)
        return if (length == filled.size) filled else filled.copyOf(length).also { filled.fill(0) }
    }

    /** What a server calls a piece that it passes on. Only who has the key knows which ones belong together. */
    fun passingName(key: ByteArray, index: Int): String =
        RecoveryBackupCrypto.hkdfSha256(key, ByteArray(32), "haydn.large.pass.v1|$index".encodeToByteArray(), 32).toHexLower()
}

internal object LargeFileWantLimits {
    /** For the most pieces that a file can have. */
    const val MOST_HEX = 2 * 65
}

/** Which pieces a phone has, as it says at the start of a transfer: one bit for each. */
internal class PieceMap(private val count: Int, private val bits: ByteArray = ByteArray((count + 7) / 8)) {
    init {
        require(bits.size == (count + 7) / 8) { "Not a list of pieces for this file" }
    }

    fun has(index: Int): Boolean = bits[index / 8].toInt() and (1 shl index % 8) != 0
    fun add(index: Int) { bits[index / 8] = (bits[index / 8].toInt() or (1 shl index % 8)).toByte() }
    val missing: List<Int> get() = (0 until count).filterNot(::has)
    fun toBytes(): ByteArray = bits.copyOf()
}

/**
 * Puts the parts of a transfer together. Each part says to which piece it belongs and where: they are small, because
 * WebRTC doesn't send more at once. They arrive in order, so anything else is a mistake.
 */
internal class PieceParts(private val file: FileParts, private val wanted: List<Int>) {
    private var at = 0
    private var piece: ByteArray? = null
    private var filled = 0

    val isDone: Boolean get() = at == wanted.size

    /** The next whole piece with its number, null if it isn't complete yet. Throws if this isn't what comes next. */
    fun add(part: ByteArray): Pair<Int, ByteArray>? {
        require(!isDone && part.size > HEAD) { "Not a part of this file" }
        val index = part.int(0)
        val offset = part.int(4)
        require(index == wanted[at] && offset == filled) { "Not the next part" }
        val target = piece ?: ByteArray(file.sealedLengthOf(index)).also { piece = it }
        require(part.size - HEAD <= target.size - filled) { "More than this piece" }
        part.copyInto(target, filled, HEAD)
        filled += part.size - HEAD
        if (filled < target.size) return null
        at++
        filled = 0
        piece = null
        return index to target
    }

    companion object {
        private const val HEAD = 8
        private const val PART = 16 * 1024 - HEAD

        /** How much the other phone sends for these pieces. */
        fun bytesFor(file: FileParts, wanted: List<Int>): Long =
            wanted.sumOf { index -> file.sealedLengthOf(index).let { it + (it + PART - 1L) / PART * HEAD } }

        fun split(index: Int, sealed: ByteArray): Sequence<ByteArray> = (sealed.indices step PART).asSequence().map { offset ->
            val length = minOf(PART, sealed.size - offset)
            ByteArray(HEAD + length).also {
                it.putInt(0, index)
                it.putInt(4, offset)
                sealed.copyInto(it, HEAD, offset, offset + length)
            }
        }

        private fun ByteArray.int(at: Int) = (0..3).fold(0) { all, i -> (all shl 8) or (this[at + i].toInt() and 0xff) }
        private fun ByteArray.putInt(at: Int, value: Int) { for (i in 0..3) this[at + i] = (value ushr (24 - 8 * i)).toByte() }
    }
}
