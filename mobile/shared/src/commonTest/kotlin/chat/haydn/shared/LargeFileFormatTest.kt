package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LargeFileFormatTest {
    private val key = ByteArray(32) { 7 }
    private val chat = "ab".repeat(32)
    private val id = "cd".repeat(32)
    private val piece = LargeFileFormat.PIECE_BYTES

    @Test
    fun pieces_cover_the_whole_file() {
        for (size in listOf(1L, piece - 1L, piece.toLong(), piece + 1L, 100L * 1024 * 1024, LargeFileFormat.MOST_BYTES)) {
            val count = LargeFileFormat.pieces(size)
            assertEquals(size, (0 until count).sumOf { LargeFileFormat.lengthOf(it, size).toLong() })
            for (index in listOf(0, count - 1)) assertTrue(LargeFileFormat.sealedLengthOf(index, size) in 64 * 1024..4 * 1024 * 1024)
        }
        assertFailsWith<IllegalArgumentException> { LargeFileFormat.pieces(0) }
        assertFailsWith<IllegalArgumentException> { LargeFileFormat.pieces(LargeFileFormat.MOST_BYTES + 1) }
        assertFailsWith<IllegalArgumentException> { LargeFileFormat.lengthOf(2, piece * 2L) }
    }

    @Test
    fun the_last_piece_only_says_roughly_how_long_it_is() {
        val sizes = (1..60_000 step 997).map { LargeFileFormat.sealedLengthOf(1, piece + it.toLong()) }
        assertEquals(setOf(64 * 1024), sizes.toSet())
        assertEquals(256 * 1024, LargeFileFormat.sealedLengthOf(0, 64L * 1024))
        assertEquals(4 * 1024 * 1024, LargeFileFormat.sealedLengthOf(0, 1024L * 1024))
    }

    @Test
    fun a_piece_only_opens_in_its_place() {
        val size = piece + 5_000L
        val content = Random(1).nextBytes(5_000)
        val sealed = LargeFileFormat.seal(key, chat, id, 1, size, content)
        assertContentEquals(content, LargeFileFormat.open(key, chat, id, 1, size, sealed))
        assertNull(LargeFileFormat.open(key, chat, id, 0, size, sealed))
        assertNull(LargeFileFormat.open(key, chat, id, 1, size + 1, sealed), "the file is longer")
        assertNull(LargeFileFormat.open(key, chat, "ce".repeat(32), 1, size, sealed))
        assertNull(LargeFileFormat.open(key, "ac".repeat(32), id, 1, size, sealed))
        assertNull(LargeFileFormat.open(ByteArray(32), chat, id, 1, size, sealed))
        assertNull(LargeFileFormat.open(key, chat, id, 1, size, sealed.copyOf(sealed.size - 1)))
        sealed[500] = (sealed[500] + 1).toByte()
        assertNull(LargeFileFormat.open(key, chat, id, 1, size, sealed))
        assertFailsWith<IllegalArgumentException> { LargeFileFormat.seal(key, chat, id, 1, size, content.copyOf(4_999)) }
    }

    @Test
    fun a_transfer_goes_on_with_what_is_missing() {
        val size = piece * 9L + 100
        val had = PieceMap(LargeFileFormat.pieces(size))
        for (index in listOf(0, 1, 2, 3, 4, 5, 6, 8)) had.add(index)
        val told = PieceMap(LargeFileFormat.pieces(size), had.toBytes())
        assertEquals(listOf(7, 9), told.missing)
        val sealed = mapOf(7 to Random(7).nextBytes(4 * 1024 * 1024), 9 to Random(9).nextBytes(64 * 1024))
        val parts = PieceParts(LargeFileFormat.partsOf(size), told.missing)
        val got = told.missing.flatMap { index -> PieceParts.split(index, sealed.getValue(index)).toList() }.mapNotNull { parts.add(it) }
        assertEquals(listOf(7, 9), got.map { it.first })
        for ((index, bytes) in got) assertContentEquals(sealed.getValue(index), bytes)
        assertTrue(parts.isDone)
        assertFailsWith<IllegalArgumentException> { parts.add(ByteArray(20)) }
    }

    @Test
    fun anything_but_the_next_part_is_refused() {
        val size = piece * 2L
        val sealed = ByteArray(4 * 1024 * 1024)
        val first = PieceParts.split(0, sealed).toList()
        assertTrue(first.all { it.size <= 16 * 1024 })
        assertFailsWith<IllegalArgumentException> { PieceParts(LargeFileFormat.partsOf(size), listOf(0, 1)).add(first[1]) }
        assertFailsWith<IllegalArgumentException> { PieceParts(LargeFileFormat.partsOf(size), listOf(1)).add(first[0]) }
        assertFailsWith<IllegalArgumentException> { PieceParts(LargeFileFormat.partsOf(size), listOf(0)).add(ByteArray(8)) }
        val parts = PieceParts(LargeFileFormat.partsOf(size), listOf(0))
        for (part in first.dropLast(1)) assertNull(parts.add(part))
        assertFailsWith<IllegalArgumentException>("longer than the piece") { parts.add(first.last() + ByteArray(10)) }
        assertFalse(parts.isDone)
        assertFailsWith<IllegalArgumentException> { PieceMap(9, ByteArray(1)) }
    }
}
