package chat.haydn.app

import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.Listener
import chat.haydn.ui.haydn.spaces.Space
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SpacesIntegrationTest {
    private val manifest = SpaceManifestInfo(
        "team", "Team", founderAccountHex = "owner", adminAccounts = listOf("admin"),
        roles = listOf(SpaceRoleInfo("moderator", "Moderator", 31), SpaceRoleInfo("member", "Member", 3)),
        channels = listOf(
            SpaceChannelInfo("general", "General"),
            SpaceChannelInfo("vault", "Vault", privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT),
            SpaceChannelInfo("audio", "Audio", kind = SpaceChannelKind.AUDIO_STAGE),
        ),
    )
    private val space = BetaSpace(manifest, vaultConversationIdByChannel = mapOf("vault" to "group"))
    private val group = BetaConversation("group", "group", "Team vault", "", isGroup = true,
        isLocalCoppiceBacked = true)
    private val event = SpaceMessageInfo(1, "team", "general", "one", "a", "Amara", body = "Original")

    @Test fun liveVoiceUsesTheControllerAndHubRosterEvenBeforeJoining() {
        val live = ActiveSpaceVoiceState("team", "audio", "Audio", muted = true,
            speakerOn = false, transportLive = true, statusLabel = "1 peer connected")
        val session = live.toVoiceSession()
        assertFalse(session.localOnly)
        assertTrue(session.muted)
        assertEquals(false, session.speakerOn)
        assertEquals("1 peer", session.statusLabel)
        assertEquals("2 peers · 3 speakers",
            live.copy(statusLabel = "2 peers connected", speakerCount = 3).toVoiceSession().statusLabel)
        assertTrue(live.copy(transportLive = false).toVoiceSession().localOnly)
        val people = listOf(SpaceVoiceParticipant("a", "Amara"), SpaceVoiceParticipant("b", "Lea", muted = true))
        val current = space.copy(voiceParticipantsByChannel = mapOf("audio" to people, "general" to people))
        for (voice in listOf(null, session)) {
            val ui = current.toSpace(voice)
            assertEquals(listOf(Listener("Amara"), Listener("Lea", true)), ui.channels.last().listeners)
            assertTrue(ui.channels.first().listeners.isEmpty())
        }
        assertTrue(space.toSpace(session).channels.last().listeners.isEmpty())
    }

    @Test fun stageStatusIncludesCountsAndPersonalStateWithoutEmptyCounts() {
        val voice = ActiveSpaceVoiceState("team", "audio", "Audio", sfuMode = true)
        assertEquals("Large stages have no sound yet", voice.toVoiceSession().statusLabel)
        assertEquals("Large stages have no sound yet · 1 speaker",
            voice.copy(speakerCount = 1, muted = true).toVoiceSession().statusLabel)
        val audience = voice.copy(sfuMode = false, transportLive = true, speakerCount = 2, listenerCount = 37,
            myRole = VoiceStageRole.LISTENER, handRaised = true, mutedByMod = true)
        val status = audience.toVoiceSession().statusLabel.orEmpty()
        assertEquals("Large stage · Audio only · 2 speakers · 37 in the audience · Hand raised · " +
            "Muted by moderator · You can hear the others once a moderator invites you to speak", status)
        assertTrue(audience.toVoiceSession().silent)
        assertTrue(voice.toVoiceSession().silent)
        assertFalse(audience.copy(myRole = VoiceStageRole.SPEAKER).toVoiceSession().silent)
        assertFalse('\u2014' in status)
    }

    @Test fun aRoomThatRefusedSaysSoAndClaimsNoConnection() {
        for (why in listOf(VOICE_ROOM_FULL, VOICE_NOT_LET_IN)) {
            val session = ActiveSpaceVoiceState("team", "audio", "Audio", myRole = VoiceStageRole.LISTENER, statusLabel = why).toVoiceSession()
            assertEquals(why, session.statusLabel)
            assertTrue(session.silent)
        }
    }

    @Test fun connectionStatusTakesPriorityOverLargeStageLabel() {
        val voice = ActiveSpaceVoiceState("team", "audio", "Audio", sfuMode = true)
        for (label in listOf("Reconnecting audio...", "Removed from stage", "SFU grant invalid",
            "Paused: IP hiding turned on")) {
            assertEquals(label, voice.copy(statusLabel = label).toVoiceSession().statusLabel)
            assertEquals("$label · 37 in the audience",
                voice.copy(statusLabel = label, sfuMode = false, listenerCount = 37).toVoiceSession().statusLabel)
        }
    }

    @Test fun aChannelFromANewerAppStaysClosed() {
        val new = SpaceChannelInfo("films", "Films", kind = SpaceChannelKind.UNKNOWN)
        val ui = space.copy(manifest = manifest.copy(channels = listOf(new) + manifest.channels)).toSpace(null, access = SpaceAccess(-1))
        val channel = ui.channel("films")!!
        assertEquals("films", channel.id)
        assertFalse(channel.canBrowse || channel.canChat || channel.canReadHosted)
        assertEquals("general", ui.channel(null)!!.id)
    }

    @Test fun aHubThatRepeatsAChannelDoesNotBreakTheList() {
        val twice = space.copy(manifest = manifest.copy(channels = manifest.channels + manifest.channels))
        assertEquals(listOf("general", "vault", "audio"), twice.toSpace(null).channels.map { it.id })
    }

    @Test fun stagePreviewShowsOnlyTheFirstTwelveOfALargeAudience() {
        val audience = List(1_000) {
            SpaceVoiceParticipant("id$it", "Guest $it", muted = true, role = VoiceStageRole.LISTENER)
        }
        val current = space.copy(voiceParticipantsByChannel = mapOf("audio" to audience))
        val preview = current.toSpace(null).channels.single { it.id == "audio" }.listeners
        assertEquals(List(12) { Listener("Guest $it", true) }, preview)
        assertEquals(1_000, current.voiceParticipantsByChannel.getValue("audio").size)
    }

    @Test fun stageNamesHighlightRequestsAndModerationBeforeListenerRole() {
        val listener = SpaceVoiceParticipant("b", "Lea", role = VoiceStageRole.LISTENER)
        val people = listOf(SpaceVoiceParticipant("a", "Amara"), listener,
            listener.copy(accountIdHex = "c", displayName = "Sam", handRaised = true),
            SpaceVoiceParticipant("d", "Jo", muted = true, mutedByMod = true))
        fun listeners(roster: List<SpaceVoiceParticipant>) =
            space.copy(voiceParticipantsByChannel = mapOf("audio" to roster)).toSpace(null)
                .channels.single { it.id == "audio" }.listeners
        assertEquals(listOf(Listener("Amara"), Listener("Lea (audience)"), Listener("Sam (hand raised)"),
            Listener("Jo (mod muted)", true)), listeners(people))
        assertEquals(listOf(Listener("Lea")), listeners(listOf(listener)))
    }

    @Test fun anchorStatusRequiresBothHubMatchAndLocalVerification() {
        val digest = SpaceManifestVerifier.anchorDigestHex(manifest)
        val local = SpaceManifestAnchorInfo(space.id, 1, digest,
            signerAccountHex = manifest.founderAccountHex, proofBase64 = "A".repeat(96),
            quilTopicHex = SpaceManifestVerifier.deriveQuilTopicHex(space.id), quilBloomFilterHex = "010203",
            quilDispatchStatus = "local_verified_checkpoint")
        val status = SpaceAnchorStatusInfo(space.id, currentManifestRevision = 1, currentAnchorDigestHex = digest,
            matchesCurrentManifest = true, anchor = local)
        assertEquals("Verified local checkpoint matching rev 1", status.checkpointLabel(manifest))
        val ready = status.copy(anchor = local.copy(quilDispatchStatus = "quil_frame_ready"))
        assertEquals("Quilibrium frame ready (rev 1)", ready.checkpointLabel(manifest))
        val confirmed = status.copy(anchor = local.copy(quilDispatchStatus = "quil_broadcast_confirmed:receipt"))
        assertEquals("Quilibrium broadcast confirmed", confirmed.checkpointLabel(manifest))
        val unconfirmed = status.copy(anchor = local.copy(quilDispatchStatus = "quil_broadcast_confirmed"))
        assertEquals("Verified local checkpoint matching rev 1", unconfirmed.checkpointLabel(manifest))
        val pending = "Not anchored at current revision yet"
        assertEquals(pending, confirmed.copy(matchesCurrentManifest = false).checkpointLabel(manifest))
        assertEquals(pending, ready.copy(matchesCurrentManifest = false).checkpointLabel(manifest))
        assertEquals(pending, ready.copy(anchor = local.copy(proofBase64 = "")).checkpointLabel(manifest))
        assertEquals(pending, ready.checkpointLabel(manifest.copy(manifestRevision = 2)))
    }

    @Test fun requiresBothTheExactVaultLinkAndLocalCoppiceBacking() {
        val linked = space.toSpace(null, listOf(group))
        assertTrue(linked.channel("vault")!!.privacyClaims)
        assertTrue(linked.channel("vault")!!.canChat)
        assertFalse(linked.channel("general")!!.privacyClaims)
        val unlinked = space.copy(vaultConversationIdByChannel = emptyMap())
        val offered = unlinked.copy(offeredVaultByChannel = mapOf("vault" to group.id)).toSpace(null, listOf(group)).channel("vault")!!
        assertTrue(offered.offeredGroup!!.contains(group.title))
        assertFalse(offered.canChat)
        assertFalse(unlinked.toSpace(null, listOf(group)).channel("vault")!!.privacyClaims)
        for (conversations in listOf(emptyList(), listOf(group.copy(id = "different")),
            listOf(group.copy(isLocalCoppiceBacked = false), group.copy(id = "other")))) {
            val vault = space.toSpace(null, conversations).channel("vault")!!
            assertFalse(vault.privacyClaims)
            assertFalse(vault.canChat)
        }
    }

    @Test fun changedVaultKeyHidesPrivacyClaimsAndDisablesSending() {
        val changed = group.copy(trustStatus = BetaTrustStatus.KEY_CHANGED)
        val vault = space.toSpace(null, listOf(changed)).channel("vault")!!
        assertFalse(vault.privacyClaims)
        assertTrue(vault.readOnly)
        assertFalse(vault.canChat)
    }

    @Test fun hostedComposerRequiresAllChannelSendPermissions() = runBlocking {
        val announcements = SpaceChannelInfo("announcements", "Announcements", minSendPerm = MANAGE_MESSAGES)
        val members = SpaceChannelInfo("staff", "Staff", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY,
            minSendPerm = MANAGE_MESSAGES or 2L)
        val restricted = space.copy(manifest = manifest.copy(channels = manifest.channels + announcements + members))
        suspend fun mapped(id: String, roles: List<String> = emptyList(), banned: Boolean = false): Space {
            val access = restricted.manifest.accessFor(id) {
                SpaceMembersPage(listOf(SpaceMemberInfo(id, id, roles, banned = banned)))
            }
            return restricted.toSpace(null, listOf(group), access)
        }

        val member = mapped("user")
        assertFalse(member.channel("general")!!.readOnly)
        assertTrue(member.channel("announcements")!!.readOnly)
        assertTrue(member.channel("announcements")!!.canBrowse)
        assertFalse(member.channel("announcements")!!.canChat)
        assertTrue(member.channel("staff")!!.readOnly)
        assertTrue(member.channel("staff")!!.canBrowse)
        assertFalse(member.channels.single { it.id == "audio" }.canBrowse)
        val moderator = mapped("mod", listOf("moderator"))
        assertFalse(moderator.channel("announcements")!!.readOnly)
        assertFalse(moderator.channel("staff")!!.readOnly)
        assertFalse(mapped("admin").channel("announcements")!!.readOnly)
        val banned = mapped("user", listOf("moderator"), banned = true)
        assertTrue(banned.channel("general")!!.readOnly)
        assertFalse(banned.channel("announcements")!!.canBrowse)
        assertFalse(banned.channel("vault")!!.readOnly)
    }

    @Test fun vaultHistoryIsLocalAndNeverMixesWithHostedEvents() {
        val message = BetaMessage("m", fromMe = true, senderName = null, text = "Private",
            createdAtMs = 10, timeLabel = "10:00", reactions = mapOf("a" to "🔥", "b" to "🔥"))
        val chat = group.copy(messages = listOf(message, message.copy(eventIdHex = "hidden", hiddenLocally = true),
            message.copy(eventIdHex = "intro", isPreEnrollmentPlaintextIntro = true)))
        val row = chat.vaultMessages("priv").single()
        assertEquals("m", row.id)
        assertEquals("You", row.author)
        assertEquals("Private", row.body)
        assertEquals(listOf("🔥" to 2), row.reactions)
        assertTrue(chat.copy(isLocked = true).vaultMessages("").isEmpty())
        assertTrue(chat.copy(isLocalCoppiceBacked = false).vaultMessages("").isEmpty())
        assertTrue(space.hostedEvents("vault", listOf(event.copy(channelId = "vault"))).isEmpty())
        assertEquals(listOf(event), space.hostedEvents("general", listOf(
            event.copy(privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT), event.copy(spaceId = "other"),
            event.copy(channelId = "vault"), event, event)))
    }

    @Test fun mapsRichMessagesAndRedactsDeletedContentInRowsAndQuotes() {
        val reply = event.copy(eventId = "two", replyToEventId = "one", editedAtMs = 42, pinned = true,
            reactions = mapOf("👍" to listOf("a", "b"), "🎉" to listOf("c"), "❤️" to emptyList()))
        val row = reply.toMessage(manifest, mapOf("one" to event))
        assertEquals("Amara · Original", row.replyPreview)
        assertTrue(row.edited)
        assertTrue(row.pinned)
        assertFalse(row.deleted)
        assertEquals(listOf("👍" to 2, "🎉" to 1), row.reactions)
        val deleted = reply.copy(deleted = true).toMessage(manifest)
        assertTrue(deleted.deleted)
        assertEquals("", deleted.body)
        assertNull(deleted.replyPreview)
        assertTrue(deleted.reactions.isEmpty())
        assertEquals("Message deleted", reply.toMessage(manifest, mapOf("one" to event.copy(deleted = true))).replyPreview)
        assertEquals("Reply to an earlier message", reply.toMessage(manifest).replyPreview)
    }

    @Test fun restrictsManagementByPermissionAndOwnership() = runBlocking {
        suspend fun access(id: String, role: String = "member") = manifest.accessFor(id) {
            SpaceMembersPage(listOf(SpaceMemberInfo(id, id, listOf(role))))
        }
        assertTrue(access("owner").owner)
        assertTrue(access("admin").roles)
        assertFalse(access("admin").owner)
        val moderator = access("mod", "moderator")
        assertTrue(moderator.members && moderator.channels && moderator.messages)
        assertFalse(moderator.roles || moderator.admin || moderator.owner)
        assertTrue(manifest.canModerateStageTarget("mod", moderator, "user"))
        assertFalse(manifest.canModerateStageTarget("mod", moderator, "mod"))
        assertFalse(manifest.canModerateStageTarget("mod", moderator, "admin"))
        assertFalse(manifest.canModerateStageTarget("admin", access("admin"), "owner"))
        assertTrue(manifest.canModerateStageTarget("owner", access("owner"), "admin"))
        val member = access("user")
        assertFalse(manifest.canModerateStageTarget("user", member, "other"))
        assertFalse(member.members || member.channels || member.messages || member.roles)
    }

    @Test
    fun searchFindsPeopleAndWordsInAnyOrder() {
        assertTrue(matchesSearch("bob piz", "Pizza tonight?", "Bob"))
        assertTrue(matchesSearch("PIZZA", "Pizza tonight?", "Bob"))
        assertFalse(matchesSearch("alice pizza", "Pizza tonight?", "Bob"))
        assertFalse(matchesSearch("izza", "Pizza tonight?", "Bob"))
    }
}
