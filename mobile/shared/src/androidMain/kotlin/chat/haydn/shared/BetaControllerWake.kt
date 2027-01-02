package chat.haydn.shared

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where to look for wake-ups, by relay. Read while the phone is unlocked and kept in memory only. */
typealias WakeChannels = Map<String, List<String>>

/** One direction of one chat. Both phones and their relay can derive it, nobody else knows the group ID. */
internal fun wakeChannel(groupIdHex: String, recipientAccountIdHex: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest("chat.haydn.wake.v1|$groupIdHex|$recipientAccountIdHex".toByteArray()).toHexLower()

/** Where the other phone tells this one that there is something in the chat [group]. */
internal fun PersistedBetaBundle.ownWakeChannel(group: String): String =
    wakeChannel(group, conversationMeta[group]?.me?.accountIdHex ?: appState.meAccountIdHex)

private fun decoded(eventBytes: ByteArray): HaydnEvent? = runCatching { HaydnEvent.decode(eventBytes) }.getOrNull()

/** Whether a locked phone tells about it. The end of a call is no news there. */
internal fun AndroidHaydnBetaController.wakesPeer(meta: ConversationCryptoMeta, eventBytes: ByteArray): Boolean =
    decoded(eventBytes)?.let { WakeUps.kindOf(it, PlatformCrypto.nowEpochMillis(), callWith(meta)) } in setOf(WakeKind.MESSAGE, WakeKind.CALL)

/** Best effort and never waited for: the message is already delivered, this only alerts a locked phone. */
internal fun AndroidHaydnBetaController.wakePeer(meta: ConversationCryptoMeta, eventBytes: ByteArray) {
    val event = decoded(eventBytes) ?: return
    val relay = relayClient()
    val channel = wakeChannel(meta.groupIdHex, meta.peerSide)
    // Both know, because the other phone asks the second one when the first is down.
    val servers = listOf(meta.originOperatorUrl, meta.secondOperatorUrl).filter { it.isNotEmpty() }
    for (server in servers) controllerScope.launch {
        tellUntilHeard({ WakeUps.kindOf(event, PlatformCrypto.nowEpochMillis(), callWith(meta)) }) { relay.postWake(channel, it, server) }
    }
}

/** A few times, because a locked phone may hear of the message in no other way. What to say can change: a call may be over. */
internal suspend fun tellUntilHeard(kind: () -> WakeKind?, tell: suspend (WakeKind) -> Unit) {
    for (pauseMs in listOf(0L, 3_000L, 15_000L, 60_000L)) {
        delay(pauseMs)
        val now = kind() ?: return
        if (runCatching { tell(now) }.isSuccess) return
    }
}

/** The call this phone is on in the chat [meta]. */
private fun AndroidHaydnBetaController.callWith(meta: ConversationCryptoMeta): String? = activeCall.value.takeIf {
    it.phase != CallPhase.IDLE && it.phase != CallPhase.ENDED && it.conversationId == meta.groupIdHex
}?.callIdHex

/** Where [call] was announced while this phone was locked. */
fun AndroidHaydnBetaController.wakeChannelsOf(call: ActiveCallState): Set<String> = setOfNotNull(
    bundle.smallGroups[call.conversationId]?.shared?.wakeChannel()
        ?: call.conversationId.takeIf { it in bundle.conversationMeta }?.let(bundle::ownWakeChannel),
)

/** A call that [caller] began at [createdAtMs], if it was declined on the lock screen. It isn't a missed one. */
internal fun AndroidHaydnBetaController.isTurnedAway(caller: String, createdAtMs: Long, group: String? = null): Boolean =
    bundle.smallGroups[group]?.shared?.let { shared -> shared.wakeChannel()?.let { turnedAway(it, createdAtMs) } == true } ?:
    bundle.conversationMeta.values.any { it.peerAccountIdHex == caller && turnedAway(bundle.ownWakeChannel(it.groupIdHex), createdAtMs) }

suspend fun AndroidHaydnBetaController.wakeChannels(): WakeChannels = serializedTx {
    val chats = bundle.conversationMeta.values
        .filter { it.enrollmentComplete && it.originOperatorUrl.isNotBlank() && !isConversationFenced(it.groupIdHex) }
    quietWakeChannels = bundle.quietWakeChannels()
    secondWakeServers = chats.filter { it.secondOperatorUrl.isNotEmpty() }.associate { bundle.ownWakeChannel(it.groupIdHex) to it.secondOperatorUrl }
    chatsOnNodes = chats.filter { it.readsQuilibrium() }.associate { bundle.ownWakeChannel(it.groupIdHex) to it.groupIdHex }
    groupsOnNodes.whileLocked = groupsToWatchOnNodes()
    val groups = bundle.openGroups().mapNotNull { group -> group.shared.wakeChannel()?.let { it to group.shared.current.map { box -> box.box.server }.filter(::mayContact) } }
        .filter { (_, servers) -> servers.isNotEmpty() }
    secondWakeServers = secondWakeServers + groups.filter { (_, servers) -> servers.size > 1 }.associate { (channel, servers) -> channel to servers[1] }
    (chats.map { it.originOperatorUrl to bundle.ownWakeChannel(it.groupIdHex) } + groups.map { (channel, servers) -> servers[0] to channel })
        .groupBy({ it.first }, { it.second })
}

/** As few questions as a server takes. */
internal fun atOnce(@Suppress("UNUSED_PARAMETER") server: String, channels: List<String>): List<List<String>> = channels.chunked(WakeWatch.MOST_CHANNELS)

/**
 * How to ask [relayUrl] about [channels]: with a question for each, so that it can't tell which ones belong together, or all
 * at once if nobody is in between.
 */
fun AndroidHaydnBetaController.wakeQuestions(relayUrl: String, channels: List<String>): List<List<String>> =
    if (relayClient().hasLineTo(relayUrl)) channels.oneByOne { it } else atOnce(relayUrl, channels)

/**
 * [ask]s [server] about [channels], and the [second] servers of those that got no answer. A server that is down doesn't
 * cost the answers of the others. Fails if none answers.
 */
internal suspend fun askForWake(
    server: String, channels: List<String>, second: Map<String, String>,
    inQuestions: (String, List<String>) -> List<List<String>> = ::atOnce,
    ask: suspend (String, List<String>) -> WakeReport,
): List<WakeAnswer> {
    val errors = java.util.concurrent.ConcurrentLinkedQueue<Exception>()
    suspend fun askAll(questions: Map<String, List<String>>) = coroutineScope {
        questions.flatMap { (at, those) -> inQuestions(at, those).map { at to it } }.map { (at, some) ->
            async {
                try {
                    WakeAnswer(at, some, ask(at, some))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors += e
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }
    val first = askAll(mapOf(server to channels))
    val answered = first.flatMapTo(HashSet()) { it.channels }
    val answers = first + askAll(channels.filter { it !in answered && it in second }.groupBy { second.getValue(it) })
    if (answers.isEmpty()) errors.peek()?.let { throw it }
    return answers
}

/**
 * Asks one relay what happened on [channels], and ends a call that the other phone ended according to the answer. Needs no
 * key, so it also works while the phone is locked.
 */
suspend fun AndroidHaydnBetaController.checkWake(relayUrl: String, channels: List<String>): List<WakeAnswer> {
    val relay = relayClient()
    val call = activeCall.value
    val callAgeMs = call.began?.elapsedNow()?.inWholeMilliseconds
    val answers = try {
        askForWake(relayUrl, channels, secondWakeServers, ::wakeQuestions) { server, those -> relay.checkWake(those, server) }
    } catch (e: StackOverflowError) {
        throw IOException("The answer can't be read", e)
    }
    if (callAgeMs != null) endIfOtherHungUp(call, callAgeMs, answers)
    return answers
}

/**
 * The same for up to [WakeWatch.MOST_CHANNELS] [channels], once there is news after the [last] answer or after a minute or so. When the server
 * can't be reached, this asks the second servers of those chats too, and the answer comes at once.
 */
suspend fun AndroidHaydnBetaController.awaitWake(relayUrl: String, channels: List<String>, last: WakeAnswer?): List<WakeAnswer> = try {
    val relay = relayClient()
    val report = if (relay.hasLineTo(relayUrl)) relay.askOnLine(WakeQuestion(channels, last?.report?.now, HoldTimes.MOST_SECONDS), relayUrl)
    else holdForNews { relay.awaitWake(channels, relayUrl, last?.report?.now, it) }
    listOf(WakeAnswer(relayUrl, channels, report))
} catch (_: IOException) {
    checkWake(relayUrl, channels)
} catch (_: StackOverflowError) {
    checkWake(relayUrl, channels)
}

/**
 * Looks on the Quilibrium nodes for messages in the chats of these [channels], for a locked phone whose servers don't answer.
 * True if there is one to tell about. The chat itself can only read it once the phone is unlocked.
 */
suspend fun AndroidHaydnBetaController.lookOnNodes(channels: List<String>): Boolean {
    val groups = chatsOnNodes.filterKeys { it in channels }
    val shared = runCatching { lockedGroupsOnNodes(channels) }.getOrDefault(emptyMap())
    if (groups.isEmpty() && shared.isEmpty()) return false
    val found = withContext(Dispatchers.IO) { runCatching { quilibrium.receive(groups.values + shared.values.map { nodeBox(it.secret, writes = false) }) }.getOrNull() } ?: return false
    cameWhileLocked += found.news.keys.intersect(groups.values.toSet())
    if (testBuild) android.util.Log.i("HaydnQuilibrium", "locked: new in ${found.news.size}, to tell ${found.alerts.size}, unread ${found.unread.size}")
    // All of them, so that each is told about only once.
    val told = shared.filterValues { runCatching { hasNewsToTell(it) }.getOrDefault(false) }.keys
    return groups.any { (channel, group) -> group in found.alerts && channel !in quietWakeChannels } || told.any { it !in quietWakeChannels }
}

/**
 * What the second servers of [channels] know. A server only remembers wake-ups until it restarts, so the first one can
 * answer without knowing of any.
 */
suspend fun AndroidHaydnBetaController.checkSecondWake(channels: List<String>): List<WakeAnswer> =
    askSecondForWake(channels, secondWakeServers, ::wakeQuestions) { server, those -> relayClient().checkWake(those, server) }

internal suspend fun askSecondForWake(
    channels: List<String>, second: Map<String, String>,
    inQuestions: (String, List<String>) -> List<List<String>> = ::atOnce,
    ask: suspend (String, List<String>) -> WakeReport,
): List<WakeAnswer> = coroutineScope {
    channels.filter { it in second }.groupBy { second.getValue(it) }.map { (server, those) ->
        async { runCatching { askForWake(server, those, emptyMap(), inQuestions, ask) }.getOrDefault(emptyList()) }
    }.awaitAll().flatten()
}

/** The end of an earlier call can reach a server just after the next one began. */
private const val EARLIER_END_MS = 2_000L
/** This phone hears of a call a little later than the server. */
private const val HEARD_LATER_MS = 5_000L

/**
 * Whether the other phone ended the call that began [callAgeMs] before the question. Counted on each server's own clock.
 * While this one is [ringing], the server also knows when the other phone called, so even a very short call counts.
 */
internal fun hungUp(answers: List<WakeAnswer>, channel: String, callAgeMs: Long, ringing: Boolean = false): Boolean = answers.any {
    val news = it.report.channels[channel] ?: return@any false
    val began = it.report.now - callAgeMs
    news.callEnd > began + EARLIER_END_MS || (ringing && news.call > began - HEARD_LATER_MS && news.callEnd > news.call)
}

private fun ActiveCallState.canBeHungUp() = !isGroupCall && phase != CallPhase.IDLE && phase != CallPhase.ENDED

private fun AndroidHaydnBetaController.endIfOtherHungUp(call: ActiveCallState, callAgeMs: Long, answers: List<WakeAnswer>) {
    if (!call.canBeHungUp() || !hungUp(answers, bundle.ownWakeChannel(call.conversationId), callAgeMs, ringing = call.phase == CallPhase.INCOMING_RINGING)) return
    controllerScope.launch {
        runCatching {
            serializedTx {
                endCallFromPeer(EventKind.CallEnd(call.callIdHex, "hangup"))
                settleRinging()
            }
        }
    }
}

/**
 * Ends a call when the other phone hung up. A locked phone can neither send nor read that as a message, but the wake
 * channel needs no key. Not for groups, where the call goes on when one person leaves.
 */
internal fun AndroidHaydnBetaController.checkIfOtherHungUp() {
    val call = activeCall.value
    if (!call.canBeHungUp() || !askingIfHungUp.tryLock()) return
    controllerScope.launch {
        // Without an answer it is asked again in a moment.
        runCatching {
            val meta = bundle.conversationMeta[call.conversationId] ?: return@runCatching
            checkWake(meta.originOperatorUrl, listOf(bundle.ownWakeChannel(meta.groupIdHex)))
        }
    }.invokeOnCompletion { askingIfHungUp.unlock() }
}
