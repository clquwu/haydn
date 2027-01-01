package chat.haydn.shared

import java.io.File
import kotlin.random.Random
import kotlinx.serialization.Serializable

/*
 * In a new chat, both phones learn each other's real account from what travelled sealed, with its signed record, see
 * `ChatIdentity.kt`. So no server hears of a real account while a chat is set up, or it could tell from the time whose chat
 * it is. What needs servers happens later, each at its own random time that is saved:
 *
 * - This phone asks whether the other person's record is still the newest. Until then the one that came sealed counts.
 * - Servers of chats that aren't the user's own get the user's record. Until then they don't know the account, which the
 *   other phone accepts for as long as it would go on without servers.
 *
 * While the question is open, the other person doesn't get this phone's address, the profile picture or a group's key.
 */
internal object RecordsLater {
    private const val MINUTE_MS = 60_000L
    private const val ASK_AFTER_MS = 2 * MINUTE_MS
    const val ASK_WITHIN_MS = 12 * MINUTE_MS
    private const val BRING_AFTER_MS = 60 * MINUTE_MS
    const val BRING_WITHIN_MS = 6 * 60 * MINUTE_MS

    /** Later than this, the app was closed meanwhile. */
    private const val IN_TIME_MS = MINUTE_MS
    private const val AFTER_OPENING_MS = 3 * MINUTE_MS

    /** How long a server may say that it doesn't know the account of a new contact. */
    const val UNKNOWN_FOR_MS = WithoutServers.SERVERS_COUNT_MS

    fun askAt(now: Long, random: Random): Long = now + random.nextLong(ASK_AFTER_MS, ASK_WITHIN_MS)

    fun bringAt(now: Long, random: Random): Long = now + random.nextLong(BRING_AFTER_MS, BRING_WITHIN_MS)

    /** What was planned for [atMs], and before [latestMs], passed while the app was closed. It must not happen just when the app opens. */
    private fun wasMissed(atMs: Long, latestMs: Long, now: Long) = atMs <= latestMs && now - atMs > IN_TIME_MS

    fun isTime(atMs: Long, latestMs: Long, now: Long): Boolean = now >= atMs && !wasMissed(atMs, latestMs, now)

    /** [atMs], or another time if that was missed. Not any more after [latestMs], so it isn't put off with each start. */
    fun planned(atMs: Long, latestMs: Long, now: Long, random: Random): Long = when {
        // The clock was wrong, or somebody turned it back.
        atMs - now > BRING_WITHIN_MS -> now
        wasMissed(atMs, latestMs, now) -> now + random.nextLong(AFTER_OPENING_MS)
        else -> atMs
    }
}

/** When a server that isn't the user's own gets the user's record. */
@Serializable
data class RecordOnServer(val atMs: Long, val latestMs: Long, val isThere: Boolean = false)

/** The other person's record of this chat wasn't checked with a server yet. */
internal val ConversationCryptoMeta.isCheckOpen: Boolean get() = checkTheirRecordAtMs > 0

internal fun PersistedBetaBundle.isCheckOpen(chat: String): Boolean = conversationMeta[chat]?.isCheckOpen == true

/** For a chat that begins now. */
internal fun ConversationCryptoMeta.beganAt(now: Long, random: Random): ConversationCryptoMeta =
    copy(startedAtMs = now, checkTheirRecordAtMs = RecordsLater.askAt(now, random))

/** Whether servers of this chat may be asked about the other person's real account. */
internal fun ConversationCryptoMeta.mayAskAboutThem(now: Long): Boolean =
    !isCheckOpen || RecordsLater.isTime(checkTheirRecordAtMs, startedAtMs + RecordsLater.ASK_WITHIN_MS, now)

/** The chats with [contact] that count for checking their account: without the archived ones if there are others. */
internal fun PersistedBetaBundle.chatsWith(contact: String): List<ConversationCryptoMeta> {
    val archived = appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    val (old, active) = conversationMeta.values.filter { it.peerAccountIdHex == contact }.partition { it.groupIdHex in archived }
    return active.ifEmpty { old }
}

/**
 * People in open groups with whom every chat is archived. Archiving only tidies up, so a phone that they removed must stop
 * counting in the group all the same, and their list of phones stays watched. For others in the archive nobody asks.
 */
