package chat.haydn.shared

import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Sends what waits in one Space, for one caller at a time. */
internal class PostSender {
    private val lock = Mutex()
    @Volatile private var failures = 0
    val isBusy: Boolean get() = lock.isLocked

    /** [work] says whether everything got through. If not, whoever came meanwhile doesn't try again at once: the next sync does. */
    suspend fun send(work: suspend () -> Boolean) {
        val before = failures
        lock.withLock { if (failures == before && !work()) failures++ }
    }
}

/**
 * What this session knows about keeping Spaces on several hubs in step. [nextAtMs], [nextCleanUpAtMs] and [nextSendAtMs]
 * count from when the phone started, because its clock can be set back.
 */
internal class SpaceHubUpkeep {
    val running = AtomicBoolean()
    val nextAtMs = AtomicLong()
    val copies = mutableMapOf<String, SpaceCopy>()
    /** Hubs that still have to delete something are only asked now and then. */
    val nextCleanUpAtMs = AtomicLong()
    /** The regular copies must not work with a list of hubs that is just changing. */
    val lock = Mutex()
    /** One sender per Space, so that posts keep their order. */
    val sending = ConcurrentHashMap<String, PostSender>()
    val nextSendAtMs = AtomicLong()
    private val changing = ConcurrentHashMap<String, Mutex>()
    private val shown = AtomicReference<Pair<String, String>?>()
    /** Which hubs didn't answer a moment ago. */
    val outages = ServerOutages()
    /** For the hubs of restored Spaces, which one search at a time asks. */
    val restoring = Mutex()
    val restorePauses = RestorePauses()
    /** Spaces whose hub just left a request without an answer, while their open channel may still wait for it. */
    val unanswered = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** One change after the other in each Space. Always outside the transaction lock. */
    suspend fun <T> inTurn(spaceId: String, work: suspend () -> T): T = changing.computeIfAbsent(spaceId) { Mutex() }.withLock { work() }

    /** Runs [work] for as long as a channel is on the screen. */
    suspend fun whileOnScreen(spaceId: String, channelId: String, work: suspend () -> Unit) {
        val here = spaceId to channelId
        shown.set(here)
        // The next channel may already be open when this one is done closing.
        try { work() } finally { shown.compareAndSet(here, null) }
    }

    fun channelOnScreen(spaceId: String): String? = shown.get()?.takeIf { it.first == spaceId }?.second
}

/** Hubs of restored Spaces that didn't answer are asked again after a minute, then after twice as long each time, up to an hour. */
internal class RestorePauses {
    private class Pause(val sinceMs: Long, val lengthMs: Long)
    private val pauses = ConcurrentHashMap<String, Pause>()

    // The clock may have been set back.
    fun isOver(hub: String, nowMs: Long): Boolean = pauses[hub]?.let { nowMs - it.sinceMs !in 0..<it.lengthMs } ?: true

    /** While the phone is [offline] nobody can answer, which says nothing about the hub. */
    fun failed(hub: String, nowMs: Long, offline: Boolean) {
        val before = pauses[hub]?.lengthMs
        pauses[hub] = Pause(nowMs, if (before == null) FIRST_MS else if (offline) before else minOf(before * 2, LONGEST_MS))
    }

    fun end(hub: String) { pauses.remove(hub) }

    private companion object {
        const val FIRST_MS = 60_000L
        const val LONGEST_MS = 60 * 60_000L
    }
}

private const val CLEAN_UP_EVERY_MS = 30 * 60_000L

/** Called with every sync, and doesn't hold it up. */
internal fun AndroidHaydnBetaController.reopenRestoredSpaces() {
    if (state.value.waitingSpaces.isEmpty() || spaceHubUpkeep.restoring.isLocked) return
    controllerScope.launch { spaceHubUpkeep.restoring.withLock { askHubsOfRestoredSpaces() } }
}

