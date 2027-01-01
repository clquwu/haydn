package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest

class LargeFilesTest {
    private val now = 1_800_000_000_000L
    private val day = 24 * 3_600_000L
    private fun file(id: String = "a", mine: Boolean = false, change: LargeFile.() -> LargeFile = { this }) =
        LargeFile(id, "chat", "message-$id", mine, 60L * 1024 * 1024, "00".repeat(32)).change()

    private fun stateOf(file: LargeFile, app: HaydnAppState = HaydnAppState()) =
        PersistedBetaBundle(appState = app, largeFiles = mapOf(file.id to file)).largeFileViews(now).getValue(file.message)

    @Test
    fun says_where_a_file_is() {
        assertEquals(LargeFileState.OFFERED, stateOf(file()).state)
        assertEquals(LargeFileState.WAITS, stateOf(file { copy(wanted = true) }).state)
        assertEquals(LargeFileState.HERE, stateOf(file { copy(wanted = true, done = true) }).state)
        assertEquals(LargeFileState.GONE, stateOf(file { copy(wanted = true, gone = true) }).state)
        assertEquals(LargeFileState.WAITS, stateOf(file(mine = true)).state)
        assertEquals(LargeFileState.ON_SERVERS, stateOf(file(mine = true) { copy(servers = listOf("https://one.example")) }).state)
        assertEquals(LargeFileState.ARRIVED, stateOf(file(mine = true) { copy(done = true) }).state)
    }

    @Test
    fun both_phones_say_when_the_servers_pass_on_no_more_today() {
        for (mine in listOf(true, false)) {
            fun later(ms: Long) = stateOf(file(mine = mine) { copy(wanted = true, laterAtMs = now + ms) }).state
            assertEquals(LargeFileState.WAITS_FOR_TOMORROW, later(day / 2))
            assertEquals(LargeFileState.WAITS, later(0))
            assertEquals(LargeFileState.WAITS, later(10 * 60_000L), "a server that only had no room")
        }
        // Nobody asked for this one, and that one is on the servers.
        assertEquals(LargeFileState.OFFERED, stateOf(file { copy(laterAtMs = now + day) }).state)
        assertEquals(LargeFileState.ON_SERVERS, stateOf(file(mine = true) { copy(laterAtMs = now + day, servers = listOf("https://one.example")) }).state)
    }

    @Test
    fun pieces_go_through_a_server_that_works_and_that_was_used_before() {
        val (a, b, c) = listOf("https://a.example", "https://b.example", "https://c.example")
        val used = VoucherPurse(keys = mapOf(1L to "key"))
        fun order(vararg purses: Pair<String, VoucherPurse>, down: String = "") = PersistedBetaBundle(passing = mapOf(*purses)).passingServers(listOf(a, b, c)) { it == down }
        assertEquals(listOf(a, b, c), order())
        assertEquals(listOf(b, a, c), order(b to used))
        // Also when it gave all it gives in a day: the next one isn't there to get more.
        assertEquals(b, order(b to used.copy(why = NoRoom.ACCOUNT_FULL, noneUntilMs = now + day)).first())
        assertEquals(listOf(a, c, b), order(b to used, down = b))
    }

    @Test
    fun a_server_never_sees_the_same_name_for_a_stored_and_a_passed_piece() {
        val key = ByteArray(32) { 7 }
        val names = (0..3).flatMap { listOf(FilePieces.nameOf(key, it), LargeFileFormat.passingName(key, it)) }
        assertEquals(8, names.toSet().size)
        assertTrue(names.all { PASSED_PIECE.containsMatchIn("https://a.example/v1/passing/$it") })
        // Questions about a piece are short, so they say something about whether the server works.
        assertFalse(PASSED_PIECE.containsMatchIn("https://a.example/v1/passing/${names[0]}/wait?for=there&seconds=5"))
        assertFalse(PASSED_PIECE.containsMatchIn("https://a.example/v1/passing/vouchers"))
        assertEquals(4 * 1024 * 1024, LargeFileFormat.MOST_SEALED)
    }