internal fun PersistedBetaBundle.archivedMembers(): Set<String> {
    val members = openGroups().flatMapTo(HashSet()) { it.memberAccountIds } - appState.meAccountIdHex
    if (members.isEmpty()) return emptySet()
    val archived = appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    return conversationMeta.values.filter { it.peerAccountIdHex in members }.groupBy { it.peerAccountIdHex }
        .filterValues { chats -> chats.all { it.groupIdHex in archived } }.keys
}

/** Those whose list can be watched on [server], because a chat with them was there. */
internal fun PersistedBetaBundle.archivedMembersOn(server: String, now: Long): List<String> = archivedMembers().filter { contact ->
    chatsWith(contact).any { chat -> chat.mayAskAboutThem(now) && listOf(chat.originOperatorUrl, chat.secondOperatorUrl).any { it.trim().trimEnd('/') == server } }
}.sorted()

/** All chats with [contact] are so new that no server may hear of them yet. What came sealed counts. */
internal fun PersistedBetaBundle.isTooEarlyToAsk(contact: String, now: Long): Boolean =
    chatsWith(contact).let { chats -> chats.isNotEmpty() && chats.none { it.mayAskAboutThem(now) } }

/** When [server] may first be asked about [contact], or null if it may at any time. */
internal fun PersistedBetaBundle.plannedToAskAtMs(contact: String, server: String, now: Long): Long? {
    val there = chatsWith(contact).filter { chat -> listOf(chat.originOperatorUrl, chat.secondOperatorUrl).any { it.trim().trimEnd('/') == server } }
    return if (there.any { it.mayAskAboutThem(now) }) null else there.minOfOrNull { it.checkTheirRecordAtMs }
}

/** The servers of [contact] may not have the record yet. Once one of them had it, that would be a sign that something is wrong. */
internal fun PersistedBetaBundle.mayBeUnknown(contact: String, now: Long): Boolean =
    chatsWith(contact).let { chats -> chats.isNotEmpty() && chats.all { it.isCheckOpen && now - it.startedAtMs in 0 until RecordsLater.UNKNOWN_FOR_MS } }

/** With another time for what was missed while the app was closed, and a time for each server that is new. */
internal fun PersistedBetaBundle.withPlannedRecords(now: Long, random: Random): PersistedBetaBundle {
    val chats = conversationMeta.mapValues { (_, chat) ->
        if (!chat.isCheckOpen) chat
        else chat.copy(checkTheirRecordAtMs = RecordsLater.planned(chat.checkTheirRecordAtMs, chat.startedAtMs + RecordsLater.ASK_WITHIN_MS, now, random))
    }
    val used = chatServers(includeArchived = false)
    val own = appState.relayUrls.mapTo(HashSet()) { it.trim().trimEnd('/') }
    val archived = appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    val places = conversationMeta.values.filter { it.groupIdHex !in archived }
        .map { chat -> chat to listOf(chat.originOperatorUrl, chat.secondOperatorUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() } }
    // For as long as a server has something of this account to do, it also has to hear of a removed device.
    val before = recordOnServers.filterKeys { it in used }
    fun has(server: String) = server in own || before[server]?.isThere == true
    val next = before.mapValues { (_, plan) -> if (plan.isThere) plan else plan.copy(atMs = RecordsLater.planned(plan.atMs, plan.latestMs, now, random)) }.toMutableMap()
    for (server in places.flatMap { it.second }.distinct() - own - next.keys) {
        // A chat that moved altogether would wait for this.
        val isAwaited = places.any { (chat, servers) -> server in servers && !chat.isCheckOpen && now - chat.startedAtMs > RecordsLater.BRING_WITHIN_MS && servers.none(::has) }
        next[server] = if (isAwaited) RecordOnServer(RecordsLater.askAt(now, random), now + RecordsLater.ASK_WITHIN_MS)
        else RecordOnServer(RecordsLater.bringAt(now, random), now + RecordsLater.BRING_WITHIN_MS)
    }
    return if (chats == conversationMeta && next == recordOnServers) this else copy(conversationMeta = chats, recordOnServers = next)
}

internal fun AndroidHaydnBetaController.recordsSoon(): Boolean =
    testBuild && File(appContext.filesDir, "records-soon").exists()