/** The Space that somebody chose while setting up the account. Its server may not answer yet. */
internal fun AndroidHaydnBetaController.joinWaitingSpace() {
    val link = bundle.spaceToJoin.ifEmpty { return }
    if (!state.value.isOnboarded || spaceHubUpkeep.restoring.isLocked) return
    controllerScope.launch {
        spaceHubUpkeep.restoring.withLock {
            val invite = SpaceInviteLink.parse(link)
            val hub = invite?.hubUrl.orEmpty()
            val pauses = spaceHubUpkeep.restorePauses
            // Somebody may have left it again, or be deleting the account.
            if (bundle.spaceToJoin != link || state.value.accountDeletion != null || !pauses.isOver(hub, System.currentTimeMillis())) return@withLock
            val done = invite == null || state.value.spaces.any { it.id == invite.spaceId } || try {
                joinSpaceNow(invite.spaceId, invite.inviteCode, invite.hubUrl, invite.backupHubs)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                isFinalAnswer(e)
            }
            if (done) {
                pauses.end(hub)
                serializedTx { if (bundle.spaceToJoin == link) commitBundle(bundle.copy(spaceToJoin = "")) }
            } else pauses.failed(hub, System.currentTimeMillis(), offline = !state.value.relayConnected)
        }
    }
}

/** The Space is gone, moved or full, or doesn't take this invite. Asking again would change nothing. */
internal fun isFinalAnswer(why: Exception): Boolean = why is NotDoneException || (why is SpaceHttpStatusException && why.statusCode in listOf(400, 403, 404, 507))

/** The user asked for it, so the pause of its hub is over. */
internal suspend fun AndroidHaydnBetaController.retryWaitingSpaceNow(spaceId: String) {
    val hub = state.value.waitingSpaces.firstOrNull { it.spaceId == spaceId }?.hubUrl ?: return
    spaceHubUpkeep.restoring.withLock {
        spaceHubUpkeep.restorePauses.end(hub)
        spaceHubUpkeep.outages.forget(hub)
        askHubsOfRestoredSpaces(only = hub)
    }
    if (state.value.waitingSpaces.any { it.spaceId == spaceId }) throw NotDoneException("The server still doesn’t answer. Haydn tries again later.")
}

private suspend fun AndroidHaydnBetaController.askHubsOfRestoredSpaces(only: String? = null) {
    val pauses = spaceHubUpkeep.restorePauses
    val now = System.currentTimeMillis()
    val waiting = state.value.waitingSpaces.groupBy { it.hubUrl }.filterKeys { (only == null || it == only) && pauses.isOver(it, now) }
    if (waiting.isEmpty() || state.value.accountDeletion != null) return
    val listings = SpaceListings { spaceClient().listSpaces(listOf(it), state.value.meAccountIdHex).second }
    listings.askAll(waiting.keys)
    for ((hub, entries) in waiting) {
        // Signing in could bring back an account that is just being deleted.
        if (state.value.accountDeletion != null) return
        // The hub's list also carries the current invite code, which may have changed since the backup.
        val mine = listings.of(hub).getOrNull()
        val left = if (mine == null) entries else entries.filter { entry ->
            quietly { reopenSpace(entry, spaceClient().findIn(mine, hub, state.value.meAccountIdHex, entry.spaceId)) } == null
        }
        if (left.isEmpty()) pauses.end(hub)
        else pauses.failed(hub, System.currentTimeMillis(), offline = !state.value.relayConnected)
    }
}

/**
 * Null if the account isn't in the Space any more. Fails if the hub may only have left it out of [listed] because this app
 * can't read it. A hub that forgot it there still answers as to a member.
 */
internal suspend fun HttpSpaceClient.findIn(listed: List<SpaceManifestInfo>, hub: String, me: String, spaceId: String): SpaceManifestInfo? {
    listed.firstOrNull { it.spaceId == spaceId }?.let { return it }
    return try {
        manifest(hub, me, spaceId).takeIf { it.spaceId == spaceId && it.isForMember }
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode != 404 && e.statusCode != 410) throw e
        null
    }
}

/**
 * Copies this account's own Spaces between their hubs, and moves back to a Space's first hub once it answers again.
 * Runs next to message sync and never holds it up.
 */
