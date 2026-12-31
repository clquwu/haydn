package chat.haydn.shared

import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Each chat has an account of its own, so that no server can tell which chats belong to the same person. If this phone sent
 * something to all of them within minutes, a server could guess it all the same. So what goes to many people one by one, and
 * what nobody waits for, goes to each at a random time of its own that is saved:
 *
 * - the secret that each member of a group has with its owner, after 5 to 9 days, see [GroupSecrets.withFreshSlot]
 * - a new name or picture, and which nodes can be used, within some hours. In a chat where the user writes, right after that
 *
 * What came due while the phone was off doesn't go out all at once either, see [SpreadPace]. All of it shares one pace.
 *
 * Still at once: adding people to a group, telling them where it went when all its servers are gone, and that this phone
 * doesn't read on nodes any more. Somebody waits for these, or messages would get lost.
 */
internal object SpreadSends {
    private const val HOUR_MS = 3_600_000L
    const val TELL_WITHIN_MS = 6 * HOUR_MS

    fun tellAt(now: Long, random: Random): Long = now + random.nextLong(TELL_WITHIN_MS)
}

/** Something that is due. Either for a [chat], or the secret of [member] in [group]. */
internal data class SpreadSend(val atMs: Long, val chat: String = "", val group: String = "", val member: String = "")

/**
 * How long to wait after one before the next. Some phones are only on for a short while each day, so at first it is quick enough
 * for a group with the most members. Once the phone was on for longer than that, there is time.
 */
internal class SpreadPace(private val random: Random = Random.Default) {
    private var onSinceMs = 0L
    private var expectedMs = 0L

    fun pauseMs(overdue: Int, now: Long): Long {
        // It was off or asleep meanwhile.
        if (now !in onSinceMs..expectedMs + ASLEEP_AFTER_MS) onSinceMs = now
        val mean = if (now - onSinceMs < SHORT_VISIT_MS) (WITHIN_A_VISIT_MS / overdue.coerceAtLeast(1)).coerceIn(25_000L, 5 * MINUTE_MS)
        else (WITH_TIME_MS / overdue.coerceAtLeast(1)).coerceIn(2 * MINUTE_MS, 10 * MINUTE_MS)
        return (mean / 2 + random.nextLong(mean)).also { expectedMs = now + it }
    }

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val ASLEEP_AFTER_MS = 2 * MINUTE_MS
        private const val SHORT_VISIT_MS = 20 * MINUTE_MS
        private const val WITHIN_A_VISIT_MS = 15 * MINUTE_MS
        private const val WITH_TIME_MS = 6 * 60 * MINUTE_MS
        /** Nothing is ever put off for longer. */
        const val LONGEST_MS = 15 * MINUTE_MS
    }
}

/** Zero once the next one may go out. A clock that was turned back doesn't stop everything. */
internal fun PersistedBetaBundle.spreadWaitMs(now: Long): Long = (nextSpreadAtMs - now).takeIf { it in 1..SpreadPace.LONGEST_MS } ?: 0L

/** What is due, the longest overdue first. Only for those who can be told now. */
internal fun PersistedBetaBundle.overdueSends(now: Long, canBeTold: (account: String) -> Boolean = { true }): List<SpreadSend> {
    val chats = tellLaterAtMs.filter { (chat, atMs) -> (atMs <= now || atMs - now > SpreadSends.TELL_WITHIN_MS) && mayTellIn(chat) }.map { (chat, atMs) -> SpreadSend(atMs, chat = chat) }
    val mine = if (smallGroups.isEmpty()) emptyList() else openGroups().filter { it.ownerAccountIdHex == appState.meAccountIdHex && it.shared.plans.isEmpty && it.shared.current.isNotEmpty() }
    val members = mine.flatMap { group ->
        group.shared.overdueSlots(now).filter { canBeTold(it.first) }.map { (account, atMs) -> SpreadSend(atMs, group = group.groupIdHex, member = account) }
    }
    return (chats + members).sortedBy { it.atMs }
}

/** It is still there, and not stopped. */
private fun PersistedBetaBundle.mayTellIn(chat: String): Boolean {
    val meta = conversationMeta[chat] ?: return false
    return meta.enrollmentComplete && !meta.egressFenced && appState.conversations.none { it.id == chat && it.isReadOnlyArchive }
}

/** Something new for all of [chats], each at a time of its own. One that has a time already keeps it. A single chat shows nothing. */
internal fun PersistedBetaBundle.tellingLater(chats: Collection<String>, now: Long, random: Random = Random.Default): PersistedBetaBundle {
    val open = chats.filter(::mayTellIn)
    val left = tellLaterAtMs.filterKeys(::mayTellIn)
    if (open.size < 2) return if (left == tellLaterAtMs) this else copy(tellLaterAtMs = left)
    return copy(tellLaterAtMs = open.associateWith { SpreadSends.tellAt(now, random) } + left)
}

