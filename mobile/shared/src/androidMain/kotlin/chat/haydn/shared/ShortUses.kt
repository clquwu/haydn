package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Many people open a messenger for a few seconds and lock the phone again. What the real account does by itself starts a minute or
 * more after an unlock, see [OwnClock], and its keys only work while the phone is unlocked. For these people it would never happen.
 *
 * So each use has one moment, at random in its first seconds:
 * - Asking for requests by username is signed then, but for a random time within the next hour. The signature names that time. It
 *   goes out then, also while the phone is locked, and the next use notes what came of it. Servers can't tell from it when somebody
 *   used the phone.
 * - Saving the contact list and the message backup is signed too, for the time that [SavePace] fixed long before. Each use signs it
 *   anew with what is new by then, and only the last one goes out. See [Ahead].
 * - Everything else is done during a use, once it is overdue for hours, and only the one thing that is overdue the longest. So is
 *   what didn't get through in the first way, for example because Android ends the app each time.
 * - If the real account does nothing in a use, one restored chat whose time has come goes on.
 */

/** What the account does by itself, and how long after it is due it no longer waits for a longer use. */
internal enum class OwnWork(val overdueMs: Long) {
    REQUESTS(2 * HOUR_MS),
    /** The contact list and the message backup. It is only due when no save got through for [SavePace.OVERDUE_MS]. */
    SAVE(HOUR_MS),
    /** Also an unblock that a server hasn't heard of. */
    USERNAME(24 * HOUR_MS),
}

private const val HOUR_MS = 3_600_000L

/** By [OwnWork], since when it is due. Something that was [due before][this] keeps its time, unless the clock was set back. */
internal fun Map<String, Long>.withDue(due: Set<OwnWork>, nowMs: Long): Map<String, Long> =
    due.associate { it.name to minOf(this[it.name] ?: nowMs, nowMs) }

/** The one that is overdue the longest comes first. */
internal fun Map<String, Long>.overdue(nowMs: Long): List<OwnWork> =
    OwnWork.entries.mapNotNull { work -> this[work.name]?.let { work to nowMs - it - work.overdueMs } }.filter { it.second >= 0 }.sortedByDescending { it.second }.map { it.first }

