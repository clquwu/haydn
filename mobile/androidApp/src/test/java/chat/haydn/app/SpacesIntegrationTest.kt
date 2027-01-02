package chat.haydn.app

import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.ChannelActions
import chat.haydn.ui.haydn.spaces.Listener
import chat.haydn.ui.haydn.spaces.Space
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.label
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
            assertEquals(listOf(Listener("Amara", account = "a"), Listener("Lea", true, "b")), ui.channels.last().listeners)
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
        assertEquals(List(12) { Listener("Guest $it", true, "id$it") }, preview)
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
        assertEquals(listOf(Listener("Amara", account = "a"), Listener("Lea (audience)", account = "b"), Listener("Sam (hand raised)", account = "c"),
            Listener("Jo (mod muted)", true, "d")), listeners(people))
        assertEquals(listOf(Listener("Lea", account = "b")), listeners(listOf(listener)))
    }

    @Test fun anchorStatusRequiresBothHubMatchAndLocalVerification() {
        val digest = SpaceManifestVerifier.anchorDigestHex(manifest)
        val local = SpaceManifestAnchorInfo(space.id, 1, digest,
            signerAccountHex = manifest.founderAccountHex, proofBase64 = "A".repeat(96),
            quilTopicHex = SpaceManifestVerifier.deriveQuilTopicHex(space.id), quilBloomFilterHex = "010203",
            quilDispatchStatus = "local_verified_checkpoint")
        val status = SpaceAnchorStatusInfo(space.id, currentManifestRevision = 1, currentAnchorDigestHex = digest,
            matchesCurrentManifest = true, anchor = local)
        assertEquals("Its server says: signed by an admin (rev 1)", status.checkpointLabel(manifest))
        val ready = status.copy(anchor = local.copy(quilDispatchStatus = "quil_frame_ready"))
        assertEquals("Its server says: ready for Quilibrium (rev 1)", ready.checkpointLabel(manifest))
        val confirmed = status.copy(anchor = local.copy(quilDispatchStatus = "quil_broadcast_confirmed:receipt"))
        assertEquals("Its server says: sent to Quilibrium", confirmed.checkpointLabel(manifest))
        val unconfirmed = status.copy(anchor = local.copy(quilDispatchStatus = "quil_broadcast_confirmed"))
        assertEquals("Its server says: signed by an admin (rev 1)", unconfirmed.checkpointLabel(manifest))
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

    @Test fun aVaultsUnreadMessagesAreThoseOfItsGroup() {
        val counted = space.copy(manifest = manifest.copy(channels = manifest.channels.map { it.copy(unreadCount = if (it.channelId == "general") 2 else 0) }))
        fun counts(unread: Int): List<Int> {
            val groups = listOf(group.copy(unreadCount = unread))
            val ui = counted.toSpace(null, groups)
            return listOf(ui.channel("vault")!!.unread, ui.unread, HaydnAppState(spaces = listOf(counted), conversations = groups).unreadInSpaces())
        }
        assertEquals(listOf(3, 5, 5), counts(3))
        assertEquals(listOf(0, 2, 2), counts(0))
    }

    @Test fun aPostShowsUntilItsHubHasIt() {
        val post = WaitingPost("general", "Hi", "one", "two", atMs = 5, problem = "Slow mode")
        val waiting = space.copy(waitingPosts = listOf(post, post.copy(channelId = "other", eventId = "three")))
        val row = waiting.waitingMessages("general", "me", "Me", mapOf("one" to event)).single()
        assertEquals(listOf("two", "Hi", "Me", "Slow mode", "Amara · Original"), listOf(row.id, row.body, row.author, row.problem, row.replyPreview))
        assertTrue(row.waiting)
        assertTrue(waiting.waitingMessages("general", "me", "Me", mapOf("two" to event)).isEmpty())
    }

    @Test fun changedVaultKeyHidesPrivacyClaimsAndDisablesSending() {
        val changed = group.copy(trustStatus = BetaTrustStatus.KEY_CHANGED)
        val vault = space.toSpace(null, listOf(changed)).channel("vault")!!
        assertFalse(vault.privacyClaims)
        assertTrue(vault.readOnly)
        assertTrue(vault.canBrowse)
        assertFalse(vault.canChat || vault.canReact)
        val archived = space.toSpace(null, listOf(group.copy(isReadOnlyArchive = true))).channel("vault")!!
        assertTrue(archived.canBrowse && !archived.canChat)
        assertFalse(space.toSpace(null, emptyList()).channel("vault")!!.canBrowse)
    }

    @Test fun hostedComposerRequiresAllChannelSendPermissions() = runBlocking {
        val announcements = SpaceChannelInfo("announcements", "Announcements", minSendPerm = MANAGE_MESSAGES)
        val members = SpaceChannelInfo("staff", "Staff", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY,
            minSendPerm = MANAGE_MESSAGES or 2L)
        val restricted = space.copy(manifest = manifest.copy(channels = manifest.channels + announcements + members))
        suspend fun mapped(id: String, roles: List<String> = emptyList(), banned: Boolean = false): Space {
            val access = restricted.manifest.accessFor(id) {
                pageFor(SpaceMemberInfo(id, id, roles, banned = banned))
            }
            return restricted.toSpace(null, listOf(group), access)
        }

        val member = mapped("user")
        assertFalse(member.channel("general")!!.readOnly)
        assertTrue(member.channel("announcements")!!.readOnly)
        assertTrue(member.channel("announcements")!!.canBrowse)
        assertFalse(member.channel("announcements")!!.canChat)
        assertTrue("reacting only needs reading", member.channel("announcements")!!.canReact)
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

    @Test fun whoCanPostIsReadFromWhatTheHubAsksFor() {
        assertEquals(PostingRule.EVERYONE, PostingRule.of(2))
        // Hubs make the announcements channel like this.
        assertEquals(PostingRule.MODERATORS, PostingRule.of(MANAGE_CHANNELS))
        assertEquals(PostingRule.ADMINS, PostingRule.of(ADMIN or SEND))
        assertNull(PostingRule.of(MANAGE_MESSAGES))
    }

    @Test fun channelManagersOnlyGetWhatTheHubLetsThemDo() = runBlocking {
        val vault = manifest.channels[1].copy(minReadPerm = 64, minSendPerm = 64)
        val roles = manifest.copy(roles = manifest.roles + SpaceRoleInfo("planner", "Planner", MANAGE_CHANNELS or 3L))
        suspend fun access(id: String, vararg roleIds: String) =
            roles.accessFor(id) { pageFor(SpaceMemberInfo(id, id, roleIds.toList())) }
        val planner = access("user", "planner")
        assertTrue(planner.canManage(manifest.channels[0]))
        assertFalse(planner.canManage(vault))
        assertTrue(access("owner").canManage(vault))
        assertFalse(access("user", "member").canManage(manifest.channels[0]))
    }

    @Test fun olderMessagesCanBeAskedForUntilThereReallyAreNone() {
        val vault = group.copy(hasOlderMessages = true)
        // A page of a vault can add nothing to show, although more follows.
        assertTrue(hasOlder(vault, null, null))
        assertFalse(hasOlder(vault.copy(hasOlderMessages = false), null, null))
        assertFalse(hasOlder(vault.copy(isLocked = true), null, null))

        val first = HubPosition("https://a.example", 5)
        assertTrue(hasOlder(null, first, null))
        assertFalse(hasOlder(null, first, firstOfAll = first))
        assertTrue(hasOlder(null, first.copy(hub = "https://b.example"), firstOfAll = first))
        assertFalse(hasOlder(null, null, null))
    }

    @Test fun aGapInAVaultIsBetweenTheMessagesThatAreShown() {
        fun message(at: Long) = BetaMessage("m$at", fromMe = true, senderName = null, text = "Hi", createdAtMs = at, timeLabel = "")
        fun gap(vararg messages: BetaMessage) =
            group.copy(messages = messages.toList()).vaultMessages("").firstAfterGap(250) { it.timestamp }?.id
        assertEquals("m900", gap(message(5), message(900), message(901)))
        assertNull(gap(message(5).copy(hiddenLocally = true), message(900)))
        val actions = ChannelActions({}, { _, _ -> }, loadOlder = { true }, replyingTo = null, cancelReply = {}, messageAfterGap = "m900")
        assertEquals("m900", actions.withBar(null).messageAfterGap)
    }

    @Test fun vaultHistoryIsLocalAndNeverMixesWithHostedEvents() {
        val message = BetaMessage("m", fromMe = true, senderName = null, text = "Private",
            createdAtMs = 10, timeLabel = "10:00", reactions = mapOf("a" to "🔥", "b" to "🔥"))
        val chat = group.copy(messages = listOf(message, message.copy(eventIdHex = "hidden", hiddenLocally = true)))
        val row = chat.vaultMessages("priv").single()
        assertEquals("m", row.id)
        assertEquals("You", row.author)
        assertEquals("Private", row.body)
        assertEquals(listOf("🔥" to 2), row.reactions)
        fun quoted(id: String) = chat.copy(messages = chat.messages + message.copy(eventIdHex = "reply", replyToEventIdHex = id, replyPreviewText = "Private"))
            .vaultMessages("").last().replyPreview
        val (one, other) = listOf("1", "2").map { message.copy(eventIdHex = it, fromMe = false, senderName = "Alex", senderAccount = it) }
        val both = chat.copy(messages = listOf(one, other))
        assertEquals("two people with one name", 2, both.vaultMessages("").distinctBy { it.authorId }.size)
        assertEquals(listOf(true, true), HaydnFixtureMapper.thread(both).messages.map { it.isFirstInRun })
        assertEquals("Private", quoted("m"))
        assertNull(quoted("hidden"))
        assertTrue(chat.copy(isLocked = true).vaultMessages("").isEmpty())
        assertTrue(chat.copy(isLocalCoppiceBacked = false).vaultMessages("").isEmpty())
        assertTrue(space.hostedEvents("vault", listOf(event.copy(channelId = "vault"))).isEmpty())
        assertEquals(listOf(event), space.hostedEvents("general", listOf(
            event.copy(privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT), event.copy(spaceId = "other"),
            event.copy(channelId = "vault"), event, event)))
    }

    @Test fun lengthsAreCountedAsHubsCountThem() {
        assertEquals(160, "👍".repeat(160).characters)
        assertTrue("a".repeat(48).isShortName)
        assertFalse("a".repeat(49).isShortName)
        assertFalse("é".repeat(25).isShortName)
        assertFalse("".isShortName)
    }

    @Test fun aVaultSaysWhenAMessageWasNotSent() {
        val message = BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 10, timeLabel = "")
        fun shown(change: BetaMessage.() -> BetaMessage) = group.copy(messages = listOf(message.change())).vaultMessages("").single().delivery
        assertEquals(DeliveryState.Failed, shown { copy(delivery = BetaDeliveryStatus.FAILED) })
        assertEquals(DeliveryState.WaitingForConnection, shown { copy(delivery = BetaDeliveryStatus.QUEUED_OFFLINE) })
        assertNull(shown { copy(fromMe = false) })
    }

    @Test fun whoCameToAVaultIsNotAMessageOfSomebody() {
        val notice = BetaMessage("n", fromMe = false, senderName = null, text = "Carol was added.", createdAtMs = 10, timeLabel = "", isNotice = true)
        val row = group.copy(messages = listOf(notice)).vaultMessages("").single()
        assertTrue(row.isNotice)
        assertEquals("" to "Carol was added.", row.author to row.body)
        assertTrue(group.copy(messages = listOf(notice)).vaultMessages("carol").isEmpty())
    }

    @Test fun theOfferOfALargeVaultStaysShort() {
        assertEquals("Ada, Bob", listOf("Ada", "Bob").shortList())
        assertEquals("P1, P2, P3, P4, P5, P6", (1..6).map { "P$it" }.shortList())
        assertEquals("P1, P2, P3, P4, P5 and 245 more", (1..250).map { "P$it" }.shortList())
    }

    @Test fun aVaultsSearchFindsWhatItsRowsShow() {
        fun message(id: String) = BetaMessage(id, fromMe = false, senderName = "Bob", createdAtMs = 10, timeLabel = "")
        val chat = group.copy(messages = listOf(message("file").copy(fileName = "Budget.pdf"),
            message("voice").copy(voiceDurationMs = 900, voiceCaption = "About the picnic")))
        assertEquals(listOf("file"), chat.vaultMessages("budget").map { it.id })
        assertEquals(listOf("voice"), chat.vaultMessages("picnic").map { it.id })
        assertEquals(2, chat.vaultMessages("bob").size)
    }

    @Test fun permissionsLoadOnceTheHubAnswersAgain() = runBlocking {
        val roster = SpaceRoster("mod")
        var asked = 0
        roster.load(manifest, "mod", retryMs = 1) {
            if (++asked < 3) Result.failure(java.io.IOException())
            else Result.success(pageFor(SpaceMemberInfo("mod", "Mo", listOf("moderator"))))
        }
        assertTrue(roster.access.channels)
        // After a change to the Space, those from before stay until then.
        val next = SpaceRoster("mod", roster.access)
        val waiting = launch { next.load(manifest, "mod") { Result.failure(java.io.IOException()) } }
        yield()
        assertTrue(next.firstPage!!.isFailure && next.access.channels)
        waiting.cancel()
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
        assertFalse(reply.copy(signatureVerified = true).toMessage(manifest).unsigned)
        assertTrue("also if the hub says nothing about it", reply.toMessage(manifest).unsigned)
        assertFalse(reply.copy(signatureVerified = false, deleted = true).toMessage(manifest).unsigned)
        assertFalse(reply.copy(signatureVerified = false, privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY).toMessage(manifest).unsigned)
    }

    @Test fun restrictsManagementByPermissionAndOwnership() = runBlocking {
        suspend fun access(id: String, role: String = "member") = manifest.accessFor(id) {
            pageFor(SpaceMemberInfo(id, id, listOf(role)))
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

    @Test
    fun searchingForAnEmojiFindsOnlyMessagesWithIt() {
        assertTrue(matchesSearch("👍", "Fine 👍", "Bob"))
        assertFalse(matchesSearch("👍", "Pizza tonight?", "Bob"))
        assertFalse(matchesSearch("!!!", "Pizza tonight!", "Bob"))
    }

    @Test
    fun searchingAVaultGoesOnInOlderMessagesUntilOneMatches() = runBlocking {
        fun message(id: String, text: String) = BetaMessage(id, fromMe = false, senderName = "Bob", text = text, createdAtMs = 1, timeLabel = "")
        val older = ArrayDeque(listOf(message("c", "Soup"), message("b", "Pizza"), message("a", "Pizza again")))
        var vault = group.copy(messages = listOf(message("d", "Pizza today")), hasOlderMessages = true)
        var loads = 0
        suspend fun search(query: String) = loadOlderUntilShown(query, { vault }) {
            loads++
            vault = vault.copy(messages = listOfNotNull(older.removeFirstOrNull()) + vault.messages, hasOlderMessages = older.isNotEmpty())
            Result.success(1)
        }
        search("pizza")
        assertEquals("the first page has no match", 2, loads)
        assertEquals(listOf("b", "d"), vault.vaultMessages("pizza").map { it.id })
        search("salad")
        assertFalse("then nothing is left", vault.hasOlderMessages)
        val failed = loadOlderUntilShown("pizza", { vault.copy(hasOlderMessages = true) }) { Result.failure(java.io.IOException()) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun aFoundMessageShowsItsLatestTextWhereverThatIs() {
        val edited = event.copy(body = "Edited", editedAtMs = 5)
        assertEquals(edited, newerOf(found = edited, here = event, asked = event))
        assertEquals(edited, newerOf(found = event, here = edited, asked = event))
        assertEquals(event, newerOf(found = event, here = null, asked = null))
        val deleted = edited.copy(deleted = true, editedAtMs = null)
        assertEquals(deleted, newerOf(found = edited, here = deleted, asked = deleted))
        assertEquals(deleted, newerOf(found = deleted, here = edited, asked = edited))
        val pinned = edited.copy(pinned = true)
        assertEquals("what arrived live since the search", pinned, newerOf(found = edited, here = pinned, asked = edited))
        assertEquals("what the hub knew before this phone did", pinned, newerOf(found = pinned, here = edited, asked = edited))
    }

    @Test
    fun aSearchKeepsPostsWithTheSameIdInTwoChannelsApart() {
        val general = event.copy(channelId = "general", eventId = "same", body = "Here")
        val other = general.copy(channelId = "other", body = "There")
        val answer = other.copy(eventId = "answer", replyToEventId = "same")
        val edited = general.copy(body = "Here, edited", editedAtMs = 5)
        val hits = quotable(listOf(general, other, answer), "general", mapOf("same" to edited), mapOf("same" to general))
        assertEquals(listOf(edited, other, answer), hits.map { it.first })
        assertEquals(other, hits[2].second[answer.replyToEventId])
        assertEquals(edited, hits[0].second["same"])
    }

    @Test
    fun aFoundMessageIsLoadedFromFurtherBack() = runBlocking {
        fun at(seq: Long) = event.copy(seq = seq, eventId = "e$seq")
        var held = listOf(at(900))
        val load: suspend (Long) -> Result<Int> = { before ->
            val older = (maxOf(1, before - 200) until before).map(::at)
            held = older + held
            Result.success(older.size)
        }
        assertTrue(loadUntilFound("e450", { held }, load))
        assertEquals(300L, held.first().seq)
        assertFalse("it was deleted meanwhile", loadUntilFound("gone", { held }, load))
        assertFalse(loadUntilFound("e1", { emptyList() }, load))
        assertFalse(loadUntilFound("gone", { held }) { Result.failure(java.io.IOException()) })
    }

    @Test
    fun nobodyIsOfferedRolesThatTheHubWouldRefuse() {
        val roles = listOf(3L, 7L, 32L, 64L).map { SpaceRoleInfo("r$it", "Role $it", it) }
        fun given(access: SpaceAccess) = roles.filter(access::canGive).map { it.permissions }
        assertEquals(listOf(3L, 7L, 32L, 64L), given(SpaceAccess(-1, owner = true)))
        assertEquals(listOf(3L, 7L, 32L), given(SpaceAccess(-1)))
        assertEquals(listOf(3L, 32L), given(SpaceAccess(3L or 32L)))
        assertEquals(listOf(32L), given(SpaceAccess(1L or 32L)))
        assertEquals(1L, SpaceAccess(1L or 32L).only(DEFAULT_MEMBER_PERMS))
    }

    @Test
    fun nobodyIsOfferedChangesToMembersThatTheHubWouldRefuse() {
        val space = manifest.copy(roles = manifest.roles + SpaceRoleInfo("boss", "Boss", 127) + SpaceRoleInfo("helper", "Helper", 3L or 8L or 32L))
        fun access(id: String, vararg roles: String) = space.accessOf(SpaceMemberInfo(id, id, roles.toList()))
        val (owner, admin, boss) = listOf(access("owner"), access("admin"), access("x", "boss"))
        val helper = access("y", "helper")
        val moderator = access("mod", "moderator")
        val member = access("user", "member")
        assertTrue(boss.admin && !boss.owner)
        for (them in listOf(admin, boss)) {
            assertTrue(owner.canRemove(them) && owner.canChangeRolesOf(them))
            for (by in listOf(admin, boss, helper, moderator)) assertFalse(by.canRemove(them) || by.canChangeRolesOf(them))
        }
        assertTrue(helper.canRemove(member) && helper.canChangeRolesOf(member))
        assertFalse("only admins can remove a moderator, and helpers cannot change roles that can do more", helper.canRemove(moderator) || helper.canChangeRolesOf(moderator))
        assertTrue(admin.canRemove(moderator) && admin.canChangeRolesOf(moderator))
        assertFalse(member.canRemove(member) || owner.canRemove(owner))
        assertFalse(space.canModerateStageTarget("mod", moderator, "x", isAdmin = boss.admin))
    }

    @Test
    fun rosterKeepsKnownPageOnFailedReloadAndSetsRefreshFailed() = runBlocking {
        val alice = SpaceMemberInfo("alice", "Alice", listOf("member"))
        val bob = SpaceMemberInfo("bob", "Bob", listOf("member"))
        val page1 = pageFor(alice, bob)
        val roster = SpaceRoster("alice", known = SpaceAccess(DEFAULT_MEMBER_PERMS), knownPage = page1)
        assertEquals(page1, roster.firstPage?.getOrNull())
        assertFalse(roster.refreshFailed)
        var calls = 0
        roster.load(manifest, "alice", retryMs = 1) {
            calls++
            if (calls == 1) {
                Result.failure(java.io.IOException("down"))
            } else {
                assertTrue(roster.refreshFailed)
                assertEquals(page1, roster.firstPage?.getOrNull())
                Result.success(pageFor(alice))
            }
        }
        assertEquals(2, calls)
        assertTrue(roster.pageFresh)
        assertFalse(roster.refreshFailed)
        assertEquals(emptyList<SpaceMemberInfo>(), roster.firstPage?.getOrNull()?.members)
    }
}

/** What a hub answers to [me]. */
internal fun pageFor(me: SpaceMemberInfo, vararg others: SpaceMemberInfo) = SpaceMembersPage(others.toList(), me = me, banned = emptyList())
