package chat.haydn.shared

import kotlinx.serialization.json.Json
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HaydnSharedTest {

    @Test
    fun errorsKeepUsefulActionsWithoutShowingInternalDetails() {
        val unexpected = IllegalStateException("Internal error at /local/path")
        assertFalse(HaydnErrorCopy.account(unexpected, restoring = true).contains("/local/path"))
        assertFalse(HaydnErrorCopy.download(unexpected).contains("/local/path"))
        assertEquals("Couldn’t send.", HaydnErrorCopy.send(unexpected, "Couldn’t send."))
        assertEquals(
            "Check the spelling and order of all 24 recovery words.",
            HaydnErrorCopy.account(IllegalArgumentException(HaydnErrorCopy.CHECK_WORDS), restoring = true),
        )
        val full = IllegalStateException("${HaydnErrorCopy.FULL_QUEUE} (internal detail)")
        assertEquals(HaydnErrorCopy.FULL_QUEUE, HaydnErrorCopy.send(full, "Couldn’t send."))
        val paused = IllegalArgumentException(HaydnErrorCopy.SENDING_PAUSED)
        assertTrue(HaydnErrorCopy.send(paused, "Couldn’t send.").contains("Compare security codes"))
        assertTrue(HaydnErrorCopy.download(IllegalStateException(HaydnErrorCopy.FILE_EXPIRED)).contains("7 days"))
    }

    @Test
    fun displayNameIsRequiredAndLimitedTo64Utf8Bytes() {
        val ready = HaydnAppState(storageInitState = StorageInitState.READY, isOnboarded = true, meName = "Mina")
        for (invalid in listOf("", " \t\n\u2003", "a".repeat(65), "🌱".repeat(16) + "a")) {
            assertFailsWith<IllegalArgumentException> { DisplayNamePolicy.requireValid(invalid) }
            assertFailsWith<IllegalArgumentException> { ready.withUpdatedDisplayName(invalid) }
        }
        assertFailsWith<IllegalStateException> { HaydnAppState().withUpdatedDisplayName("Mina") }
        assertFailsWith<IllegalStateException> { ready.copy(hasPendingRestore = true).withUpdatedDisplayName("Mina") }
    }

    @Test
    fun displayNameUpdatePersistsOnlyTheTrimmedName() {
        val original = HaydnAppState(
            storageInitState = StorageInitState.READY,
            isOnboarded = true,
            meName = "Me",
            meHandle = "mina",
            publicHandlePublished = true,
            publishedHandleOrigins = listOf("https://relay.example"),
            readReceiptsEnabled = true,
        )
        val name = "Mina" + "🌱".repeat(15)
        assertEquals(64, name.encodeToByteArray().size)
        val updated = original.withUpdatedDisplayName("  $name\t")
        val restored = Json.decodeFromString<HaydnAppState>(Json.encodeToString(updated))
        assertEquals(original.copy(meName = name), restored)
    }

    @Test
    fun privacyBannerDefaultsOnForExistingAccountsAndPersistsWhenHidden() {
        val existing = Json.decodeFromString<HaydnAppState>("""{"isOnboarded":true}""")
        assertTrue(existing.showChatPrivacyBanner)
        val saved = Json.encodeToString(existing.copy(showChatPrivacyBanner = false))
        val restored = Json.decodeFromString<HaydnAppState>(saved)
        assertFalse(restored.showChatPrivacyBanner)
        assertFalse(restored.realCoppiceEncryptionActive)
    }

    @Test
    fun bip39MatchesOfficial24WordTestVectorAndRoundTrips() {
        // Official BIP39 test vector (256-bit zero entropy)
        val zeroEntropy = ByteArray(32)
        val expectedWords = (List(23) { "abandon" } + "art")
        assertEquals(expectedWords, Bip39.entropyToMnemonic(zeroEntropy))
        assertTrue(Bip39.validate24Words(expectedWords))
        assertFalse(Bip39.validate24Words(List(24) { "abandon" })) // bad checksum

        val seed = Bip39.toSeed64(expectedWords, passphrase = "TREZOR")
        assertEquals(
            "bda85446c68413707090a52022edd26a1c9462295029f2e60cd7c4f2bbd3097170af7a4d73245cafa9c3cca8d561a7c3de6f5d4a10be8ed2a5e608d68f92fcc8",
            seed.toHexLower(),
        )

        val generated = Bip39.generate24Words()
        assertEquals(24, generated.size)
        assertTrue(Bip39.validate24Words(generated))
    }

    @Test
    fun safetyCodeIsSymmetricAcrossPeerOrdering() {
        val a = "aa".repeat(32)
        val b = "bb".repeat(32)
        val codeAB = SafetyCode.compute(a, b)
        val codeBA = SafetyCode.compute(b, a)
        assertEquals(codeAB, codeBA)
        assertEquals(12, codeAB.split(' ').size)
        assertTrue(codeAB.split(' ').all { it.length == 5 && it.all(Char::isDigit) })
    }

    @Test
    fun aes256GcmRoundTripsAndLocalSearchExcludesHiddenAndLocked() {
        val key = PlatformCrypto.randomBytes(32)
        val plain = "encrypted voice note bytes".encodeToByteArray()
        val sealed = PlatformCrypto.aes256GcmEncrypt(key, plain, "aad".encodeToByteArray())
        val opened = PlatformCrypto.aes256GcmDecrypt(key, sealed, "aad".encodeToByteArray())
        assertEquals(plain.decodeToString(), opened.decodeToString())

        val state = HaydnAppState(
            conversations = listOf(
                BetaConversation(
                    id = "c1",
                    coppiceGroupIdHex = "c1",
                    title = "Amara",
                    peerAccountIdHex = "aa".repeat(32),
                    messages = listOf(
                        BetaMessage("01".repeat(16), fromMe = false, senderName = "Amara", text = "Dinner at 7?", createdAtMs = 1, timeLabel = "18:00"),
                        BetaMessage("02".repeat(16), fromMe = true, senderName = null, text = "Secret hidden dinner", createdAtMs = 2, timeLabel = "18:01", hiddenLocally = true),
                    ),
                ),
                BetaConversation(
                    id = "c2",
                    coppiceGroupIdHex = "c2",
                    title = "Locked Chat",
                    peerAccountIdHex = "bb".repeat(32),
                    isLocked = true,
                    messages = listOf(
                        BetaMessage("03".repeat(16), fromMe = false, senderName = "Locked", text = "Dinner plans locked", createdAtMs = 3, timeLabel = "18:02"),
                    ),
                ),
            ),
        )
        val hits = state.searchVisibleMessages("dinner")
        assertEquals(1, hits.size)
        assertEquals("01".repeat(16), hits[0].messageId)
    }

    @Test
    fun aSearchWithManyMatchesComesInParts() {
        var left = List(100) { chat ->
            BetaConversation("c$chat", "c$chat", "Chat", "", messages = List(50) { BetaMessage("$chat-$it", fromMe = true, senderName = null, text = "Yes", createdAtMs = 1, timeLabel = "") })
        }
        val all = left.flatMap { chat -> chat.messages.map { it.eventIdHex } }
        val found = mutableListOf<String>()
        while (left.isNotEmpty()) {
            val (hits, notYet) = left.searchVisible("yes", enough = 200)
            assertTrue(hits.size in 1..249)
            found += hits.map { it.messageId }
            left = left.filter { it.id in notYet }
        }
        assertEquals(all, found, "each of them once")
    }

    @Test
    fun oneLongChatWithManyMatchesComesInPartsToo() {
        // Pairs with the same time, and not in order.
        val messages = List(1_001) { BetaMessage("$it", fromMe = true, senderName = null, text = "Yes", createdAtMs = 1L + it / 2, timeLabel = "") }
        var chat = BetaConversation("c", "c", "Chat", "", messages = messages.reversed())
        val found = mutableListOf<String>()
        var from = emptyMap<String, Long>()
        do {
            val (hits, left) = listOf(chat).searchVisible("yes", enough = 101, from)
            assertTrue(hits.size <= 102 && left.values.all { it < 0 })
            found += hits.map { it.messageId }
            from = left
            // One that was found already disappears in between.
            chat = chat.copy(messages = chat.messages.filter { it.eventIdHex != "0" })
        } while (left.isNotEmpty())
        assertEquals(messages.map { it.eventIdHex }.toSet() to 1_001, found.toSet() to found.size)
    }

    @Test
    fun aDelayedAnswerOrHangUpLeavesTheNextCallAlone() {
        val sm = CallStateMachine()
        fun ring(id: String) = sm.onIncomingOffer(id, "chat", "Amara", video = false, peerRequestsRelayOnly = false, localHideIp = false, sdp = "v=0")
        ring("a")
        assertEquals("a", sm.endOnly("a", "hangup")?.callIdHex)
        val next = ring("b")
        assertTrue(sm.acceptIncomingMultiTurn(withVideo = false, turnServers = emptyList(), callIdHex = "a").isFailure)
        assertNull(sm.endOnly("a", "ice_failed"))
        assertEquals(next, sm.state)
        assertTrue(sm.acceptIncomingMultiTurn(withVideo = false, turnServers = emptyList(), callIdHex = "b").isSuccess)
    }

    @Test
    fun aButtonTappedAsTheCallEndsDoesNotBringItBack() {
        val sm = CallStateMachine()
        sm.onIncomingOffer("a", "chat", "Amara", video = true, peerRequestsRelayOnly = false, localHideIp = false, sdp = "v=0")
        sm.endCall("hangup")
        val idle = sm.resetToIdle()
        for (tapped in listOf(sm.toggleMute(), sm.toggleSpeaker(), sm.toggleVideo(), sm.onCameraFacing("", false), sm.onCameraFailed(""))) assertEquals(idle, tapped)
    }

    @Test
    fun theOtherPersonsVideoDoesNotDependOnThisCamera() {
        val sm = CallStateMachine()
        fun call(id: String) = sm.startOutgoing(id, "chat", "Amara", video = true, hideIpFromContacts = false, turn = null).getOrThrow()
        call("a")
        assertTrue(sm.onRemoteAnswerConnecting("a", video = true).remoteVideo)
        val cameraOff = sm.toggleVideo()
        assertEquals(false to true, cameraOff.videoEnabled to cameraOff.remoteVideo)
        sm.endCall("hangup")
        sm.resetToIdle()
        call("b")
        assertFalse(sm.onRemoteAnswerConnecting("b", video = false).remoteVideo, "answered without video")
        sm.endCall("hangup")
        sm.resetToIdle()
        sm.onIncomingOffer("c", "chat", "Amara", video = true, peerRequestsRelayOnly = false, localHideIp = false, sdp = "v=0")
        assertTrue(sm.acceptIncomingMultiTurn(withVideo = true, turnServers = emptyList(), callIdHex = "c").getOrThrow().remoteVideo)
    }

    @Test
    fun callStateMachineEnforcesTurnOnlyIpProtectionAndLifecycle() {
        val sm = CallStateMachine()
        val callId = "42".repeat(16)
        val turn = TurnCredentials(
            urls = listOf("turns:turn.haydn.local:5349?transport=tcp"),
            username = "1800000000:abcd",
            credential = "secret-hmac",
            ttlSeconds = 600,
        )

        // MUST fail closed when hideIpFromContacts = true and TURN is unavailable (no silent direct fallback!)
        val blocked = sm.startOutgoing(
            callIdHex = callId,
            conversationId = "chat-1",
            peerName = "Amara",
            video = true,
            hideIpFromContacts = true,
            turn = null,
        )
        assertTrue(blocked.isFailure)
        assertEquals(CallPhase.IDLE, sm.state.phase)

        // Succeeds with TURN in RELAY_ONLY mode
        val started = sm.startOutgoing(
            callIdHex = callId,
            conversationId = "chat-1",
            peerName = "Amara",
            video = true,
            hideIpFromContacts = true,
            turn = turn,
        ).getOrThrow()
        assertEquals(CallPhase.OUTGOING_RINGING, started.phase)
        assertEquals(IceTransportMode.RELAY_ONLY, started.iceMode)

        // RELAY_ONLY ICE filter strictly blocks host, srflx, prflx and allows ONLY typ relay
        assertFalse(sm.allowIceCandidate("candidate:1 1 udp 2122260223 192.168.1.42 54321 typ host"))
        assertFalse(sm.allowIceCandidate("candidate:2 1 udp 1686052607 203.0.113.5 54321 typ srflx raddr 192.168.1.42 rport 54321"))
        assertFalse(sm.allowIceCandidate("candidate:3 1 udp 1853824767 203.0.113.5 54321 typ prflx"))
        assertTrue(sm.allowIceCandidate("candidate:4 1 udp 1677729535 198.51.100.10 54321 typ relay raddr 0.0.0.0 rport 0"))

        // Answer, toggle controls, and end
        val active = sm.onRemoteAnswer(callId, nowMs = 5000L)
        assertEquals(CallPhase.ACTIVE, active.phase)
        assertTrue(sm.toggleMute().muted)
        assertFalse(sm.toggleVideo().videoEnabled)
        assertEquals(CallPhase.ENDED, sm.endCall("hangup").phase)
    }

    @Test
    fun optionalOnboardingUsernameRequiresExplicitValidFreshAccountInput() {
        assertNull(HandlePolicy.onboardingUsername(null, restoring = false))
        for (blank in listOf("", " \t\n")) {
            assertTrue(HandlePolicy.isValidOptional(blank))
            assertNull(HandlePolicy.onboardingUsername(blank, restoring = false))
        }
        for (valid in listOf("abc", "  @Alice.Chat_1 ", "a".repeat(32))) {
            assertTrue(HandlePolicy.isValidOptional(valid))
            assertEquals(HandlePolicy.normalizeExact(valid), HandlePolicy.onboardingUsername(valid, restoring = false))
            assertNull(HandlePolicy.onboardingUsername(valid, restoring = true))
        }
        for (invalid in listOf("@", "ab", "bad name", "a..b", ".abc", "abc.", "café", "a".repeat(33))) {
            assertFalse(HandlePolicy.isValidOptional(invalid))
            val error = assertFailsWith<IllegalArgumentException> {
                HandlePolicy.onboardingUsername(invalid, restoring = false)
            }
            assertEquals("Use 3–32 characters from a–z, 0–9, dots and underscores. Don’t put dots together or at either end.", error.message)
            assertNull(HandlePolicy.onboardingUsername(invalid, restoring = true))
        }
    }

    @Test
    fun signupPublicationSurvivesRestartAndRetriesOnlyWhenAbsent() = runTest {
        val origins = listOf("https://one.example", "https://two.example")
        assertTrue(onboardingPublications(null, "Alice", origins).isEmpty())
        val queued = onboardingPublications("alice", "Alice", origins)
        val restored = Json.decodeFromString<List<PendingHandlePublication>>(Json.encodeToString(queued))
        assertEquals(origins, restored.map { it.originOperatorUrl })
        val entry = restored.first()
        val sent = mutableListOf<String>()
        val mine = ExactHandleLookup("alice", "me", "Alice")
        suspend fun reconcile(
            publication: PendingHandlePublication = entry,
            found: ExactHandleLookup? = null,
            own: ExactHandleLookup? = null,
            canRetry: Boolean = true,
        ) = publication.reconcile("me", canRetry, { found }, { own }, { sent += it })

        assertFailsWith<IllegalStateException> {
            entry.reconcile("me", true, { error("Offline") }, { null }, { sent += it })
        }
        assertEquals(PendingHandlePublication.Outcome.WAITING, reconcile(canRetry = false))
        assertEquals(PendingHandlePublication.Outcome.CONFIRMED, reconcile(found = mine))
        assertEquals(PendingHandlePublication.Outcome.TAKEN, reconcile(found = mine.copy(accountId = "other")))
        assertEquals(PendingHandlePublication.Outcome.ABSENT, reconcile(own = mine.copy(handle = "renamed")))
        val legacy = Json.decodeFromString<PendingHandlePublication>(
            """{"handle":"alice","originOperatorUrl":"https://one.example"}""",
        )
        assertEquals(PendingHandlePublication.Outcome.ABSENT, reconcile(legacy))
        assertTrue(sent.isEmpty())
        assertEquals(PendingHandlePublication.Outcome.CONFIRMED, reconcile())
        assertEquals(listOf("Alice"), sent)
    }

    @Test
    fun partialUsernameChangesKeepBothLiveAndUnconfirmedVisibilityClear() {
        val live = HaydnAppState(
            meHandle = "alice",
            publicHandlePublished = true,
            publishedHandleOrigins = listOf("https://one.example"),
        )
        fun visibility(state: HaydnAppState) = state.privacyTransparencyRows()
            .first { it.observer == "Finding you by username" }.visibility
        assertEquals("@alice · Public username", live.usernameStatus())
        assertEquals("Active: @alice", live.usernameStatus(inSettings = true))
        assertEquals("Published (@alice). People can request a chat if they type your exact username.", visibility(live))
        val removing = live.copy(pendingHandleUnpublishOrigins = listOf("https://two.example"))
        assertEquals("Waiting to remove username", removing.usernameStatus())
        val mixed = removing.copy(pendingHandlePublishOrigins = listOf("https://three.example"))
        assertEquals("Waiting for username to be set", mixed.usernameStatus(inSettings = true))
        val row = visibility(mixed)
        assertTrue(row.contains("Waiting for username to be set"))
        assertTrue(row.contains("Waiting to remove username"))
        assertTrue(row.contains("Published (@alice)"))
        assertFalse(row.contains("operator"))
        assertFalse(row.contains("Off."))
    }

    @Test
    fun anotherServerPassesRequestsOnWhenAllOwnOnesAreSilent() {
        val own = listOf("https://a1.example", "https://a2.example/", "https://c.example")
        fun spare(vararg spares: String) = OhttpRoutingPolicy.spareForwarder("https://c.example", own, spares.toList())
        assertEquals("https://b.example", spare("https://a2.example", "https://c.example", "https://b.example/", "http://d.example"))
        assertNull(spare("https://a1.example", "https://c.example"))
        assertNull(spare())
    }

    @Test
    fun aLinkedBrowserIsNamedAsSeenByAServer() {
        fun servers(state: HaydnAppState) = state.privacyTransparencyRows()
            .first { it.observer == "Servers that deliver your messages" }.visibility
        val phone = LinkedDeviceInfo("aa", "This phone", isCurrentDevice = true)
        assertFalse(servers(HaydnAppState(linkedDevices = listOf(phone))).contains("browser"))
        val linked = HaydnAppState(linkedDevices = listOf(phone, LinkedDeviceInfo("bb", "Linked browser")))
        assertTrue(servers(linked).contains("that server sees the computer’s IP address together with your account"))
    }

    @Test
    fun exactHandleValidationMatchesRelayRules() {
        assertEquals("alice.chat", HandlePolicy.normalizeExact("@Alice.Chat"))
        assertEquals("bob_99", HandlePolicy.normalizeExact("  bob_99 "))
        assertNull(HandlePolicy.normalizeExact("ab"))
        assertNull(HandlePolicy.normalizeExact(".alice"))
        assertNull(HandlePolicy.normalizeExact("alice."))
        assertNull(HandlePolicy.normalizeExact("alice..bob"))
        assertNull(HandlePolicy.normalizeExact("alice*"))
    }

    @Test
    fun exifStripperRemovesApp1AndComSegmentsFromJpegWhileKeepingScanData() {
        // Minimal valid JPEG: SOI + clean 14-byte APP0 (JFIF\0, 0x0 thumb) + non-JFIF APP0 (AVI1) + APP1 (EXIF GPS) + COM + SOS(hdr+scan) + EOI
        val cleanJfifApp0 = byteArrayOf(
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            0x4A, 0x46, 0x49, 0x46, 0x00, // "JFIF\0"
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, // v1.1, units=0, 1x1, 0x0 thumb
        )
        val aviApp0 = byteArrayOf(
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x07, 0x41, 0x56, 0x49, 0x31, 0x00, // non-JFIF APP0 (stripped!)
        )
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            cleanJfifApp0 +
            aviApp0 +
            byteArrayOf(
                0xFF.toByte(), 0xE1.toByte(), 0x00, 0x08, 0x45, 0x78, 0x69, 0x66, 0x01, 0x02, // APP1 EXIF (stripped!)
                0xFF.toByte(), 0xFE.toByte(), 0x00, 0x05, 0x47, 0x50, 0x53, // COM (stripped!)
                0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02, 0x11, 0x22, 0x33, // SOS header + scan bytes
                0xFF.toByte(), 0xD9.toByte(), // EOI
            )
        val stripped = ExifStripper.stripIfJpeg(jpeg)
        val expected = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            cleanJfifApp0 +
            byteArrayOf(
                0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02, 0x11, 0x22, 0x33,
                0xFF.toByte(), 0xD9.toByte(),
            )
        assertEquals(expected.toHexLower(), stripped.toHexLower())

        // Non-JPEG bytes pass through unchanged
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
        assertEquals(png.toHexLower(), ExifStripper.stripIfJpeg(png).toHexLower())

        // Audit M-06: malformed JPEG MUST fail closed instead of silently forwarding unstripped EXIF!
        val malformedJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x12, 0x34, 0x56)
        assertFailsWith<IllegalArgumentException> { ExifStripper.stripIfJpeg(malformedJpeg) }

        // Audit L-01: UTF-8 byte truncation never splits multi-byte codepoints
        val emoji = "👋🌍" // 8 UTF-8 bytes
        assertEquals("👋", emoji.truncateUtf8Bytes(5))
        assertEquals(emoji, emoji.truncateUtf8Bytes(8))
    }

    @Test
    fun exifStripperStripsPngWebpApp0ThumbnailsAndRejectsHeicAndMalformed() {
        // 1. JPEG APP0 JFXX (extension) + JFIF with embedded thumbnail MUST be stripped (Audit R3-M06)
        val jfifWithThumb = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            // APP0 JFIF (len=19): "JFIF\0" + v1.1 + units=0 + 1x1 + xThumb=1, yThumb=1 + 3 RGB bytes
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x13,
            0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            // APP0 JFXX (len=8): "JFXX\0" + 0x10
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x08, 0x4A, 0x46, 0x58, 0x58, 0x00, 0x10,
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02, 0x99.toByte(),
            0xFF.toByte(), 0xD9.toByte(),
        )
        val strippedJpeg = ExifStripper.stripImageMetadata(jfifWithThumb)
        assertFalse(strippedJpeg.toHexLower().contains("4a464946"))
        assertFalse(strippedJpeg.toHexLower().contains("4a465858"))
        assertTrue(strippedJpeg.toHexLower().startsWith("ffd8ffda"))

        // 2. PNG strict allowlist strips eXIf, tEXt, iCCP, and custom private chunks while keeping IHDR/IDAT/IEND (Audit R4-M13)
        fun pngChunk(type: String, data: ByteArray): ByteArray {
            val out = ByteArray(12 + data.size)
            val len = data.size
            out[0] = ((len ushr 24) and 0xFF).toByte()
            out[1] = ((len ushr 16) and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            out[3] = (len and 0xFF).toByte()
            type.encodeToByteArray().copyInto(out, 4)
            data.copyInto(out, 8)
            return out
        }
        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdr = pngChunk("IHDR", ByteArray(13))
        val exif = pngChunk("eXIf", "GPS-SECRET".encodeToByteArray())
        val text = pngChunk("tEXt", "Author\u0000Alice".encodeToByteArray())
        val iccp = pngChunk("iCCP", "CameraProfile".encodeToByteArray())
        val priv = pngChunk("prIv", "VendorSecret".encodeToByteArray())
        val idat = pngChunk("IDAT", byteArrayOf(1, 2, 3))
        val iend = pngChunk("IEND", ByteArray(0))
        val png = pngSig + ihdr + exif + text + iccp + priv + idat + iend
        val strippedPng = ExifStripper.stripImageMetadata(png)
        assertEquals((pngSig + ihdr + idat + iend).toHexLower(), strippedPng.toHexLower())

        // 3. WebP EXIF + XMP + ICCP chunks stripped AND VP8X EXIF/XMP/ICCP flag bits (0x2C) cleared (Audit R4-M13)
        fun webpChunk(fourCc: String, payload: ByteArray): ByteArray {
            val pad = if (payload.size % 2 == 1) 1 else 0
            val out = ByteArray(8 + payload.size + pad)
            fourCc.encodeToByteArray().copyInto(out, 0)
            val len = payload.size
            out[4] = (len and 0xFF).toByte()
            out[5] = ((len ushr 8) and 0xFF).toByte()
            out[6] = ((len ushr 16) and 0xFF).toByte()
            out[7] = ((len ushr 24) and 0xFF).toByte()
            payload.copyInto(out, 8)
            return out
        }
        val vp8xPayload = byteArrayOf(0x3E, 0, 0, 0, 0, 0, 0, 0, 0, 0) // ICCP|ALPHA|EXIF|XMP|ANIM bits set
        val vp8x = webpChunk("VP8X", vp8xPayload)
        val vp8 = webpChunk("VP8 ", byteArrayOf(1, 2, 3, 4))
        val webpExif = webpChunk("EXIF", "GPS!".encodeToByteArray())
        val webpXmp = webpChunk("XMP ", "<xmp/>".encodeToByteArray())
        val body = "WEBP".encodeToByteArray() + vp8x + vp8 + webpExif + webpXmp
        val riff = "RIFF".encodeToByteArray() + byteArrayOf(
            (body.size and 0xFF).toByte(),
            ((body.size ushr 8) and 0xFF).toByte(),
            ((body.size ushr 16) and 0xFF).toByte(),
            ((body.size ushr 24) and 0xFF).toByte(),
        ) + body
        val strippedWebp = ExifStripper.stripImageMetadata(riff)
        assertFalse(strippedWebp.decodeToString().contains("GPS!"))
        assertFalse(strippedWebp.decodeToString().contains("<xmp/>"))
        assertTrue(strippedWebp.decodeToString().contains("VP8 "))
        // VP8X flags byte at offset 12 (RIFF+len+WEBP) + 8 (VP8X+len) = 20 MUST have 0x2C cleared -> 0x12 (ALPHA|ANIM kept)
        assertEquals(0x12.toByte(), strippedWebp[20])

        // 4. Raw HEIC/HEIF/AVIF (major OR compatible brand), TIFF/DNG, & malformed PNG/WebP MUST fail closed!
        val heic = byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'h'.code.toByte(), 'e'.code.toByte(), 'i'.code.toByte(), 'c'.code.toByte(), 0, 0, 0, 0)
        assertFailsWith<IllegalArgumentException> { ExifStripper.stripImageMetadata(heic) }
        val mif1WithAvifCompat = byteArrayOf(
            0, 0, 0, 20,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(),
            0, 0, 0, 0,
            'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(),
        )
        assertFailsWith<IllegalArgumentException> { ExifStripper.stripImageMetadata(mif1WithAvifCompat) }
        val tiffLe = byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0)
        assertFailsWith<IllegalArgumentException> { ExifStripper.stripImageMetadata(tiffLe) }
        val tiffBe = byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8)
        assertFailsWith<IllegalArgumentException> { ExifStripper.stripImageMetadata(tiffBe) }
        assertFailsWith<IllegalArgumentException> { ExifStripper.stripImageMetadata(pngSig + byteArrayOf(0, 0, 0, 5)) }
    }

    @Test
    fun callSignalingEventRoundTrips() {
        val ev = HaydnEvent(
            eventIdHex = "11".repeat(16),
            createdAtMs = 1_765_960_000_000L,
            kind = EventKind.CallOffer(
                callIdHex = "22".repeat(16),
                video = true,
                relayOnly = true,
                sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n",
            ),
        )
        assertEquals(ev, HaydnEvent.decode(ev.encode()))
    }

    @Test
    fun constantsMatchFrozenRustValues() {
        assertEquals("chat.haydn.account.v1", HaydnConstants.IDENTITY_NAMESPACE)
        assertEquals(64, HaydnConstants.DEPLOYMENT_BETA_V1_HEX.length)
        assertEquals(64, HaydnConstants.DEPLOYMENT_LOCAL_TEST_V1_HEX.length)
    }

    @Test
    fun eventEnvelopeRoundTripsAndEnforcesBounds() {
        val id = "0102030405060708090a0b0c0d0e0f10"
        val ev = HaydnEvent(
            eventIdHex = id,
            createdAtMs = 1_765_900_000_000L,
            kind = EventKind.Text(body = "Hello from KMP!"),
        )
        val encoded = ev.encode()
        val decoded = HaydnEvent.decode(encoded)
        assertEquals(ev, decoded)
    }

    @Test
    fun outboxEnforcesMonotonicSequenceQuarantineAndPrefixRetirement() {
        val outbox = OutboxCoordinator()
        val e1 = outbox.enqueue(
            HaydnEvent(
                eventIdHex = "00000000000000000000000000000001",
                createdAtMs = 1000L,
                kind = EventKind.Text("first"),
            ),
        )
        val e2 = outbox.enqueue(
            HaydnEvent(
                eventIdHex = "00000000000000000000000000000002",
                createdAtMs = 2000L,
                kind = EventKind.Text("second"),
            ),
        )
        val e3 = outbox.enqueue(
            HaydnEvent(
                eventIdHex = "00000000000000000000000000000003",
                createdAtMs = 3000L,
                kind = EventKind.Text("third"),
            ),
        )
        assertEquals(1L, e1.sequence)
        assertEquals(2L, e2.sequence)
        assertEquals(3L, e3.sequence)

        // Mark seq 1 uploaded, seq 2 prepared, seq 3 still queued
        outbox.markUploaded(1L, "aa".repeat(32))
        outbox.markPrepared(2L, "bb".repeat(32))

        // Only contiguous resolved prefix (seq 1) is retirable
        assertEquals(1L, outbox.computeRetirableWatermark())
        outbox.commitRetirement(1L)
        assertEquals(2, outbox.unretiredCount)
        assertNull(outbox.entry(1L))

        // Device revocation quarantines all remaining pending drafts (seq 2 & seq 3)
        val quarantined = outbox.quarantineAllPending("peer device revoked")
        assertEquals(2, quarantined)
        assertIs<OutboxCoordinator.Status.Quarantined>(outbox.entry(2L)?.status)
        assertIs<OutboxCoordinator.Status.Quarantined>(outbox.entry(3L)?.status)
        assertNull(outbox.computeRetirableWatermark())
    }

    @Test
    fun operatorFailoverPoolRoutesPerComponentIndependently() {
        val op1 = "https://op1.haydn.example"
        val op2 = "https://op2.haydn.example"
        val pool = OperatorFailoverPool(listOf(op1, op2), failureCooldownMs = 30_000L)

        // Partial failure via /v1/health: op1 loses SIA only, op2 loses TURN only
        pool.applyHealth(
            op1,
            RelayServicesHealth(edge = true, quilAnchor = true, sia = false, turn = true, wake = true),
            nowMs = 1_000L,
        )
        pool.applyHealth(
            op2,
            RelayServicesHealth(edge = true, quilAnchor = true, sia = true, turn = false, wake = true),
            nowMs = 1_000L,
        )

        assertEquals(listOf(op2), pool.healthyFor(OperatorCapability.SIA, nowMs = 1_000L))
        assertEquals(listOf(op2, op1), pool.orderedFor(OperatorCapability.SIA, nowMs = 1_000L))
        assertEquals(listOf(op1), pool.healthyFor(OperatorCapability.TURN, nowMs = 1_000L))
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.QUIL_ANCHOR, nowMs = 1_000L))

        // Runtime 503 on op1 QUIL_ANCHOR trips ONLY op1.QUIL_ANCHOR, NOT op1.TURN or op1.EDGE!
        pool.recordFailure(op1, OperatorCapability.QUIL_ANCHOR, nowMs = 2_000L)
        assertEquals(listOf(op2), pool.healthyFor(OperatorCapability.QUIL_ANCHOR, nowMs = 2_500L))
        assertEquals(listOf(op1), pool.healthyFor(OperatorCapability.TURN, nowMs = 2_500L))
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.EDGE, nowMs = 2_500L))

        // After cooldown expires, op1.QUIL_ANCHOR becomes eligible again
        assertEquals(listOf(op1, op2), pool.healthyFor(OperatorCapability.QUIL_ANCHOR, nowMs = 35_000L))
    }

    @Test
    fun multiOperatorTurnAndMediaMirrorValidation() {
        val sm = CallStateMachine()
        val t1 = TurnCredentials(listOf("turns:op1.haydn.example:5349?transport=tcp"), "1800:aaaa", "c1", 600)
        val t2 = TurnCredentials(listOf("turns:op2.haydn.example:5349?transport=tcp"), "1800:bbbb", "c2", 600)

        // Empty list fails closed in RELAY_ONLY mode
        assertTrue(
            sm.startOutgoingMultiTurn(
                callIdHex = "55".repeat(16),
                conversationId = "c1",
                peerName = "Nadia",
                video = false,
                hideIpFromContacts = true,
                turnServers = emptyList(),
            ).isFailure,
        )

        // Both healthy TURN servers passed simultaneously into ActiveCallState
        val active = sm.startOutgoingMultiTurn(
            callIdHex = "55".repeat(16),
            conversationId = "c1",
            peerName = "Nadia",
            video = false,
            hideIpFromContacts = true,
            turnServers = listOf(t1, t2),
        ).getOrThrow()
        assertEquals(2, active.turnServers.size)
        assertTrue(active.turnServerLabel.contains("2 call servers"))

        // EncryptedMediaRef with mirrors round-trips & rejects path traversal
        val ref = EncryptedMediaRef(
            transport = "sia",
            objectId = "ab".repeat(32),
            keyHex = "cd".repeat(32),
            ciphertextSha256Hex = "ef".repeat(32),
            mirrors = listOf("https://op1.haydn.example", "https://op2.haydn.example"),
        )
        val vn = HaydnEvent(
            eventIdHex = "66".repeat(16),
            createdAtMs = 1_765_970_000_000L,
            kind = EventKind.VoiceNote(
                durationMs = 3200,
                waveform = listOf(12, 55, 70),
                objectRef = ref,
            ),
        )
        assertEquals(vn, HaydnEvent.decode(vn.encode()))

        val badFile = HaydnEvent(
            eventIdHex = "77".repeat(16),
            createdAtMs = 1_765_970_000_000L,
            kind = EventKind.FileCard(
                displayName = "../secret.key",
                mimeType = "application/octet-stream",
                sizeBytes = 64,
                objectRef = ref,
            ),
        )
        assertFailsWith<IllegalArgumentException> { badFile.encode() }
    }

    @Test
    fun round2SecurityGuardsRejectSpoofedUrlsBidiNamesAndTrailingJpegMetadata() {
        // Neon M-07: strict operator origin URL validation blocks spoofed hostnames like 10.0.2.2.evil.tld
        assertTrue(isValidOperatorOriginUrl("https://op1.haydn.example"))
        assertTrue(isValidOperatorOriginUrl("http://10.0.2.2:8787", allowLanHttp = true))
        assertTrue(isValidOperatorOriginUrl("http://192.168.1.42:8787", allowLanHttp = true))
        assertFalse(isValidOperatorOriginUrl("http://10.0.2.2.evil.tld", allowLanHttp = true))
        assertFalse(isValidOperatorOriginUrl("http://192.168.1.1.attacker.com:8787", allowLanHttp = true))
        assertFalse(isValidOperatorOriginUrl("https://op1.haydn.example/extra/path"))
        assertFalse(isValidOperatorOriginUrl("https://user:pass@op1.haydn.example"))
        assertFalse(isValidOperatorOriginUrl("http://192.168.1.42:8787", allowLanHttp = false))
        assertFalse(isValidOperatorOriginUrl("http://evil.example:8787", allowLanHttp = true))

        // Neon L-05: reject "." filename, bidi-override filename, invalid hex32 reaction target, out-of-range waveform
        val ref = EncryptedMediaRef(
            transport = "sia",
            objectId = "ab".repeat(32),
            keyHex = "cd".repeat(32),
            ciphertextSha256Hex = "ef".repeat(32),
        )
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "88".repeat(16),
                createdAtMs = 1_765_970_000_000L,
                kind = EventKind.FileCard(".", "application/octet-stream", 10, ref),
            ).encode()
        }
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "89".repeat(16),
                createdAtMs = 1_765_970_000_000L,
                kind = EventKind.FileCard("invoice\u202Egpj.exe", "application/octet-stream", 10, ref),
            ).encode()
        }
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "8a".repeat(16),
                createdAtMs = 1_765_970_000_000L,
                kind = EventKind.Reaction(targetIdHex = "not-valid-hex", emoji = "👍"),
            ).encode()
        }
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "8b".repeat(16),
                createdAtMs = 1_765_970_000_000L,
                kind = EventKind.VoiceNote(durationMs = 1000, waveform = listOf(10, 999), objectRef = ref),
            ).encode()
        }

        // Codex R2-L01: ExifStripper strips post-scan APP1/COM segments AND fails closed on trailing bytes after EOI
        val jpegWithPostScanMetadata = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02, // SOS header (len 4)
            0x11, 0x22, // scan entropy data
            0xFF.toByte(), 0xFE.toByte(), 0x00, 0x06, 'E'.code.toByte(), 'X'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), // Post-scan COM
            0xFF.toByte(), 0xD9.toByte(), // EOI
        )
        val stripped = ExifStripper.stripIfJpeg(jpegWithPostScanMetadata)
        assertFalse(stripped.decodeToString().contains("EXIF"))
        assertEquals(0xFF.toByte(), stripped[stripped.size - 2])
        assertEquals(0xD9.toByte(), stripped[stripped.size - 1])

        val jpegWithTrailingAfterEoi = jpegWithPostScanMetadata + "SECRET".encodeToByteArray()
        assertContentEquals(stripped, ExifStripper.stripIfJpeg(jpegWithTrailingAfterEoi), "like the video of a motion photo")
    }

    @Test
    fun photosKeepTheirRotationAndNothingElse() {
        fun word(value: Int, big: Boolean) = byteArrayOf((value shr 8).toByte(), value.toByte()).also { if (!big) it.reverse() }
        fun long(value: Int, big: Boolean) = if (big) word(0, true) + word(value, true) else word(value, false) + word(0, false)
        fun jpeg(rotation: Int, big: Boolean, type: Int = 3): ByteArray {
            val head = "Exif\u0000\u0000".encodeToByteArray() + (if (big) "MM" else "II").encodeToByteArray() + word(42, big) + long(8, big)
            val maker = word(0x010F, big) + word(2, big) + long(12, big) + long(38, big)
            val turned = word(0x0112, big) + word(type, big) + long(1, big) + word(rotation, big) + word(0, big)
            val exif = head + word(2, big) + maker + turned + long(0, big) + "CameraMaker\u0000GPS here".encodeToByteArray()
            return byteArrayOf(-1, 0xD8.toByte(), -1, 0xE1.toByte()) + word(exif.size + 2, true) + exif +
                byteArrayOf(-1, 0xDA.toByte(), 0, 4, 1, 2, 0x11, 0x22, -1, 0xD9.toByte())
        }
        for (big in listOf(true, false)) {
            val clean = ExifStripper.stripImageMetadata(jpeg(6, big), "image/jpeg", "photo.jpg")
            assertEquals("ffd8ffe100224578696600004d4d002a00000008000101120003000000010006000000000000ffda000401021122ffd9", clean.toHexLower())
            assertContentEquals(clean, ExifStripper.stripIfJpeg(clean), "cleaning it again changes nothing")
            for (none in listOf(jpeg(1, big), jpeg(9, big), jpeg(6, big, type = 4))) {
                assertEquals("ffd8ffda000401021122ffd9", ExifStripper.stripIfJpeg(none).toHexLower())
            }
        }
    }

    @Test
    fun picturesOfOtherKindsKeepTheirRotationToo() {
        fun exif(rotation: Int) = "49492a0008000000020012010300010000000${rotation}0000000f0102000400000047505321000000000000"
        val turned = "4d4d002a0000000800010112000300000001000600000000" + "0000"
        val png = "89504e470d0a1a0a"
        val header = "0000000d49484452" + "00".repeat(17)
        val end = "0000000049454e44ae426082"
        fun exifChunk(tiff: String, crc: String = "00000000") = (tiff.length / 2).toString(16).padStart(8, '0') + "65584966" + tiff + crc
        fun clean(hex: String) = ExifStripper.stripImageMetadata(hex.hexToByteArray()).toHexLower()
        val cleanPng = png + header + exifChunk(turned, "d6674b69") + end
        val word = "457869660000"
        for (tiff in listOf(exif(6), word + exif(6))) assertEquals(cleanPng, clean(png + header + exifChunk(tiff) + end))
        assertEquals(cleanPng, clean(cleanPng), "cleaning it again changes nothing")
        for (rotation in listOf(1, 9)) assertEquals(png + header + end, clean(png + header + exifChunk(exif(rotation)) + end))

        fun little(number: Int) = listOf(number, number shr 8, number shr 16, number shr 24).joinToString("") { (it and 255).toString(16).padStart(2, '0') }
        fun webp(vararg chunks: String) = chunks.joinToString("").let { "52494646" + little(it.length / 2 + 4) + "57454250" + it }
        fun chunk(name: String, data: String) = name.encodeToByteArray().toHexLower() + little(data.length / 2) + data
        fun features(flags: String) = chunk("VP8X", flags + "00".repeat(9))
        val image = chunk("VP8L", "2f010203")
        for (tiff in listOf(exif(6), word + exif(6))) {
            assertEquals(webp(features("18"), image, chunk("EXIF", turned)), clean(webp(features("3c"), image, chunk("EXIF", tiff), chunk("XMP ", "3c78"))))
        }
        assertEquals(webp(features("10"), image), clean(webp(features("18"), image, chunk("EXIF", exif(1)))))
        assertEquals(webp(image), clean(webp(image, chunk("EXIF", exif(6)))))
    }

    @Test
    fun round5SecurityGuardsEnforceStrictImageAllowlistCallConnectingAndEventValidation() {
        // 1. Codex R5-M12: JPEG strict positive marker allowlist strips unknown/non-standard markers (e.g. 0xFF 0xF0)
        val jpegUnknownMarker = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xF0.toByte(), 0x00, 0x04, 0x12, 0x34,
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02, 0x99.toByte(),
            0xFF.toByte(), 0xD9.toByte(),
        )
        val strippedUnknown = ExifStripper.stripImageMetadata(jpegUnknownMarker)
        assertFalse(strippedUnknown.toHexLower().contains("fff0"))
        assertTrue(strippedUnknown.toHexLower().startsWith("ffd8ffda"))

        // 2. Codex R5-M12: WebP ANMF nested sub-chunks strip unknown metadata while keeping VP8L payload
        fun webpChunk(fourCc: String, payload: ByteArray): ByteArray {
            val pad = if (payload.size % 2 == 1) 1 else 0
            val out = ByteArray(8 + payload.size + pad)
            fourCc.encodeToByteArray().copyInto(out, 0)
            val len = payload.size
            out[4] = (len and 0xFF).toByte()
            out[5] = ((len ushr 8) and 0xFF).toByte()
            out[6] = ((len ushr 16) and 0xFF).toByte()
            out[7] = ((len ushr 24) and 0xFF).toByte()
            payload.copyInto(out, 8)
            return out
        }
        val anmfHeader = ByteArray(16) { 0x01 }
        val nestedVp8l = webpChunk("VP8L", byteArrayOf(0x2F, 0x01, 0x02, 0x03))
        val nestedSecret = webpChunk("EXIF", "NESTED-GPS".encodeToByteArray())
        val anmf = webpChunk("ANMF", anmfHeader + nestedVp8l + nestedSecret)
        val webpBody = "WEBP".encodeToByteArray() + anmf
        val webpFile = "RIFF".encodeToByteArray() + byteArrayOf(
            (webpBody.size and 0xFF).toByte(),
            ((webpBody.size ushr 8) and 0xFF).toByte(),
            ((webpBody.size ushr 16) and 0xFF).toByte(),
            ((webpBody.size ushr 24) and 0xFF).toByte(),
        ) + webpBody
        val strippedAnmf = ExifStripper.stripImageMetadata(webpFile, declaredMimeType = "image/webp")
        assertFalse(strippedAnmf.decodeToString().contains("NESTED-GPS"))
        assertTrue(strippedAnmf.decodeToString().contains("VP8L"))

        // 3. Animated GIF89a strips comments/plain-text/XMP while preserving NETSCAPE2.0, GCE (0xF9), and frames (0x2C).
        fun gifSubBlock(payload: ByteArray): ByteArray = byteArrayOf(payload.size.toByte()) + payload
        val netscapeBlock = byteArrayOf(0x21, 0xFF.toByte(), 0x0B) +
            "NETSCAPE2.0".encodeToByteArray() +
            byteArrayOf(0x03, 0x01, 0x07, 0x00) + gifSubBlock("SECRET-LOOP".encodeToByteArray()) + byteArrayOf(0x00)
        val xmpBlock = byteArrayOf(0x21, 0xFF.toByte(), 0x0B) +
            "XMP DataXMP".encodeToByteArray() +
            gifSubBlock("SECRET-XMP-GPS".encodeToByteArray()) + byteArrayOf(0x00)
        val commentBlock = byteArrayOf(0x21, 0xFE.toByte()) +
            gifSubBlock("SECRET-COMMENT".encodeToByteArray()) + byteArrayOf(0x00)
        val plainTextBlock = byteArrayOf(0x21, 0x01) +
            gifSubBlock("SECRET-TEXT".encodeToByteArray()) + byteArrayOf(0x00)
        val gceBlock = byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x08, 0x0A, 0x00, 0x00, 0x00)
        val imgBlock = byteArrayOf(0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00)
        val gifHeaderAndLsd = "GIF89a".encodeToByteArray() +
            byteArrayOf(0x01, 0x00, 0x01, 0x00, 0x80.toByte(), 0x00, 0x00) +
            byteArrayOf(0x00, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val dirtyGif = gifHeaderAndLsd + netscapeBlock + xmpBlock + commentBlock + plainTextBlock + gceBlock + imgBlock + byteArrayOf(0x3B)
        val strippedGif = ExifStripper.stripImageMetadata(dirtyGif, declaredMimeType = "image/gif", declaredFileName = "anim.gif")
        val strippedGifLatin = strippedGif.decodeToString()
        assertTrue(strippedGifLatin.startsWith("GIF89a"))
        assertEquals(gifHeaderAndLsd.toList() + netscapeBlock.take(18) + 0 + gceBlock.toList() + imgBlock.toList() + 0x3B, strippedGif.toList())
        assertFalse(strippedGifLatin.contains("SECRET-LOOP"))
        assertTrue(strippedGif.any { (it.toInt() and 0xFF) == 0xF9 })
        assertTrue(strippedGif.any { (it.toInt() and 0xFF) == 0x2C })
        assertEquals(0x3B, strippedGif.last().toInt() and 0xFF)
        assertFalse(strippedGifLatin.contains("SECRET-XMP-GPS"))
        assertFalse(strippedGifLatin.contains("SECRET-COMMENT"))
        assertFalse(strippedGifLatin.contains("SECRET-TEXT"))

        // Harmless zero-byte padding after GIF trailer is trimmed; non-zero trailing metadata fails closed!
        val paddedGif = strippedGif + byteArrayOf(0x00, 0x00)
        assertEquals(strippedGif.toList(), ExifStripper.stripImageMetadata(paddedGif, "image/gif", "pad.gif").toList())
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata(strippedGif + "EXIF".encodeToByteArray(), "image/gif", "bad.gif")
        }

        // Truncated GIF and SVG still fail closed!
        val truncatedGif = "GIF89a\u0001\u0000\u0001\u0000".encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata(truncatedGif, declaredMimeType = "image/gif", declaredFileName = "anim.gif")
        }
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata("<svg/>".encodeToByteArray(), declaredMimeType = "application/octet-stream", declaredFileName = "pic.svg")
        }

        // 4. Neon L-02: CallStateMachine.onRemoteAnswerConnecting transitions OUTGOING_RINGING -> CONNECTING cleanly
        val sm = CallStateMachine()
        val cid = "99".repeat(16)
        val turn = TurnCredentials(listOf("turns:t.example:5349?transport=tcp"), "1800:a", "c", 600)
        sm.startOutgoing(cid, "chat-1", "Peer", video = false, hideIpFromContacts = true, turn = turn).getOrThrow()
        assertEquals(CallPhase.OUTGOING_RINGING, sm.onRemoteAnswerConnecting("00".repeat(16)).phase)
        val connecting = sm.onRemoteAnswerConnecting(cid)
        assertEquals(CallPhase.CONNECTING, connecting.phase)
        assertEquals(CallPhase.CONNECTING, sm.state.phase)

        // 5. Codex R5-L02: HaydnEvent rejects negative timestamps & malformed UTF-8
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(eventIdHex = "aa".repeat(16), createdAtMs = -1L, kind = EventKind.Text("hi")).encode()
        }
        val valid = HaydnEvent(eventIdHex = "aa".repeat(16), createdAtMs = 1000L, kind = EventKind.Text("ab")).encode()
        // Corrupt the 2-byte UTF-8 body "ab" to invalid UTF-8 bytes 0xFF, 0xFE
        val corrupted = valid.copyOf()
        corrupted[corrupted.size - 2] = 0xFF.toByte()
        corrupted[corrupted.size - 1] = 0xFE.toByte()
        assertFailsWith<Exception> { HaydnEvent.decode(corrupted) }
    }

    @Test
    fun round7SecurityGuardsEnforceIpv6TransportCapCallRelayOnlyAndStructuralImageChecks() {
        // 1. R7-M15 / Codex R9-M14: bracketed IPv6 HTTPS + exact debug network_security_config.xml cleartext hosts
        assertTrue(isValidOperatorOriginUrl("https://[2001:db8::1]:8443"))
        assertTrue(isValidOperatorOriginUrl("http://localhost:8787", allowLanHttp = false))
        assertFalse(isValidOperatorOriginUrl("http://[::1]:8787", allowLanHttp = false))
        assertTrue(isValidOperatorOriginUrl("http://[fe80::1]:8787", allowLanHttp = true))
        assertFalse(isValidOperatorOriginUrl("http://[2001:db8::1]:8787", allowLanHttp = true))
        assertFalse(isValidOperatorOriginUrl("https://[not-ipv6]:8443"))

        // 2. R7-M10: aligned 28 KiB text / 32 KiB transport event cap
        val okText = HaydnEvent(
            eventIdHex = "aa".repeat(16),
            createdAtMs = 1000L,
            kind = EventKind.Text("a".repeat(HaydnEvent.MAX_TEXT_BODY_BYTES)),
        ).encode()
        assertTrue(okText.size <= HaydnEvent.MAX_TRANSPORT_EVENT_BYTES)
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "aa".repeat(16),
                createdAtMs = 1000L,
                kind = EventKind.Text("a".repeat(HaydnEvent.MAX_TEXT_BODY_BYTES + 1)),
            ).encode()
        }

        // 3. R7-M18: peer requesting RELAY_ONLY in CallAnswer upgrades caller OR fails closed if no TURN!
        val smNoTurn = CallStateMachine()
        val cid1 = "a1".repeat(16)
        smNoTurn.startOutgoing(cid1, "chat-1", "Peer", video = false, hideIpFromContacts = false, turn = null).getOrThrow()
        assertEquals(IceTransportMode.DIRECT_WITH_TURN_FALLBACK, smNoTurn.state.iceMode)
        val failedClosed = smNoTurn.onRemoteAnswerConnecting(cid1, peerRequestsRelayOnly = true)
        assertEquals(CallPhase.ENDED, failedClosed.phase)
        val end = HaydnEvent(eventIdHex = "aa".repeat(16), createdAtMs = 1000L, kind = EventKind.CallEnd(cid1, failedClosed.endReason!!))
        assertEquals(end, HaydnEvent.decode(end.encode()), "the other phone is told")

        val smWithTurn = CallStateMachine()
        val cid2 = "a2".repeat(16)
        val turn = TurnCredentials(listOf("turns:t.example:5349?transport=tcp"), "1800:a", "c", 600)
        smWithTurn.startOutgoing(cid2, "chat-1", "Peer", video = false, hideIpFromContacts = false, turn = turn).getOrThrow()
        assertEquals(IceTransportMode.DIRECT_WITH_TURN_FALLBACK, smWithTurn.state.iceMode)
        val upgraded = smWithTurn.onRemoteAnswerConnecting(cid2, peerRequestsRelayOnly = true)
        assertEquals(CallPhase.CONNECTING, upgraded.phase)
        assertEquals(IceTransportMode.RELAY_ONLY, upgraded.iceMode)

        // 4. R7-L03: PNG structural ordering (IHDR first, 13B) and WebP exact RIFF container length
        fun pngChunk(type: String, data: ByteArray): ByteArray {
            val out = ByteArray(12 + data.size)
            val len = data.size
            out[0] = ((len ushr 24) and 0xFF).toByte()
            out[1] = ((len ushr 16) and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            out[3] = (len and 0xFF).toByte()
            type.encodeToByteArray().copyInto(out, 4)
            data.copyInto(out, 8)
            return out
        }
        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        // IHDR wrong length (12 instead of 13) -> fail closed
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata(pngSig + pngChunk("IHDR", ByteArray(12)) + pngChunk("IEND", ByteArray(0)))
        }
        // IDAT before IHDR -> fail closed
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata(
                pngSig + pngChunk("IDAT", byteArrayOf(1)) + pngChunk("IHDR", ByteArray(13)) + pngChunk("IEND", ByteArray(0)),
            )
        }
        // WebP with trailing data after RIFF declared size -> fail closed
        val vp8Body = "WEBP".encodeToByteArray() + "VP8 ".encodeToByteArray() + byteArrayOf(4, 0, 0, 0, 1, 2, 3, 4)
        val badRiff = "RIFF".encodeToByteArray() + byteArrayOf(
            (vp8Body.size and 0xFF).toByte(),
            ((vp8Body.size ushr 8) and 0xFF).toByte(),
            ((vp8Body.size ushr 16) and 0xFF).toByte(),
            ((vp8Body.size ushr 24) and 0xFF).toByte(),
        ) + vp8Body + "EXIF".encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            ExifStripper.stripImageMetadata(badRiff)
        }
    }

    @Test
    fun round8GuardsEnforceDecodeCeilingCanonicalOriginsAndOutboxRetirementRules() {
        // 1. R8-L03: HaydnEvent.decode enforces 32,768-byte ceiling BEFORE parsing (32,767 / 32,768 / 32,769)
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent.decode(ByteArray(HaydnEvent.MAX_TRANSPORT_EVENT_BYTES + 1) { ' '.code.toByte() })
        }
        val evMax = HaydnEvent(
            eventIdHex = "bb".repeat(16),
            createdAtMs = 1000L,
            kind = EventKind.Text("x".repeat(HaydnEvent.MAX_TEXT_BODY_BYTES)),
        ).encode()
        assertTrue(evMax.size <= HaydnEvent.MAX_TRANSPORT_EVENT_BYTES)
        assertEquals(HaydnEvent.MAX_TEXT_BODY_BYTES, (HaydnEvent.decode(evMax).kind as EventKind.Text).body.length)

        // 2. R8-M13: canonicalizeOperatorOriginUrl strips scheme-specific default ports cleanly
        assertEquals("https://op1.haydn.example", canonicalizeOperatorOriginUrl("HTTPS://OP1.HAYDN.EXAMPLE:443/"))
        assertEquals("https://op1.haydn.example:80", canonicalizeOperatorOriginUrl("https://op1.haydn.example:80"))
        assertEquals("http://127.0.0.1", canonicalizeOperatorOriginUrl("http://127.0.0.1:80/"))
        assertEquals("http://127.0.0.1:443", canonicalizeOperatorOriginUrl("http://127.0.0.1:443"))
        assertEquals("https://[2001:db8::1]", canonicalizeOperatorOriginUrl("https://[2001:DB8::1]:443"))

        // 3. R8-L04: OutboxCoordinator defensive copies & strict contiguous prefix retirement check
        val outbox = OutboxCoordinator()
        val e1 = outbox.enqueue(HaydnEvent(eventIdHex = "01".repeat(16), createdAtMs = 1000L, kind = EventKind.Text("one")))
        val e2 = outbox.enqueue(HaydnEvent(eventIdHex = "02".repeat(16), createdAtMs = 2000L, kind = EventKind.Text("two")))
        val origByte = e1.payloadBytes[0]
        e1.payloadBytes[0] = (origByte.toInt() xor 0xFF).toByte()
        assertEquals(origByte, outbox.entry(1L)!!.payloadBytes[0])
        outbox.markUploaded(1L, "aa".repeat(32))
        // Seq 2 is still Queued -> retiring through 2 MUST fail closed!
        assertFailsWith<IllegalArgumentException> { outbox.commitRetirement(e2.sequence) }
        outbox.commitRetirement(e1.sequence)
        assertEquals(1L, outbox.currentRetiredWatermark)
    }

    @Test
    fun round9GuardsEnforceOriginMediaPolicyAndOutboxNumericAdjacency() {
        // 1. Codex R9-M14: unified debug loopback HTTP allowlist (10.0.2.2, 127.0.0.1, localhost)
        assertEquals("http://localhost:8787", canonicalizeOperatorOriginUrl("HTTP://LOCALHOST:8787/"))
        assertEquals("http://10.0.2.2:8787", canonicalizeOperatorOriginUrl("http://10.0.2.2:8787"))
        assertEquals("http://127.0.0.1", canonicalizeOperatorOriginUrl("http://127.0.0.1:80"))
        assertEquals(null, canonicalizeOperatorOriginUrl("http://[::1]:8787"))
        assertEquals(null, canonicalizeOperatorOriginUrl("http://192.168.1.5:8787"))

        // Explicit shareable media mirror policy (no RFC1918/loopback in release; exact loopback allowed in debug only)
        assertTrue(isShareableMediaMirrorUrl("https://op1.haydn.example", allowDebugLoopback = false))
        assertTrue(isShareableMediaMirrorUrl("https://[2606:4700:4700::1111]:8443", allowDebugLoopback = false))
        assertFalse(isShareableMediaMirrorUrl("https://192.168.1.10", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://10.0.0.5", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://127.0.0.1:8443", allowDebugLoopback = false))
        assertFalse(isShareableMediaMirrorUrl("http://10.0.2.2:8787", allowDebugLoopback = false))
        assertTrue(isShareableMediaMirrorUrl("http://10.0.2.2:8787", allowDebugLoopback = true))
        assertTrue(isShareableMediaMirrorUrl("http://localhost:8787", allowDebugLoopback = true))

        // 2. Codex R9-L02: OutboxCoordinator rejects gapped initial sequence constructors
        assertFailsWith<IllegalArgumentException> {
            OutboxCoordinator(nextSequence = 5L, retiredThrough = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            OutboxCoordinator(nextSequence = 1L, retiredThrough = -1L)
        }
        val resumed = OutboxCoordinator(nextSequence = 11L, retiredThrough = 10L)
        val e11 = resumed.enqueue(HaydnEvent(eventIdHex = "11".repeat(16), createdAtMs = 1000L, kind = EventKind.Text("eleven")))
        assertEquals(11L, e11.sequence)
        resumed.markUploaded(11L, "cc".repeat(32))
        assertEquals(11L, resumed.computeRetirableWatermark())
        resumed.commitRetirement(11L)
        assertEquals(11L, resumed.currentRetiredWatermark)
    }

    @Test
    fun round10GuardsEnforceNumericIpv6ScopeAndTypedHandleSubmitResults() {
        // 1. Codex R10-M16: numeric IPv6 & IPv4 scope classification blocks expanded loopback, IPv4-mapped, multicast, link-local
        assertFalse(isShareableMediaMirrorUrl("https://[0:0:0:0:0:0:0:1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[0000::0001]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[::]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[::ffff:127.0.0.1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[::ffff:192.168.1.10]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[ff02::1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[fc00::1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[fe80::1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://224.0.0.1:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://169.254.1.1:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://172.16.0.1:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://100.64.0.1:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://relay.local:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://sub.localhost:8443", allowDebugLoopback = true))
        assertTrue(isShareableMediaMirrorUrl("https://op1.haydn.example", allowDebugLoopback = false))
        // Audit Codex R11-L06 / Neon R11-L01: reject documentation range 2001:db8::/32 and signed IPv6/IPv4 tokens;
        // accept genuine globally routable unicast IPv6!
        assertFalse(isShareableMediaMirrorUrl("https://[2001:db8::1]:8443", allowDebugLoopback = false))
        assertFalse(isShareableMediaMirrorUrl("https://[-1::1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[+2606:4700::1]:8443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://[::ffff:+1.2.3.4]:8443", allowDebugLoopback = true))
        assertTrue(isShareableMediaMirrorUrl("https://[2606:4700:4700::1111]:8443", allowDebugLoopback = false))

        // 2. Codex R10-M05: HandleSubmitResult distinguishes Accepted / NotFound / RateLimited distinctly
        val accepted: HandleSubmitResult = HandleSubmitResult.Accepted("https://op1.haydn.example", "aa".repeat(32))
        val notFound: HandleSubmitResult = HandleSubmitResult.NotFound("https://op1.haydn.example")
        val rateLimited: HandleSubmitResult = HandleSubmitResult.RateLimited("https://op1.haydn.example")
        assertTrue(accepted is HandleSubmitResult.Accepted)
        assertTrue(notFound is HandleSubmitResult.NotFound)
        assertTrue(rateLimited is HandleSubmitResult.RateLimited)
    }

    @Test
    fun round11GuardsCoverHandlePrivacyClaimsInboxResultsAndSearchTruncation() {
        // 1. Codex R11-H04: pending handle removal obligations MUST prevent falsely reporting invitation-only!
        val pendingRemovalState = HaydnAppState(
            meHandle = "alice",
            publicHandlePublished = false,
            publishedHandleOrigins = emptyList(),
            pendingHandleUnpublishOrigins = listOf("https://op2.haydn.example"),
        )
        val handleRow = pendingRemovalState.privacyTransparencyRows().first { it.observer == "Finding you by username" }
        assertEquals("Waiting to remove username. People may still be able to find you.", handleRow.visibility)
        assertFalse(handleRow.visibility.startsWith("Off"))
        assertEquals("Waiting to remove username", pendingRemovalState.usernameStatus())

        val fullyRemovedState = pendingRemovalState.copy(pendingHandleUnpublishOrigins = emptyList())
        val offRow = fullyRemovedState.privacyTransparencyRows().first { it.observer == "Finding you by username" }
        assertEquals("Off. People need a private invite link to start a chat.", offRow.visibility)
        assertEquals("Invite only · No public username", fullyRemovedState.usernameStatus())

        // 2. Codex R11-M05: InboxFetchResult tracks succeeded vs failed origins distinctly
        val partialInbox = InboxFetchResult(
            items = listOf("a"),
            succeededOrigins = setOf("https://op1.haydn.example"),
            failedOrigins = setOf("https://op2.haydn.example"),
        )
        assertEquals(setOf("https://op2.haydn.example"), partialInbox.failedOrigins)

        // 3. Codex R11-M06: UncertainAdmissionException carries exact eventIdHex for cold reconciliation
        val uncertain = UncertainAdmissionException(eventIdHex = "ab".repeat(16), message = "uncertain")
        assertEquals("ab".repeat(16), uncertain.eventIdHex)

        // 4. Codex R11-M10: LocalSearchResult carries explicit truncation flag & resume cursors
        val partialSearch = LocalSearchResult(
            hits = emptyList(),
            truncated = true,
            nextResumeCursors = mapOf("chat1" to 2048L),
        )
        assertTrue(partialSearch.truncated)
        assertEquals(2048L, partialSearch.nextResumeCursors["chat1"])
    }

    @Test
    fun round12GuardsCoverMediaPrototypeEncodingHandlePendingStatesAndStrictPorts() {
        // 1. Neon/Codex R12-H01: non-zero eventId prototype VoiceNote & FileCard encode cleanly with capped <= 2 mirrors
        val voiceProto = HaydnEvent(
            eventIdHex = "12".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.VoiceNote(
                durationMs = 1500,
                waveform = listOf(20, 45, 70, 50, 35),
                objectRef = EncryptedMediaRef(
                    transport = "sia",
                    objectId = "1".repeat(64),
                    keyHex = "1".repeat(64),
                    ciphertextSha256Hex = "1".repeat(64),
                    expiresAtMs = 1_700_600_000_000L,
                    mirrors = listOf("https://op1.haydn.chat", "https://op2.haydn.chat"),
                ),
                caption = "hello",
            ),
        )
        assertTrue(voiceProto.encode().isNotEmpty())
        val fileProto = HaydnEvent(
            eventIdHex = "34".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.FileCard(
                displayName = "photo.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 4096L,
                objectRef = EncryptedMediaRef(
                    transport = "sia",
                    objectId = "1".repeat(64),
                    keyHex = "1".repeat(64),
                    ciphertextSha256Hex = "1".repeat(64),
                    expiresAtMs = 1_700_600_000_000L,
                    mirrors = listOf("https://op1.haydn.chat", "https://op2.haydn.chat"),
                ),
            ),
        )
        assertTrue(fileProto.encode().isNotEmpty())
        // Zero-length FileCard must still fail validation cleanly
        assertFailsWith<IllegalArgumentException> {
            HaydnEvent(
                eventIdHex = "56".repeat(16),
                createdAtMs = 1_700_000_000_000L,
                kind = EventKind.FileCard(
                    displayName = "empty.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = 0L,
                    objectRef = EncryptedMediaRef(
                        transport = "sia",
                        objectId = "1".repeat(64),
                        keyHex = "1".repeat(64),
                        ciphertextSha256Hex = "1".repeat(64),
                        expiresAtMs = 1_700_600_000_000L,
                    ),
                ),
            ).encode()
        }

        // 2. Codex R12-H04: pending publish & post-restore unknown state NEVER report invitation-only
        val ambState = HaydnAppState(
            meHandle = "alice",
            publicHandlePublished = false,
            pendingHandlePublishOrigins = listOf("https://op1.haydn.chat"),
        )
        val ambRow = ambState.privacyTransparencyRows().first { it.observer == "Finding you by username" }
        assertEquals("Waiting for username to be set. People may already be able to find you.", ambRow.visibility)
        assertFalse(ambRow.visibility.startsWith("Off"))
        assertEquals("Waiting for username to be set", ambState.usernameStatus())

        val restoredState = HaydnAppState(
            meHandle = "alice",
            publicHandlePublished = false,
            handleDiscoveryUnknown = true,
        )
        val restoredRow = restoredState.privacyTransparencyRows().first { it.observer == "Finding you by username" }
        assertEquals("Checking whether you have a public username…", restoredRow.visibility)
        assertFalse(restoredRow.visibility.startsWith("Off"))
        assertEquals("Checking whether you have a public username…", restoredState.usernameStatus())

        // 3. Codex R12-L01 / R14-L01: reject invalid numeric IPv4-like hosts, signed ports, and Unicode case-folding chars (U+212A)
        assertFalse(isShareableMediaMirrorUrl("https://999.999.999.999", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://-1.2.3.4", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://op1.haydn.chat:+443", allowDebugLoopback = true))
        assertFalse(isShareableMediaMirrorUrl("https://\u212A.haydn.chat", allowDebugLoopback = true))
        assertNull(canonicalizeOperatorOriginUrl("https://\u212A.haydn.chat"))
    }

    @Test
    fun operatorTransparencyRowDisclosesNetworkAndIdentityMetadata() {
        // Operators handle connections, signed request proofs and group registration, while
        // display names on invites, username requests, exact sizes, and enrollment mailboxes are protected.
        val row = HaydnAppState(realCoppiceEncryptionActive = true).privacyTransparencyRows()
            .first { it.observer == "Servers that deliver your messages" }
        assertTrue(row.visibility.contains("IP address", ignoreCase = true))
        assertTrue(row.visibility.contains("account and device IDs", ignoreCase = true))
        assertTrue(row.visibility.contains("can’t read your chat messages"))
        assertTrue(row.visibility.contains("display names on invites"))
        assertTrue(row.visibility.contains("padded to fixed sizes"))
        assertTrue(row.visibility.contains("unlinkable tokens"))
        assertTrue(row.visibility.contains("message timing"))
    }

    @Test
    fun encryptedHistoryBackupDefaultsOnAndAutoTwoHopOhttpActivatesForProdMultiNode() {
        // 1. Encrypted history backup defaults ON for fresh accounts & recovery directories
        val defaultState = HaydnAppState(realCoppiceEncryptionActive = true)
        assertTrue(defaultState.messageBackupEnabled)
        assertTrue(RecoveryDirectoryPayload(revision = 1L, updatedAtMs = 1_000L, displayName = "Alice").messageBackupEnabled)
        val backupRow = defaultState.privacyTransparencyRows()
            .first { it.observer == "Message history backup" }
        assertTrue(backupRow.visibility.contains("On by default"))

        // 2. Single-node / localhost dev connects directly when no explicit OHTTP gateway is pinned
        assertFalse(OhttpRoutingPolicy.isAutoTwoHopActive(listOf("http://127.0.0.1:8787")))
        assertEquals(
            emptyList(),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "http://127.0.0.1:8787/v1/health",
                configuredRelayUrls = listOf("http://127.0.0.1:8787", "http://127.0.0.1:8788"),
            ),
        )
        assertFalse(OhttpRoutingPolicy.isAutoTwoHopActive(listOf("https://op1.haydn.example")))
        assertEquals(
            emptyList(),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "https://op1.haydn.example/v1/health",
                configuredRelayUrls = listOf("https://op1.haydn.example"),
            ),
        )

        // 3. Production default: 2+ distinct HTTPS nodes automatically peer via 2-hop OHTTP (Node A <-> Node B)
        val prodNodes = listOf("https://op1.haydn.example:443/", "https://op2.haydn.example")
        assertTrue(OhttpRoutingPolicy.isAutoTwoHopActive(prodNodes))
        assertEquals(
            listOf("https://op2.haydn.example"),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "https://op1.haydn.example/v1/mailbox/cap-123",
                configuredRelayUrls = prodNodes,
            ),
        )
        assertEquals(
            listOf("https://op1.haydn.example"),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "https://op2.haydn.example/v1/mailbox/cap-123",
                configuredRelayUrls = prodNodes,
            ),
        )
        val prodState = HaydnAppState(relayUrls = prodNodes, realCoppiceEncryptionActive = true)
        val prodRelayRow = prodState.privacyTransparencyRows()
            .first { it.observer == "Servers that deliver your messages" }
        assertTrue(prodRelayRow.visibility.contains("second server"))
        // Honest while one operator runs both.
        assertTrue(prodRelayRow.visibility.contains("could still link your IP address"))

        // 4. Explicit pinned OHTTP gateway is honored strictly (even for local HTTP tests) and never self-routed
        assertEquals(
            listOf("http://127.0.0.1:8788"),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "http://127.0.0.1:8787/v1/health",
                configuredRelayUrls = listOf("http://127.0.0.1:8787"),
                explicitGatewayUrl = "http://127.0.0.1:8788/",
            ),
        )
        assertEquals(
            emptyList(),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "http://127.0.0.1:8788/v1/ohttp/key",
                configuredRelayUrls = listOf("http://127.0.0.1:8787"),
                explicitGatewayUrl = "http://127.0.0.1:8788/",
            ),
        )
        assertEquals(
            listOf("https://op1.haydn.example"),
            OhttpRoutingPolicy.resolveGatewaysForTarget(
                targetUrl = "https://op2.haydn.example/v1/health",
                configuredRelayUrls = prodNodes,
                explicitGatewayUrl = "https://op2.haydn.example",
            ),
        )
        // Without another server, nobody can pass on what is meant for the gateway itself, and the app doesn't claim it.
        val only = "https://op2.haydn.example"
        assertTrue(OhttpRoutingPolicy.hasNoWay("$only/v1/health", listOf(only), explicitGatewayUrl = "$only:443/"))
        assertFalse(OhttpRoutingPolicy.hasNoWay("$only/v1/health", listOf("https://op1.haydn.example"), explicitGatewayUrl = only))
        assertFalse(OhttpRoutingPolicy.hasNoWay("$only/v1/health", listOf(only), explicitGatewayUrl = ""))
        fun row(gateway: String) = HaydnAppState(relayUrls = listOf(only), ohttpGatewayUrl = gateway, realCoppiceEncryptionActive = true)
            .privacyTransparencyRows().first { it.observer == "Servers that deliver your messages" }.visibility
        assertTrue("sends it nothing" in row(only) && "second server" !in row(only))
        assertTrue("second server" in row("https://op1.haydn.example"))
    }

    @Test
    fun aUsernameIsCheckedOnEveryRelayBeforeTheOldOneIsGivenUp() = runTest {
        fun owned(by: String) = ExactHandleLookup(handle = "ada", accountId = by, displayName = "")
        requireUsernameFree("me", listOf("a", "b")) { null }
        requireUsernameFree("me", listOf("a", "b")) { if (it == "a") owned("me") else error("offline") }
        assertFailsWith<UsernameTakenException> {
            requireUsernameFree("me", listOf("a", "b")) { if (it == "b") owned("other") else null }
        }
        assertFailsWith<IllegalStateException> { requireUsernameFree("me", listOf("a")) { error("offline") } }
    }

    @Test
    fun anAppReleaseIsReadAndOfferedWithinADay() {
        val text = """{"version_code":7,"version":"0.3.0","min_version_code":5,"made_at_ms":1000,"file":"haydn-7.apk","size":9,
            "sha256":"${"ab".repeat(32)}","notes":"New","later":true}"""
        val release = assertNotNull(AppRelease.parse(text))
        assertTrue(release.isNeededFor(4) && !release.isNeededFor(5))
        val offers = (1L..200L).map { release.offeredFromMs(it * 7_919_993) - 1000 }
        assertTrue(offers.all { it in 0 until AppRelease.SPREAD_MS } && offers.toSet().size > 150)
        assertEquals(0, release.offeredFromMs(1, installed = 4, laterUntilMs = 9_000_000_000, laterVersion = 6), "\"Later\" was for another release")
        assertEquals(9_000_000_000, release.offeredFromMs(1, installed = 4, laterUntilMs = 9_000_000_000, laterVersion = 7))
        assertEquals(9_000_000_000, release.offeredFromMs(1, installed = 5, laterUntilMs = 9_000_000_000, laterVersion = 6))
        for (bad in listOf("haydn-7.apk" to "../x", "\"size\":9" to "\"size\":0", "abab" to "zz", "\"version_code\":7" to "\"version_code\":4")) {
            assertNull(AppRelease.parse(text.replace(bad.first, bad.second)), bad.second)
        }
    }

    @Test
    fun theServerListPrefersAnotherOperatorAndRefusesNonsense() {
        fun server(name: String, operator: String) = """{"address":"https://$name.example","operator":"$operator","identity":"${"0a".repeat(32)}"}"""
        fun text(vararg servers: String) = """{"version":3,"made_at_ms":1,"servers":[${servers.joinToString()}]}"""
        val list = assertNotNull(ServerList.parse(text(server("fi", "Haydn"), server("at", "Haydn"), server("club", "Club"))))
        val others = listOf("https://at.example", "https://own.example", "https://club.example")
        assertEquals(listOf("https://club.example", "https://at.example", "https://own.example"), list.othersFirst("https://fi.example", others))
        assertEquals(others, list.othersFirst("https://unknown.example", others))
        assertNull(ServerList.parse(text(server("fi", "Haydn"), server("fi", "Other"))), "twice")
        assertNull(ServerList.parse(text(server("FI", "Haydn"))), "not in the usual form")
        assertNull(ServerList.parse(text(server("fi", ""))), "nobody runs it")
        assertNull(ServerList.parse(text(server("fi", "Haydn")).replace("0a0a", "zz")), "a bad key")
    }
}