    @Test
    fun a_voucher_for_4_mb_is_not_spent_on_1_mb() {
        fun loads(mb: Long) = Load.of(file { copy(sizeBytes = mb * 1024 * 1024) })
        assertEquals(14, loads(50).size)
        assertEquals((0..52).toList(), loads(50).flatMap { it.pieces })
        assertEquals(25 + 1, loads(100).size, "as before for those that only go from phone to phone")
        val shape = file { copy(sizeBytes = 50L * 1024 * 1024) }.shape
        assertTrue(loads(50).all { load -> load.pieces.sumOf(shape::sealedLengthOf) <= LargeFileFormat.MOST_SEALED })
        val load = loads(50).first()
        val pieces = load.pieces.map { index -> ByteArray(shape.sealedLengthOf(index)) { (it + index).toByte() } }
        val back = checkNotNull(load.split(shape, load.join(pieces)))
        assertTrue(pieces.zip(back).all { (a, b) -> a.contentEquals(b) })
        assertNull(load.split(shape, load.join(pieces).copyOf(100)))
    }

    @Test
    fun a_piece_is_checked_before_it_is_kept_also_after_a_restart() = runTest {
        val content = Random(3).nextBytes(9_000_000)
        val key = ByteArray(32) { 4 }
        val made = mutableMapOf<Int, ByteArray>()
        var at = 0
        val shape = checkNotNull(FilePieces.of(content.size.toLong()))
        val hash = shape.seal(key, "chat", "a", { into -> content.copyInto(into, 0, at, at + into.size); at += into.size }) { n, sealed -> made[n] = sealed }
        val file = file { copy(sizeBytes = content.size.toLong(), keyHex = key.toHexLower(), listHash = hash) }
        assertEquals(shape.count, file.pieces)
        val here = mutableMapOf<Int, ByteArray>()
        var pieces = LargeFilePieces(file, here::get)
        assertFalse(pieces.isRight(3, made.getValue(3)), "the list isn't here yet")
        for (n in 0 until file.pieces) {
            assertFalse(pieces.isRight(n, made.getValue((n + 1) % file.pieces)))
            assertTrue(pieces.isRight(n, made.getValue(n)))
            here[n] = made.getValue(n)
            if (n == 2) pieces = LargeFilePieces(file, here::get)
        }
        assertTrue(content.contentEquals((0 until file.pieces).fold(ByteArray(0)) { all, n -> all + checkNotNull(pieces.open(n, here.getValue(n))) }))
        assertNull(pieces.open(1, here.getValue(2)))
    }

    @Test
    fun nobody_can_put_another_file_in_its_place() {
        val first = file { copy(wanted = true) }
        val bundle = PersistedBetaBundle().withNewLargeFile(first)
        assertEquals(first, bundle.withNewLargeFile(file { copy(chat = "other", keyHex = "11".repeat(32)) }).largeFiles["a"])
        assertNull(bundle.withoutLargeFiles { it.message == first.message }.largeFiles["a"])
        assertTrue(bundle.withoutLargeFiles { false } === bundle)
        assertTrue(bundle.withLargeFile("unknown") { it.copy(done = true) } === bundle)
    }

    @Test
    fun one_transfer_for_each_file_and_no_cleaning_meanwhile() = runTest {
        val work = LargeFileWork()
        val go = CompletableDeferred<Unit>()
        val first = async { work.alone("a", "message-a") { work.moved(file(), 3); go.await(); "done" } }
        testScheduler.runCurrent()
        assertEquals(mapOf("message-a" to 18), work.moving.value)
        assertNull(work.alone("a", "message-a") { "twice" })
        assertEquals("other", work.alone("b", "message-b") { "other" })
        var pruned = 0
        work.keepOnly(setOf("a")) { pruned++ }
        assertEquals(0, pruned)
        go.complete(Unit)
        assertEquals("done", first.await())
        assertFalse(work.isBusy("a"))
        assertTrue(work.moving.value.isEmpty())
        repeat(2) { work.keepOnly(setOf("a")) { pruned++ } }
        assertEquals(1, pruned)
        work.keepOnly(emptySet()) { pruned++ }
        assertEquals(2, pruned)
    }

