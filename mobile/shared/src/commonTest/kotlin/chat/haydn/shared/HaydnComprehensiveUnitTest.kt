package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What HaydnSharedTest doesn't cover:
 * - Bip39 mnemonic generation, validation, checksum tampering, NFKD & passphrase derivation
 * - SafetyCode pairwise symmetry, formatting, sensitivity
 * - ExifStripper leaves other files alone
 * - OperatorFailoverPool per-component partial failover & cooldown recovery
 * - HaydnEvent all 13 EventKind variants + negative validation boundaries
 * - HaydnAppState privacy transparency & settings invariants
 */
class HaydnComprehensiveUnitTest {

    // --- 1. BIP39 Recovery Words ---

    @Test
    fun bip39GenerateValidateAndDeterministicSeed() {
        val entropy = ByteArray(32) { (it * 17 + 3).toByte() }
        val words = Bip39.entropyToMnemonic(entropy)
        assertEquals(24, words.size)
        assertTrue(Bip39.validate24Words(words))

        // Corrupt last word -> checksum must fail
        val tampered = words.toMutableList()
        tampered[23] = if (tampered[23] == "abandon") "ability" else "abandon"
        assertFalse(Bip39.validate24Words(tampered))

        // Wrong word count or non-wordlist token -> fail
        assertFalse(Bip39.validate24Words(words.dropLast(1)))
        assertFalse(Bip39.validate24Words(words.dropLast(1) + "notaword123"))

        // Deterministic PBKDF2-HMAC-SHA512 seed + passphrase separation
        val seedA = Bip39.toSeed64(words)
        val seedB = Bip39.toSeed64(words.map { "  ${it.uppercase()}  " })
        val seedPass = Bip39.toSeed64(words, passphrase = "secret")
        assertEquals(64, seedA.size)
        assertContentEquals(seedA, seedB)
        assertFalse(seedA.contentEquals(seedPass))

        // Random generation always yields a valid 24-word phrase
        val randWords = Bip39.generate24Words()
        assertEquals(24, randWords.size)
        assertTrue(Bip39.validate24Words(randWords))
    }

    // --- 2. Pairwise SafetyCode ---

    @Test
    fun safetyCodeSymmetricFormattedAndSensitive() {
        val alice = "a".repeat(64)
        val bob = "b".repeat(64)
        val c1 = SafetyCode.compute(alice, bob)
        val c2 = SafetyCode.compute(bob.uppercase(), alice.uppercase())
        assertEquals(c1, c2)
        val groups = c1.split(" ")
        assertEquals(12, groups.size)
        assertTrue(groups.all { it.length == 5 && it.all(Char::isDigit) })
        // Half of it only depends on Alice, or somebody in between could search for two accounts that fit each other.
        val hers = SafetyCode.half(alice)
        for (other in listOf(bob, "c".repeat(64), "d".repeat(64))) assertTrue(hers in SafetyCode.compute(alice, other))
        val chat = BetaConversation("c", "c", "Bob", bob, isLocalCoppiceBacked = true)
        assertEquals(c1, chat.securityCode(alice))
        assertEquals(null, chat.copy(isGroup = true).securityCode(alice))

        val bobBitFlip = "b".repeat(63) + "c"
        assertNotEquals(c1, SafetyCode.compute(alice, bobBitFlip))
    }

    // --- 3. ExifStripper (non-image passthrough) ---

    @Test
    fun exifStripperPassesPlainText() {
        val plain = "Hello PDF or plain document".encodeToByteArray()
        assertContentEquals(plain, ExifStripper.stripImageMetadata(plain, "text/plain", "note.txt"))
    }

    // --- 6. OperatorFailoverPool ---

