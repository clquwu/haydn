package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

private const val CHAT = "chat"
private const val ID = "file"

class FilePiecesTest {
    private val key = ByteArray(32) { it.toByte() }

    private class Sealed(val shape: FilePieces, val sha: String, val parts: List<ByteArray>, val order: List<Int>)

    private suspend fun seal(file: ByteArray, inSpace: Boolean = false, id: String = ID, place: String = CHAT, key: ByteArray = this.key): Sealed {
        val shape = assertNotNull(FilePieces.of(file.size.toLong(), inSpace))
        val parts = arrayOfNulls<ByteArray>(shape.count)
        val order = mutableListOf<Int>()
        var at = 0
        val sha = shape.seal(key, place, id, read = { into -> file.copyInto(into, 0, at, at + into.size); at += into.size }) { part, sealed ->
            parts[part] = sealed
            order += part
        }
        return Sealed(shape, sha, parts.map { assertNotNull(it) }, order)
    }

    private fun Sealed.open(parts: List<ByteArray> = this.parts, sha: String = this.sha, place: String = CHAT, id: String = ID): ByteArray? {
        val list = shape.listIn(parts[0], sha) ?: return null
        return parts.indices.fold(ByteArray(0)) { all, i -> all + (list.open(key, place, id, i, parts[i]) ?: return null) }
    }

    private fun bytes(size: Int, seed: Int = 1) = Random(seed).nextBytes(size)

    @Test
    fun filesOfEverySizeComeBackTheSame() = runTest {
        val room = 64 * 1024 - 60
        val sizes = listOf(1, 100, room, room + 1, 4 * room, 4 * room + 1, 16 * room + 1, 1024 * 1024, 3_000_000)
        for (size in sizes) for (inSpace in listOf(false, true)) {
            val file = bytes(size)
            val sealed = seal(file, inSpace)
            assertContentEquals(file, sealed.open(), "$size")
            assertEquals(sealed.shape.total, sealed.parts.sumOf { it.size })
            assertEquals(size.toLong(), (0 until sealed.shape.count).sumOf { sealed.shape.lengthOf(it).toLong() })
        }
    }

    @Test
    fun onlyAFewSizesAreSeen() {
        val mb = 1024 * 1024
        fun total(size: Int, inSpace: Boolean = false) = FilePieces.of(size.toLong(), inSpace)?.total
        assertEquals(listOf<Int?>(64 * 1024, 256 * 1024, mb, 4 * mb, 8 * mb), listOf(10, 200_000, 900_000, 3 * mb, 7 * mb).map { total(it) })
        assertEquals(52 * mb, total(50 * mb), "the largest one in a chat")
        assertEquals(20 * mb + 64 * 1024, total(MAX_SPACE_FILE_BYTES, inSpace = true))
        assertEquals(12 * mb, total(9 * mb, inSpace = true))
        assertEquals(listOf<Int?>(null, null, null), listOf(total(0), total(50 * mb + 1), total(MAX_SPACE_FILE_BYTES + 1, inSpace = true)))
        for (size in 1..50 * mb step 777_777) assertTrue(assertNotNull(total(size)) >= size)
    }

    @Test
    fun aPhotoOf4MbComesInFiveParts() {
        val shape = assertNotNull(FilePieces.of(3_500_000))
        val kb = 1024
        assertEquals(listOf(256 * kb, 1024 * kb, 1024 * kb, 1024 * kb, 768 * kb), (0 until shape.count).map(shape::sealedLengthOf))
        assertEquals(shape.startOf(2), shape.startOf(1) + shape.lengthOf(1))
        assertEquals(53, FilePieces.of(LargeFileFormat.MOST_ON_SERVERS)?.count)
    }

    @Test
    fun theFirstPartComesLastBecauseTheListIsInIt() = runTest { assertEquals(listOf(1, 2, 3, 4, 0), seal(bytes(3_000_000)).order) }

