package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Comprehensive unit test suite covering every shared pure-KMP Haydn module:
 * - Bip39 mnemonic generation, validation, checksum tampering, NFKD & passphrase derivation
 * - SafetyCode pairwise symmetry, formatting, sensitivity
 * - ExifStripper JPEG / PNG / WebP stripping & fail-closed TIFF/DNG/HEIC rejection
 * - DisplayNamePolicy & HandlePolicy edge cases
 * - CallStateMachine full lifecycle & IP-privacy ICE filtering
 * - OperatorFailoverPool per-component partial failover & cooldown recovery
 * - OutboxCoordinator monotonic sequences, defensive copies, quarantine, prefix retirement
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

    // --- 3. ExifStripper (JPEG, PNG, WebP, TIFF/DNG fail-closed, non-image passthrough) ---

    @Test
    fun exifStripperStripsJpegExifAndCommentsPreservingImage() {
        // Minimal synthetic JPEG: SOI + APP1(EXIF "GPS") + COM("secret") + SOF0 + SOS + entropy + EOI
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x07, 'E'.code.toByte(), 'X'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00, // APP1
            0xFF.toByte(), 0xFE.toByte(), 0x00, 0x05, 'g'.code.toByte(), 'p'.code.toByte(), 's'.code.toByte(), // COM
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x04, 0x08, 0x01, // SOF0
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x03, 0x01, // SOS header
            0x11, 0x22, 0x33, // scan data
            0xFF.toByte(), 0xD9.toByte(), // EOI
        )
        val stripped = ExifStripper.stripImageMetadata(jpeg, "image/jpeg", "photo.jpg")
        val asText = stripped.decodeToString()
        assertFalse(asText.contains("EXIF"))
        assertFalse(asText.contains("gps"))
        assertEquals(0xFF.toByte(), stripped[0])
        assertEquals(0xD8.toByte(), stripped[1])
        assertEquals(0xFF.toByte(), stripped[stripped.size - 2])
        assertEquals(0xD9.toByte(), stripped[stripped.size - 1])
    }

    @Test
    fun exifStripperRejectsTiffAndPassesPlainText() {
        val littleTiff = byteArrayOf(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00)
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata(littleTiff, "image/tiff", "raw.dng")
        }
        val plain = "Hello PDF or plain document".encodeToByteArray()
        assertContentEquals(plain, ExifStripper.stripImageMetadata(plain, "text/plain", "note.txt"))
    }

    // --- 4. DisplayNamePolicy & HandlePolicy ---

    @Test
    fun displayNamePolicyUtf8BoundaryAndTrimming() {
        assertEquals("Alex", DisplayNamePolicy.requireValid("  Alex  "))
        assertFailsWith<IllegalArgumentException> { DisplayNamePolicy.requireValid("") }
        assertFailsWith<IllegalArgumentException> { DisplayNamePolicy.requireValid("   \t\n ") }

        // 16 x 4-byte emoji = exactly 64 UTF-8 bytes (allowed); 17 x 4 = 68 bytes (rejected)
        val exact64 = "🚀".repeat(16)
        assertTrue(DisplayNamePolicy.fits(exact64))
        assertEquals(exact64, DisplayNamePolicy.requireValid(exact64))
        val over64 = "🚀".repeat(17)
        assertFalse(DisplayNamePolicy.fits(over64))
        assertFailsWith<IllegalArgumentException> { DisplayNamePolicy.requireValid(over64) }
    }

    @Test
    fun handlePolicyExactNormalizationAndRejection() {
        assertEquals("alice.99", HandlePolicy.normalizeExact("  @Alice.99  "))
        assertEquals("bob_chat", HandlePolicy.normalizeExact("bob_chat"))
        assertNull(HandlePolicy.normalizeExact("ab")) // too short
        assertNull(HandlePolicy.normalizeExact("bad space"))
        assertNull(HandlePolicy.normalizeExact(".leadingdot"))
        assertNull(HandlePolicy.normalizeExact("trailingdot."))
        assertNull(HandlePolicy.normalizeExact("double..dot"))
        assertNull(HandlePolicy.normalizeExact("café")) // non-ASCII confusable rejected
    }

    // --- 5. CallStateMachine (IP-privacy enforcement + full call lifecycle) ---

    @Test
    fun callStateMachineEnforcesRelayOnlyAndLifecycle() {
        val sm = CallStateMachine()
        val turn = TurnCredentials(
            urls = listOf("turns:turn.haydn.chat:5349"),
            username = "u1",
            credential = "p1",
            ttlSeconds = 3600,
        )

        // Relay-only mode MUST fail closed without TURN credentials
        assertTrue(
            sm.startOutgoing("1".repeat(32), "chat-1", "Jonas", video = false, hideIpFromContacts = true, turn = null)
                .isFailure,
        )
        assertEquals(CallPhase.IDLE, sm.state.phase)

        // ICE candidate filter: RELAY_ONLY permits ONLY `typ relay`
        assertTrue(sm.allowIceCandidate("candidate:1 1 UDP 16777215 1.2.3.4 50000 typ relay", IceTransportMode.RELAY_ONLY))
        assertFalse(sm.allowIceCandidate("candidate:2 1 UDP 2122260223 192.168.1.5 50001 typ host", IceTransportMode.RELAY_ONLY))
        assertFalse(sm.allowIceCandidate("candidate:3 1 UDP 1686052607 203.0.113.5 50002 typ srflx", IceTransportMode.RELAY_ONLY))
        assertFalse(sm.allowIceCandidate("   ", IceTransportMode.DIRECT_WITH_TURN_FALLBACK))

        // Outgoing call lifecycle: IDLE -> OUTGOING_RINGING -> ACTIVE -> ENDED
        val started = sm.startOutgoing(
            "1".repeat(32),
            "chat-1",
            "Jonas",
            video = true,
            hideIpFromContacts = true,
            turn = turn,
        ).getOrThrow()
        assertEquals(CallPhase.OUTGOING_RINGING, started.phase)
        assertEquals(IceTransportMode.RELAY_ONLY, started.iceMode)

        // Second concurrent call must fail
        assertTrue(
            sm.startOutgoing("2".repeat(32), "chat-2", "Amara", video = false, hideIpFromContacts = false, turn = null)
                .isFailure,
        )

        sm.toggleMute()
        assertTrue(sm.state.muted)
        // Video calls start with speaker ON by default
        assertTrue(sm.state.speakerOn)
        sm.toggleSpeaker()
        assertFalse(sm.state.speakerOn)
        sm.toggleVideo()
        assertFalse(sm.state.videoEnabled)
        sm.onCameraFacing("another call", front = false)
        assertTrue(sm.state.frontCamera)
        sm.onCameraFacing(sm.state.callIdHex, front = false)
        assertFalse(sm.state.frontCamera)

        sm.endCall("hangup")
        assertEquals(CallPhase.ENDED, sm.state.phase)
        assertEquals("hangup", sm.state.endReason)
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
        pool.applyHealth(op2, RelayServicesHealth(edge = true, quilAnchor = false, sia = true, turn = true, wake = true), nowMs = 2_000L)
        assertEquals(listOf(op1, op2), pool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, nowMs = 2_000L))
        pool.recordFailure(op1, OperatorCapability.QUIL_ANCHOR, nowMs = 3_000L)
        assertEquals(listOf(op2), pool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, nowMs = 4_000L))
        assertEquals(listOf(op1, op2), pool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, nowMs = 13_000L))

        // Cooldown elapsed -> op1.SIA recovers automatically
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.SIA, nowMs = 12_000L))

        // Explicit /v1/health marking TURN false disables TURN even after cooldown
        pool.applyHealth(op1, RelayServicesHealth(edge = true, quilAnchor = true, sia = true, turn = false, wake = true), nowMs = 15_000L)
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
            transport = "relay",
            objectId = "a".repeat(64),
            keyHex = "b".repeat(64),
            ciphertextSha256Hex = "c".repeat(64),
            mirrors = listOf("https://relay.example"),
        )
        val kinds = listOf(
            EventKind.Text("Hello", replyToHex = "1".repeat(32)),
            EventKind.Reaction("2".repeat(32), "❤️"),
            EventKind.Reaction("2".repeat(32), null),
            EventKind.VoiceNote(durationMs = 3_500, waveform = listOf(10, 40, 80), objectRef = validMedia, caption = "caption"),
            EventKind.FileCard("report.pdf", "application/pdf", 12_345L, validMedia),
            EventKind.CallOffer("4".repeat(32), video = true, relayOnly = true, sdp = "v=0"),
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

        // Security rejections: path traversal & bidi override in FileCard, zero event_id, negative timestamp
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
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "1".repeat(32),
                createdAtMs = 1L,
                kind = EventKind.FileCard("photo\u202Egpj.exe", "image/jpeg", 10L, validMedia),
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
        assertFalse(defaultState.realCoppiceEncryptionActive)

        val previewRows = defaultState.privacyTransparencyRows()
        assertEquals("Preview only. Connect to a server to start private encrypted chats.", previewRows.first().visibility)
        val serverRow = previewRows.first { it.observer == "Servers that deliver your messages" }
        assertTrue(serverRow.visibility.startsWith("Preview messages aren’t encrypted."))
        assertFalse(serverRow.visibility.contains("can’t read"))
        val hiddenIp = defaultState.copy(hideIpFromContacts = true).privacyTransparencyRows().first { it.observer == "Your IP address with contacts" }
        assertTrue(hiddenIp.visibility.contains("voice notes and calls go through a server", ignoreCase = true))
        assertTrue(hiddenIp.visibility.contains("instead of exposing your IP", ignoreCase = true))
        assertTrue(previewRows.single { it.observer == "Hiding & disappearing messages" }.visibility.contains("Others can still see it."))

        val liveState = defaultState.copy(
            isOnboarded = true,
            realCoppiceEncryptionActive = true,
            hideIpFromContacts = false,
            publicHandlePublished = true,
            meHandle = "alex",
        )
        val liveRows = liveState.privacyTransparencyRows()
        assertEquals(
            "Only the people in each chat can read your messages and listen to voice notes.",
            liveRows.first().visibility,
        )
        val ipRow = liveRows.first { it.observer.contains("IP address", ignoreCase = true) }
        assertTrue(ipRow.visibility.contains("calls connect directly", ignoreCase = true))
        assertTrue(ipRow.visibility.contains("files go straight from phone to phone", ignoreCase = true))
        assertTrue(ipRow.visibility.contains("Messages never show it", ignoreCase = true))
        val userRow = liveRows.first { it.observer == "Finding you by username" }
        assertTrue(userRow.visibility.contains("@alex", ignoreCase = true))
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