    @Test
    fun the_events_survive_the_way_and_refuse_nonsense() {
        val id = "ab".repeat(32)
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "1".repeat(32), createdAtMs = now, kind = kind)
        for (kind in listOf(
            EventKind.LargeFile(id, "film.zip", "application/zip", 3_000_000_00L, id, servers = listOf("https://one.example"), caption = "look"),
            EventKind.LargeFile(id, "film.zip", "application/zip", 30_000_000L, id, listHash = id),
            EventKind.LargeFile(id, "film.mp4", "video/mp4", 300_000_000L, id, video = VideoLook(75, "a".repeat(VideoLook.MOST_STILL_LENGTH))),
            EventKind.LargeFileStored(id, listOf("https://one.example")), EventKind.LargeFileWant(id), EventKind.LargeFileReady(id),
            EventKind.LargeFileWant(id, relay = true, have = PieceMap(LargeFileFormat.pieces(LargeFileFormat.MOST_BYTES)).toBytes().toHexLower()),
            EventKind.LargeFilePass(id, "https://one.example"), EventKind.LargeFileLater(id, now),
            EventKind.LargeFileGot(id), EventKind.LargeFileOffer("2".repeat(32), id, "v=0"),
        )) assertEquals(kind, HaydnEvent.decode(event(kind).encode()).kind)
        for (kind in listOf(
            EventKind.LargeFile(id, "../x", "a/b", 1, id, id), EventKind.LargeFile(id, "x", "a/b", 1, id), EventKind.LargeFile(id, "x", "a/b", 60_000_000, id, id), EventKind.LargeFile(id, "x", "a/b", 1, id, "zz"), EventKind.LargeFile(id, "x", "a/b", LargeFileFormat.MOST_BYTES + 1, id),
            EventKind.LargeFileWant(id, have = "0".repeat(132)), EventKind.LargeFileWant(id, have = "zz"), EventKind.LargeFilePass(id, ""), EventKind.LargeFileLater(id, 0),
            EventKind.LargeFile("short", "x", "a/b", 1, id, id), EventKind.LargeFileStored(id, emptyList()),
            EventKind.LargeFile(id, "x", "a/b", 1, id, id, video = VideoLook(-1)), EventKind.LargeFile(id, "x", "a/b", 1, id, id, video = VideoLook(1, "a".repeat(VideoLook.MOST_STILL_LENGTH + 4))),
        )) assertTrue(runCatching { event(kind).encode() }.isFailure, "$kind")
    }

    @Test
    fun a_photo_that_nobody_took_waits_like_a_large_file_and_looks_like_a_photo() {
        val id = "1".repeat(64)
        val photo = ChatFile(id, id, id, 3_000_000, width = 30, height = 20)
        fun later(mine: Boolean, isOnce: Boolean = false, change: LargeFile.() -> LargeFile = { this }) = photo.asLater("chat", "message", mine, null, now, isOnce).change()

        // It comes by itself on Wi-Fi, but only what somebody asked for goes over the limit for files that nobody opened.
        val theirs = later(mine = false)
        assertTrue(theirs.isAwaited(isMetered = false) && !theirs.isAwaited(isMetered = true) && !theirs.wanted && theirs.isStillComing)
        assertEquals(LargeFileState.OFFERED, stateOf(theirs).state)
        assertEquals(LargeFileState.WAITS, stateOf(later(mine = false) { copy(wanted = true) }).state)
        assertEquals(LargeFileState.WAITS, stateOf(later(mine = true)).state)
        assertEquals(LargeFileState.ON_SERVERS, stateOf(later(mine = false) { copy(servers = listOf("https://one.example")) }).state, "it loads like any other from there")
        assertEquals(LargeFileState.HERE, stateOf(later(mine = false) { copy(done = true) }).state)
        assertEquals(FilePieces.of(photo.sizeBytes)!!.count, theirs.pieces, "the same parts as when a server takes it")

        // A photo to view once doesn't wait for longer than a server would keep it. One that arrived stays until it is opened.
        val week = 7L * 24 * 3_600_000
        assertFalse(later(mine = true).isOver(now + 100 * week))
        assertFalse(later(mine = true, isOnce = true).isOver(now + week - 1))
        assertTrue(later(mine = true, isOnce = true).isOver(now + week))
        assertFalse(later(mine = false, isOnce = true) { copy(done = true) }.isOver(now + week))
        assertTrue(later(mine = false) { copy(done = true, expiresAtMs = now) }.isOver(now))
    }

    @Test
    fun the_message_of_a_file_says_that_it_comes_later() {
        val id = "1".repeat(64)
        val ref = EncryptedMediaRef(id, id, id, emptyList())
        val card = EventKind.FileCard("a.jpg", "image/jpeg", 3_000_000, ref, comesLater = true)
        val voice = EventKind.VoiceNote(1_000, listOf(1), 1_000, ref, comesLater = true)
        fun sent(kind: EventKind) = HaydnEvent(eventIdHex = "2".repeat(32), createdAtMs = now, kind = kind).encode()
        for (kind in listOf(card, voice, EventKind.ViewOnce(card))) assertEquals(kind, HaydnEvent.decode(sent(kind)).kind)
        assertFalse("comes_later" in sent(card.copy(comesLater = false)).decodeToString())
    }

    @Test
    fun knows_pictures_by_bytes_type_or_name() {
        val tiffLe = byteArrayOf(0x49, 0x49, 0x2A, 0x00, 8, 0, 0, 0)
        val tiffBe = byteArrayOf(0x4D, 0x4D, 0x00, 0x2A, 0, 0, 0, 8)
        val avif = byteArrayOf(0, 0, 0, 16) + "ftypavif".encodeToByteArray() + byteArrayOf(0, 0, 0, 0)
        val heic = byteArrayOf(0, 0, 0, 16) + "ftypheic".encodeToByteArray() + byteArrayOf(0, 0, 0, 0)
        val crx = byteArrayOf(0, 0, 0, 16) + "ftypcrx ".encodeToByteArray() + byteArrayOf(0, 0, 0, 0)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertTrue(ExifStripper.isImage(tiffLe, "application/octet-stream", "a.dng"))
        assertTrue(ExifStripper.isImage(tiffBe, "application/octet-stream", "a.bin"))
        assertTrue(ExifStripper.isImage(avif, "application/octet-stream", "a.bin"))
        assertTrue(ExifStripper.isImage(heic, "application/octet-stream", "a.bin"))
        assertTrue(ExifStripper.isImage(crx, "application/octet-stream", "a.bin"))
        assertTrue(ExifStripper.isImage(jpeg, "application/octet-stream", "a.bin"))
        for (ext in listOf("cr3", "crw", "x3f", "nef", "svg")) {
            assertTrue(ExifStripper.isImage(ByteArray(16), "application/octet-stream", "photo.$ext"), ext)
        }
        assertFalse(ExifStripper.isImage("%PDF-1.7".encodeToByteArray(), "application/pdf", "doc.pdf"))
        assertFalse(ExifStripper.isImage("ID3\u0003\u0000\u0000".encodeToByteArray(), "audio/mpeg", "song.mp3"))
        assertFalse(ExifStripper.isImage(byteArrayOf(0, 0, 0, 16) + "ftypisom".encodeToByteArray() + byteArrayOf(0, 0, 0, 0), "video/mp4", "clip.mp4"))
        assertFalse(ExifStripper.isImage(byteArrayOf(0x50, 0x4B, 0x03, 0x04), "application/zip", "all.zip"))
    }

    @Test
    fun startingWith_returns_everything_once_and_in_order() = runTest {
        val all = ByteArray(10_000) { (it * 31).toByte() }
        val start = all.copyOf(4096)
        for (chunk in listOf(1, 100, 10_000)) {
            var pos = start.size
            val whole = startingWith(start) { to, at, length ->
                if (pos >= all.size) -1
                else minOf(length, all.size - pos).also { all.copyInto(to, at, pos, pos + it); pos += it }
            }
            val got = ByteArray(all.size)
            var out = 0
            while (out < got.size) {
                val n = whole(got, out, minOf(chunk, got.size - out))
                assertTrue(n > 0)
                out += n
            }
            assertEquals(-1, whole(ByteArray(4), 0, 4))
            assertTrue(all.contentEquals(got), "chunk=$chunk")
        }
    }
}