internal class ShortUses(
    private val scope: CoroutineScope,
    /** Goes on while the phone sleeps. */
    private val nowMs: () -> Long,
    private val random: Random = Random.Default,
    private val isLocked: () -> Boolean,
    private val ways: Ways,
    private val pause: suspend (ms: Long) -> Unit = { delay(it) },
) {
    interface Ways {
        /** Notes what [Later.ask] brought, and says what is overdue, the longest first. Asks no server. */
        suspend fun look(): List<OwnWork>
        /** Signs what is due of [work], for [inMs] from now if it doesn't say another time. Asks no server. */
        suspend fun signAhead(work: OwnWork, inMs: Long): Later?
        /** In how long the next save is due. */
        suspend fun nextSaveInMs(): Long = Long.MAX_VALUE
        suspend fun work(on: OwnWork)
        /** One restored chat whose time has come goes on. */
        suspend fun oneChat() {}
    }

    /** Something that is signed already. It needs no key any more, so a locked phone can do it. [ask] fails if something didn't get through. */
    class Later(val inMs: Long? = null, /** The next use may sign it anew. */ val isRenewed: Boolean = false, val ask: suspend () -> Unit)

    /** Either it goes out, or something newer takes its place. */
    private class Waiting(val job: Job, val isRenewed: Boolean, private val isTaken: AtomicBoolean) {
        /** False if it is on its way already. */
        fun drop(): Boolean = isTaken.compareAndSet(false, true).also { if (it) job.cancel() }
    }

    private var use: Job? = null
    private var isWorking = false
    private val signing = Mutex()
    @Volatile private var saveSignedAtMs = 0L
    private val later = ConcurrentHashMap<OwnWork, Waiting>()
    /** When something of it last got through while the phone could be locked. */
    private val wentWellAtMs = ConcurrentHashMap<OwnWork, Long>()

    /** The phone was unlocked, or the app came to the front. */
    fun begins() = synchronized(this) {
        if (isWorking) return@synchronized
        // The moment belongs to this use, not to the one before.
        use?.cancel()
        use = scope.launch {
            delay(random.nextLong(FIRST_MS, LAST_MS))
            synchronized(this@ShortUses) { isWorking = true }
            try {
                attempt { moment() }
            } finally {
                synchronized(this@ShortUses) { isWorking = false }
            }
        }
    }

    private suspend fun moment() {
        if (isLocked()) return
        // What goes through later needs no use, even if it takes several steps.
        val now = ways.look().firstOrNull { work -> !waits(work) && wentWellAtMs[work]?.let { nowMs() - it < GOES_ON_MS } != true }
        signing.withLock {
            for (work in AHEAD) if (work != now && mayReplace(work)) signs(work)
        }
        if (isLocked()) return
        // Never both in one use, or the time would show whose chat it is.
        if (now != null) ways.work(now) else ways.oneChat()
    }

    private suspend fun signs(work: OwnWork) {
        val inMs = random.nextLong(LATER_MS, LATEST_MS)
        attempt {
            val fromMs = nowMs()
            ways.signAhead(work, inMs)?.let { signed -> goesOut(work, fromMs + (signed.inMs ?: inMs), signed) }
        }
    }

    /**
     * The save that waits gets what is new by now, for the same time, so servers learn nothing from it. If it [hasDeleted] things in
     * it, it doesn't go out any more, even if no new one can be signed.
     */
    fun signsSaveAgain(hasDeleted: Boolean = false) {
        scope.launch {
            signing.withLock {
                val waiting = later[OwnWork.SAVE]?.takeIf { it.isRenewed && waits(OwnWork.SAVE) } ?: return@withLock
                if (hasDeleted) { if (!waiting.drop()) return@withLock }
                else if (isLocked() || nowMs() - saveSignedAtMs < SIGN_AGAIN_MS || !mayReplace(OwnWork.SAVE)) return@withLock
                if (!isLocked()) signs(OwnWork.SAVE)
            }
        }
    }

    fun isSaveComing() = waits(OwnWork.SAVE)

    private fun waits(work: OwnWork) = later[work]?.job?.isActive == true

    /** Shortly before its time, the one that waits stays, because signing takes a moment. */
    private suspend fun mayReplace(work: OwnWork): Boolean =
        !waits(work) || later[work]?.isRenewed == true && ways.nextSaveInMs() > LATER_MS && later[work]?.drop() == true

    private fun goesOut(work: OwnWork, atMs: Long, signed: Later) {
        if (work == OwnWork.SAVE) saveSignedAtMs = nowMs()
        val isTaken = AtomicBoolean()
        later[work] = Waiting(scope.launch { attempt { askAt(work, atMs, signed, isTaken) } }, signed.isRenewed, isTaken)
    }

    private suspend fun askAt(work: OwnWork, atMs: Long, signed: Later, isTaken: AtomicBoolean) {
        while (true) {
            val left = atMs - nowMs()
            if (left <= 0) break
            // While the phone sleeps, a pause stands still. In short ones, the time isn't missed by much once something wakes it.
            pause(minOf(left, CHECK_MS))
        }
        // The phone slept through it, or Android stopped the app until now. Then somebody may just have unlocked the phone, and servers
        // only take a signature within five minutes.
        if (nowMs() - atMs > LATE_MS || !isTaken.compareAndSet(false, true)) return
        signed.ask()
        wentWellAtMs[work] = nowMs()
    }

    /** Another account, or none. */
    fun stop() = synchronized(this) {
        use?.cancel()
        later.values.forEach { it.job.cancel() }
        later.clear()
        wentWellAtMs.clear()
    }

    private suspend fun attempt(work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // It stays due.
        }
    }

    companion object {
        const val FIRST_MS = 2_000L
        const val LAST_MS = 12_000L
        const val LATER_MS = 3 * 60_000L
        const val LATEST_MS = 45 * 60_000L
        const val LATE_MS = 2 * 60_000L
        const val CHECK_MS = 10_000L
        /** Longer than a night. */
        const val GOES_ON_MS = 16 * HOUR_MS
        const val SIGN_AGAIN_MS = 60_000L
        private val AHEAD = listOf(OwnWork.REQUESTS, OwnWork.SAVE)
    }
}

/** What [ShortUses] asked for while the phone was locked, and what the servers had said before that. */
internal class FoundRequests(val fetched: FetchedRequests, val marks: Map<String, ChangeMark>, val atMs: Long)

/** The phone was unlocked, or the app came to the front. Asks no server by itself, see [ShortUses]. */
fun AndroidHaydnBetaController.useBegins() = shortUses.begins()

/** The app is left, so a waiting save gets what is new by now. */
fun AndroidHaydnBetaController.useEnds() = shortUses.signsSaveAgain()

internal class ControllerShortUses(private val app: AndroidHaydnBetaController) : ShortUses.Ways {
    private fun wantsRequests() = app.bundle.getsRequests() && (app.bundle.isTimeForRequests(PlatformCrypto.nowEpochMillis()) || app.ownAccount.hasNewsOfRequests())

