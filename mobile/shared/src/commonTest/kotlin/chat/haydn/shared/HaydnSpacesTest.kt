package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HaydnSpacesTest {
    @Test
    fun aLocalSendCannotSkipUnfetchedChannelEvents() {
        val space = BetaSpace(SpaceManifestInfo("sp-test", "Test"), seenSeqByChannel = mapOf("general" to 10L))
        assertEquals(11L, space.cursorAfterSend("general", 11L))
        assertEquals(10L, space.cursorAfterSend("general", 12L))
        assertEquals(10L, space.cursorAfterSend("general", 9L))
        assertEquals(0L, space.cursorAfterSend("new", 12L))
    }

    @Test
    fun twoMembersNeverHaveTheSameHash() {
        val alice = SpaceMemberInfo(accountIdHex = "aa".repeat(16), displayName = "Alice|admin", roleIds = emptyList(), joinedAtMs = 1000L)
        val other = alice.copy(displayName = "Alice", roleIds = listOf("admin"))
        assertFalse(memberLeafHash(alice).contentEquals(memberLeafHash(other)))
        assertFalse(memberLeafHash(alice).contentEquals(memberLeafHash(alice.copy(banned = true))))
    }

    @Test
    fun onlySafeHubAddressesAreUsedAndInOrder() {
        // Audit C-05: orderedCandidateHubs rejects cleartext non-loopback HTTP, paths, credentials, and SSRF hosts!
        val ordered = SpaceHubFailoverPolicy.orderedCandidateHubs(
            manifestHubs = listOf(
                "https://fi.haydn.chat/",
                "http://evil.example:8080",
                "http://169.254.169.254",
                "https://evil.example/path",
                "https://user:pass@evil.example",
                "https://at.haydn.chat",
                "https://pl.haydn.chat",
            ),
            fallbackHubs = listOf("https://at.haydn.chat", "http://127.0.0.1:8788"),
        )
        assertEquals(
            listOf("https://fi.haydn.chat", "https://at.haydn.chat", "https://pl.haydn.chat", "http://127.0.0.1:8788"),
            ordered,
        )
    }

    @Test
    fun spaceInviteLinkBuildsParsesAndRejectsMalformedInputs() {
        val link = SpaceInviteLink.build(
            spaceId = "sp-0123456789abcdef",
            inviteCode = "a1b2c3d4e5f60718293a4b5c",
            hubUrl = "http://127.0.0.1:8788/",
        )
        assertEquals(
            "haydn://space/sp-0123456789abcdef?code=a1b2c3d4e5f60718293a4b5c&hub=http%3A%2F%2F127.0.0.1%3A8788",
            link,
        )
        val parsed = SpaceInviteLink.parse(link)
        assertEquals(
            ParsedSpaceInvite(
                spaceId = "sp-0123456789abcdef",
                inviteCode = "a1b2c3d4e5f60718293a4b5c",
                hubUrl = "http://127.0.0.1:8788",
            ),
            parsed,
        )

        val hubs = listOf("https://a.example", "https://b.example", "https://c.example", "https://d.example")
        val withBackups = SpaceInviteLink.build("sp-1", "a1b2c3d4e5f60718", hubs[0], hubs)
        assertEquals("haydn://space/sp-1?code=a1b2c3d4e5f60718&hub=https%3A%2F%2Fa.example&hub2=https%3A%2F%2Fb.example&hub3=https%3A%2F%2Fc.example", withBackups)
        assertEquals(ParsedSpaceInvite("sp-1", "a1b2c3d4e5f60718", hubs[0], hubs.subList(1, 3)), SpaceInviteLink.parse(withBackups))

        for (text in listOf("Join us ($withBackups).", "Here it is: $withBackups!", "“$withBackups”, see you")) {
            assertEquals(SpaceInviteLink.parse(withBackups), SpaceInviteLink.parse(text), text)
        }

        // Reject short/non-hex invite code, bad scheme, traversal space ID, and invalid hub scheme.
        assertEquals(null, SpaceInviteLink.parse("https://evil.example/other/sp-1?code=a1b2c3d4e5f60718"))
        assertEquals(null, SpaceInviteLink.parse("haydn://space/../etc?code=a1b2c3d4e5f60718"))
        assertEquals(null, SpaceInviteLink.parse("haydn://space/sp-1?code=short"))
        assertEquals(null, SpaceInviteLink.parse("haydn://space/sp-1?code=a1b2c3d4e5f60718&hub=javascript%3Aalert(1)"))
    }

    @Test
    fun spaceWsFrameCodecMasksClientPayloadAndEnforcesBounds() {
        val payload = "{\"op\":\"park\"}".encodeToByteArray()
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val frame = SpaceWsFrameCodec.encodeMaskedClientFrame(SpaceWsFrameCodec.OPCODE_TEXT, payload, mask)
        assertEquals(0x81.toByte(), frame[0])
        assertEquals((0x80 or payload.size).toByte(), frame[1])
        // Unmask payload and verify exact round-trip.
        val unmasked = ByteArray(payload.size) { i ->
            (frame[6 + i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        assertEquals("{\"op\":\"park\"}", unmasked.decodeToString())

        // Extended 16-bit length encoding (>125 bytes).
        val medium = ByteArray(300) { (it and 0xFF).toByte() }
        val medFrame = SpaceWsFrameCodec.encodeMaskedClientFrame(SpaceWsFrameCodec.OPCODE_TEXT, medium, mask)
        assertEquals((0x80 or 126).toByte(), medFrame[1])
        assertEquals(1.toByte(), medFrame[2]) // 300 >> 8
        assertEquals(44.toByte(), medFrame[3]) // 300 & 0xFF
        assertEquals(2 + 2 + 4 + 300, medFrame.size)
    }

    @Test
    fun spaceManifestAnchorDigestIsDeterministicAndRejectsTampering() {
        val founderHex = "aa".repeat(32)
        val admin2Hex = "bb".repeat(32)
        val m1 = SpaceManifestInfo(
            spaceId = "sp-anchor-1",
            name = "Guild",
            inviteCode = "secret-invite-a",
            manifestRevision = 3L,
            previousManifestHash = "11".repeat(32),
            founderAccountHex = founderHex,
            adminAccounts = listOf(admin2Hex, founderHex),
            approvalThreshold = 1,
            activeHubs = listOf("https://pl.haydn.chat", "https://fi.haydn.chat"),
            membershipRootHex = "22".repeat(32),
            revocationRootHex = "33".repeat(32),
            memberCount = 42L,
        )
        // Reordering admins or rotating private inviteCode MUST produce the exact same public anchor digest.
        val m2 = m1.copy(
            inviteCode = "secret-invite-b",
            adminAccounts = listOf(founderHex, admin2Hex),
        )
        val digest = SpaceManifestVerifier.anchorDigestHex(m1)
        assertEquals("833e743dfb659182dec9ed8acfd326db0da7e6002778a71a8e00cdbe4716f223", digest)
        assertEquals(digest, SpaceManifestVerifier.anchorDigestHex(m2))
        // `model.rs` of the hub has the same Space with the same digest. A hub refuses an anchor with another one.
        val full = m1.copy(
            roles = listOf(SpaceRoleInfo("mod", "Moderator", 7L, 2), SpaceRoleInfo("everyone", "Everyone", 3L)),
            channels = listOf(
                SpaceChannelInfo(
                    "vault", "Vault", "Only us", privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT,
                    minReadPerm = 4L, minSendPerm = 8L, coppiceGroupIdHex = "44".repeat(32),
                ),
                SpaceChannelInfo("stage", "Stage", "", SpaceChannelKind.AUDIO_STAGE, SpaceChannelPrivacyTier.MEMBERS_ONLY, slowModeSecs = 30),
            ),
        )
        assertEquals("75ba09f5aa7fb28fbac70162213bb5eed519890c25927d65ea03c79d763e0ac5", SpaceManifestVerifier.anchorDigestHex(full))
        val sorted = full.copy(
            channels = listOf(full.channels[0].copy(position = 2), full.channels[1].copy(category = "Évènements")), icon = "55".repeat(32),
        )
        assertEquals("fa78a26a99608170bd850f3730d1726d79247cd1d4d27e8ea37ea664006288a8", SpaceManifestVerifier.anchorDigestHex(sorted))
        val limited = sorted.copy(channels = listOf(sorted.channels[0], sorted.channels[1].copy(onlyRoles = listOf("everyone", "mod"))))
        assertEquals("6f34720fe759cc2c8c27ec3700ed1cfb1edb274939b2fd472673e3c3ee30252f", SpaceManifestVerifier.anchorDigestHex(limited))
        val kept = limited.copy(channels = listOf(limited.channels[0].copy(keepFilesDays = 7), limited.channels[1].copy(keepFilesDays = FILES_FOREVER)))
        assertEquals("0d48b1040631e040fa553fbf341e5cfef8b390826ca5e112467d4f0d244ec69a", SpaceManifestVerifier.anchorDigestHex(kept))
        val shorter = kept.copy(
            channels = listOf(kept.channels[0].copy(keepFilesFromMs = 1_800_000_000_000, keepFilesBefore = FILES_FOREVER), kept.channels[1]), newMembersWaitHours = 24,
        )
        assertEquals("534ffff796f8492db8742e85ab1883c427b82a3d321781160e5b774fe09b29bc", SpaceManifestVerifier.anchorDigestHex(shorter))
        assertEquals(listOf(FILES_FOREVER, 7), listOf(1_799_999_999_999, 1_800_000_000_000).map { shorter.channels[0].keptDays(it) })
        assertEquals(listOf(true, true, false, false), listOf(30 to 7, FILES_FOREVER to 0, 0 to FILES_FOREVER, 365 to 0).map { (from, to) -> isShorterForFiles(from, to) })

        // Reordering activeHubs MUST change the digest (preserves failover priority order)!
        val reorderedHubs = m1.copy(activeHubs = listOf("https://fi.haydn.chat", "https://pl.haydn.chat"))
        assertFalse(digest == SpaceManifestVerifier.anchorDigestHex(reorderedHubs))

        // Changing channel privacyTier or adding roles MUST change the digest!
        val withVault = m1.copy(
            channels = listOf(
                SpaceChannelInfo("vault", "vault", privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT),
            ),
        )
        assertFalse(digest == SpaceManifestVerifier.anchorDigestHex(withVault))

        val topicHex = SpaceManifestVerifier.deriveQuilTopicHex(m1.spaceId)
        assertEquals("1079f889f8d525cf89bcf2a7cf5f21eaac3845f08e0ffb7c727378d333a36957", topicHex)
        val validProofB64 = "A".repeat(96) // 72 decoded bytes (>= 64 byte floor)

        val validAnchor = SpaceManifestAnchorInfo(
            spaceId = m1.spaceId,
            manifestRevision = m1.manifestRevision,
            anchorDigestHex = digest,
            previousManifestHash = m1.previousManifestHash,
            membershipRootHex = m1.membershipRootHex,
            revocationRootHex = m1.revocationRootHex,
            activeHubs = m1.activeHubs,
            quilTopicHex = topicHex,
            quilBloomFilterHex = "010203",
            signerAccountHex = founderHex,
            proofBase64 = validProofB64,
        )
        assertTrue(SpaceManifestVerifier.verifyAnchor(validAnchor, m1))
        // Every tamper vector MUST fail closed!
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor, m1.copy(manifestRevision = 4L)))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor, m1.copy(membershipRootHex = "ff".repeat(32))))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor.copy(signerAccountHex = "cc".repeat(32)), m1))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor.copy(previousManifestHash = "99".repeat(32)), m1))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor.copy(activeHubs = reorderedHubs.activeHubs), m1))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor.copy(quilTopicHex = "00".repeat(32)), m1))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor.copy(quilBloomFilterHex = "zzzzzz"), m1))
        assertFalse(SpaceManifestVerifier.verifyAnchor(validAnchor.copy(proofBase64 = "ZmFrZQ=="), m1))
    }

    @Test
    fun vaultsWithLongNamesFitIntoAnInvitation() {
        for (name in listOf("a".repeat(45), "a".repeat(64), "名".repeat(21))) for (channel in listOf("c".repeat(20), "d".repeat(48))) {
            val title = SpaceVaultBindingPolicy.vaultTitle(name, channel)
            assertTrue(title.encodeToByteArray().size <= 64)
            assertEquals(title, DisplayNamePolicy.clean(title), "a group keeps it as it is")
        }
    }

    @Test
    fun aVaultsGroupBelongsToThatVaultWhateverItIsCalled() {
        fun group(id: String, title: String) =
            BetaConversation(id = id, coppiceGroupIdHex = id, title = title, peerAccountIdHex = "", isGroup = true, isLocalCoppiceBacked = true)
        fun space(id: String, name: String, used: Map<String, String> = emptyMap()) = BetaSpace(
            SpaceManifestInfo("s", "Team", founderAccountHex = "aa",
                channels = listOf(SpaceChannelInfo(id, name, privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT))),
            vaultConversationIdByChannel = used,
        )
        val title = SpaceVaultBindingPolicy.vaultTitle("Team", "planning")
        val old = group("g1", title)
        val new = group("g2", title)
        val names = mapOf("g1" to SpaceVaultBindingPolicy.vaultId("s", "one"), "g2" to SpaceVaultBindingPolicy.vaultId("s", "two"))
        fun offers(space: BetaSpace, groups: List<BetaConversation>, names: Map<String, String>) =
            SpaceVaultBindingPolicy.withOffers(listOf(space), groups, groups.associate { it.id to "aa" }, names).single().offeredVaultByChannel

        assertEquals(mapOf("one" to "g1"), offers(space("one", "projects"), listOf(old), names), "renamed before the group arrived")

        // Deleted, and made again with other people.
        val again = space("two", "planning", used = mapOf("one" to "g1"))
        assertTrue(offers(again, listOf(old), names).isEmpty())
        assertTrue(offers(space("two", "planning"), listOf(new), emptyMap()).isEmpty(), "the title alone says nothing")
        assertEquals(mapOf("two" to "g2"), offers(again, listOf(old, new), names))
        assertTrue(offers(space("two", "planning"), listOf(old), names).isEmpty(), "nobody agreed to use the first one")
    }

    @Test
    fun spaceVaultAutoBindingAcceptsAuthorizedManagerAndFailsClosedOtherwise() {
        val founderHex = "aa".repeat(32)
        val adminHex = "bb".repeat(32)
        val memberHex = "cc".repeat(32)
        val manifest = SpaceManifestInfo(
            spaceId = "sp-vault-test",
            name = "Phase 7 Live Test",
            founderAccountHex = founderHex,
            adminAccounts = listOf(founderHex, adminHex),
            channels = listOf(
                SpaceChannelInfo(
                    channelId = "core-vault",
                    name = "core-vault",
                    privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT,
                ),
            ),
        )
        val space = BetaSpace(manifest = manifest)
        val title = SpaceVaultBindingPolicy.vaultTitle(manifest.name, "core-vault")
        val names = listOf("founder", "member", "archived", "admin").associate { "grp-$it" to SpaceVaultBindingPolicy.vaultId("sp-vault-test", "core-vault") }
        val founderGroup = BetaConversation(
            id = "grp-founder",
            coppiceGroupIdHex = "grp-founder",
            title = title,
            peerAccountIdHex = "",
            isGroup = true,
            isLocalCoppiceBacked = true,
        )
        val memberSpoof = founderGroup.copy(id = "grp-member", coppiceGroupIdHex = "grp-member")
        val archivedGroup = founderGroup.copy(id = "grp-archived", coppiceGroupIdHex = "grp-archived", isReadOnlyArchive = true)
        val adminGroup = founderGroup.copy(id = "grp-admin", coppiceGroupIdHex = "grp-admin")

        // 1. Authorized founder group is offered, not used.
        val boundFounder = SpaceVaultBindingPolicy.withOffers(
            spaces = listOf(space),
            conversations = listOf(founderGroup),
            adminByGroup = mapOf("grp-founder" to founderHex),
            vaultByGroup = names,
        )
        assertEquals("grp-founder", boundFounder.single().offeredVaultByChannel["core-vault"])

        // 2. Authorized admin group is offered even with uppercase hex.
        val boundAdmin = SpaceVaultBindingPolicy.withOffers(
            spaces = listOf(space),
            conversations = listOf(adminGroup),
            adminByGroup = mapOf("grp-admin" to adminHex.uppercase()),
            vaultByGroup = names,
        )
        assertEquals("grp-admin", boundAdmin.single().offeredVaultByChannel["core-vault"])

        // 3. A group of a regular member or a stranger that names this vault is REJECTED.
        val rejectedSpoof = SpaceVaultBindingPolicy.withOffers(
            spaces = listOf(space),
            conversations = listOf(memberSpoof),
            adminByGroup = mapOf("grp-member" to memberHex),
            vaultByGroup = names,
        )
        assertTrue(rejectedSpoof.single().offeredVaultByChannel.isEmpty())
        val unproven = SpaceVaultBindingPolicy.withOffers(listOf(space), listOf(founderGroup), adminByGroup = mapOf("grp-founder" to ""), vaultByGroup = names)
        assertTrue(unproven.single().offeredVaultByChannel.isEmpty(), "nobody's account in the Space signed for this group")

        // 4. Archived vault group is ignored.
        val rejectedArchived = SpaceVaultBindingPolicy.withOffers(
            spaces = listOf(space),
            conversations = listOf(archivedGroup),
            adminByGroup = mapOf("grp-archived" to founderHex),
            vaultByGroup = names,
        )
        assertTrue(rejectedArchived.single().offeredVaultByChannel.isEmpty())

        // 5. Ambiguous duplicate active authorized groups fail closed.
        val ambiguous = SpaceVaultBindingPolicy.withOffers(
            spaces = listOf(space),
            conversations = listOf(founderGroup, adminGroup),
            adminByGroup = mapOf("grp-founder" to founderHex, "grp-admin" to adminHex),
            vaultByGroup = names,
        )
        assertTrue(ambiguous.single().offeredVaultByChannel.isEmpty())

        // 6. Existing valid live binding is never overwritten.
        val alreadyBound = space.copy(vaultConversationIdByChannel = mapOf("core-vault" to "grp-founder"))
        val kept = SpaceVaultBindingPolicy.withOffers(
            spaces = listOf(alreadyBound),
            conversations = listOf(founderGroup, adminGroup),
            adminByGroup = mapOf("grp-founder" to founderHex, "grp-admin" to adminHex),
            vaultByGroup = names,
        )
        assertEquals(listOf(alreadyBound), kept)
        assertTrue(boundFounder.single().vaultConversationIdByChannel.isEmpty(), "the user is asked first")
    }
}
