package chat.haydn.shared

import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.delay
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

/** When posts that couldn't be sent are tried again. A new connection is always worth a try: the last one may have failed because it just ended. */
internal class PostTries {
    private var nextAtMs = 0L
    private var tries = 0
    private var network = -1

    /** [network] goes up each time the phone gets a connection. If this is true, the caller tries now. */
    @Synchronized
    fun isDue(nowMs: Long, network: Int): Boolean {
        if (network != this.network) tries = 0 else if (nowMs < nextAtMs) return false
        this.network = network
        tries++
        nextAtMs = nowMs + (tries * SEND_AGAIN_MS).coerceAtMost(6 * SEND_AGAIN_MS)
        return true
    }

    @Synchronized
    fun waitMs(nowMs: Long): Long = (nextAtMs - nowMs).coerceAtLeast(0)

    @Synchronized
    fun nothingWaits() { tries = 0 }

    private companion object {
        const val SEND_AGAIN_MS = 10_000L
    }
}

/**
 * What this session knows about keeping Spaces on several hubs in step. [nextAtMs] and [nextCleanUpAtMs]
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
    @Volatile var background: Job? = null
    @Volatile var calls = RunningCalls()
    /** Spaces to copy to their other hubs right away, drained by [keepSpaceHubsInStep]. */
    val copySoon: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** For what the user asked for. The upkeep goes on later. */
    suspend fun <T> forUser(work: suspend () -> T): T {
        background?.let { it.cancel(); calls.cut(); it.join() }
        return lock.withLock { work() }
    }
    /** One sender per Space, so that posts keep their order. */
    val sending = ConcurrentHashMap<String, PostSender>()
    val postTries = PostTries()
    private val changing = ConcurrentHashMap<String, Mutex>()
    private val shown = AtomicReference<Pair<String, String>?>()
    /** Which hubs didn't answer a moment ago. */
    val outages = ServerOutages()
    /** One Space after the other is joined or opened again by itself. */
    val restoring = Mutex()
    val restorePauses = RestorePauses()
    /** See `SpaceTurns.kt`. */
    val takingTurn = AtomicBoolean()
    /** Restored chats don't wait for Spaces. */
    val takingChats = AtomicBoolean()
    /** Only one chat at a time, also if a short use begins meanwhile. */
    val chatTurn = Mutex()
    /** Spaces whose hub just left a request without an answer, while their open channel may still wait for it. */
    val unanswered = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** When each Space was last asked for news, counted from when the phone started. */
    val askedAtMs = ConcurrentHashMap<String, Long>()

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

/** For Spaces whose hubs didn't answer, by the name of their turn. They are asked again after a minute (or a chosen first pause), then after twice as long each time, up to an hour. */
internal class RestorePauses {
    private class Pause(val sinceMs: Long, val lengthMs: Long)
    private val pauses = ConcurrentHashMap<String, Pause>()

    // The clock may have been set back.
    fun isOver(name: String, nowMs: Long): Boolean = pauses[name]?.let { nowMs - it.sinceMs !in 0..<it.lengthMs } ?: true

    /** While the phone is [offline] nobody can answer, which says nothing about the hub. */
    fun failed(name: String, nowMs: Long, offline: Boolean, firstMs: Long = FIRST_MS) {
        val before = pauses[name]?.lengthMs
        pauses[name] = Pause(nowMs, if (before == null) firstMs else if (offline) before else minOf(before * 2, LONGEST_MS))
    }

    fun end(name: String) { pauses.remove(name) }

    private companion object {
        const val FIRST_MS = 60_000L
        const val LONGEST_MS = 60 * 60_000L
    }
}

private const val CLEAN_UP_EVERY_MS = 30 * 60_000L

/** Whether a server says that a Space isn't there, which it could say of any. */
internal fun isNotHere(why: Exception): Boolean = (why as? SpaceHttpStatusException)?.statusCode == 404 || (why as? NotDoneException)?.userMessage == HaydnErrorCopy.SPACE_DELETED

/** The Space is gone, moved or full, or doesn't take this invite. Asking again would change nothing. See [isNotHere] first. */
internal fun isFinalAnswer(why: Exception): Boolean = why is NotDoneException || (why is SpaceHttpStatusException && why.statusCode in listOf(400, 403, 404, 507))

/**
 * Null if the account isn't in the Space any more. Fails if the hub may only have left it out of [listed] because this app
 * can't read it. A hub that forgot it there still answers as to a member.
 */