    override suspend fun look(): List<OwnWork> = app.serializedTx {
        if (!app.mayTendAccount()) return@serializedTx emptyList()
        app.takeFoundRequests()
        while (true) (app.aheadMemory.saved.poll() ?: break)()
        // A test on phones can't wait for hours.
        if (app.testBuild && java.io.File(app.appContext.filesDir, "saves-due").delete()) app.commitBundle(app.bundle.copy(nextSaveAtMs = PlatformCrypto.nowEpochMillis() + 30_000L))
        app.planSave()
        val bundle = app.bundle
        val nowMs = PlatformCrypto.nowEpochMillis()
        val due = buildSet {
            if (wantsRequests()) add(OwnWork.REQUESTS)
            // A backup that was turned off has to be deleted.
            if (bundle.isSaveOverdue(nowMs) || !bundle.appState.messageBackupEnabled && bundle.backupCopies.isNotEmpty()) add(OwnWork.SAVE)
            if (bundle.ownRecordMissingOn.isNotEmpty() || bundle.waitsForUsername() || bundle.unblocksToTell.isNotEmpty() || bundle.getsRequests() && app.ownAccount.isTimeToLook()) add(OwnWork.USERNAME)
        }
        val since = app.bundle.ownWorkDueAtMs.withDue(due, nowMs)
        if (since != app.bundle.ownWorkDueAtMs) app.commitBundle(app.bundle.copy(ownWorkDueAtMs = since))
        since.overdue(nowMs)
    }

    override suspend fun signAhead(work: OwnWork, inMs: Long): ShortUses.Later? = app.serializedTx {
        if (!app.mayTendAccount()) return@serializedTx null
        when (work) {
            OwnWork.REQUESTS -> signRequests(inMs)
            OwnWork.SAVE -> signSave(inMs)
            OwnWork.USERNAME -> null
        }
    }

    override suspend fun nextSaveInMs(): Long = app.bundle.nextSaveAtMs - PlatformCrypto.nowEpochMillis()

    override suspend fun oneChat() { app.oneChatGoesOn() }

    private fun wantedUploads() = app.bundle.appState.run { Triple(meAccountIdHex, messageBackupEnabled, relayUrls) }

    /** The save whose questions went out already. */
    private var askedForMs = 0L

    /** The whole save, for the time that was fixed for it. What has to be asked first goes out [soonMs] from now, but only once for each save. */
    private suspend fun signSave(soonMs: Long): ShortUses.Later? {
        // Nothing waits then, and longer uses do it.
        if (app.laterMs() == 0L) return null
        val fromMs = System.nanoTime() / 1_000_000
        val atMs = app.planSave()
        val inMs = atMs - PlatformCrypto.nowEpochMillis()
        val parts = listOfNotNull(app.prepareDirectory(), app.prepareMessageBackup())
        val asksFirst = askedForMs != atMs && soonMs < inMs && parts.any { it.questions().isNotEmpty() }
        val servers = app.sign(parts, PlatformCrypto.nowEpochMillis() + if (asksFirst) soonMs else inMs, questionsOnly = asksFirst) ?: return null
        // Messages wait for as long as this takes.
        if (app.testBuild) android.util.Log.i("HaydnWho", "SIGN a save took ${System.nanoTime() / 1_000_000 - fromMs} ms")
        val wanted = wantedUploads()
        return ShortUses.Later(if (asksFirst) soonMs else inMs, isRenewed = !asksFirst) {
            // The backup can be turned off by now, a server removed, or the account be on its way out.
            if (app.state.value.accountDeletion != null || wantedUploads() != wanted) throw IOException("It is no longer wanted")
            if (asksFirst) askedForMs = atMs
            val failures = parts.map { part -> runCatching { if (asksFirst) part.ask(servers) else part.send(servers) }.exceptionOrNull() }
            // One server is enough. The other one gets it with the next save.
            if (!asksFirst && parts.all { it.savedOn.isNotEmpty() }) app.aheadMemory.saved += { app.commitBundle(app.bundle.copy(savedAtMs = maxOf(app.bundle.savedAtMs, atMs))) }
            failures.firstNotNullOfOrNull { it }?.let { throw it }
        }
    }

    private fun signRequests(inMs: Long): ShortUses.Later? {
        if (!wantsRequests()) return null
        val me = app.bundle.appState.meAccountIdHex
        val marks = app.ownAccount.marks.toMap()
        val proof = app.signForLater("GET", "/v1/handles/inbox/$me", app.relayClient().operatorUrls, PlatformCrypto.nowEpochMillis() + inMs)
        return ShortUses.Later {
            if (app.bundle.appState.meAccountIdHex == me) app.foundRequests = PlatformCrypto.nowEpochMillis().let { FoundRequests(app.fetchHandleRequests(app.relayClient(), app.bundle.appState, proof), marks, it) }
        }
    }