internal fun AndroidHaydnBetaController.keepSpaceHubsInStep() {
    val now = SystemClock.elapsedRealtime()
    val app = state.value
    val cleanUp = now >= spaceHubUpkeep.nextCleanUpAtMs.get() &&
        (app.spaces.any { it.leavingHubs.isNotEmpty() } || app.deletedSpaces.any { it.waitingFor.isNotEmpty() })
    if ((app.spaces.none { it.hubs.size > 1 } && !cleanUp) || now < spaceHubUpkeep.nextAtMs.get()) return
    if (!spaceHubUpkeep.running.compareAndSet(false, true)) return
    spaceHubUpkeep.nextAtMs.set(now + SpaceCopy.CHECK_EVERY_MS)
    controllerScope.launch {
        try {
            spaceHubUpkeep.lock.withLock {
                // First, because a hub that was taken off must not get the Space back from an old list.
                if (cleanUp) {
                    spaceHubUpkeep.nextCleanUpAtMs.set(now + CLEAN_UP_EVERY_MS)
                    state.value.spaces.filter { it.leavingHubs.isNotEmpty() }.forEach { runCatching { finishLeaving(it.id) } }
                    finishDeletingSpaces()
                }
                val listings = SpaceListings { spaceClient().listSpaces(listOf(it), state.value.meAccountIdHex).second }
                for (space in state.value.spaces.filter { it.hubs.size > 1 && it.interruptedHubs.isEmpty() }) runCatching { keepInStep(space.id, listings) }
            }
        } finally {
            spaceHubUpkeep.running.set(false)
        }
    }
}

private suspend fun AndroidHaydnBetaController.keepInStep(spaceId: String, listings: SpaceListings) {
    val space = serializedTx { bundle.appState.spaces.firstOrNull { it.id == spaceId } } ?: return
    val me = state.value.meAccountIdHex
    val first = space.hubs.first()
    val away = space.activeHubUrl.isNotBlank() && space.activeHubUrl != first
    if (away) {
        val back = listings.of(first).getOrNull()
        if (back?.any { it.spaceId == space.id } != true) {
            val there = if (back == null) null else runCatching { spaceClient().hasSpace(first, me, space.id) }
            if (there?.saysDeleted() == true) {
                serializedTx { commitBundle(bundle.copy(appState = bundle.appState.withoutDeletedSpace(space.id))) }
                spaceHubUpkeep.nextCleanUpAtMs.set(0)
            } else if (space.joinMainWith.isNotEmpty() && there?.getOrNull() == true) {
                joinOnMain(space, first)
            }
            return
        }
        if (space.joinMainWith.isNotEmpty()) serializedTx { changeSpaceLocked(space.id) { it.copy(joinMainWith = "") } }
        val now = System.currentTimeMillis()
        if (space.mainBackSinceMs != 0L && spaceHubUpkeep.copies[space.id]?.isDue(space.copyVersion, now) == false) return
        // What was sent meanwhile goes first, so nobody comes back to a gap.
        val inStep = space.isAdmin(me) && copyBetweenHubs(space, first) == space.hubs.size - 1
        // Also after the wait, because the main hub can have been away once more.
        val hasAll = if (inStep) true else spaceClient().bringPostsTo(first, space, me, now)
        if (hasAll != true && space.waitsForMain(now)) {
            // Looking reads a lot, so new messages don't make it look sooner.
            val pauseMs = if (hasAll == null) SpaceCopy.UNCHANGED_MS else space.pauseForMainMs(now)
            spaceHubUpkeep.copies[space.id] = SpaceCopy(space.copyVersion, now, complete = false, pauseMs)
            if (space.mainBackSinceMs == 0L) serializedTx {
                changeSpaceLocked(space.id) { if (it.activeHubUrl == space.activeHubUrl) it.copy(mainBackSinceMs = now) else it }
            }
            return
        }
        spaceHubUpkeep.copies.remove(space.id)
        // If it stays, the next round looks again.
        serializedTx { changeSpaceLocked(space.id) { it.backOn(first, compared = space, me) } }
        return
    }
    if (!space.isAdmin(me)) return
    val now = System.currentTimeMillis()
    val version = space.copyVersion
    if (spaceHubUpkeep.copies[space.id]?.isDue(version, now) == false) return
    val complete = copyBetweenHubs(space, first) == space.hubs.size - 1
    spaceHubUpkeep.copies[space.id] = SpaceCopy(version, now, complete)
}

/** Otherwise nobody there sees what this account writes until an admin's phone has copied its membership. */
private suspend fun AndroidHaydnBetaController.joinOnMain(space: BetaSpace, main: String) {
    try {
        spaceClient().joinSpace(listOf(main), state.value.meAccountIdHex, space.id, space.joinMainWith, state.value.nameInSpaces) {}
    } catch (e: SpaceHttpStatusException) {
        // The code was changed, or an admin doesn't want this account there.
        if (e.statusCode !in 400..499 || e.statusCode in setOf(401, 408, 429)) return
    }
    // Only once. Whoever is taken out of the Space later must not come back by itself.
    serializedTx { changeSpaceLocked(space.id) { it.copy(joinMainWith = "") } }
}