    @Test
    fun aServerCanChangeNothing() = runTest {
        val sealed = seal(bytes(3_000_000))
        for (part in sealed.parts.indices) for (at in listOf(0, sealed.parts[part].size / 2, sealed.parts[part].size - 1)) {
            val changed = sealed.parts.toMutableList().also { all -> all[part] = all[part].copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() } }
            assertNull(sealed.open(changed), "part $part at $at")
        }
    }

    @Test
    fun aServerCanNotSwapRepeatOrLeaveOutParts() = runTest {
        val sealed = seal(bytes(3_000_000))
        val list = assertNotNull(sealed.shape.listIn(sealed.parts[0], sealed.sha))
        for (at in sealed.parts.indices) for (given in sealed.parts.indices) assertEquals(at == given, list.has(at, sealed.parts[given]), "$given in the place of $at")
        assertFalse(list.has(5, sealed.parts[4]), "one more than there are")
        assertFalse(list.has(-1, sealed.parts[0]))
        // The same within one part.
        val slot = FilePieces.SLOT
        val one = sealed.parts[1]
        val swapped = one.copyOfRange(slot, 2 * slot) + one.copyOfRange(0, slot) + one.copyOfRange(2 * slot, one.size)
        val repeated = one.copyOfRange(0, slot) + one.copyOfRange(0, slot) + one.copyOfRange(2 * slot, one.size)
        for (wrong in listOf(swapped, repeated, one.copyOf(one.size - slot), one + ByteArray(slot), ByteArray(0))) assertFalse(list.has(1, wrong))
    }

    @Test
    fun partsOfAnotherFileDoNotFit() = runTest {
        val mine = seal(bytes(3_000_000))
        // The same content, key, chat and name, only encrypted another time.
        val again = seal(bytes(3_000_000))
        for (part in mine.parts.indices) assertNull(mine.open(mine.parts.toMutableList().also { it[part] = again.parts[part] }), "part $part")
        assertNull(mine.open(again.parts), "another file with its own list")
    }

    /** Somebody in the group has the key and works together with the server. */
    @Test
    fun aForgedListIsNoticedAlsoFromSomebodyWithTheKey() = runTest {
        val mine = seal(bytes(200_000))
        val forged = seal(bytes(200_000, seed = 2))
        assertNull(mine.shape.listIn(forged.parts[0], mine.sha))
        // Its first part with the right list in front of it.
        val mixed = forged.parts[0].copyOf().also { mine.parts[0].copyInto(it, 0, 0, 4 * 32) }
        assertNull(mine.shape.listIn(mixed, mine.sha))
        // The right pieces with one fingerprint changed.
        val list = mine.parts[0].copyOf().also { it[3 * 32] = (it[3 * 32].toInt() xor 1).toByte() }
        assertNull(mine.shape.listIn(list, mine.sha))
    }

    @Test
    fun aMessageThatIsWrongAboutTheFileOpensNothing() = runTest {
        val file = bytes(200_000)
        val sealed = seal(file)
        assertNull(sealed.open(place = "another chat"))
        assertNull(sealed.open(id = "another file"))
        // The size counts too, also where the total is the same.
        val shape = assertNotNull(FilePieces.of(file.size - 1L))
        assertEquals(sealed.shape.total, shape.total)
        assertNull(assertNotNull(shape.listIn(sealed.parts[0], sealed.sha)).open(key, CHAT, ID, 0, sealed.parts[0]))
    }

    @Test
    fun aFileThatEndsTooEarlyIsNotSent() = runTest {
        val file = bytes(100_000)
        var at = 0
        val failed = runCatching {
            assertNotNull(FilePieces.of(200_000)).seal(key, CHAT, ID, read = { into ->
                require(at + into.size <= file.size) { "ended" }
                at += into.size
            }) { _, _ -> error("nothing of it may be sent") }
        }
        assertEquals("ended", failed.exceptionOrNull()?.message)
    }

    @Test
    fun namesSayNothingAboutWhatBelongsTogether() {
        val names = (0 until 53).flatMap { listOf(FilePieces.nameOf(key, it), LargeFileFormat.passingName(key, it)) }
        assertEquals(106, names.toSet().size)
        assertTrue(names.all { Regex("[0-9a-f]{64}").matches(it) })
        assertNotEquals(names[0], FilePieces.nameOf(ByteArray(32), 0))
    }

    @Test
    fun onlyAPhotoThatBeginsWithTheWholePictureIsShownEarly() {
        fun jpeg(kind: Int) = byteArrayOf(-1, 0xd8.toByte(), -1, 0xe0.toByte(), 0, 4, 1, 2, -1, kind.toByte(), 0, 11, 8, 0, 1, 0, 1, 1, 1, 0x11, 0, -1, 0xda.toByte(), 0, 2, 9, 9)
        val stepwise = jpeg(0xc2)
        assertContentEquals(stepwise + byteArrayOf(-1, 0xd9.toByte()), PhotoSoFar.showable(stepwise))
        assertNull(PhotoSoFar.showable(jpeg(0xc0)))
        val damaged = listOf(ByteArray(0), byteArrayOf(-1, 0xd8.toByte()), stepwise.copyOf(7), ByteArray(1000) { -1 }, byteArrayOf(-1, 0xd8.toByte(), -1, 0xe0.toByte(), 0, 0) + ByteArray(50), bytes(5000), "GIF89a".encodeToByteArray())
        for (it in damaged) assertNull(PhotoSoFar.showable(it))
    }
}