internal fun AndroidHaydnBetaController.planRecords() {
    val now = PlatformCrypto.nowEpochMillis()
    val planned = bundle.withPlannedRecords(now, Random.Default)
    // Most tests on phones would wait for minutes. The one for this doesn't write the file.
    val next = if (recordsSoon()) planned.withRecordsAt(now) else planned
    if (next != bundle) commitBundle(next)
}

private fun PersistedBetaBundle.withRecordsAt(now: Long) = copy(
    conversationMeta = conversationMeta.mapValues { (_, chat) -> if (chat.isCheckOpen) chat.copy(startedAtMs = now - RecordsLater.ASK_WITHIN_MS - 1, checkTheirRecordAtMs = now) else chat },
    recordOnServers = recordOnServers.mapValues { (_, plan) -> if (plan.isThere) plan else RecordOnServer(now, latestMs = now - 1) },
)

/** The newest record of [contact] was just found on a server. Their new chats go on, or stop if that phone was removed. */
internal fun AndroidHaydnBetaController.settleChecks(contact: String) {
    val now = PlatformCrypto.nowEpochMillis()
    val open = bundle.conversationMeta.values.filter { it.peerAccountIdHex == contact && it.isCheckOpen && it.mayAskAboutThem(now) }
    if (open.isEmpty()) return
    val devices = verifyStatementJsonAndMeta(contact, bundle.peerStatementsJson[contact] ?: return, previousJson = null).deviceIds
    for (chat in open) {
        // First, so that nothing goes out in between.
        if (chat.peerDeviceIdHex !in devices) {
            commitBundle(bundle.withNewPhone(setOf(chat.groupIdHex), now))
            engageEgressFenceAndKeyChanged(chat.groupIdHex, "This phone was removed from the account")
            commitWithRecordOf(contact, bundle.withoutLostPhone(contact, devices))
        }
        val meta = bundle.conversationMeta[chat.groupIdHex] ?: continue
        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (chat.groupIdHex to meta.copy(checkTheirRecordAtMs = 0))))
    }
}

/** Asks about new contacts whose time has come, also if nobody writes to them. The question itself begins at a random time. */
internal suspend fun AndroidHaydnBetaController.checkNewContacts() {
    val now = PlatformCrypto.nowEpochMillis()
    val due = bundle.conversationMeta.values.filter { it.isCheckOpen && it.mayAskAboutThem(now) && !isConversationFenced(it.groupIdHex) }
        .map { it.peerAccountIdHex }.distinct().filterNot(::isDeletedContact)
    for (contact in due.shuffled()) if (recordsSoon() || !canWaitForList(contact)) runCatching { checkListOf(contact, quiet = true) }
        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

/** People whose chats are archived, but who are in a group with the user. Their list is watched like that of other contacts. */
internal suspend fun AndroidHaydnBetaController.checkArchivedMembers() {
    for (contact in bundle.archivedMembers().shuffled()) {
        if (isDeletedContact(contact) || !mayTryListOf(contact) || canWaitForList(contact)) continue
        val worked = try {
            checkListOf(contact, quiet = true)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        // Without an open question every look fetches the list, for example with a proxy. Nobody waits for it here.
        val isWatched = worked && !bundle.isTooEarlyToAsk(contact, PlatformCrypto.nowEpochMillis()) &&
            relayClientForPeer(contact).serversForRecords().any { recordWatch.markLately(it, contact) != null }
        if (isWatched) changeMemory.nextTryOfListMs -= contact
        else changeMemory.nextTryOfListMs[contact] = android.os.SystemClock.elapsedRealtime() + (if (worked) FETCH_AGAIN_MS else TRY_AGAIN_MS).let { it + Random.nextLong(it / 2) }
    }
}

private fun AndroidHaydnBetaController.mayTryListOf(contact: String) = android.os.SystemClock.elapsedRealtime() >= (changeMemory.nextTryOfListMs[contact] ?: 0)

/** Whether a server has a new list of somebody that only [checkArchivedMembers] looks at. */
internal fun AndroidHaydnBetaController.archivedMembersHaveNews(): Boolean = bundle.archivedMembers().any { contact ->
    mayTryListOf(contact) && bundle.chatsWith(contact).flatMap { listOf(it.originOperatorUrl, it.secondOperatorUrl) }.map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }.distinct().any { hasNewList(contact, recordWatch.marks(it)) }
}

private const val FETCH_AGAIN_MS = 10 * 60_000L
private const val TRY_AGAIN_MS = 60_000L
