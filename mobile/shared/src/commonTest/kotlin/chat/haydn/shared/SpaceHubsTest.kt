package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class SpaceHubsTest {
    private val first = "https://one.example"
    private val second = "https://two.example"
    private val message = SpaceMessageInfo(eventId = "a", spaceId = "s", channelId = "general", seq = 7, authorAccountHex = "me", authorName = "Alice", body = "Hi", createdAtMs = 1)
    private val space = BetaSpace(
        SpaceManifestInfo("s", "Club", founderAccountHex = "me", activeHubs = listOf(first, second)),
        activeHubUrl = first,
        messagesByChannel = mapOf("general" to listOf(message)),
        seenSeqByChannel = mapOf("general" to 7L),
        me = "me",
    )

    @Test
    fun movingToAnotherHubLoadsItsMessagesAgain() {
        val moved = space.onHub(second)
        assertEquals(second, moved.activeHubUrl)
        assertTrue(moved.messagesByChannel.isEmpty())
        assertEquals(space, space.onHub(first))
    }

    @Test
    fun onlyTheOpenSpaceIsAskedEachTime() {
        val spaces = listOf("open", "other", "new").map { space.copy(manifest = space.manifest.copy(spaceId = it)) }
        fun asked(open: String?, nowMs: Long) = spaces.toAsk(open, mapOf("open" to 100_000L, "other" to 100_000L), nowMs).map { it.id }
        assertEquals(listOf("open", "new"), asked("open", 105_000))
        assertEquals(listOf("open", "new"), asked("open", 159_999))
        assertEquals(listOf("open", "other", "new"), asked("open", 160_000))
        assertEquals(listOf("open", "other", "new"), asked("open", 99_999), "a time that is still to come")
        assertEquals(listOf("other", "new"), asked("other", 105_000), "another one was opened")
        assertEquals(listOf("open", "other", "new"), asked(null, 105_000), "before the account is deleted")
    }

    @Test
    fun theQuietHaydnSpaceIsOnlyAskedWhenOpenedOrAlertingOrForItsAdmin() {
        val other = space.copy(manifest = space.manifest.copy(spaceId = "other"))
        val quiet = space.copy(manifest = space.manifest.copy(spaceId = "haydn", founderAccountHex = "owner"), me = "member", isQuietFromSetup = true)
        fun asked(s: BetaSpace, open: String?) = listOf(other, s).toAsk(open, emptyMap(), 100_000L).map { it.id }
        assertEquals(listOf("other"), asked(quiet, "other"))
        assertEquals(listOf("other", "haydn"), asked(quiet, "haydn"))
        assertEquals(listOf("other", "haydn"), asked(quiet, null))
        assertEquals(listOf("other", "haydn"), asked(quiet.copy(isQuietFromSetup = false, alerts = SpaceAlerts.MENTIONS), "other"))
        assertEquals(listOf("other", "haydn"), asked(quiet.copy(me = "owner"), "other"))
    }

    @Test
    fun aSpaceThatItsHubLostGoesOnWhereACopyIs() {
        val app = HaydnAppState(spaces = listOf(space))
        val refresh = SpacesRefresh(app.spaces).apply { movedTo["s"] = second }
        assertEquals(second, refresh.takenInto(app).spaces.single().activeHubUrl)
        // It moved by itself while the hubs were asked.
        val moved = app.copy(spaces = listOf(space.onHub("https://three.example")))
        assertEquals("https://three.example", refresh.takenInto(moved).spaces.single().activeHubUrl)
    }

    @Test
    fun aSpaceWaitsForItsMainHubForADayAtMost() {
        val hour = 3_600_000L
        val away = space.onHub(second)
        assertTrue(away.waitsForMain(100 * hour))
        val seen = away.copy(mainBackSinceMs = 100 * hour)
        assertTrue(seen.waitsForMain(123 * hour))
        assertFalse(seen.waitsForMain(124 * hour))
        assertFalse(seen.waitsForMain(99 * hour), "the clock was set back")
        // The next outage starts from the beginning.
        assertTrue(seen.onHub(first).onHub(second).waitsForMain(200 * hour))
        // The outage began when the phone left the main hub, not when it went on to the next one.
        val outage = space.onHub(second, 7).onHub("https://three.example", 9)
        assertEquals(7, outage.leftMainAtMs)
        assertEquals(0, outage.onHub(first).leftMainAtMs)
    }

    @Test
    fun aChannelThatAnAdminDeletedLeavesNothingBehind() {
        val general = SpaceChannelInfo("general", "general")
        val vault = SpaceChannelInfo("v", "v", privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT)
        fun with(vararg channels: SpaceChannelInfo) = space.copy(
            manifest = space.manifest.copy(channels = channels.toList()), readUntilMsByChannel = mapOf("general" to 1L),
            seenChangeByChannel = mapOf("general" to 1L), vaultConversationIdByChannel = mapOf("v" to "group"),
        )
        fun after(before: BetaSpace, now: BetaSpace) =
            HaydnAppState(spaces = listOf(now)).followingSpaceOwners(HaydnAppState(spaces = listOf(before))).spaces.single()
        val before = with(general, vault)
        assertEquals(before.messagesByChannel, after(before, with(general.copy(unreadCount = 3, topic = "New"), vault)).messagesByChannel)
        for (now in listOf(with(vault), with(general.copy(privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY), vault))) {
            val left = after(before, now)
            assertTrue(left.messagesByChannel.isEmpty() && left.seenSeqByChannel.isEmpty())
            assertTrue(left.seenChangeByChannel.isEmpty() && left.readUntilMsByChannel.isEmpty())
        }
        // A hub that deletes a vault and makes a channel it can read must not get what people write in the vault.
        val open = after(after(before, with(general)), with(general, vault.copy(privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY)))
        assertFalse(open.supportsHostedText("v"))
    }

    @Test
    fun theNameFitsWhatAHubTakes() {
        fun name(own: String) = HaydnAppState(meName = own).nameInSpaces
        assertEquals("a".repeat(64), name("a".repeat(65)))
        assertEquals("名".repeat(21), name("名".repeat(22)))
        assertEquals("😀".repeat(16), name("😀".repeat(17)))
        assertEquals("Member", name(""))
    }

    private fun digest(seq: Long, unread: Long, atMs: Long) = SpaceDigestInfo("s", "general", seq, unread, "Hi", atMs)
    private fun BetaSpace.with(digest: SpaceDigestInfo) = withDigests(mapOf(digest.channelId to digest))
    private val BetaSpace.unread get() = manifest.channels.single().unreadCount

    @Test
    fun aHubThatCountsDifferentlyStillShowsWhatIsNew() {
        val held = space.copy(manifest = space.manifest.copy(channels = listOf(SpaceChannelInfo("general", "general"))),
            messagesByChannel = mapOf("general" to listOf(message.copy(seq = 1_000, createdAtMs = 50))), seenSeqByChannel = mapOf("general" to 1_000L))
        val moved = held.onHub(second)
        // Asked from 0, so the hub counts everything.
        val same = moved.with(digest(400, unread = 400, atMs = 50))
        assertEquals(0, same.unread)
        assertEquals(400L, same.seenSeqByChannel["general"])
        assertEquals(1, same.with(digest(401, unread = 1, atMs = 60)).unread)
        val new = moved.with(digest(401, unread = 401, atMs = 60))
        assertEquals(1, new.unread)
        assertEquals(400L, new.seenSeqByChannel["general"])
        // Back again before the channel was opened.
        assertEquals(0, new.onHub(first).with(digest(1_000, unread = 1_000, atMs = 50)).unread)
        // Never opened, so everything in it is new.
        assertEquals(12, held.copy(messagesByChannel = emptyMap(), seenSeqByChannel = emptyMap()).onHub(second).with(digest(12, 12, 60)).unread)
    }

    @Test
    fun aMessageOfOnesOwnKeepsWhatWasLoaded() {
        fun with(count: Int) = space.copy(messagesByChannel = mapOf("general" to (1..count).map { message.copy(seq = it.toLong(), eventId = "e$it") }))
        fun BetaSpace.after(seq: Int) = withEvent(message.copy(seq = seq.toLong(), eventId = "e$seq")).messagesByChannel.getValue("general")
        assertEquals((1L..252L).toList(), with(251).after(252).map { it.seq })
        assertEquals((2L..201L).toList(), with(200).after(201).map { it.seq })
    }

    @Test
    fun aPostThatGoesOutLateLeavesItsChannelUnread() {
        val held = space.copy(
            manifest = space.manifest.copy(channels = listOf(SpaceChannelInfo("general", "general", unreadCount = 3))),
            messagesByChannel = mapOf("general" to listOf(message.copy(seq = 10))), seenSeqByChannel = mapOf("general" to 10L),
        )
        val mine = message.copy(seq = 14, eventId = "mine")
        val elsewhere = held.withEvent(mine, onScreen = false)
        assertEquals(3, elsewhere.unread)
        assertEquals(10L, elsewhere.seenSeqByChannel["general"])
        assertEquals(0, held.withEvent(mine).unread)
    }

    @Test
    fun aChangeToAMessageFromBeforeLeavesNoGap() {
        val later = space.copy(messagesByChannel = mapOf("general" to listOf(message)))
        assertEquals(later, later.withEvent(message.copy(eventId = "old", seq = 2, pinned = true)))
        assertEquals("new", later.withEvent(message.copy(body = "new")).messagesByChannel.getValue("general").single().body)
    }

    @Test
    fun onlyTheOwnersCopyCountsAsComplete() {
        val copied = space.copy(hubsCopiedAtMs = 10_000_000)
        assertEquals(6_400_000, copied.copy(me = "admin").notCopiedSinceMs())
        assertEquals(0, copied.notCopiedSinceMs())
        assertEquals(6_400_000, copied.copy(hubsCopiedByOwner = true).notCopiedSinceMs())
    }

    @Test
    fun anInterruptedMoveIsFinishedOrForgotten() {
        val moving = saved.copy(leavingHubs = mapOf(first to 5L))
        assertEquals(setOf(first), moving.interruptedHubs)
        val old = moving.manifest
        val new = old.copy(activeHubs = listOf(second), manifestRevision = old.manifestRevision + 1)
        val moved = moving.afterInterruptedChange(listOf(old, new), all = false)
        assertEquals(listOf(second), moved.hubs)
        assertEquals(second, moved.activeHubUrl)
        assertEquals(mapOf(first to 5L), moved.leavingHubs)
        assertEquals(emptySet(), moved.interruptedHubs)
        assertEquals(saved, moving.afterInterruptedChange(listOf(old, old), all = true))
        // A new hub that got in keeps its copy. One that didn't has to delete it.
        val third = "https://three.example"
        val adding = moving.copy(leavingHubs = mapOf(first to 5L, third to 6L), hubsCopiedAtMs = 7)
        val added = adding.afterInterruptedChange(listOf(new.copy(activeHubs = listOf(third))), all = false)
        assertEquals(listOf(third) to setOf(first), added.hubs to added.leavingHubs.keys)
        assertEquals(0L, added.hubsCopiedAtMs)
        assertEquals(mapOf(third to 6L), adding.afterInterruptedChange(listOf(old, old), all = true).leavingHubs)
        val backup = saved.copy(leavingHubs = mapOf(third to 6L))
        assertEquals(emptyMap(), backup.afterInterruptedChange(listOf(new.copy(activeHubs = old.activeHubs + third)), all = false).leavingHubs)
        // The hub that didn't answer may be the one that knows.
        assertEquals(moving, moving.afterInterruptedChange(listOf(old), all = false))
    }

    @Test
    fun onlyTheOwnerAndAdminsCopyBetweenHubs() {
        assertTrue(space.isAdmin() && space.isMine)
        assertFalse(space.isAdmin("someone else"))
    }

    @Test
    fun changesAreCopiedAfterAMinuteAndEverythingElseNowAndThen() {
        val copied = SpaceCopy(version = 1, atMs = 0, complete = true)
        assertFalse(copied.isDue(2, 59_000))
        assertTrue(copied.isDue(2, 60_000))
        assertFalse(copied.isDue(1, 60_000))
        assertTrue(copied.isDue(1, 600_000))
        // A hub that didn't answer is not asked every minute.
        assertFalse(copied.copy(complete = false).isDue(2, 60_000))
        assertTrue(copied.copy(atMs = 5_000_000).isDue(1, 4_000_000), "the clock was set back")
        // Whoever waits for the main hub looks less often after a while, but every hour.
        val minute = 60_000L
        val pauses = listOf(5L, 25L, 500L).map { space.copy(mainBackSinceMs = 1).pauseForMainMs(1 + it * minute) / minute }
        assertEquals(listOf(10L, 25L, 60L), pauses)
        assertEquals(10L, space.pauseForMainMs(500 * minute) / minute)
    }

    private fun BetaSpace.on(vararg hubs: String, revision: Long = 2) = copy(manifest = manifest.copy(activeHubs = hubs.toList(), manifestRevision = revision))
    private val saved = space.followingOwner(null) { false }

    @Test
    fun aSpaceFromBeforeKeepsItsHubs() {
        assertEquals(listOf(first, second), saved.hubs)
        assertEquals(emptyList(), saved.offeredHubs)
        // The same when the owner changes the list before this phone has saved which hubs it agreed to.
        val changed = space.on(first, "https://new.example").followingOwner(space) { false }
        assertEquals(listOf(first), changed.hubs)
        assertEquals(listOf("https://new.example"), changed.offeredHubs)
    }

    @Test
    fun theOwnerCannotSendThisPhoneToAHubOfTheirChoice() {
        val added = saved.on(first, second, "https://spy.example").followingOwner(saved) { false }
        assertEquals(listOf(first, second), added.hubs)
        assertEquals(listOf("https://spy.example"), added.offeredHubs)
        assertEquals(first, added.activeHubUrl)
        val moved = saved.on("https://spy.example").followingOwner(saved) { false }
        assertEquals(emptyList(), moved.hubs)
        assertEquals(first, moved.activeHubUrl)
        // Taken off and added again, a hub is a new one.
        assertEquals(listOf(second), added.on(second).followingOwner(added) { false }.let { it.on(second, first).followingOwner(it) { false } }.hubs)
    }

    @Test
    fun aPhoneFollowsToAHubItAlreadyKnows() {
        val moved = saved.on(second).followingOwner(saved) { false }
        assertEquals(second, moved.activeHubUrl)
        assertTrue(moved.messagesByChannel.isEmpty())
        val known = saved.on("https://mine.example").followingOwner(saved) { it == "https://mine.example" }
        assertEquals("https://mine.example", known.activeHubUrl)
        // Somebody may have joined through another address of the hub. That goes on working.
        val alias = saved.copy(activeHubUrl = "https://alias.example")
        assertEquals("https://alias.example", alias.on(second).followingOwner(alias) { false }.activeHubUrl)
    }

    @Test
    fun ownServersCountAsKnown() {
        val before = HaydnAppState(spaces = listOf(saved), spaceHubUrls = listOf("https://mine.example"), relayUrls = emptyList())
        fun follow(app: HaydnAppState, hub: String) = app.copy(spaces = listOf(saved.on(hub))).followingSpaceOwners(app).spaces.single().hubs
        assertEquals(listOf("https://mine.example"), follow(before, "https://mine.example/"))
        assertEquals(emptyList(), follow(before, "https://other.example"))
        assertEquals(listOf("https://other.example"), follow(before.copy(socks5ProxyAddress = "127.0.0.1:9050"), "https://other.example"))
    }

    @Test
    fun aSlowAnswerDoesNotUndoWhatHappenedMeanwhile() {
        fun BetaSpace.shown() = messagesByChannel["general"].orEmpty().singleOrNull()
        fun BetaSpace.with(event: SpaceMessageInfo) = copy(messagesByChannel = mapOf("general" to listOf(event)))
        val mine = message.copy(reactions = mapOf("👍" to listOf("me")))
        val both = message.copy(reactions = mapOf("👍" to listOf("me", "bob")))
        assertEquals(mine, space.withAnswer(space, first, mine, onScreen = true).shown())
        assertEquals(both, space.with(both).withAnswer(space, first, mine, onScreen = true).shown())
        // The text goes, whatever else happened to it.
        val gone = message.copy(body = "", deleted = true)
        assertEquals(gone, space.with(both).withAnswer(space, first, gone, onScreen = true).shown())
        // Another hub answered, so its messages have to be loaded. But not if the Space has moved on by itself.
        assertEquals(space.onHub(second, 0), space.withAnswer(space, second, mine, onScreen = true).copy(leftMainAtMs = 0))
        val moved = space.onHub("https://three.example")
        assertEquals(moved, moved.withAnswer(space, second, mine, onScreen = true))

        fun settings(revision: Long, name: String) = space.manifest.copy(manifestRevision = revision, name = name)
        val renamed = space.copy(manifest = settings(3, "Renamed"), manifestHub = first)
        assertEquals("Mine", space.withAnswer(space, first, settings(2, "Mine")).name)
        assertEquals("Renamed", renamed.withAnswer(space, first, settings(2, "Mine")).name)
        assertEquals("Mine", renamed.withAnswer(space, first, settings(4, "Mine")).name)
        assertEquals(space.onHub(second, 0).copy(manifest = settings(2, "Mine"), manifestHub = second), space.withAnswer(space, second, settings(2, "Mine")).copy(leftMainAtMs = 0))
        assertEquals(moved, moved.withAnswer(space, second, settings(2, "Mine")))
        val behind = renamed.withAnswer(renamed, second, settings(2, "Mine"))
        assertEquals("Renamed" to second, behind.name to behind.activeHubUrl)
        assertEquals(renamed, renamed.withAnswer(renamed, first, settings(99, "Other").copy(spaceId = "b")))
    }

    @Test
    fun aBackupHubCannotChangeOwnerAdminsOrHubList() {
        val general = SpaceChannelInfo("general", "general", "General", kind = SpaceChannelKind.TEXT, privacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED)
        val news = SpaceChannelInfo("news", "news", "News", kind = SpaceChannelKind.TEXT, privacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED)
        val base = space.copy(manifest = space.manifest.copy(manifestRevision = 10, adminAccounts = listOf("admin"), channels = listOf(general)), manifestHub = first)
        val lying = base.manifest.copy(
            manifestRevision = 999_999,
            founderAccountHex = "eve",
            adminAccounts = listOf("eve"),
            activeHubs = listOf(second),
            channels = listOf(general, news),
        )
        val taken = base.takingSettings(second, lying, nowMs = 1_000L)
        assertEquals(base.manifest.founderAccountHex, taken.manifest.founderAccountHex)
        assertEquals(base.manifest.adminAccounts, taken.manifest.adminAccounts)
        assertEquals(base.manifest.activeHubs, taken.manifest.activeHubs)
        assertEquals(listOf(general, news), taken.manifest.channels)
        assertEquals(second, taken.manifestHub)

        // After that, the main hub answers with number 5: all of it is taken.
        val fromMain = base.manifest.copy(manifestRevision = 5, name = "Real", channels = listOf(general))
        val healed = taken.takingSettings(first, fromMain, nowMs = 1_000L)
        assertEquals("Real", healed.name)
        assertEquals(5L, healed.manifest.manifestRevision)
        assertEquals(first, healed.manifestHub)

        // A new main hub that is behind doesn't bring the old list back.
        val moved = base.copy(manifest = base.manifest.copy(activeHubs = listOf(second), manifestRevision = 10), agreedHubs = listOf(second), manifestHub = second)
        val oldFromNewMain = moved.manifest.copy(activeHubs = listOf(first, second), manifestRevision = 5)
        val keptMoved = moved.takingSettings(second, oldFromNewMain, nowMs = 1_000L)
        assertEquals(listOf(second), keptMoved.manifest.activeHubs)
        assertEquals(10L, keptMoved.manifest.manifestRevision)
        assertEquals(second, keptMoved.manifestHub)
        val movedKeepingOld = base.copy(manifest = base.manifest.copy(activeHubs = listOf(second, first), manifestRevision = 10), agreedHubs = listOf(second, first), manifestHub = second)
        val keptBoth = movedKeepingOld.takingSettings(second, oldFromNewMain, nowMs = 1_000L)
        assertEquals(listOf(second, first), keptBoth.manifest.activeHubs)
        assertEquals(10L, keptBoth.manifest.manifestRevision)

        // The user's own handover, answered by a backup, counts right away. The main hub with its lower number doesn't undo it.
        val handed = base.manifest.copy(manifestRevision = 20_000, founderAccountHex = "bob")
        val afterHandover = base.withAnswer(base, second, handed, isOwnChange = true)
        assertEquals("bob", afterHandover.manifest.founderAccountHex)
        assertEquals(first, afterHandover.manifestHub)
        val staleMain = base.manifest.copy(manifestRevision = 11, founderAccountHex = "me")
        assertEquals("bob", afterHandover.takingSettings(first, staleMain, nowMs = 1_000L).manifest.founderAccountHex)

        // After 8 days without the main hub, a backup's list counts.
        val away = base.copy(leftMainAtMs = 1_000L)
        val afterWeek = away.takingSettings(second, lying, nowMs = 1_000L + 8 * 24 * 3_600_000L)
        assertEquals("eve", afterWeek.manifest.founderAccountHex)
        assertEquals(listOf(second), afterWeek.manifest.activeHubs)
    }

    @Test
    fun interruptedChangeIgnoresUnknownHubs() {
        val moving = saved.copy(leavingHubs = mapOf(first to 5L))
        val rogue = moving.manifest.copy(activeHubs = listOf("https://rogue.example"), manifestRevision = moving.manifest.manifestRevision + 1)
        assertEquals(moving, moving.afterInterruptedChange(listOf(rogue), all = false))
    }

    @Test
    fun aPostFromTheMomentTheMainHubReturnsReachesIt() {
        val away = space.onHub(second).copy(waitingPosts = listOf(WaitingPost("general", "Late", eventId = "late", atMs = 5)))
        val late = message.copy(eventId = "late", seq = 3, body = "Late")
        // The other hub took it after the phone had looked what the main hub lacks.
        val posted = away.withAnswer(away, second, late, onScreen = true)
        assertEquals(emptyList(), posted.waitingPosts)
        assertEquals(second, posted.backOn(first, compared = away).activeHubUrl)
        assertEquals(first, posted.backOn(first, compared = posted).activeHubUrl)
        // Its answer comes when the phone is on the main hub again, which gets the same post then.
        val back = away.backOn(first, compared = away)
        assertEquals(first, back.activeHubUrl)
        val waiting = back.withAnswer(away, second, late, onScreen = true)
        assertEquals(listOf("late"), waiting.waitingPosts.map { it.eventId })
        assertEquals(emptyList(), waiting.withAnswer(waiting, first, late, onScreen = true).waitingPosts)
        // Another change to the Space in the meantime doesn't matter, but another move does.
        assertEquals("https://three.example", away.onHub("https://three.example").backOn(first, compared = away).activeHubUrl)
    }

    @Test
    fun aRefreshThatStartedEarlierDoesNotRemoveASpaceJoinedAgain() {
        val app = HaydnAppState(spaces = listOf(space.copy(me = "bob")), activeSpaceId = "s")
        val refresh = SpacesRefresh(app.spaces).apply { removed += "s" }
        assertEquals(emptyList(), refresh.takenInto(app).spaces)
        val again = app.copy(spaces = listOf(space.copy(manifest = space.manifest.copy(manifestRevision = 3))))
        assertEquals(again, refresh.takenInto(again))
        refresh.deleted += "s"
        assertEquals("s", refresh.takenInto(app).deletedSpaces.single().id)
        assertEquals(again, refresh.takenInto(again))
    }

    @Test
    fun aSpaceThatOnlyItsMainHubEndedStaysAndSaysSo() {
        val app = HaydnAppState(spaces = listOf(space), activeSpaceId = "s")
        fun heard(from: HaydnAppState, isOver: Boolean?) = SpacesRefresh(from.spaces).apply { isOver?.let { overOnMain["s"] = it } }.takenInto(from)
        val doubted = heard(app, true)
        assertEquals(listOf(true, emptyList<DeletedSpace>()), listOf(doubted.spaces.single().isOverOnMain, doubted.deletedSpaces))
        assertTrue(heard(doubted, null).spaces.single().isOverOnMain, "it didn't answer")
        assertEquals(app, heard(doubted, false))
    }

    @Test
    fun aDeletedSpaceLeavesANoteUntilAllIsDone() {
        val app = HaydnAppState(spaces = listOf(space), activeSpaceId = "s")
        val gone = app.withoutDeletedSpace("s", waitingFor = listOf(second))
        assertEquals(emptyList(), gone.spaces)
        assertEquals(null, gone.activeSpaceId)
        assertEquals(DeletedSpace("s", "Club", byMe = true, waitingFor = listOf(second)), gone.deletedSpaces.single())
        assertEquals(gone, gone.withoutDeletedSpace("s"))
        val seen = gone.updateDeletedSpace("s") { it.copy(seen = true) }
        assertEquals(1, seen.deletedSpaces.size)
        assertEquals(emptyList(), seen.updateDeletedSpace("s") { it.copy(waitingFor = emptyList()) }.deletedSpaces)
        assertFalse(app.copy(spaces = listOf(space.copy(me = "member"))).withoutDeletedSpace("s").deletedSpaces.single().byMe)

        // A hub did it, but its answer got lost and a refresh finds out. The others may still have it.
        fun refreshed(account: String, asked: Boolean): DeletedSpace {
            val before = app.copy(spaces = listOf(space.copy(me = account, deletionAsked = asked, ownerProof = "proof")))
            return SpacesRefresh(before.spaces).apply { removed += "s"; deleted += "s" }.takenInto(before).deletedSpaces.single()
        }
        assertEquals(space.hubsWithCopy to "proof", refreshed("me", asked = true).let { it.waitingFor to it.ownerProof })
        assertEquals(setOf(first, second), space.hubsWithCopy.toSet())
        // Somebody else had it deleted, for example whoever runs that server.
        for (note in listOf(refreshed("me", asked = false), refreshed("member", asked = true))) assertEquals(emptyList<String>() to "", note.waitingFor to note.ownerProof)
    }

    @Test
    fun aHandoverNoteDropsOnlyNamedServersAndLeavesOldSavesReadable() {
        val third = "https://three.example"
        val pending = space.copy(handover = SpaceHandover("bob", listOf(first, second, third)))
        assertEquals(pending, pending.withHandoverDone("carol", listOf(first)))
        val afterFirst = pending.withHandoverDone("bob", listOf(first))
        assertEquals(SpaceHandover("bob", listOf(second, third)), afterFirst.handover)
        val afterAll = afterFirst.withHandoverDone("bob", listOf(second, third))
        assertNull(afterAll.handover)

        val savedWithoutHandover = """{"manifest":{"space_id":"s","name":"Club"}}"""
        val loaded = Json.decodeFromString<BetaSpace>(savedWithoutHandover)
        assertEquals("s", loaded.id)
        assertNull(loaded.handover)
    }

    @Test
    fun backupCannotTakeOverAfterMainHubIsBack() {
        val leftAt = 1_000_000L
        val eightDaysLater = leftAt + 8 * 24 * 60 * 60_000L
        val base = space.copy(
            manifest = space.manifest.copy(founderAccountHex = "alice", adminAccounts = listOf("alice"), activeHubs = listOf(first, second), manifestRevision = 2),
            activeHubUrl = second,
            leftMainAtMs = leftAt,
            mainBackSinceMs = 0L,
        )
        val hostile = base.manifest.copy(founderAccountHex = "mallory", adminAccounts = listOf("mallory"), activeHubs = listOf(second), manifestRevision = 3)
        // Main still gone after 8 days -> backup may take over.
        val whileGone = base.takingSettings(second, hostile, nowMs = eightDaysLater)
        assertEquals("mallory", whileGone.manifest.founderAccountHex)
        // Main came back recently -> backup cannot take over even 8 days after leaving main.
        val recentBack = base.copy(mainBackSinceMs = eightDaysLater - 24 * 60 * 60_000L).takingSettings(second, hostile, nowMs = eightDaysLater)
        assertEquals("alice", recentBack.manifest.founderAccountHex)
        assertEquals(listOf("alice"), recentBack.manifest.adminAccounts)
        assertEquals(listOf(first, second), recentBack.manifest.activeHubs)
        // Main came back briefly and then died again for over 7 days -> backup may take over.
        val goneAgainAt = leftAt + 60_000L
        val diedAgain = base.copy(mainBackSinceMs = goneAgainAt).takingSettings(second, hostile, nowMs = goneAgainAt + 8 * 24 * 60 * 60_000L)
        assertEquals("mallory", diedAgain.manifest.founderAccountHex)
        // Main was seen alive recently via mainSeenAtMs -> backup cannot take over even >7 days after mainBackSinceMs.
        val stillSeen = base.copy(
            mainBackSinceMs = goneAgainAt,
            mainSeenAtMs = goneAgainAt + 7 * 24 * 60 * 60_000L,
        ).takingSettings(second, hostile, nowMs = goneAgainAt + 8 * 24 * 60 * 60_000L)
        assertEquals("alice", stillSeen.manifest.founderAccountHex)
    }
}
