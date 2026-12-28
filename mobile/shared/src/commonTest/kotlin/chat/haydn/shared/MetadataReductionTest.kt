package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetadataReductionTest {

    @Test
    fun x25519MatchesRfc7748TestVectors() {
        // RFC 7748 Section 6.1 test vector #1
        val scalar1 = "a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4".hexToBytes()
        val u1 = "e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c".hexToBytes()
        val expected1 = "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"
        assertEquals(expected1, X25519.scalarMult(scalar1, u1).toHexLower())

        // RFC 7748 Section 6.1 Diffie-Hellman key agreement
        val alicePriv = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a".hexToBytes()
        val alicePubExpected = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        val bobPriv = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb".hexToBytes()
        val bobPubExpected = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        val sharedExpected = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"

        val alicePub = X25519.publicFromPrivate(alicePriv)
        val bobPub = X25519.publicFromPrivate(bobPriv)
        assertEquals(alicePubExpected, alicePub.toHexLower())
        assertEquals(bobPubExpected, bobPub.toHexLower())
        assertEquals(sharedExpected, X25519.scalarMult(alicePriv, bobPub).toHexLower())
        assertEquals(sharedExpected, X25519.scalarMult(bobPriv, alicePub).toHexLower())
    }

    @Test
    fun sealedUsernameRequestHidesPlaintextAndEnforcesFixedSizeAndAad() {
        val recipPriv = X25519.generatePrivateKey()
        val recipPub = X25519.publicFromPrivate(recipPriv)
        val privHex = recipPriv.toHexLower()
        val pubHex = recipPub.toHexLower()
        val aad = "haydn.handle_req.v1|alice|acct_target|acct_sender|req_id"

        val shortSealed = SealedIntroCrypto.sealUsernameRequest(pubHex, aad, "Bo", "Hi")
        val longSealed = SealedIntroCrypto.sealUsernameRequest(
            pubHex,
            aad,
            "Maximilian Alexander",
            "Hey Alice! Let's meet at the studio around 18:30 with the new drafts.",
        )

        // Zero plaintext leakage on wire
        assertFalse(shortSealed.contains("Bo"))
        assertFalse(longSealed.contains("Maximilian"))
        assertFalse(longSealed.contains("studio"))
        // Fixed padded ciphertext length regardless of message length!
        assertEquals(shortSealed.length, longSealed.length)

        val opened = SealedIntroCrypto.openUsernameRequest(privHex, pubHex, aad, longSealed)
        assertEquals("Maximilian Alexander", opened.displayName)
        assertTrue(opened.introText.contains("studio"))

        // Wrong AAD fails closed
        assertFailsWith<Throwable> {
            SealedIntroCrypto.openUsernameRequest(privHex, pubHex, "$aad-tampered", longSealed)
        }
    }

    @Test
    fun haydnEventFixedBucketPaddingAndLegacyDecode() {
        val shortEv = HaydnEvent(
            eventIdHex = "11".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.Text("hi"),
        )
        val medEv = HaydnEvent(
            eventIdHex = "22".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.Text("A".repeat(300)),
        )
        val largeEv = HaydnEvent(
            eventIdHex = "33".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.Text("B".repeat(1200)),
        )

        val encShort = shortEv.encode()
        val encMed = medEv.encode()
        val encLarge = largeEv.encode()

        assertEquals(512, encShort.size)
        assertEquals(512, encMed.size)
        assertEquals(2048, encLarge.size)
        assertEquals(shortEv, HaydnEvent.decode(encShort))
        assertEquals(medEv, HaydnEvent.decode(encMed))
        assertEquals(largeEv, HaydnEvent.decode(encLarge))

        // Tampered non-zero padding byte rejected strictly
        val badPad = encShort.copyOf()
        badPad[badPad.lastIndex] = 0x42
        assertFailsWith<IllegalArgumentException> { HaydnEvent.decode(badPad) }

        // Legacy raw unpadded JSON still decodes cleanly
        val legacyJson = """{"version":1,"event_id":"${"11".repeat(16)}","created_at_ms":1700000000000,"kind":{"type":"text","body":"legacy"}}"""
        val decodedLegacy = HaydnEvent.decode(legacyJson.encodeToByteArray())
        assertEquals("legacy", (decodedLegacy.kind as EventKind.Text).body)
    }

    @Test
    fun mediaBlobCoarsePaddingAndLegacyPassthrough() {
        val small = ByteArray(1234) { (it % 251).toByte() }
        val med = ByteArray(90_000) { (it % 199).toByte() }
        val paddedSmall = MediaBlobPadding.pad(small)
        val paddedMed = MediaBlobPadding.pad(med)
        assertEquals(64 * 1024, paddedSmall.size)
        assertEquals(256 * 1024, paddedMed.size)
        assertContentEquals(small, MediaBlobPadding.unpad(paddedSmall))
        assertContentEquals(med, MediaBlobPadding.unpad(paddedMed))
        // Legacy unpadded blob passes through unchanged
        assertContentEquals(small, MediaBlobPadding.unpad(small))
        // An old file that only looks like it.
        val looksPadded = "HMB1".encodeToByteArray() + byteArrayOf(0, 0, 0, 1, 65, 0, 0, 0)
        assertContentEquals(looksPadded, MediaBlobPadding.unpad(looksPadded))
        // Also one that looks as if it were padded.
        for (next in listOf("", "abc", "\u0000\u0000\u0000\u0002hi and more", "\u007f\u007f\u007f\u007f and more", "\u0000\u0000\u0000\u0063 too short")) {
            val file = "HMB1$next".encodeToByteArray()
            assertContentEquals(file, MediaBlobPadding.unpad(file))
            assertContentEquals(file, MediaBlobPadding.unpad(MediaBlobPadding.pad(file)))
        }
    }

    @Test
    fun inviteFragmentNameAndSealedIntroV2Roundtrip() {
        val encoded = SealedIntroCrypto.encodeFragmentName("Clara S. 🎵")
        assertEquals("Clara S. 🎵", SealedIntroCrypto.decodeFragmentName(encoded))

        val v2 = SealedIntroCrypto.encodeInviteIntroV2("Clara", "Hey! Let's chat.")
        val (name, text) = SealedIntroCrypto.decodeInviteIntro(v2, fallbackDisplayName = "")
        assertEquals("Clara", name)
        assertEquals("Hey! Let's chat.", text)

        // Legacy plain intro falls back cleanly
        val (legName, legText) = SealedIntroCrypto.decodeInviteIntro("Hello legacy", fallbackDisplayName = "Bob")
        assertEquals("Bob", legName)
        assertEquals("Hello legacy", legText)
    }

    @Test
    fun relayAttestationVerifierEnforcesHonestTeeAndPinMatching() {
        val pcr0 = "ab".repeat(48)
        val unattested = RelayAttestationReport(
            mode = "software_unattested",
            binarySha256 = "11".repeat(32),
        )
        assertEquals(
            RelayAttestationStatus.UNATTESTED_SOFTWARE,
            RelayAttestationVerifier.evaluate(unattested, emptyList()).first,
        )
        // Pinned measurements + unattested relay -> PIN_MISMATCH (fail closed!)
        assertEquals(
            RelayAttestationStatus.PIN_MISMATCH,
            RelayAttestationVerifier.evaluate(unattested, listOf(pcr0)).first,
        )

        val nitro = RelayAttestationReport(
            mode = "aws_nitro_enclave",
            binarySha256 = "22".repeat(32),
            pcr0Hex = pcr0,
            quoteB64 = "AQIDBA==",
        )
        // Unpinned TEE quote stays UNATTESTED_SOFTWARE until pinned!
        assertEquals(
            RelayAttestationStatus.UNATTESTED_SOFTWARE,
            RelayAttestationVerifier.evaluate(nitro, emptyList()).first,
        )
        // A matching pin proves nothing: any server can report it.
        assertEquals(
            RelayAttestationStatus.UNATTESTED_SOFTWARE,
            RelayAttestationVerifier.evaluate(nitro, listOf(pcr0)).first,
        )
        // Wrong pin -> PIN_MISMATCH!
        assertEquals(
            RelayAttestationStatus.PIN_MISMATCH,
            RelayAttestationVerifier.evaluate(nitro, listOf("cd".repeat(48))).first,
        )

        // SOCKS5 address parser
        assertEquals("127.0.0.1" to 9050, RelayAttestationVerifier.parseSocks5Address("127.0.0.1:9050"))
        assertEquals("127.0.0.1" to 9050, RelayAttestationVerifier.parseSocks5Address("socks5h://127.0.0.1:9050"))
        assertEquals(null, RelayAttestationVerifier.parseSocks5Address("invalid"))
    }

    @Test
    fun groupCallsEnforceAudioOnlyAndSmallGroupsBoundRosterToEight() {
        val sm = CallStateMachine()
        val turn = TurnCredentials(listOf("turn:127.0.0.1:3478"), "u", "p", 600)
        // Outgoing video call in a group MUST fail!
        assertTrue(
            sm.startOutgoingMultiTurn(
                callIdHex = "aa".repeat(16),
                conversationId = "bb".repeat(32),
                peerName = "Band",
                video = true,
                hideIpFromContacts = true,
                turnServers = listOf(turn),
                isGroupCall = true,
                groupParticipants = listOf("Alice", "Bob", "Carol"),
            ).isFailure,
        )
        // A group call starts with sound only, and the camera goes on when the user says so
        val started = sm.startOutgoingMultiTurn(
            callIdHex = "aa".repeat(16),
            conversationId = "bb".repeat(32),
            peerName = "Band",
            video = false,
            hideIpFromContacts = true,
            turnServers = listOf(turn),
            isGroupCall = true,
            groupParticipants = listOf("Alice", "Bob", "Carol"),
        ).getOrThrow()
        assertTrue(started.isGroupCall)
        assertFalse(started.videoEnabled)
        assertTrue(sm.toggleVideo().videoEnabled)
        assertFalse(sm.toggleVideo().videoEnabled)
        // Four cameras at most, the own one included
        val call = "aa".repeat(16)
        fun camera(account: String, on: Boolean) = sm.onCamera(call, CallCamera(account, account.uppercase()), on)
        for (account in listOf("b", "c", "d")) camera(account, true)
        assertEquals(listOf("b", "c", "d"), camera("b", true).cameras.map { it.account })
        assertTrue(sm.toggleVideo().videoEnabled)
        // Two took the last place at once: both see four others or three others and themselves, and only one gives way
        assertEquals(4, camera("e", true).cameras.size)
        assertTrue(sm.losesPlaceTo("e", me = "f", justTurnedOn = true))
        assertFalse(sm.losesPlaceTo("e", me = "a", justTurnedOn = true))
        assertFalse(sm.losesPlaceTo("e", me = "f", justTurnedOn = false))
        assertFalse(sm.toggleVideo().videoEnabled)
        assertFalse(sm.toggleVideo().videoEnabled)
        assertEquals(listOf("b", "c", "d"), camera("e", false).cameras.map { it.account })
        assertTrue(sm.toggleVideo().videoEnabled)
        assertEquals(3, sm.onCamera("cc".repeat(16), CallCamera("e", "E"), true).cameras.size)
        sm.resetToIdle()

        // Incoming group offer with malicious video=true is downgraded to audio-only!
        val inc = sm.onIncomingOffer(
            callIdHex = "cc".repeat(16),
            conversationId = "bb".repeat(32),
            peerName = "Band",
            video = true,
            peerRequestsRelayOnly = true,
            localHideIp = true,
            sdp = "v=0",
            isGroupCall = true,
        )!!
        assertFalse(inc.videoEnabled)
        assertFalse(sm.acceptIncomingMultiTurn(withVideo = true, turnServers = listOf(turn)).getOrThrow().videoEnabled)

        // GroupSync event validation: <= 8 members allowed, 9 members rejected
        val okGroup = HaydnEvent(
            eventIdHex = "12".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.GroupSync(
                groupId = "ab".repeat(32),
                action = "create",
                title = "Studio",
                ownerAccount = "01".repeat(32),
                memberAccounts = (1..8).map { it.toString().padStart(2, '0').repeat(32) },
                memberNames = (1..8).map { "User $it" },
            ),
        )
        assertEquals(okGroup, HaydnEvent.decode(okGroup.encode()))

        val tooBig = HaydnEvent(
            eventIdHex = "13".repeat(16),
            createdAtMs = 1_700_000_000_000L,
            kind = EventKind.GroupSync(
                groupId = "ab".repeat(32),
                action = "create",
                title = "Too Big",
                ownerAccount = "01".repeat(32),
                memberAccounts = (1..9).map { it.toString().padStart(2, '0').repeat(32) },
            ),
        )
        assertFailsWith<IllegalArgumentException> { tooBig.encode() }
    }

    @Test
    fun seedFreeDevicePairingLinkAndEncryptedChannelRoundtrip() {
        val sid = "aa".repeat(16)
        val key = "bb".repeat(32)
        val acct = "cc".repeat(32)
        val link = DevicePairingCrypto.buildPairingLink(sid, key, acct, "https://op1.haydn.example")
        assertTrue(link.startsWith("haydn://link/$sid"))
        assertTrue(link.contains("#k=$key&a=$acct"))

        val parsed = DevicePairingCrypto.parsePairingLink(link)
        assertEquals(sid, parsed.sessionIdHex)
        assertEquals(key, parsed.pairingKeyHex)
        assertEquals(acct, parsed.accountIdHex)
        assertEquals("https://op1.haydn.example", parsed.relayOriginUrl)

        val req = CompanionLinkRequest(
            deviceLabel = "Firefox on Laptop",
            deviceIdHex = "dd".repeat(32),
            authorizedDeviceJson = """{"device":"${"dd".repeat(32)}","public_key":"${"ee".repeat(32)}"}""",
        )
        val ctReq = DevicePairingCrypto.encryptRequest(key, sid, acct, req)
        val decReq = DevicePairingCrypto.decryptRequest(key, sid, acct, ctReq)
        assertEquals("Firefox on Laptop", decReq.deviceLabel)
        assertEquals("dd".repeat(32), decReq.deviceIdHex)

        // Wrong session/account AAD must fail closed!
        assertFailsWith<Throwable> {
            DevicePairingCrypto.decryptRequest(key, sid, "ff".repeat(32), ctReq)
        }

        val reply = CompanionLinkReply(
            status = "authorized",
            accountIdHex = acct,
            statementJson = """{"revision":2}""",
        )
        val ctReply = DevicePairingCrypto.encryptReply(key, sid, acct, reply)
        val decReply = DevicePairingCrypto.decryptReply(key, sid, acct, ctReply)
        assertEquals("authorized", decReply.status)
        assertEquals(acct, decReply.accountIdHex)
    }
}