/** In [chat] something goes out anyway, or it was told. */
internal fun PersistedBetaBundle.withoutTellingLater(chat: String): PersistedBetaBundle = if (chat in tellLaterAtMs) copy(tellLaterAtMs = tellLaterAtMs - chat) else this

/** Most tests on phones would wait for hours. */
internal fun AndroidHaydnBetaController.laterFor(next: PersistedBetaBundle, chats: Collection<String>): PersistedBetaBundle =
    if (testBuild && File(appContext.filesDir, "records-soon").exists()) next else next.tellingLater(chats, PlatformCrypto.nowEpochMillis())

/** Empty while this phone doesn't use any. */
private fun AndroidHaydnBetaController.nodesNow(): String =
    if (!wantsQuilibrium()) "" else PlatformCrypto.sha256(knownNodes().map { "${it.node.address} ${it.operator}" }.sorted().joinToString("\n").toByteArray()).toHexLower().take(16)

/**
 * With another list of nodes, or once the user turns them on, there may be something to say in every chat. Answers to the other
 * phone, and turning them off, go out at once.
 */
internal fun AndroidHaydnBetaController.planWordsAboutNodes() {
    val nodes = nodesNow()
    if (nodes == bundle.nodesInUse) return
    val next = bundle.copy(nodesInUse = nodes)
    commitBundle(if (nodes.isEmpty()) next else laterFor(next, bundle.conversationMeta.values.filter(::quilibriumNeedsWork).map { it.groupIdHex }))
}

/** Whether this phone may say something about nodes in this chat now. */
internal fun AndroidHaydnBetaController.quilibriumMayWorkNow(meta: ConversationCryptoMeta): Boolean =
    quilibriumNeedsWork(meta) && (!wantsQuilibrium() || meta.groupIdHex !in bundle.tellLaterAtMs && nodesNow() == bundle.nodesInUse)

/** Sends what is due, one after the other, until nothing is. Every sync calls this again. */
internal fun AndroidHaydnBetaController.spreadInBackground() {
    if (spreading?.isActive == true || !bundle.appState.relayConnected) return
    val me = bundle.appState.meAccountIdHex
    spreading = controllerScope.launch {
        quietly {
            while (true) {
                val wait = serializedTx { waitForSpread(me) } ?: return@quietly
                delay(wait)
                val send = serializedTx { takeSpread(me) } ?: continue
                if (send.group.isNotEmpty()) inviteNewMembers(send.group)
            }
        }
    }
}

private fun AndroidHaydnBetaController.overdue(me: String): List<SpreadSend> {
    val app = bundle.appState
    if (app.meAccountIdHex != me || !app.isOnboarded || !app.relayConnected || stateStore.needsReload || state.value.accountDeletion != null) return emptyList()
    return bundle.overdueSends(PlatformCrypto.nowEpochMillis()) { findActiveDmMetaForAccount(it)?.isCheckOpen == false }
}

private fun AndroidHaydnBetaController.waitForSpread(me: String): Long? =
    if (overdue(me).isEmpty()) null else bundle.spreadWaitMs(PlatformCrypto.nowEpochMillis())

/** Null if there was nothing, or if it isn't time yet. */
private suspend fun AndroidHaydnBetaController.takeSpread(me: String): SpreadSend? {
    val now = PlatformCrypto.nowEpochMillis()
    val all = overdue(me)
    val send = all.firstOrNull() ?: return null
    if (bundle.spreadWaitMs(now) > 0) return null
    // Saved before it goes out, so that a phone that restarts again and again doesn't send one each time.
    val paced = bundle.copy(nextSpreadAtMs = now + spreadPace.pauseMs(all.size, now))
    if (send.chat.isEmpty()) {
        commitBundle(paced.withSecrets(send.group) { it.withFreshSlot(send.member, now) })
        return send
    }
    commitBundle(paced.withoutTellingLater(send.chat))
    try {
        val meta = bundle.conversationMeta.getValue(send.chat)
        if (bundle.owesProfile(send.chat)) sendProfile(meta)
        if (quilibriumNeedsWork(meta)) settleQuilibrium(send.chat)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // For example because the contact's account couldn't be checked. The others don't wait for that.
        commitBundle(bundle.copy(tellLaterAtMs = bundle.tellLaterAtMs + (send.chat to now + TRY_AGAIN_MS + Random.nextLong(TRY_AGAIN_MS))))
    }
    return send
}

private const val TRY_AGAIN_MS = 20 * 60_000L