    @Test
    fun operatorFailoverPoolIsolatesCapabilitiesAndRecoversAfterCooldown() {
        val op1 = "https://op1.example"
        val op2 = "https://op2.example"
        val pool = OperatorFailoverPool(listOf("$op1/", op2, op1), failureCooldownMs = 10_000L)
        assertEquals(listOf(op1, op2), pool.operators)

        // Trip ONLY op1.SIA; op1.EDGE & op1.TURN remain healthy!
        pool.recordFailure(op1, OperatorCapability.SIA, nowMs = 1_000L)
        assertEquals(listOf(op2), pool.healthyFor(OperatorCapability.SIA, nowMs = 2_000L))
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.EDGE, nowMs = 2_000L))
        assertEquals(listOf(op2, op1), pool.orderedFor(OperatorCapability.SIA, nowMs = 2_000L))

        // What a server says about itself doesn't matter here, only whether its last request failed.
        pool.applyHealth(op2, RelayServicesHealth(edge = true, quilAnchor = false, sia = true, turn = true), nowMs = 2_000L)
        assertEquals(listOf(op1, op2), pool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, nowMs = 2_000L))
        pool.recordFailure(op1, OperatorCapability.QUIL_ANCHOR, nowMs = 3_000L)
        assertEquals(listOf(op2), pool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, nowMs = 4_000L))
        assertEquals(listOf(op1, op2), pool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, nowMs = 13_000L))

        // Cooldown elapsed -> op1.SIA recovers automatically
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.SIA, nowMs = 12_000L))

        // Explicit /v1/health marking TURN false disables TURN even after cooldown
        pool.applyHealth(op1, RelayServicesHealth(edge = true, quilAnchor = true, sia = true, turn = false), nowMs = 15_000L)
        assertEquals(listOf(op2), pool.healthyFor(OperatorCapability.TURN, nowMs = 15_000L))
        pool.recordSuccess(op1, OperatorCapability.TURN)
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.TURN, nowMs = 15_000L))
    }

    @Test
    fun aServerThatIsDownIsSkippedOnlyWhileAnotherAnswers() {
        val outages = ServerOutages()
        outages.failed("a", sentAtMs = 1_000L, nowMs = 1_000L)
        // Nothing answers: the phone may be offline, so keep trying.
        assertFalse(outages.skip("a", nowMs = 1_100L))
        assertEquals(12_000, outages.timeoutMs("a", 12_000))

        outages.answered("b", nowMs = 1_200L)
        assertTrue(outages.skip("a", nowMs = 1_300L))
        assertFalse(outages.skip("b", nowMs = 1_300L))
        assertFalse(outages.skip("a", nowMs = 11_000L))
        assertEquals(4_000, outages.timeoutMs("a", 12_000))
        assertEquals(1_500, outages.timeoutMs("a", 1_500))

        // The pauses grow, but never beyond half a minute.
        outages.failed("a", sentAtMs = 11_000L, nowMs = 11_000L)
        outages.answered("b", nowMs = 11_100L)
        assertTrue(outages.skip("a", nowMs = 30_900L))
        repeat(9) { outages.failed("a", sentAtMs = 40_000L, nowMs = 40_000L) }
        outages.answered("b", nowMs = 40_000L)
        assertTrue(outages.skip("a", nowMs = 69_999L))
        assertFalse(outages.skip("a", nowMs = 70_000L))
        // A clock that was set back doesn't stretch a pause.
        assertFalse(outages.skip("a", nowMs = 39_000L))

        outages.answered("a", nowMs = 70_100L)
        assertFalse(outages.skip("a", nowMs = 70_200L))
        assertEquals(12_000, outages.timeoutMs("a", 12_000))

        // Both were asked together, and only this one stayed silent. The next request doesn't wait as long again.
        outages.answered("b", nowMs = 80_100L)
        outages.failed("a", sentAtMs = 80_000L, nowMs = 92_000L)
        assertTrue(outages.skip("a", nowMs = 92_001L))

        // One request got lost, but another one to the same server was answered.
        outages.answered("a", nowMs = 103_000L)
        outages.answered("b", nowMs = 103_000L)
        outages.failed("a", sentAtMs = 102_000L, nowMs = 104_000L)
        assertFalse(outages.isDown("a"))
    }

    // --- 8. HaydnEvent all variants & negative boundaries ---

    @Test
    fun haydnEventAllVariantsAndRejections() {
        val validMedia = EncryptedMediaRef(
            objectId = "a".repeat(64),
            keyHex = "b".repeat(64),
            ciphertextSha256Hex = "c".repeat(64),
            mirrors = listOf("https://relay.example"),
        )
        val kinds = listOf(
            EventKind.Text("Hello", replyToHex = "1".repeat(32)),
            EventKind.Reaction("2".repeat(32), "❤️"),
            EventKind.Reaction("2".repeat(32), null),
            EventKind.VoiceNote(durationMs = 3_500, waveform = listOf(10, 40, 80), sizeBytes = 9_000, objectRef = validMedia, caption = "caption"),
            EventKind.FileCard("report.pdf", "application/pdf", 12_345L, validMedia),
            EventKind.CallOffer("4".repeat(32), video = true, relayOnly = true, sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n"),
            EventKind.CallAnswer("4".repeat(32), video = false, relayOnly = true, sdp = "v=0"),
            EventKind.CallIce(callIdHex = "4".repeat(32), candidate = "candidate:1 typ relay", sdpMlineIndex = 0, sdpMid = "0"),
            EventKind.CallEnd("4".repeat(32), "hangup"),
        )
        for ((idx, k) in kinds.withIndex()) {
            val evt = HaydnEvent(
                eventIdHex = (idx + 1).toString(16).padStart(32, '0'),
                createdAtMs = 1_700_000_000_000L + idx,
                kind = k,
            )
            val dec = HaydnEvent.decode(evt.encode())
            assertEquals(evt, dec)
        }

        // Security rejections: path traversal in FileCard, zero event_id, negative timestamp
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(eventIdHex = "0".repeat(32), createdAtMs = 1L, kind = EventKind.Text("x")).encode()
        }
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(eventIdHex = "1".repeat(32), createdAtMs = -5L, kind = EventKind.Text("x")).encode()
        }
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "1".repeat(32),
                createdAtMs = 1L,
                kind = EventKind.FileCard("../evil.sh", "text/plain", 10L, validMedia),
            ).encode()
        }
    }

    // --- 9. HaydnAppState transparency rows & privacy banner default ---

    @Test
    fun appStateDefaultsAndTransparencyRowsHonesty() {
        val defaultState = HaydnAppState()
        assertTrue(defaultState.showChatPrivacyBanner)
        // The owner's decision of 27 December 2026. What it means has to be said.
        assertFalse(defaultState.hideIpFromContacts)
        assertTrue(defaultState.privacyTransparencyRows().any { "can see it" in it.visibility && it.observer == "Your IP address with contacts" })
        assertTrue(defaultState.messagesOverQuilibrium)
        assertFalse(defaultState.privacyTransparencyRows().any { it.observer == "Quilibrium nodes" }, "the app knows no nodes")
        assertTrue(defaultState.privacyTransparencyRows(canUseQuilibrium = true).any { it.observer == "Quilibrium nodes" })
        val turnedOff = defaultState.copy(messagesOverQuilibrium = false)
        assertFalse(turnedOff.privacyTransparencyRows(canUseQuilibrium = true).any { it.observer == "Quilibrium nodes" })
        assertTrue("8 days" in turnedOff.privacyTransparencyRows(readsQuilibrium = true).single { it.observer == "Quilibrium nodes" }.visibility)
        assertTrue(defaultState.genericLockscreenAlerts)

        // A new account without any chat reads the same as everybody else.
        val rows = defaultState.privacyTransparencyRows()
        assertEquals(
            "Only the people in each chat can read your messages and listen to voice notes. To be sure who that is, compare security codes.",
            rows.first().visibility,
        )
        assertTrue(rows.first { it.observer == "Servers that deliver your messages" }.visibility.startsWith("These servers can’t read your messages"))
        assertTrue("encrypted on this device" in rows.first { it.observer == "Message history backup" }.visibility)
        assertFalse(rows.any { "Preview" in it.visibility || "aren’t encrypted" in it.visibility })
        val hiddenIp = defaultState.copy(hideIpFromContacts = true).privacyTransparencyRows().first { it.observer == "Your IP address with contacts" }
        assertTrue(hiddenIp.visibility.contains("voice notes and calls go through a server", ignoreCase = true))
        assertTrue(hiddenIp.visibility.contains("instead of exposing your IP", ignoreCase = true))
        assertTrue(rows.single { it.observer == "Hiding & disappearing messages" }.visibility.contains("Others can still see it."))

        val liveState = defaultState.copy(
            isOnboarded = true,
            hideIpFromContacts = false,
            publicHandlePublished = true,
            meHandle = "alex",
        )
        val liveRows = liveState.privacyTransparencyRows()
        val ipRow = liveRows.first { it.observer.contains("IP address", ignoreCase = true) }
        assertTrue(ipRow.visibility.contains("calls connect directly", ignoreCase = true))
        assertTrue(ipRow.visibility.contains("files go straight from phone to phone", ignoreCase = true))
        assertTrue(ipRow.visibility.contains("Messages never show it", ignoreCase = true))
        val userRow = liveRows.first { it.observer == "Finding you by username" }
        assertTrue(userRow.visibility.contains("@alex", ignoreCase = true))
        val spacesDirect = defaultState.privacyTransparencyRows().first { it.observer == "Spaces" }
        assertTrue(spacesDirect.visibility.contains("The servers also see your IP address."))
        val spacesProxy = defaultState.copy(socks5ProxyAddress = "127.0.0.1:9050").privacyTransparencyRows().first { it.observer == "Spaces" }
        assertTrue(spacesProxy.visibility.contains("The servers also see your proxy’s address."))
    }

    @Test
    fun aPhotoOnlyCountsAsHavingAPlaceWhenItSaysOne() {
        /** EXIF data with a list of three fractions each for latitude and longitude, whose first number is [degrees]. */
        fun exif(degrees: Int, big: Boolean, tag: Int = 0x8825): ByteArray {
            val out = ArrayList<Byte>()
            fun number(value: Int, length: Int) = (0 until length).map { (value ushr 8 * if (big) length - 1 - it else it).toByte() }.forEach(out::add)
            fun entry(tag: Int, type: Int, count: Int, value: Int) { number(tag, 2); number(type, 2); number(count, 4); number(value, 4) }
            (if (big) "MM\u0000*" else "II*\u0000").forEach { out += it.code.toByte() }
            number(8, 4); number(1, 2); entry(tag, 4, 1, 26); number(0, 4)
            number(2, 2); entry(2, 5, 3, 56); entry(4, 5, 3, 80); number(0, 4)
            repeat(2) { number(degrees, 4); number(1, 4); repeat(2) { number(0, 4); number(1, 4) } }
            return out.toByteArray()
        }
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0, 0) + "Exif\u0000\u0000".encodeToByteArray()
        for (big in listOf(true, false)) {
            assertTrue(ExifStripper.hasPlace(jpeg + exif(48, big)))
            assertFalse(ExifStripper.hasPlace(jpeg + exif(0, big)), "Android's photo picker leaves zeros")
            assertFalse(ExifStripper.hasPlace(jpeg + exif(48, big, tag = 0x010F)), "the maker of the camera")
            for (cut in 0 until 100) ExifStripper.hasPlace(jpeg + exif(48, big).copyOf(cut))
        }
        assertTrue(ExifStripper.hasPlace("<x exif:GPSLatitude=\"48,51N\"/>".encodeToByteArray()))
        assertFalse(ExifStripper.hasPlace(ByteArray(0)))
    }
}