    override suspend fun work(on: OwnWork) {
        val sync = FullSync(app.bundle.appState.meAccountIdHex, hasNews = false).also { it.marks = app.ownAccount.marks.toMap() }
        var isDone = false
        runSteps(listOf(suspend {
            when (on) {
                OwnWork.REQUESTS -> {
                    app.lookForHandleRequests(sync)
                    if (sync.knowsRequests) app.notedRequests(sync.marks)
                }
                OwnWork.SAVE -> app.saveNow()
                OwnWork.USERNAME -> {
                    app.bringOwnRecord()
                    app.checkOwnUsernames(app.relayClient(), app.bundle.appState, sync.issues)
                    app.tellServersOfUnblocks()
                    app.ownAccount.looked(finished = sync.issues.isEmpty() && app.bundle.unblocksToTell.isEmpty(), sync.marks)
                }
            }
            isDone = sync.issues.isEmpty() && sync.knowsRequests
        }), app.givingWay, { app.serializedTx { it() } }, sync.issues, tries = 1) { app.mayTendAccount() && app.bundle.appState.meAccountIdHex == sync.accountIdHex }
        app.serializedTx {
            if (app.bundle.appState.meAccountIdHex == sync.accountIdHex) app.commitBundle(app.bundle.copy(ownWorkDueAtMs = app.bundle.ownWorkDueAtMs.after(on, isDone, PlatformCrypto.nowEpochMillis())))
        }
    }
}

/** Something that failed isn't tried in the next use already, or a server that refuses it could count the uses. */
internal fun Map<String, Long>.after(work: OwnWork, isDone: Boolean, nowMs: Long, random: Random = Random.Default): Map<String, Long> =
    if (isDone) this - work.name else this + (work.name to nowMs - work.overdueMs + random.nextLong(HOUR_MS, 3 * HOUR_MS))

/** For when no save got through for long. */
private suspend fun AndroidHaydnBetaController.saveNow() {
    val isSave = bundle.isSaveOverdue(PlatformCrypto.nowEpochMillis())
    val list = runCatching { syncRecoveryDirectoryLocked(force = false, isSave) }
    // Also what is left to delete of a backup that was turned off.
    syncMessageArchiveLocked(isSave)
    list.getOrThrow()
    if (isSave) commitBundle(bundle.copy(savedAtMs = PlatformCrypto.nowEpochMillis()))
}

/** What a longer use does for the contact list and the message backup. The saves themselves are signed ahead, see [ShortUses]. */
internal suspend fun AndroidHaydnBetaController.tendSaves() {
    if (laterMs() == 0L) {
        val list = runCatching { syncRecoveryDirectoryLocked(force = false) }
        syncMessageArchiveLocked()
        list.getOrThrow()
        return
    }
    planSave()
    if (bundle.isSaveOverdue(PlatformCrypto.nowEpochMillis()) && !shortUses.isSaveComing()) return saveNow()
    // What a restore needs first doesn't wait.
    syncRecoveryDirectoryLocked(force = false)
    if (isBackupBusy()) syncMessageArchiveLocked()
}

/** Call it inside a turn. What comes after this is due anew, even if it was already there when somebody next looks. */
internal fun AndroidHaydnBetaController.notedRequests(marks: Map<String, ChangeMark>, askedAtMs: Long = PlatformCrypto.nowEpochMillis()) {
    ownAccount.sawRequests(marks)
    foundRequests = null
    commitBundle(bundle.copy(ownWorkDueAtMs = bundle.ownWorkDueAtMs - OwnWork.REQUESTS.name, requestsDueAtMs = if (isInAHurry()) askedAtMs else nextRequestsAt(askedAtMs)))
}

/**
 * The question that brings news begins some minutes after an unlock, so for somebody with short uses it may never be open. Saved,
 * or an app that Android ends all the time would ask far more often.
 */
internal fun nextRequestsAt(nowMs: Long, random: Random = Random.Default): Long = nowMs + random.nextLong(HOUR_MS, 3 * HOUR_MS)

/** More than three hours means that the clock was wrong. */
internal fun PersistedBetaBundle.isTimeForRequests(nowMs: Long): Boolean = requestsDueAtMs - nowMs !in 1..3 * HOUR_MS

private suspend fun AndroidHaydnBetaController.takeFoundRequests() {
    val found = foundRequests ?: return
    foundRequests = null
    val app = bundle.appState
    // Somebody answered one of them meanwhile, and it must not come back. Then it is asked again.
    if (found.fetched.account != app.meAccountIdHex || found.fetched.before != app.pendingHandleRequests) return
    val sync = FullSync(app.meAccountIdHex, hasNews = false)
    lookForHandleRequests(sync, found.fetched)
    if (sync.knowsRequests && sync.issues.isEmpty()) notedRequests(found.marks, found.atMs)
}