/** Where nobody noted when an outage began, only channels with a message in this time are looked at. */
private const val OUTAGE_POSTS_MS = 7 * 24 * 60 * 60_000L

/** How far back one try looks in a channel, in pages of 200 posts. */
private const val OUTAGE_PAGES = 50

/**
 * Returns whether [main] has the newest posts of the hub that a Space is on, or null if that couldn't be found out. Only an
 * admin's phone can bring those of others, but everybody can send their own again: a post keeps its ID, so it stays one
 * post. Looks at everything since this phone left the main hub, because a gap can be behind posts that are on both.
 */
internal suspend fun HttpSpaceClient.bringPostsTo(main: String, space: BetaSpace, me: String, nowMs: Long): Boolean? {
    val here = space.activeHubUrl
    val sinceMs = space.leftMainAtMs.takeIf { it > 0L }?.minus(SpaceCopy.OVERLAP_MS)
    val channels = space.manifest.channels.filter { space.supportsHostedText(it.channelId) }.associateBy { it.channelId }
    var hasAll = true
    var tooSoon = false
    // This phone may have been on another one before, when that one failed too.
    for (hub in space.hubs - main - here + here) {
        val digests = channels.keys.chunked(200).flatMap { ids ->
            quietly { fetchDigests(hub, me, ids.map { Triple(space.id, it, 0L) }) }
                // A hub that fails may only do so for a moment, and still have the only copy of something. The wait ends
                // after a day anyway. Posts on one that isn't used any more come with an admin's phone.
                ?: if (hub == here) return null else emptyList()
        }
        for (id in digests.filter { it.latestAtMs > (sinceMs ?: (nowMs - OUTAGE_POSTS_MS)) }.map { it.channelId }) {
            val channel = channels[id] ?: continue
            val missing = try {
                missingPosts(hub, main, me, space.id, id, sinceMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Deleted or closed meanwhile.
                if ((e as? SpaceHttpStatusException)?.statusCode in setOf(403, 404) || hub != here) continue
                return null
            }
            if (missing.hasOthers) hasAll = false
            for (post in missing.own) {
                try {
                    postMessage(listOf(main), me, space.id, id, post.eventId, post.body, channel.privacyTier, post.replyToEventId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val status = (e as? SpaceHttpStatusException)?.statusCode
                    // Slow mode counts for this channel only.
                    if (status == 429) {
                        tooSoon = true
                        break
                    }
                    if (status !in 400..499 || status in setOf(401, 408)) return null
                    // This account may not post there any more, but an admin's phone can still bring it.
                    if (status == 403) hasAll = false
                }
            }
        }
    }
    return if (tooSoon) null else hasAll
}

private class MissingPosts(
    /** The oldest first. */
    val own: List<SpaceMessageInfo>,
    /** Or there is more than this looked at. */
    val hasOthers: Boolean,
)

/** The posts of a channel that [here] has and [main] doesn't. Goes back until a whole page is on both, and at least to [sinceMs]. */
private suspend fun HttpSpaceClient.missingPosts(here: String, main: String, me: String, spaceId: String, channelId: String, sinceMs: Long?): MissingPosts {
    suspend fun page(hub: String, before: Long) = fetchEventsBefore(listOf(hub), me, spaceId, channelId, before, limit = 200).second.events
    // After a restore a hub's numbers start higher, so often only an empty page shows that there is nothing before.
    fun List<SpaceMessageInfo>.isStart() = isEmpty() || first().seq <= 1
    var there = page(main, Long.MAX_VALUE)
    var isWhole = there.isStart()
    var before = Long.MAX_VALUE
    var own = emptyList<SpaceMessageInfo>()
    var hasOthers = false
    repeat(OUTAGE_PAGES) {
        val posts = page(here, before)
        val oldest = posts.firstOrNull() ?: return MissingPosts(own, hasOthers)
        var more = OUTAGE_PAGES
        while (!isWhole && there.first().createdAtMs > oldest.createdAtMs && more-- > 0) {
            val older = page(main, there.first().seq)
            isWhole = older.isStart()
            there = older + there
        }
        // Nobody knows what the main hub has before that. A post that it has already doesn't get there twice.
        if (!isWhole && there.first().createdAtMs > oldest.createdAtMs) {
            val known = there.mapTo(HashSet()) { it.eventId }
            return MissingPosts(posts.filter { !it.deleted && it.authorAccountHex == me && it.eventId !in known } + own, hasOthers = true)
        }
        val new = posts.missingIn(there, isWhole)
        own = new.filter { it.authorAccountHex == me } + own
        if (new.any { it.authorAccountHex != me }) hasOthers = true
        if (new.isEmpty() && (sinceMs == null || oldest.createdAtMs < sinceMs) || oldest.seq <= 1) return MissingPosts(own, hasOthers)
        before = oldest.seq
    }
    return MissingPosts(own, hasOthers = true)
}

/** Those that [there], the newest posts of another hub, should have. What is older than those may still be there, unless [isWhole]. */
private fun List<SpaceMessageInfo>.missingIn(there: List<SpaceMessageInfo>, isWhole: Boolean): List<SpaceMessageInfo> {
    val known = there.mapTo(HashSet()) { it.eventId }
    val sinceMs = if (isWhole) 0L else there.first().createdAtMs
    return filter { !it.deleted && it.eventId !in known && it.createdAtMs >= sinceMs }
}

/**
 * Brings every hub of a Space up to date with the others through [main], and returns how many of them then have the same.
 * Only hubs in the Space's own settings take part, so its members and messages never reach another one.
 */
internal suspend fun AndroidHaydnBetaController.copyBetweenHubs(space: BetaSpace, main: String): Int {
    val startedAtMs = System.currentTimeMillis()
    val same = spaceClient().copyBetween(space, main, state.value.meAccountIdHex) {
        serializedTx { changeSpaceLocked(space.id) { it.withNothingCopied() } }
    }
    if (same == space.hubs.count { it != main }) serializedTx {
        val me = state.value.meAccountIdHex
        changeSpace(space.id) { it.copy(hubsCopiedAtMs = startedAtMs, hubsCopiedByOwner = it.manifest.founderAccountHex == me) }
    }
    return same
}

/** [beforeFilling] is called before a hub gets the Space from the start. */
internal suspend fun HttpSpaceClient.copyBetween(space: BetaSpace, main: String, me: String, beforeFilling: suspend () -> Unit): Int {
    val client = this
    val byOwner = me == space.manifest.founderAccountHex
    val since = space.notCopiedSinceMs(me)
    val others = space.hubs.filterNot { it == main }
    val empty = mutableSetOf<String>()
    val damaged = mutableSetOf<String>()
    // Read from the main hub itself: this phone may have taken its copy from another one meanwhile.
    val trusted = runCatching { client.listSpaces(listOf(main), me).second.firstOrNull { it.spaceId == space.id } }
        .onFailure { if (it is CancellationException) throw it }.getOrNull() ?: space.manifest
    val answered = others.filter { hub ->
        try {
            // First collect what the others took while the main hub was away. Another hub may bring messages,
            // but not a new owner or admins.
            if (!client.copy(hub, main, me, space.id, since) { trusted.sameOwnerAndAdmins(it) }.hasAll(byOwner)) damaged += hub
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            // It has no copy yet, or doesn't know the new owner yet. It gets everything.
            val behind = e.statusCode == 404 || e.statusCode == 403
            if (behind) empty += hub
            behind
        } catch (_: Exception) {
            false
        }
    }
    if (empty.isNotEmpty()) beforeFilling()
    // Once a damaged channel is repaired, its older messages have to be copied too.
    return answered.count { hub ->
        val copied = quietly { client.copy(main, hub, me, space.id, if (hub in empty) 0L else since) { true } }
        // Not all of a large Space at once. The rest follows with the next copies.
        quietly { client.bringFiles(hub, main, me, space.id, FILES_PER_COPY) }
        quietly { client.bringFiles(main, hub, me, space.id, FILES_PER_COPY) }
        copied != null && copied.sameSettings && copied.hasAll(byOwner) && hub !in damaged
    }
}

private class CopiedSpace(
    /** Both hubs have the same members and settings now. */
    val sameSettings: Boolean,
    /** The first hub has no damaged channel, whose messages it can't give. */
    private val wasReadable: Boolean,
    /** The second hub took every message. It can't if its own channel is damaged. */
    val tookAll: Boolean,
) {
    /** Hubs always leave out unsigned messages from others than the owner, so that says nothing. */
    fun hasAll(byOwner: Boolean) = wasReadable && (tookAll || !byOwner)
}

/** Copies in parts. The first one also has the members and settings, if they are [trusted]. */
private suspend fun HttpSpaceClient.copy(
    from: String, to: String, me: String, spaceId: String, sinceMs: Long, trusted: (SpaceManifestInfo) -> Boolean,
): CopiedSpace {
    var page = ""
    var same = false
    var readable = true
    var tookAll = true
    do {
        val part = exportReplicationSnapshot(from, me, spaceId, sinceMs, page)
        val theirs = part.head.manifest.takeIf { page.isEmpty() }
        val (ours, leftOut) = if (theirs != null && trusted(theirs)) applyCopy(to, me, spaceId, part.raw)
            else applyReplicationSnapshot(to, me, spaceId, part.raw, messagesOnly = true)
        if (theirs != null) same = theirs == ours
        if (theirs != null && ours.icon.isNotEmpty()) bringIcon(from, to, me, spaceId, ours.icon)
        if (part.head.unreadable.isNotEmpty()) readable = false
        // Nobody misses the messages of a channel that was deleted on the second hub.
        val channels = ours.channels.map { it.channelId }.toSet()
        if (leftOut > part.head.messages.filterKeys { it !in channels }.values.sumOf { it.size }) tookAll = false
        page = part.head.nextPage
    } while (page.isNotEmpty())
    return CopiedSpace(same, readable, tookAll)
}

private const val FILES_PER_COPY = 30L * 1024 * 1024

/** The settings only have its hash. A hub from before 28 December 2026 has none. */
private suspend fun HttpSpaceClient.bringIcon(from: String, to: String, me: String, spaceId: String, icon: String) {
    if (!iconsThere.add("$to|$icon") || picture(listOf(to), me, spaceId, icon) != null) return
    try {
        picture(listOf(from), me, spaceId, icon)?.let { putPicture(to, me, spaceId, it) } ?: iconsThere.remove("$to|$icon")
    } catch (e: Exception) {
        iconsThere -= "$to|$icon"
        if (e !is SpaceHttpStatusException) throw e
    }
}

/**
 * Brings the files that posts on [to] name and that only [from] has, up to [mostBytes] of them. True once it has all that
 * can be had. A hub from before December 2026 has no files.
 */
internal suspend fun HttpSpaceClient.bringFiles(from: String, to: String, me: String, spaceId: String, mostBytes: Long): Boolean {
    var left = mostBytes
    val gone = mutableSetOf<String>()
    while (true) {
        val missing = try {
            missingFiles(to, me, spaceId).filter { it.id !in gone }
        } catch (e: SpaceHttpStatusException) {
            if (e.statusCode == 404) return true else throw e
        }
        if (missing.isEmpty()) return true
        for (file in missing) {
            if (left < file.size) return false
            val content = file(listOf(from), me, spaceId, file.channelId, file.id)
            if (content == null) {
                gone += file.id
                continue
            }
            left -= content.size
            withContext(Dispatchers.IO) { putFile(to, me, spaceId, file.channelId, file.id, content) }
        }
    }
}

private fun SpaceManifestInfo.sameOwnerAndAdmins(other: SpaceManifestInfo): Boolean =
    other.founderAccountHex == founderAccountHex && other.adminAccounts.toSet() == adminAccounts.toSet()

/** A hub merges members and settings with its own, but not all of them from everybody. It can still take the messages. */
private suspend fun HttpSpaceClient.applyCopy(hub: String, me: String, spaceId: String, copy: String): Pair<SpaceManifestInfo, Int> =
    try {
        applyReplicationSnapshot(hub, me, spaceId, copy)
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode != 409) throw e
        applyReplicationSnapshot(hub, me, spaceId, copy, messagesOnly = true)
    }

/**
 * Puts a Space on [wanted], the main hub first. The new hubs get everything before anybody is sent there, and a hub that
 * is taken off gives back what only it has before it deletes its copy. If that has to wait, the upkeep goes on with it.
 */
internal suspend fun AndroidHaydnBetaController.changeSpaceHubsNow(spaceId: String, wanted: List<String>) {
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(wanted, emptyList())
    if (hubs.isEmpty() || hubs.size != wanted.size) throw NotDoneException("Enter an address starting with https://")
    if (hubs.size > MAX_SPACE_HUBS) throw NotDoneException("A Space can be on up to $MAX_SPACE_HUBS servers.")
    spaceHubUpkeep.lock.withLock {
        val app = state.value
        val me = app.meAccountIdHex
        val space = app.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("This Space is gone.")
        if (space.manifest.founderAccountHex != me) throw NotDoneException("Only the owner can change the servers of a Space.")
        val before = space.listedHubs.ifEmpty { listOf(space.activeHubUrl) }
        if (hubs == before) return
        val client = spaceClient()
        val source = before.firstOrNull { hub ->
            quietly { client.listSpaces(listOf(hub), me).second.any { it.spaceId == spaceId && it.founderAccountHex == me } } == true
        } ?: throw NotDoneException("None of this Space’s servers answered. Nothing was changed.")
        // What the other hubs took while this one was away.
        quietly { copyBetweenHubs(space, source) }
        // One of them may have lost its copy, and got only a part of it now.
        val now = state.value.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("This Space is gone.")
        val sinceMs = minOf(space.notCopiedSinceMs(me), now.notCopiedSinceMs(me))
        var complete = true
        val returning = mutableSetOf<String>()
        val startedAtMs = System.currentTimeMillis()
        for (hub in hubs - before.toSet()) {
            val copied = try {
                client.copyToNew(source, hub, me, spaceId) {
                    // Whatever happens next, the upkeep has it delete its copy unless it got into the list.
                    val noted = mapOf(hub to startedAtMs - SpaceCopy.OVERLAP_MS)
                    serializedTx { changeSpace(spaceId) { it.copy(leavingHubs = noted + it.leavingHubs) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                spaceHubUpkeep.nextCleanUpAtMs.set(0)
                throw NotDoneException("$hub didn’t take the Space. Nothing was changed.")
            }
            if (copied == null) returning += hub
            if (copied != true) complete = false
        }
        // If the first one had a damaged channel, the others bring all they have.
        val removed = (before - hubs.toSet()).associateWith { if (complete) sinceMs else 0L }
        var noted = emptyMap<String, Long>()
        serializedTx {
            changeSpace(spaceId) {
                noted = it.leavingHubs
                // If the answer gets lost, the upkeep has to know that a hub lacks something.
                it.copy(leavingHubs = noted + removed, hubsCopiedAtMs = if (complete) it.hubsCopiedAtMs else 0L)
            }
        }
        val manifest = try {
            client.changeHubs(source, me, spaceId, hubs, leaving = source.takeIf { it !in hubs })
        } catch (e: IOException) {
            val status = (e as? SpaceHttpStatusException)?.statusCode
            // Otherwise it may have done it, and the upkeep finds out.
            if (status in 400..499) serializedTx { changeSpace(spaceId) { it.copy(leavingHubs = noted) } }
            spaceHubUpkeep.nextCleanUpAtMs.set(0)
            throw if (status == 404) NotDoneException("This Space’s server is too old for this. Nothing was changed.") else e
        }
        serializedTx {
            changeSpace(spaceId) {
                it.copy(
                    manifest = manifest, agreedHubs = hubs, leavingHubs = it.leavingHubs - hubs.toSet(),
                    hubsCopiedAtMs = if (complete) it.hubsCopiedAtMs else 0L,
                ).onHub(hubs.first())
            }
        }
        for (hub in hubs - source) quietly { client.copy(source, hub, me, spaceId, if (hub in returning) 0L else sinceMs) { true } }
        finishLeaving(spaceId)
    }
}

/**
 * Gives a new hub all of a Space, and returns whether everything arrived. Null if the Space was taken off that hub before:
 * it only opens it again once it is in the list. [beforeCopying] is called if the hub hasn't got the Space yet.
 */
internal suspend fun HttpSpaceClient.copyToNew(source: String, hub: String, me: String, spaceId: String, beforeCopying: suspend () -> Unit): Boolean? {
    // If it is there, this may be another address of the same hub, which must not delete it.
    val there = listSpaces(listOf(hub), me).second.firstOrNull { it.spaceId == spaceId }
    if (there == null) beforeCopying()
    return try {
        copy(source, hub, me, spaceId, 0L) { true }.hasAll(byOwner = true)
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode != 409 || there == null || hub in BetaSpace(there).listedHubs) throw e
        null
    }
}

/**
 * The phone may have stopped, or got no answer, while it changed the list of hubs. Finds out whether that happened.
 * Returns whether every hub answered, or null if none did.
 */
private suspend fun AndroidHaydnBetaController.settleInterruptedChange(space: BetaSpace): Boolean? {
    val me = state.value.meAccountIdHex
    val asked = space.listedHubs
    val lists = asked.mapNotNull { hub -> quietly { spaceClient().listSpaces(listOf(hub), me).second } }
    val answers = lists.mapNotNull { list -> list.firstOrNull { it.spaceId == space.id && it.founderAccountHex == me } }
    if (answers.isNotEmpty()) serializedTx { changeSpace(space.id) { it.afterInterruptedChange(answers, all = answers.size == asked.size) } }
    return if (lists.isEmpty()) null else answers.size == asked.size
}

/** Collects the last messages from hubs that were taken off a Space, and has them delete their copy. */
private suspend fun AndroidHaydnBetaController.finishLeaving(spaceId: String) {
    val me = state.value.meAccountIdHex
    fun current() = state.value.spaces.firstOrNull { it.id == spaceId && it.manifest.founderAccountHex == me }
    // A hub that was just added is among them too, and must not delete its copy if it got into the list.
    val isSettled = current()?.takeIf { it.leavingHubs.isNotEmpty() }?.let { settleInterruptedChange(it) } ?: return
    val space = current() ?: return
    val hubs = space.listedHubs
    val main = hubs.firstOrNull() ?: return
    val client = spaceClient()
    val done = space.leavingHubs.filterKeys { it !in hubs }.filter { (hub, sinceMs) ->
        try {
            client.clearOut(hub, main, me, spaceId, hubs, sinceMs, isSettled)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            (e.statusCode == 404 || e.statusCode == 410) && client.isWithout(hub, me, spaceId)
        } catch (_: Exception) {
            false
        }
    }
    if (done.isNotEmpty()) serializedTx { changeSpace(spaceId) { it.copy(leavingHubs = it.leavingHubs - done.keys) } }
}

/**
 * Has [hub] give [main] what only it has, and then delete its copy. False while [main] can't take or show everything.
 * [isSettled] says that no hub can have a newer list than [hubs].
 */
internal suspend fun HttpSpaceClient.clearOut(
    hub: String, main: String, me: String, spaceId: String, hubs: List<String>, sinceMs: Long, isSettled: Boolean = true,
): Boolean {
    try {
        changeHubs(hub, me, spaceId, hubs, leaving = hub)
    } catch (e: SpaceHttpStatusException) {
        when (e.statusCode) {
            // It was away when this account became the owner.
            403 -> applyReplicationSnapshot(hub, me, spaceId, ownerProof(main, me, spaceId)?.ifEmpty { null } ?: throw e)
            // It got a copy, but the change that adds it was refused. A hub can only leave a list that it is in.
            400 -> if (isSettled) changeHubs(hub, me, spaceId, listOf(hub)) else throw e
            else -> throw e
        }
        changeHubs(hub, me, spaceId, hubs, leaving = hub)
    }
    val since = try {
        // Asks for no messages. A damaged channel can't take any, and this hub may have the only copy of the older ones too.
        if (exportReplicationSnapshot(main, me, spaceId, Long.MAX_VALUE, "").head.unreadable.isNotEmpty()) return false
        sinceMs
    } catch (e: SpaceHttpStatusException) {
        // It lost messages, for example because it was restored from a backup, or doesn't know its new owner yet.
        if (e.statusCode != 404 && e.statusCode != 403) throw e
        0L
    }
    if (!copy(hub, main, me, spaceId, since) { true }.tookAll) return false
    // It has the only copy of some. A large Space takes several times.
    if (!bringFiles(hub, main, me, spaceId, 4 * FILES_PER_COPY)) return false
    changeHubs(hub, me, spaceId, hubs, leaving = hub, erase = true)
    return true
}

internal fun AndroidHaydnBetaController.useOfferedSpaceHubsLocked(spaceId: String, hubs: List<String>) = changeSpace(spaceId) { space ->
    val agreed = space.copy(agreedHubs = space.hubs + space.offeredHubs.filter { it in hubs })
    if (space.activeHubUrl in space.listedHubs || agreed.hubs.isEmpty()) agreed else agreed.onHub(agreed.hubs.first())
}

private fun AndroidHaydnBetaController.changeSpace(spaceId: String, change: (BetaSpace) -> BetaSpace) {
    val app = bundle.appState
    commitBundle(bundle.copy(appState = app.copy(spaces = app.spaces.map { if (it.id == spaceId) change(it) else it })))
}

/** Null if it failed. */
internal suspend fun <T> quietly(work: suspend () -> T): T? = try {
    work()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