internal suspend fun HttpSpaceClient.findIn(listed: List<SpaceManifestInfo>, hub: String, spaceId: String): SpaceManifestInfo? {
    listed.firstOrNull { it.spaceId == spaceId }?.let { return it }
    return try {
        manifest(hub, spaceId).takeIf { it.spaceId == spaceId && it.isForMember }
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
        (app.spaces.any { it.leavingHubs.isNotEmpty() } || app.deletedSpaces.any { it.waitingFor.isNotEmpty() } || bundle.spaceAccounts.values.any { it.isOver })
    if ((app.spaces.none { it.hubs.size > 1 } && !cleanUp) || now < spaceHubUpkeep.nextAtMs.get()) return
    val wait = spaceNews.wait
    val urgent = spaceHubUpkeep.copySoon.isNotEmpty()
    if (!urgent && wait.quietMs(now) > 0L) return
    if (!spaceHubUpkeep.running.compareAndSet(false, true)) return
    spaceHubUpkeep.nextAtMs.set(now + SpaceCopy.CHECK_EVERY_MS)
    val calls = RunningCalls()
    spaceHubUpkeep.calls = calls
    val job = controllerScope.launch(start = CoroutineStart.LAZY) {
        quietly {
            if (!urgent) delay(wait.asideMs())
            spaceHubUpkeep.lock.withLock {
                val listings = spaceListings(calls)
                suspend fun drainCopySoon() {
                    while (true) {
                        val id = spaceHubUpkeep.copySoon.firstOrNull() ?: break
                        if (!spaceHubUpkeep.copySoon.remove(id)) continue
                        val s = state.value.spaces.firstOrNull { it.id == id } ?: continue
                        if (s.hubs.size > 1 && s.interruptedHubs.isEmpty()) {
                            spaceHubUpkeep.copies.remove(id)
                            runCatching { keepInStep(id, listings, calls) }.onFailure { err ->
                                if (err is CancellationException) {
                                    spaceHubUpkeep.copySoon.add(id)
                                    throw err
                                }
                            }
                        }
                    }
                }
                for (space in state.value.spaces.filter { it.hubs.size > 1 && it.interruptedHubs.isEmpty() }) {
                    drainCopySoon()
                    val forced = spaceHubUpkeep.copySoon.remove(space.id)
                    if (forced) spaceHubUpkeep.copies.remove(space.id)
                    if (forced || wait.isOpen || !space.isLeftAlone(SystemClock.elapsedRealtime(), wait)) {
                        runCatching { keepInStep(space.id, listings, calls) }.onFailure { err ->
                            if (err is CancellationException) {
                                if (forced) spaceHubUpkeep.copySoon.add(space.id)
                                throw err
                            }
                        }
                    }
                }
                drainCopySoon()
                if (cleanUp && (!urgent || wait.quietMs(now) == 0L)) {
                    spaceHubUpkeep.nextCleanUpAtMs.set(now + CLEAN_UP_EVERY_MS)
                    state.value.spaces.filter { it.leavingHubs.isNotEmpty() }.forEach {
                        runCatching { finishLeaving(it.id, calls) }.onFailure { err -> if (err is CancellationException) throw err }
                    }
                    finishDeletingSpaces(calls)
                    dropAccountsOfDeletedSpaces(calls)
                }
            }
        }
    }
    job.invokeOnCompletion { cause ->
        if (spaceHubUpkeep.background === job) spaceHubUpkeep.background = null
        spaceHubUpkeep.running.set(false)
        if (cause == null && spaceHubUpkeep.copySoon.isNotEmpty()) keepSpaceHubsInStep()
    }
    spaceHubUpkeep.background = job
    job.start()
}

/** Whether the user would have to open the Spaces first, see [SpaceNewsWait]. */
internal fun BetaSpace.isLeftAlone(nowMs: Long, wait: SpaceNewsWait): Boolean = alertsNow == SpaceAlerts.NONE && isQuietFromSetup || hubs.any { wait.leftMs(it, nowMs) > 0L }

/** Copies a Space to its other hubs right away after a kick, ban, or invite rotation, via [keepSpaceHubsInStep] so [SpaceHubUpkeep.forUser] can cancel it. */
internal fun AndroidHaydnBetaController.copyToOtherHubsNow(spaceId: String) {
    val space = state.value.spaces.firstOrNull { it.id == spaceId } ?: return
    if (space.hubs.size <= 1 || !space.isAdmin() || space.interruptedHubs.isNotEmpty()) return
    spaceHubUpkeep.copySoon.add(spaceId)
    spaceHubUpkeep.nextAtMs.set(0L)
    keepSpaceHubsInStep()
}

private suspend fun AndroidHaydnBetaController.keepInStep(spaceId: String, listings: SpaceListings, calls: RunningCalls) {
    quietly { finishHandover(spaceId, listings, calls) }
    var space = serializedTx { bundle.appState.spaces.firstOrNull { it.id == spaceId } } ?: return
    val first = space.hubs.first()
    val away = space.activeHubUrl.isNotBlank() && space.activeHubUrl != first
    if (away) {
        val back = listings.of(first, spaceId).getOrNull()
        if (back?.any { it.spaceId == space.id } != true) {
            val there = if (back == null) null else runCatching { spaceClient(space.id, calls).hasSpace(first, space.id) }
            // The one that this phone uses meanwhile still has it. So the others, that one too, have to agree.
            if (there?.saysDeleted() == true && isOverOnOthers(spaceClient(space.id, calls), space, first)) {
                serializedTx { commitBundle(bundle.copy(appState = bundle.appState.withoutDeletedSpace(space.id))) }
                spaceHubUpkeep.nextCleanUpAtMs.set(0)
            } else if (space.joinMainWith.isNotEmpty() && there?.getOrNull() == true) {
                joinOnMain(space, first, calls)
            }
            return
        }
        if (space.joinMainWith.isNotEmpty()) serializedTx { changeSpaceLocked(space.id) { it.copy(joinMainWith = "") } }
        val now = System.currentTimeMillis()
        // Record that the main hub is back/seen before any long copy so the 7-day rule cannot be bypassed and the 24h wait always runs.
        // Throttle mainSeenAtMs disk writes to at most once an hour after the initial return is recorded.
        val firstSeen = space.mainBackSinceMs == 0L
        val shouldSaveSeen = firstSeen || now - space.mainSeenAtMs >= 60 * 60_000L
        if (shouldSaveSeen) {
            space = space.copy(
                mainBackSinceMs = if (firstSeen) now else space.mainBackSinceMs,
                mainSeenAtMs = maxOf(space.mainSeenAtMs, now),
            )
            serializedTx {
                changeSpaceLocked(space.id) {
                    if (it.activeHubUrl == space.activeHubUrl) {
                        it.copy(
                            mainBackSinceMs = if (it.mainBackSinceMs == 0L) now else it.mainBackSinceMs,
                            mainSeenAtMs = maxOf(it.mainSeenAtMs, now),
                        )
                    } else {
                        it
                    }
                }
            }
        }
        if (space.waitsForMain(now) && spaceHubUpkeep.copies[space.id]?.isDue(space.copyVersion, now) == false) return
        // A backup isn't believed about the owner. The main hub checks the signed handover itself.
        // Don't forward while the main hub still has to hear this phone's own handover.
        val mainMustHear = first in space.handover?.waitingFor.orEmpty()
        val hasAll: Boolean? = runCatching {
            val backupSaysMe = !mainMustHear && !space.isMine && space.me.isNotBlank() && listings.of(space.activeHubUrl, spaceId).getOrNull()
                ?.any { it.spaceId == spaceId && it.founderAccountHex == space.me } == true
            var canRetry = mainMustHear
            if (shouldForwardNewOwner(space, first, backupSaysMe)) {
                val client = spaceClient(spaceId, calls)
                val result = forwardNewOwner(client, space.activeHubUrl, first, spaceId, space.me)
                if (result.onMain != null) {
                    serializedTx { changeSpaceLocked(spaceId) { it.takingSettings(first, result.onMain) } }
                    spaceHubUpkeep.copies.remove(spaceId)
                    return // The next round copies as the owner.
                }
                canRetry = result.canRetry
            }
            // What was sent meanwhile goes first, so nobody comes back to a gap.
            val inStep = space.isAdmin() && copyBetweenHubs(space, first, calls) == space.hubs.size - 1
            // Also after the wait, because the main hub can have been away once more.
            if (inStep) true else if (canRetry) null else spaceClient(space.id, calls).bringPostsTo(first, space, now)
        }.onFailure { err -> if (err is CancellationException) throw err }.getOrNull()
        if (hasAll != true && space.waitsForMain(now)) {
            // Looking reads a lot, so new messages don't make it look sooner.
            val pauseMs = if (hasAll == null) SpaceCopy.UNCHANGED_MS else space.pauseForMainMs(now)
            spaceHubUpkeep.copies[space.id] = SpaceCopy(space.copyVersion, now, complete = false, pauseMs)
            return
        }
        spaceHubUpkeep.copies.remove(space.id)
        // If it stays, the next round looks again.
        serializedTx { changeSpaceLocked(space.id) { it.backOn(first, compared = space) } }
        return
    }
    if (!space.isAdmin()) return
    val now = System.currentTimeMillis()
    val version = space.copyVersion
    if (spaceHubUpkeep.copies[space.id]?.isDue(version, now) == false) return
    val complete = copyBetweenHubs(space, first, calls) == space.hubs.size - 1
    spaceHubUpkeep.copies[space.id] = SpaceCopy(version, now, complete)
}

/** Otherwise nobody there sees what this account writes until an admin's phone has copied its membership. */
private suspend fun AndroidHaydnBetaController.joinOnMain(space: BetaSpace, main: String, calls: RunningCalls? = null) {
    try {
        spaceClient(space.id, calls).joinSpace(listOf(main), space.id, space.joinMainWith, state.value.nameIn(space)) {}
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
private const val MAX_OUTAGE_PAGE_POSTS = 200
private const val MAX_OUTAGE_PAGE_BYTES = 2_000_000L
private const val MAX_COPY_PAGE_TOKEN_LEN = 256
private const val COPY_CURSOR_MAX_AGE_MS = 7L * 24 * 60 * 60_000L
private const val COPY_CURSOR_MAX_BYTES = 2L * 1024 * 1024 * 1024
/** Counts only files actually transferred; unobtainable files are bounded by page and time limits. */
private const val MOST_FILES_PER_RUN = 200
private const val MAX_MISSING_PAGES_PER_RUN = 200
private const val MAX_FILES_RUN_MS = 3 * 60_000L

private fun monotonicMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

/** Thrown internally when [OutageBudget] is exhausted during [bringPostsTo]. */
internal class OutageBudgetReachedException : IOException("Outage lookup limit reached")

/** Bounds requests and elapsed time for one [bringPostsTo] run so a hostile backup cannot stall other Spaces. */
internal class OutageBudget(
    val maxRequests: Int = 200,
    val maxMs: Long = 3 * 60_000L,
    private val nowMs: () -> Long = ::monotonicMs,
) {
    private val startedAtMs = nowMs()
    private var requests = 0

    fun check() {
        requests++
        if (requests > maxRequests || nowMs() - startedAtMs > maxMs) throw OutageBudgetReachedException()
    }

    fun checkTime() {
        if (nowMs() - startedAtMs > maxMs) throw OutageBudgetReachedException()
    }
}

/**
 * Returns whether [main] has the newest posts of the hub that a Space is on, or null if that couldn't be found out. Only an
 * admin's phone can bring those of others, but everybody can send their own again: a post keeps its ID, so it stays one
 * post. Looks at everything since this phone left the main hub, because a gap can be behind posts that are on both.
 */
internal suspend fun HttpSpaceClient.bringPostsTo(
    main: String, space: BetaSpace, nowMs: Long, budget: OutageBudget = OutageBudget(),
): Boolean? {
    val here = space.activeHubUrl
    val sinceMs = space.leftMainAtMs.takeIf { it > 0L }?.minus(SpaceCopy.OVERLAP_MS)
    val channels = space.manifest.channels.filter { space.supportsHostedText(it.channelId) }.associateBy { it.channelId }
    var hasAll = true
    var tooSoon = false
    try {
        // This phone may have been on another one before, when that one failed too.
        for (hub in space.hubs - main - here + here) {
            val digests = channels.keys.chunked(200).flatMap { ids ->
                budget.check()
                quietly { fetchDigests(hub, ids.map { Triple(space.id, it, 0L) }) }
                    // A hub that fails may only do so for a moment, and still have the only copy of something. The wait ends
                    // after a day anyway. Posts on one that isn't used any more come with an admin's phone.
                    ?: if (hub == here) return null else emptyList()
            }
            for (id in digests.filter { it.channelId in channels && it.latestAtMs > (sinceMs ?: (nowMs - OUTAGE_POSTS_MS)) }.distinctBy { it.channelId }.map { it.channelId }) {
                val channel = channels[id] ?: continue
                val missing = try {
                    missingPosts(hub, main, space.id, id, sinceMs, space.sentAwayHashes, budget)
                } catch (e: OutageBudgetReachedException) {
                    throw e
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
                        budget.checkTime()
                        postMessage(
                            listOf(main), space.id, id, post.eventId, post.body, channel.privacyTier, post.replyToEventId,
                            mentions = post.mentions,
                            files = post.files,
                            partOf = { file, part -> filePart(listOf(hub), space.id, id, file.id, part) { true } },
                        )
                    } catch (e: OutageBudgetReachedException) {
                        throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: NotDoneException) {
                        // A file attached to this post may be gone on the source hub; leave it for an admin copy.
                        hasAll = false
                    } catch (e: Exception) {
                        val status = (e as? SpaceHttpStatusException)?.statusCode
                        // Slow mode counts for this channel only.
                        if (status == 429) {
                            tooSoon = true
                            break
                        }
                        if (status !in 400..499 || status in setOf(401, 408)) return null
                        // This account may not post there any more, or a file is gone on the source hub; an admin's phone can still bring it.
                        if (status == 403 || status == 410) hasAll = false
                    }
                }
            }
        }
    } catch (_: OutageBudgetReachedException) {
        return null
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
private suspend fun HttpSpaceClient.missingPosts(
    here: String,
    main: String,
    spaceId: String,
    channelId: String,
    sinceMs: Long?,
    sentAwayHashes: Map<String, String>,
    budget: OutageBudget,
): MissingPosts {
    suspend fun page(hub: String, before: Long): List<SpaceMessageInfo> {
        budget.check()
        val events = fetchEventsBefore(listOf(hub), spaceId, channelId, before, limit = MAX_OUTAGE_PAGE_POSTS).second.events
        if (events.size > MAX_OUTAGE_PAGE_POSTS) throw IOException("Page has too many posts")
        var pageBytes = 0L
        for (e in events) {
            pageBytes += e.body.length + e.eventId.length + e.authorAccountHex.length + (e.replyToEventId?.length ?: 0) +
                e.mentions.sumOf { it.account.length + it.name.length + 16L } +
                e.files.sumOf { it.id.length + it.info.length + 24L } + 128L
            if (pageBytes > MAX_OUTAGE_PAGE_BYTES) throw IOException("Page is too large")
        }
        return events
    }
    fun List<SpaceMessageInfo>.isStart() = isEmpty() || first().seq <= 1
    fun SpaceMessageInfo.isVerifiedOwn() =
        authorAccountHex == me && sentAwayHashes[eventId] == awayPostHash(channelId, body, replyToEventId, mentions, files)

    val firstMain = page(main, Long.MAX_VALUE)
    val mainKnownIds = firstMain.mapTo(HashSet()) { it.eventId }
    var mainOldestAtMs = firstMain.firstOrNull()?.createdAtMs ?: 0L
    var mainOldestSeq = firstMain.firstOrNull()?.seq ?: 0L
    var isWhole = firstMain.isStart()

    var before = Long.MAX_VALUE
    var own = emptyList<SpaceMessageInfo>()
    val ownSeen = HashSet<String>()
    var hasOthers = false
    repeat(OUTAGE_PAGES) {
        val posts = page(here, before)
        val oldest = posts.firstOrNull() ?: return MissingPosts(own, hasOthers)
        var more = OUTAGE_PAGES
        while (!isWhole && mainOldestAtMs > oldest.createdAtMs && more-- > 0) {
            val older = page(main, mainOldestSeq)
            isWhole = older.isStart()
            if (older.isNotEmpty()) {
                for (e in older) mainKnownIds.add(e.eventId)
                mainOldestAtMs = older.first().createdAtMs
                mainOldestSeq = older.first().seq
            }
        }
        if (!isWhole && mainOldestAtMs > oldest.createdAtMs) {
            val pageOwn = posts.filter { !it.deleted && it.eventId !in mainKnownIds && it.isVerifiedOwn() && ownSeen.add(it.eventId) }
            own = pageOwn + own
            return MissingPosts(own, hasOthers = true)
        }
        val windowSinceMs = if (isWhole) 0L else mainOldestAtMs
        var anyMissing = false
        val pageOwn = mutableListOf<SpaceMessageInfo>()
        for (p in posts) {
            if (p.deleted || p.eventId in mainKnownIds || p.createdAtMs < windowSinceMs) continue
            anyMissing = true
            if (p.isVerifiedOwn()) {
                if (ownSeen.add(p.eventId)) pageOwn += p
            } else {
                hasOthers = true
            }
        }
        own = pageOwn + own
        if (!anyMissing && (sinceMs == null || oldest.createdAtMs < sinceMs) || oldest.seq <= 1) {
            return MissingPosts(own, hasOthers)
        }
        before = oldest.seq
    }
    return MissingPosts(own, hasOthers = true)
}

/**
 * Brings every hub of a Space up to date with the others through [main], and returns how many of them then have the same.
 * Only hubs in the Space's own settings take part, so its members and messages never reach another one.
 */
internal suspend fun AndroidHaydnBetaController.copyBetweenHubs(space: BetaSpace, main: String, calls: RunningCalls? = null): Int {
    val brought = mutableMapOf<String, BroughtFiles>()
    var earliestStartedAtMs = System.currentTimeMillis()
    val cursors = ConcurrentHashMap(space.copyCursors)
    val same = spaceClient(space.id, calls).copyBetween(
        space = space,
        main = main,
        onFiles = brought::put,
        getCursor = { from, to -> cursors["$from|$to"] },
        saveCursor = { from, to, cursor ->
            val key = "$from|$to"
            if (cursor == null) cursors.remove(key) else cursors[key] = cursor
            serializedTx {
                changeSpaceLocked(space.id) {
                    val next = if (cursor == null) it.copyCursors - key else it.copyCursors + (key to cursor)
                    it.copy(copyCursors = next)
                }
            }
        },
        onStarted = { started -> if (started > 0L && started < earliestStartedAtMs) earliestStartedAtMs = started },
        onCollected = { fromHub, usedSinceMs ->
            serializedTx {
                changeSpaceLocked(space.id) { current ->
                    current.notingCollectedFrom(main, fromHub, usedSinceMs).also { updated ->
                        for ((k, v) in updated.copyCursors) {
                            if (k.startsWith("$main|")) cursors[k] = v
                        }
                    }
                }
            }
        },
    ) {
        serializedTx { changeSpaceLocked(space.id) { it.withNothingCopied() } }
    }
    val isCopied = same == space.hubs.count { it != main }
    val full = brought.filterValues { it.hadNoRoom }.keys
    serializedTx {
        changeSpace(space.id) {
            val next = it.copy(hubsWithoutRoom = it.hubsWithoutRoom - brought.keys + full)
            if (isCopied) next.copy(
                hubsCopiedAtMs = earliestStartedAtMs,
                hubsCopiedByOwner = it.isMine,
                copyCursors = it.copyCursors.filterKeys { k -> k.startsWith("leave|") || k.startsWith("add|") },
            ) else next
        }
    }
    return same
}

/** [beforeFilling] is called before a hub gets the Space from the start. */
internal suspend fun HttpSpaceClient.copyBetween(
    space: BetaSpace,
    main: String,
    onFiles: (hub: String, BroughtFiles) -> Unit = { _, _ -> },
    getCursor: (from: String, to: String) -> CopyCursor? = { _, _ -> null },
    saveCursor: suspend (from: String, to: String, CopyCursor?) -> Unit = { _, _, _ -> },
    onStarted: (Long) -> Unit = {},
    onCollected: suspend (fromHub: String, usedSinceMs: Long) -> Unit = { _, _ -> },
    beforeFilling: suspend () -> Unit,
): Int {
    val client = this
    val byOwner = space.isMine
    val since = space.notCopiedSinceMs()
    val others = space.hubs.filterNot { it == main }
    val empty = mutableSetOf<String>()
    val forbidden = mutableSetOf<String>()
    val damaged = mutableSetOf<String>()
    // Read from the main hub itself: this phone may have taken its copy from another one meanwhile.
    suspend fun listed() = runCatching { client.listSpaces(listOf(main)).second.firstOrNull { it.spaceId == space.id } }
        .onFailure { if (it is CancellationException) throw it }.getOrNull()
    var onMain = listed()
    // It was away when this account became the owner. Only the signed handover can tell it.
    if (byOwner && onMain != null && onMain.founderAccountHex != me &&
        others.any { hub -> quietly { client.bringNewOwner(hub, main, space.id) } == true }) onMain = listed()
    val trusted = onMain ?: space.manifest
    val collectedFrom = mutableMapOf<String, Long>()
    val answered = others.filter { hub ->
        try {
            // First collect what the others took while the main hub was away. Another hub may bring messages,
            // but not a new owner or admins. The main hub itself looks at who gets rights in another way.
            val copied = client.copy(
                hub, main, space.id, since, noNewRights = true,
                budget = CopyBudget(),
                cursor = getCursor(hub, main),
                onCursor = { saveCursor(hub, main, it) },
                keepDone = true,
                byOwner = byOwner,
                onDelivered = { onCollected(hub, it) },
            ) { trusted.sameOwnerAndAdmins(it) }
            if (copied.deliveredMessages > 0) collectedFrom[hub] = copied.usedSinceMs
            onStarted(copied.startedAtMs)
            if (copied.paused || !copied.hasAll(byOwner)) damaged += hub
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            // It has no copy yet, or doesn't know the new owner yet. It gets everything.
            val behind = e.statusCode == 404 || e.statusCode == 403
            if (behind) empty += hub
            if (e.statusCode == 403) forbidden += hub
            behind
        } catch (_: Exception) {
            false
        }
    }
    if (empty.isNotEmpty()) beforeFilling()
    // Once a damaged channel is repaired, its older messages have to be copied too.
    return answered.count { hub ->
        // A backup that was away during an ownership handover rejects copies > 1 MiB from the new owner until it receives the small proof.
        // Do NOT send the proof to 404 (wiped) hubs, or copy() would see the Space listed and keep a stale cursor.
        if (hub in forbidden && byOwner) quietly { client.bringNewOwner(main, hub, space.id) }
        val hubSince = if (hub in empty) 0L else since
        val otherNeedSinceMs = collectedFrom.filterKeys { it != hub }.values.minOrNull() ?: Long.MAX_VALUE
        val copied = quietly {
            client.copy(
                main, hub, space.id, hubSince,
                budget = CopyBudget(),
                cursor = getCursor(main, hub),
                onCursor = { saveCursor(main, hub, it) },
                keepDone = true,
                needSinceMs = otherNeedSinceMs,
                byOwner = byOwner,
            ) { true }
        }
        if (copied != null) onStarted(copied.startedAtMs)
        // Not all of a large Space at once. The rest follows with the next copies.
        quietly { client.bringFiles(hub, main, space.id, FILES_PER_COPY) }?.let { onFiles(main, it) }
        quietly { client.bringFiles(main, hub, space.id, FILES_PER_COPY) }?.let { onFiles(hub, it) }
        copied != null && !copied.paused && copied.sameSettings && copied.hasAll(byOwner) && hub !in damaged
    }
}

internal class CopiedSpace(
    /** Both hubs have the same members and settings now. */
    val sameSettings: Boolean,
    /** The first hub has no damaged channel, whose messages it can't give. */
    private val wasReadable: Boolean,
    /** The second hub took every message. It can't if its own channel is damaged. */
    val tookAll: Boolean,
    /** True when the copy hit its per-run [CopyBudget] and saved a cursor to resume later. */
    val paused: Boolean = false,
    /** Wall-clock time when the first page of this (possibly resumed) copy began. */
    val startedAtMs: Long = 0L,
    /** Lower bound `since_ms` actually queried on this copy run. */
    val usedSinceMs: Long = 0L,
    /** Number of message entries delivered during this copy run. */
    val deliveredMessages: Int = 0,
) {
    /** Hubs always leave out unsigned messages from others than the owner, so that says nothing. */
    fun hasAll(byOwner: Boolean) = !paused && wasReadable && (tookAll || !byOwner)
}

/** Thrown internally when a copy run exhausts its [CopyBudget] and should resume on the next round. */
internal class CopyBudgetReachedException : IOException("Copy limit reached")

/** Bounds a single Space copy run so a hostile hub returning endless fresh page tokens cannot stall other Spaces. */
internal class CopyBudget(
    val maxBytes: Long = 100L * 1024 * 1024,
    val maxMs: Long = 5 * 60_000L,
    val maxPages: Int = 100,
    private val nowMs: () -> Long = ::monotonicMs,
) {
    private val startedAtMs = nowMs()
    private var bytes = 0L
    private var pages = 0

    fun recordPage(pageBytes: Long) {
        pages++
        bytes += pageBytes
        if (pages > maxPages || bytes > maxBytes || nowMs() - startedAtMs > maxMs) {
            throw CopyBudgetReachedException()
        }
    }
}

/**
 * Copies in parts. The first one also has the members and settings, if they are [trusted]. With [noNewRights], [to] only takes
 * what is about people if somebody could do more afterwards or a channel would be gone. Whoever runs [from] could have
 * written anything into them.
 */
internal suspend fun HttpSpaceClient.copy(
    from: String,
    to: String,
    spaceId: String,
    sinceMs: Long,
    noNewRights: Boolean = false,
    code: String = "",
    budget: CopyBudget? = null,
    cursor: CopyCursor? = null,
    onCursor: suspend (CopyCursor?) -> Unit = {},
    keepDone: Boolean = false,
    needSinceMs: Long = Long.MAX_VALUE,
    byOwner: Boolean = true,
    onDelivered: suspend (usedSinceMs: Long) -> Unit = {},
    nowMs: () -> Long = System::currentTimeMillis,
    trusted: (SpaceManifestInfo) -> Boolean,
): CopiedSpace {
    // If the destination no longer lists this Space (wiped/reinstalled), ignore any saved cursor so it gets a full copy.
    // If the listing check itself fails, keep the cursor and fail this run rather than risking a partial resume.
    val effectiveCursor = if (cursor != null) {
        val destHasSpace = try {
            listSpaces(listOf(to)).second.any { it.spaceId == spaceId }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Could not check destination Space list", e)
        }
        if (!destHasSpace) {
            onCursor(null)
            null
        } else cursor
    } else null
    val now = nowMs()
    val doneMatch = effectiveCursor != null &&
        effectiveCursor.done &&
        effectiveCursor.sinceMs == sinceMs &&
        effectiveCursor.sameSettings &&
        effectiveCursor.readable &&
        (effectiveCursor.tookAll || !byOwner) &&
        (now - effectiveCursor.startedAtMs) in 0..COPY_CURSOR_MAX_AGE_MS
    val pages = HashSet<String>()
    val resuming = effectiveCursor != null &&
        !effectiveCursor.done &&
        effectiveCursor.sinceMs == sinceMs &&
        effectiveCursor.page.isNotEmpty() &&
        effectiveCursor.page.length <= MAX_COPY_PAGE_TOKEN_LEN &&
        (now - effectiveCursor.startedAtMs) in 0..COPY_CURSOR_MAX_AGE_MS &&
        effectiveCursor.totalBytes < COPY_CURSOR_MAX_BYTES
    val querySinceMs = when {
        resuming -> effectiveCursor!!.resumeSinceMs
        doneMatch -> minOf((effectiveCursor!!.startedAtMs - SpaceCopy.OVERLAP_MS).coerceAtLeast(sinceMs), needSinceMs)
        else -> sinceMs
    }
    val startedAtMs = if (resuming) effectiveCursor!!.startedAtMs else now
    var pendingRecopySinceMs = if (resuming) minOf(effectiveCursor!!.recopySinceMs, needSinceMs) else Long.MAX_VALUE
    var page = if (resuming) effectiveCursor!!.page else ""
    if (resuming) pages.add(page)
    var same = if (resuming) effectiveCursor!!.sameSettings else false
    var readable = if (resuming) effectiveCursor!!.readable else true
    var tookAll = if (resuming || doneMatch) effectiveCursor!!.tookAll else true
    var totalBytes = if (resuming) effectiveCursor!!.totalBytes else 0L
    var deliveredMessages = 0
    var deliveredNotified = false
    suspend fun notifyDeliveredOnce() {
        if (!deliveredNotified && deliveredMessages > 0) {
            deliveredNotified = true
            onDelivered(querySinceMs)
        }
    }
    try {
        if (resuming) {
            // Sync settings/members/icon up front so bans reach backups immediately; tolerate 404 on restored hubs that reject since > 0.
            try {
                val headPart = exportReplicationSnapshot(from, spaceId, Long.MAX_VALUE, "")
                val headBytes = headPart.raw.encodeToByteArray().size.toLong()
                budget?.recordPage(headBytes)
                totalBytes += headBytes
                val theirs = headPart.head.manifest
                val (ours, _) = if (theirs != null && trusted(theirs)) applyCopy(to, spaceId, headPart.raw, noNewRights, code)
                    else applyReplicationSnapshot(to, spaceId, headPart.raw, messagesOnly = true)
                if (theirs != null) same = theirs == ours
                if (theirs != null && ours.icon.isNotEmpty()) bringIcon(from, to, spaceId, ours.icon)
                if (headPart.head.unreadable.isNotEmpty()) readable = false
            } catch (e: SpaceHttpStatusException) {
                if (e.statusCode != 404) throw e
            }
        }
        do {
            val part = exportReplicationSnapshot(from, spaceId, querySinceMs, page)
            val partBytes = part.raw.encodeToByteArray().size.toLong()
            budget?.recordPage(partBytes)
            totalBytes += partBytes
            val theirs = part.head.manifest.takeIf { page.isEmpty() }
            val (ours, leftOut) = if (theirs != null && trusted(theirs)) applyCopy(to, spaceId, part.raw, noNewRights, code)
                else applyReplicationSnapshot(to, spaceId, part.raw, messagesOnly = true)
            deliveredMessages += part.head.messages.values.sumOf { it.size }
            if (theirs != null) same = theirs == ours
            if (theirs != null && ours.icon.isNotEmpty()) bringIcon(from, to, spaceId, ours.icon)
            if (part.head.unreadable.isNotEmpty()) readable = false
            // Nobody misses the messages of a channel that was deleted on the second hub.
            val channels = ours.channels.map { it.channelId }.toSet()
            if (leftOut > part.head.messages.filterKeys { it !in channels }.values.sumOf { it.size }) tookAll = false
            page = part.head.nextPage
            if (page.length > MAX_COPY_PAGE_TOKEN_LEN) throw IOException("Invalid page token")
            if (page.isNotEmpty()) {
                if (!pages.add(page)) throw IOException("The hub goes round in circles")
                notifyDeliveredOnce()
                onCursor(
                    CopyCursor(
                        sinceMs = sinceMs,
                        startedAtMs = startedAtMs,
                        page = page,
                        readable = readable,
                        tookAll = tookAll,
                        totalBytes = totalBytes,
                        done = false,
                        sameSettings = same,
                        resumeSinceMs = querySinceMs,
                        recopySinceMs = pendingRecopySinceMs,
                    ),
                )
            }
        } while (page.isNotEmpty())
        notifyDeliveredOnce()
        if (resuming && pendingRecopySinceMs < startedAtMs && pendingRecopySinceMs < Long.MAX_VALUE) {
            // Another backup delivered older messages while this push was paused; sweep from pendingRecopySinceMs next round.
            if (same && readable && (tookAll || !byOwner)) {
                onCursor(
                    CopyCursor(
                        sinceMs = sinceMs,
                        startedAtMs = (pendingRecopySinceMs + SpaceCopy.OVERLAP_MS).coerceAtLeast(0L),
                        page = "",
                        readable = true,
                        tookAll = tookAll,
                        totalBytes = totalBytes,
                        done = true,
                        sameSettings = true,
                        resumeSinceMs = sinceMs,
                        recopySinceMs = Long.MAX_VALUE,
                    ),
                )
            } else {
                onCursor(null)
            }
            return CopiedSpace(same, readable, tookAll = false, paused = true, startedAtMs = startedAtMs, usedSinceMs = querySinceMs, deliveredMessages = deliveredMessages)
        }
        if (keepDone && same && readable && (tookAll || !byOwner)) {
            onCursor(
                CopyCursor(
                    sinceMs = sinceMs,
                    startedAtMs = startedAtMs,
                    page = "",
                    readable = true,
                    tookAll = tookAll,
                    totalBytes = totalBytes,
                    done = true,
                    sameSettings = true,
                    resumeSinceMs = sinceMs,
                    recopySinceMs = Long.MAX_VALUE,
                ),
            )
        } else {
            onCursor(null)
        }
        return CopiedSpace(same, readable, tookAll, paused = false, startedAtMs = startedAtMs, usedSinceMs = querySinceMs, deliveredMessages = deliveredMessages)
    } catch (_: CopyBudgetReachedException) {
        notifyDeliveredOnce()
        return CopiedSpace(same, readable, tookAll = false, paused = true, startedAtMs = startedAtMs, usedSinceMs = querySinceMs, deliveredMessages = deliveredMessages)
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode in setOf(400, 403, 404)) onCursor(null)
        throw e
    }
}

private const val FILES_PER_COPY = 30L * 1024 * 1024

/** What hubs take, with what the encryption adds. */
private const val MAX_SEALED_FILE = 21L * 1024 * 1024

/** The settings only have its hash. */
private suspend fun HttpSpaceClient.bringIcon(from: String, to: String, spaceId: String, icon: String) {
    if (!iconsThere.add("$to|$icon") || picture(listOf(to), spaceId, icon) != null) return
    try {
        picture(listOf(from), spaceId, icon)?.let { putPicture(to, spaceId, it) } ?: iconsThere.remove("$to|$icon")
    } catch (e: Exception) {
        iconsThere -= "$to|$icon"
        if (e !is SpaceHttpStatusException) throw e
    }
}

/** [isAll]: the hub has all that can be had. [hadNoRoom]: older files are missing there, because the hub is too full for them. */
internal data class BroughtFiles(val isAll: Boolean, val hadNoRoom: Boolean)

/** Brings the files that posts on [to] name and that only [from] has, up to [mostBytes] of them. */
internal suspend fun HttpSpaceClient.bringFiles(from: String, to: String, spaceId: String, mostBytes: Long): BroughtFiles {
    var left = mostBytes
    var processed = 0
    val startedAtMs = monotonicMs()
    val gone = mutableSetOf<String>()
    var hadNoRoom = false
    var after: String? = null
    val seenCursors = mutableSetOf<String>()
    var passHadMissing = false
    var pages = 0
    while (true) {
        if (pages >= MAX_MISSING_PAGES_PER_RUN || monotonicMs() - startedAtMs > MAX_FILES_RUN_MS) {
            return BroughtFiles(isAll = false, hadNoRoom)
        }
        pages++
        val there = missingFiles(to, spaceId, after)
        if (there.noRoom > 0) hadNoRoom = true
        // It could say that a file is smaller than nothing, which would make room for more.
        if (there.files.any { it.size !in 1..MAX_SEALED_FILE }) throw IOException("The hub asks for files that don't exist")
        val missing = there.files.filter { it.id !in gone }
        if (missing.isNotEmpty()) passHadMissing = true
        for (file in missing) {
            if (left < file.size || processed >= MOST_FILES_PER_RUN || monotonicMs() - startedAtMs > MAX_FILES_RUN_MS) {
                return BroughtFiles(isAll = false, hadNoRoom)
            }
            var sent = 0L
            // The hub that gets it checks each part.
            val isThere = try {
                putFile(to, spaceId, file.channelId, file.id, file.size) { part ->
                    filePart(listOf(from), spaceId, file.channelId, file.id, part) { true }?.also { sent += it.size }
                }
            } catch (e: SpaceHttpStatusException) {
                // One of them deleted it, or has no room for it. The others can still go there.
                if (e.statusCode != 410) throw e
                false
            } finally {
                left -= sent
            }
            if (isThere || sent > 0L) processed++
            if (!isThere) gone += file.id
        }
        if (there.more > 0) {
            val next = there.next
            // Never report isAll = true while the hub says more pages remain.
            if (next.isNullOrEmpty() || next.length > MAX_COPY_PAGE_TOKEN_LEN || !seenCursors.add(next)) return BroughtFiles(isAll = false, hadNoRoom)
            after = next
        } else if (!passHadMissing) {
            return BroughtFiles(isAll = true, hadNoRoom)
        } else {
            after = null
            seenCursors.clear()
            passHadMissing = false
        }
    }
}

private fun SpaceManifestInfo.sameOwnerAndAdmins(other: SpaceManifestInfo): Boolean =
    other.founderAccountHex == founderAccountHex && other.adminAccounts.toSet() == adminAccounts.toSet()

/** A hub merges members and settings with its own, but not all of them from everybody. It can still take the messages. */
private suspend fun HttpSpaceClient.applyCopy(hub: String, spaceId: String, copy: String, noNewRights: Boolean, code: String): Pair<SpaceManifestInfo, Int> =
    try {
        applyReplicationSnapshot(hub, spaceId, copy, noNewRights = noNewRights, code = code)
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode != 409) throw e
        applyReplicationSnapshot(hub, spaceId, copy, messagesOnly = true)
    }

/**
 * Puts a Space on [wanted], the main hub first. The new hubs get everything before anybody is sent there, and a hub that
 * is taken off gives back what only it has before it deletes its copy. If that has to wait, the upkeep goes on with it.
 * [code] is for the new hub.
 */
internal suspend fun AndroidHaydnBetaController.changeSpaceHubsNow(spaceId: String, wanted: List<String>, code: String) {
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(wanted, emptyList())
    if (hubs.isEmpty() || hubs.size != wanted.size) throw NotDoneException("Enter an address starting with https://")
    if (hubs.size > MAX_SPACE_HUBS) throw NotDoneException("A Space can be on up to $MAX_SPACE_HUBS servers.")
    spaceHubUpkeep.forUser {
        val space = state.value.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("This Space is gone.")
        if (!space.isMine) throw NotDoneException("Only the owner can change the servers of a Space.")
        val before = space.listedHubs.ifEmpty { listOf(space.activeHubUrl) }
        if (hubs == before) return@forUser
        // Before they hear of the account, so that deleting it reaches all of them.
        serializedTx { commitBundle(bundle.withSpaceAccount(spaceId) { hubs.fold(it, SpaceAccount::knownAt) }) }
        val calls = RunningCalls()
        val client = spaceClient(spaceId, calls)
        val source = before.firstOrNull { hub ->
            quietly { client.listSpaces(listOf(hub)).second.any { it.spaceId == spaceId && it.founderAccountHex == client.me } } == true
        } ?: throw NotDoneException("None of this Space’s servers answered. Nothing was changed.")
        // What the other hubs took while this one was away.
        quietly { copyBetweenHubs(space, source) }
        // One of them may have lost its copy, and got only a part of it now.
        val now = state.value.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("This Space is gone.")
        val sinceMs = minOf(space.notCopiedSinceMs(), now.notCopiedSinceMs())
        var complete = true
        val returning = mutableSetOf<String>()
        val startedAtMs = System.currentTimeMillis()
        var minAddStartedAtMs = Long.MAX_VALUE
        for (hub in hubs - before.toSet()) {
            val addKey = "add|$source|$hub"
            val existingAdd = now.copyCursors[addKey]
            if (existingAdd != null && existingAdd.startedAtMs > 0L) {
                minAddStartedAtMs = minOf(minAddStartedAtMs, existingAdd.startedAtMs)
            }
            val copied = try {
                client.copyToNew(
                    source, hub, spaceId, cleanSpaceCode(code),
                    cursor = existingAdd,
                    onCursor = { cursor ->
                        serializedTx {
                            changeSpaceLocked(spaceId) {
                                val next = if (cursor == null) it.copyCursors - addKey else it.copyCursors + (addKey to cursor)
                                it.copy(copyCursors = next)
                            }
                        }
                    },
                ) {
                    // Whatever happens next, the upkeep has it delete its copy unless it got into the list.
                    val noted = mapOf(hub to startedAtMs - SpaceCopy.OVERLAP_MS)
                    serializedTx { changeSpace(spaceId) { it.copy(leavingHubs = noted + it.leavingHubs) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotDoneException) {
                throw e
            } catch (e: Exception) {
                spaceHubUpkeep.nextCleanUpAtMs.set(0)
                throw e.takeIf { code.isNotBlank() || it is SpaceHttpStatusException && it.spaceCode != null }?.aboutCode(asBackup = true) ?: NotDoneException("$hub didn’t take the Space. Nothing was changed.")
            }
            if (copied == null) returning += hub
            if (copied != true) complete = false
        }
        val resumedAddStart = minAddStartedAtMs.takeIf { it < Long.MAX_VALUE }
        val (followUpSinceMs, clampedCopiedAtMs) = addResumeBounds(sinceMs, now.hubsCopiedAtMs, resumedAddStart)
        // If the first one had a damaged channel, the others bring all they have.
        val removed = (before - hubs.toSet()).associateWith { if (complete) followUpSinceMs else 0L }
        var noted = emptyMap<String, Long>()
        serializedTx {
            changeSpace(spaceId) {
                noted = it.leavingHubs
                val freshCursors = it.copyCursors.filterKeys { k -> removed.keys.none { h -> k.startsWith("leave|$h|") } }
                val nextCopiedAt = if (!complete) 0L else if (resumedAddStart != null) minOf(it.hubsCopiedAtMs, clampedCopiedAtMs) else it.hubsCopiedAtMs
                // If the answer gets lost, the upkeep has to know that a hub lacks something.
                it.copy(leavingHubs = noted + removed, hubsCopiedAtMs = nextCopiedAt, copyCursors = freshCursors)
            }
        }
        val manifest = try {
            client.changeHubs(source, spaceId, hubs, leaving = source.takeIf { it !in hubs })
        } catch (e: IOException) {
            val status = (e as? SpaceHttpStatusException)?.statusCode
            // Otherwise it may have done it, and the upkeep finds out.
            if (status in 400..499) serializedTx { changeSpace(spaceId) { it.copy(leavingHubs = noted) } }
            spaceHubUpkeep.nextCleanUpAtMs.set(0)
            throw e
        }
        serializedTx {
            changeSpace(spaceId) {
                val nextCopiedAt = if (!complete) 0L else if (resumedAddStart != null) minOf(it.hubsCopiedAtMs, clampedCopiedAtMs) else it.hubsCopiedAtMs
                val cleanedAddCursors = it.copyCursors.filterKeys { k -> !(k.startsWith("add|") && hubs.any { h -> k.endsWith("|$h") }) }
                it.copy(
                    manifest = manifest, manifestHub = hubs.first(), agreedHubs = hubs, leavingHubs = it.leavingHubs - hubs.toSet(),
                    hubsCopiedAtMs = nextCopiedAt,
                    copyCursors = cleanedAddCursors,
                ).onHub(hubs.first())
            }
        }
        for (hub in hubs - source) {
            quietly {
                client.copy(
                    source, hub, spaceId, if (hub in returning) 0L else followUpSinceMs,
                    budget = CopyBudget(maxBytes = 200L * 1024 * 1024, maxMs = 10 * 60_000L, maxPages = 200),
                ) { true }
            }
        }
    }
    // Collect removed hubs in background upkeep so a hostile removed hub never blocks the user lock.
    spaceHubUpkeep.nextCleanUpAtMs.set(0)
    spaceHubUpkeep.nextAtMs.set(0)
    keepSpaceHubsInStep()
}

/** Clamps the follow-up `since_ms` and `hubsCopiedAtMs` when an `add|` copy resumed from an earlier timestamp. */
internal fun addResumeBounds(sinceMs: Long, hubsCopiedAtMs: Long, resumedStartedAtMs: Long?): Pair<Long, Long> {
    if (resumedStartedAtMs == null || resumedStartedAtMs <= 0L) return sinceMs to hubsCopiedAtMs
    val followUp = minOf(sinceMs, (resumedStartedAtMs - SpaceCopy.OVERLAP_MS).coerceAtLeast(0L))
    val copiedAt = if (hubsCopiedAtMs > 0L) minOf(hubsCopiedAtMs, resumedStartedAtMs) else 0L
    return followUp to copiedAt
}

/**
 * Gives a new hub all of a Space, and returns whether everything arrived. Null if the Space was taken off that hub before:
 * it only opens it again once it is in the list. [beforeCopying] is called if the hub hasn't got the Space yet.
 */
internal suspend fun HttpSpaceClient.copyToNew(
    source: String,
    hub: String,
    spaceId: String,
    code: String = "",
    budget: CopyBudget = CopyBudget(maxBytes = 200L * 1024 * 1024, maxMs = 10 * 60_000L, maxPages = 200),
    cursor: CopyCursor? = null,
    onCursor: suspend (CopyCursor?) -> Unit = {},
    beforeCopying: suspend () -> Unit,
): Boolean? {
    // If it is there, this may be another address of the same hub, which must not delete it.
    val there = listSpaces(listOf(hub)).second.firstOrNull { it.spaceId == spaceId }
    val effectiveCursor = if (there == null && cursor != null) {
        onCursor(null)
        null
    } else cursor
    if (there == null) beforeCopying()
    return try {
        val copied = copy(
            source, hub, spaceId, 0L, code = code,
            budget = budget,
            cursor = effectiveCursor,
            onCursor = onCursor,
        ) { true }
        if (copied.paused) {
            throw NotDoneException("Copying the Space to $hub took too long. Try again to continue where it left off.")
        }
        copied.hasAll(byOwner = true)
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode != 409 || there == null || hub in BetaSpace(there).listedHubs) throw e
        null
    }
}

/**
 * The phone may have stopped, or got no answer, while it changed the list of hubs. Finds out whether that happened.
 * Returns whether every hub answered, or null if none did.
 */
private suspend fun AndroidHaydnBetaController.settleInterruptedChange(space: BetaSpace, calls: RunningCalls? = null): Boolean? {
    val client = spaceClient(space.id, calls)
    val asked = space.listedHubs
    val lists = asked.mapNotNull { hub -> quietly { client.listSpaces(listOf(hub)).second } }
    val answers = lists.mapNotNull { list -> list.firstOrNull { it.spaceId == space.id && it.founderAccountHex == client.me } }
    if (answers.isNotEmpty()) serializedTx { changeSpace(space.id) { it.afterInterruptedChange(answers, all = answers.size == asked.size) } }
    return if (lists.isEmpty()) null else answers.size == asked.size
}

/** True when a recent paused `add|` copy cursor exists for [hub], so cleanup must not erase it before retry. */
internal fun BetaSpace.hasActiveAddCursor(hub: String, nowMs: Long = System.currentTimeMillis()): Boolean =
    copyCursors.any { (k, c) -> k.startsWith("add|") && k.endsWith("|$hub") && (nowMs - c.startedAtMs) in 0..COPY_CURSOR_MAX_AGE_MS }

/** Collects the last messages from hubs that were taken off a Space, and has them delete their copy. */
private suspend fun AndroidHaydnBetaController.finishLeaving(spaceId: String, calls: RunningCalls? = null) {
    fun current() = state.value.spaces.firstOrNull { it.id == spaceId && it.isMine }
    // A hub that was just added is among them too, and must not delete its copy if it got into the list.
    val isSettled = current()?.takeIf { it.leavingHubs.isNotEmpty() }?.let { settleInterruptedChange(it, calls) } ?: return
    val space = current() ?: return
    val hubs = space.listedHubs
    val main = hubs.firstOrNull() ?: return
    val client = spaceClient(spaceId, calls)
    val done = space.leavingHubs.filterKeys { it !in hubs }.filter { (hub, sinceMs) ->
        if (space.hasActiveAddCursor(hub)) return@filter false
        val expiredAddKeys = space.copyCursors.keys.filter { it.startsWith("add|") && it.endsWith("|$hub") }
        if (expiredAddKeys.isNotEmpty()) {
            serializedTx { changeSpaceLocked(spaceId) { it.copy(copyCursors = it.copyCursors - expiredAddKeys.toSet()) } }
        }
        try {
            val key = "leave|$hub|$main"
            client.clearOut(
                hub, main, spaceId, hubs, sinceMs, isSettled,
                cursor = space.copyCursors[key],
                onCursor = { cursor ->
                    serializedTx {
                        changeSpaceLocked(spaceId) {
                            val next = if (cursor == null) it.copyCursors - key else it.copyCursors + (key to cursor)
                            it.copy(copyCursors = next)
                        }
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            (e.statusCode == 404 || e.statusCode == 410) && client.isWithout(hub, spaceId)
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
    hub: String,
    main: String,
    spaceId: String,
    hubs: List<String>,
    sinceMs: Long,
    isSettled: Boolean = true,
    cursor: CopyCursor? = null,
    onCursor: suspend (CopyCursor?) -> Unit = {},
): Boolean {
    try {
        changeHubs(hub, spaceId, hubs, leaving = hub)
    } catch (e: SpaceHttpStatusException) {
        when (e.statusCode) {
            // It was away when this account became the owner.
            403 -> applyReplicationSnapshot(hub, spaceId, ownerProof(main, spaceId)?.ifEmpty { null } ?: throw e)
            // It got a copy, but the change that adds it was refused. A hub can only leave a list that it is in.
            400 -> if (isSettled) changeHubs(hub, spaceId, listOf(hub)) else throw e
            else -> throw e
        }
        changeHubs(hub, spaceId, hubs, leaving = hub)
    }
    val since = try {
        // Asks for no messages. A damaged channel can't take any, and this hub may have the only copy of the older ones too.
        if (exportReplicationSnapshot(main, spaceId, Long.MAX_VALUE, "").head.unreadable.isNotEmpty()) return false
        sinceMs
    } catch (e: SpaceHttpStatusException) {
        // It lost messages, for example because it was restored from a backup, or doesn't know its new owner yet.
        if (e.statusCode != 404 && e.statusCode != 403) throw e
        0L
    }
    val copied = copy(hub, main, spaceId, since, noNewRights = true, budget = CopyBudget(), cursor = cursor, onCursor = onCursor, keepDone = true) { true }
    if (copied.paused || !copied.tookAll) return false
    // It has the only copy of some. A large Space takes several times.
    val brought = bringFiles(hub, main, spaceId, 4 * FILES_PER_COPY)
    if (!brought.isAll || brought.hadNoRoom) return false
    onCursor(null)
    changeHubs(hub, spaceId, hubs, leaving = hub, erase = true)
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
