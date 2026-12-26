package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Live state for one linked browser. Losing it is safe: the browser asks for everything again. */
internal class BrowserSession {
    var epoch: String? = null
    var cursor = 0L
    var sent = 0L
    var lastHeardMs = 0L
    var order: List<String> = emptyList()
    var locked: List<String> = emptyList()
    var me: String? = null
    val digests = mutableMapOf<String, String>()

    /** Everything the browser's copy was made from, only to compare, and until when nothing in it expires. */
    var shown: Any? = null
    var shownUntilMs = 0L

    private var sending: Job? = null

    /** Something is still on its way to the browser. Until it is through, nothing more is made for it. */
    val isBusy: Boolean get() = sending?.isActive == true

    /** Sends [updates] one after the other, without holding up anything else. */
    fun send(scope: CoroutineScope, updates: List<ByteArray>, post: suspend (ByteArray) -> Unit, failed: suspend () -> Unit) {
        if (updates.isEmpty()) return
        sending = scope.launch {
            try {
                updates.forEach { postPatiently(it, post) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed()
            }
        }
    }

    /** A server that is full has room again once the browser has read some. Starting over would send everything again. */
    private suspend fun postPatiently(update: ByteArray, post: suspend (ByteArray) -> Unit) {
        for (waitMs in listOf(2_000L, 4_000L, 8_000L)) {
            try {
                return post(update)
            } catch (_: IOException) {
                delay(waitMs)
            }
        }
        post(update)
    }

    fun stop() {
        sending?.cancel()
    }

    fun restart(newEpoch: String?) {
        epoch = newEpoch
        sent = 0L
        order = emptyList()
        locked = emptyList()
        me = null
        digests.clear()
        shown = null
    }

    fun sendAgain(chatId: String) {
        digests -= chatId
        shown = null
    }

    /** Whether the browser already has these lists of chats and this name. */
    fun has(newOrder: List<String>, newLocked: List<String>, newMe: String) = order == newOrder && locked == newLocked && me == newMe
}

/** Browsers slow a hidden tab down to one request a minute. Starting over each time would send every chat again. */
private const val KEEP_SESSION_MS = 150_000L

/** What a browser asked for through the channel with this token. */
internal class BrowserMail(val tokenHex: String, val requests: Result<List<Pair<Long, ByteArray>>>)

/** Reads the browsers' requests outside the lock. A server that doesn't answer holds up neither messages nor calls. */
internal class BrowserPolls(private val scope: CoroutineScope) {
    private class Poll(val tokenHex: String, val mail: Deferred<BrowserMail>)

    private val running = mutableMapOf<String, Poll>()

    /** What has arrived after at most [waitMs]. The next round gets the rest. One call at a time. */
    suspend fun collect(
        links: Map<String, BrowserLink>,
        waitMs: Long = 1_000L,
        poll: suspend (deviceId: String, link: BrowserLink) -> List<Pair<Long, ByteArray>>,
    ): Map<String, BrowserMail> {
        for ((deviceId, link) in links) {
            val earlier = running[deviceId]
            if (earlier?.tokenHex == link.tokenHex) continue
            // It was linked again meanwhile, and nothing more comes over the old link.
            earlier?.mail?.cancel()
            running[deviceId] = Poll(link.tokenHex, scope.async { BrowserMail(link.tokenHex, runCatching { poll(deviceId, link) }) })
        }
        withTimeoutOrNull(waitMs) { running.values.map { it.mail }.joinAll() }
        val done = running.filterValues { it.mail.isCompleted }
        running -= done.keys
        return done.mapValues { it.value.mail.await() }
    }
}

/** Called once per sync, before the lock is taken. */
/** Clears the chats from a browser's screen, if it is open or opens in the next minutes. */
internal suspend fun sayGoodbye(relay: HttpRelayClient, link: BrowserLink, session: BrowserSession?) {
    val bye = BrowserUpdate(epoch = session?.epoch.orEmpty(), n = (session?.sent ?: 0L) + 1, type = "bye", now = PlatformCrypto.nowEpochMillis())
    runCatching { relay.postCompanion("browser", link.tokenHex, BrowserCompanion.sealUpdate(link, bye), link.relayUrl) }
}

internal suspend fun AndroidHaydnBetaController.readLinkedBrowsers(): Map<String, BrowserMail> {
    if (bundle.browserLinks.isEmpty()) return emptyMap()
    val links = serializedTx {
        if (!bundle.appState.relayConnected) emptyMap()
        else bundle.browserLinks.mapValues { (deviceId, link) -> link to (browserSessions[deviceId]?.cursor ?: 0L) }
    }
    val relay = relayClient()
    return browserPolls.collect(links.mapValues { it.value.first }) { deviceId, link ->
        relay.pollCompanion("phone", link.tokenHex, links.getValue(deviceId).second, link.relayUrl)
    }
}

/**
 * Serves linked browsers: carries out their requests in [mail], then sends them the chats that changed.
 * Runs inside the controller's lock at the start of each sync, but nothing is sent before it is released.
 * A failure never stops the sync.
 */
internal suspend fun AndroidHaydnBetaController.serveLinkedBrowsersLocked(mail: Map<String, BrowserMail>) {
    if (bundle.browserLinks.isEmpty() || !bundle.appState.relayConnected) return
    val relay = relayClient()
    for ((deviceId, link) in bundle.browserLinks) {
        // The browser may have been removed or linked again since it was asked.
        val requests = mail[deviceId]?.takeIf { it.tokenHex == link.tokenHex }?.requests ?: continue
        val session = browserSessions.getOrPut(deviceId) { BrowserSession() }
        // The server keeps what the browser asked until the next round.
        if (session.isBusy) continue
        runCatching {
            val updates = answerBrowserLocked(deviceId, link, session, requests.getOrThrow())
            session.send(
                controllerScope, updates,
                post = { relay.postCompanion("browser", link.tokenHex, it, link.relayUrl) },
                // Start over on the next request instead of guessing what arrived.
                failed = { serializedTx { session.restart(null) } },
            )
        }.onFailure { session.restart(null) }
    }
}

/** What to send to the browser, in this order. */
private suspend fun AndroidHaydnBetaController.answerBrowserLocked(
    deviceId: String,
    link: BrowserLink,
    session: BrowserSession,
    requests: List<Pair<Long, ByteArray>>,
): List<ByteArray> {
    val nowMs = PlatformCrypto.nowEpochMillis()
    val updates = mutableListOf<ByteArray>()
    fun reply(update: (Long) -> BrowserUpdate) {
        updates += BrowserCompanion.sealUpdate(link, update(session.sent + 1).copy(now = nowMs))
        session.sent++
    }
    for ((seq, bytes) in requests) {
        val request = runCatching { BrowserCompanion.openRequest(link, bytes) }.getOrNull()
        // The browser says this only once, so the server keeps it until it is saved here.
        if (request?.type == "bye") {
            commitBundle(bundle.copy(browserLinks = bundle.browserLinks - deviceId))
            browserSessions.remove(deviceId)
            return emptyList()
        }
        session.cursor = seq
        // Skip anything that does not open with this browser's key.
        if (request == null) continue
        session.lastHeardMs = nowMs
        if (!link.used && bundle.browserLinks[deviceId]?.used == false) {
            commitBundle(syncLinkedDevicesState(bundle.copy(browserLinks = bundle.browserLinks + (deviceId to link.copy(used = true)))))
        }
        if (request.type == "hello" || session.epoch != request.epoch) session.restart(request.epoch)
        when (request.type) {
            "ping" -> reply { n -> BrowserUpdate(epoch = request.epoch, n = n, type = "pong") }
            "send" -> {
                val recent = kotlin.math.abs(nowMs - request.at) < BrowserCompanion.MAX_REQUEST_AGE_MS
                val ok = sendForBrowserLocked(deviceId, request, recent)
                // The browser shows what it sent until the chat comes, also when the message is not among the newest any more.
                session.sendAgain(request.chat)
                // Without an answer the browser asks again.
                if (ok != null) reply { n -> BrowserUpdate(epoch = request.epoch, n = n, type = "sent", id = request.id, ok = ok) }
            }
        }
    }
    val epoch = session.epoch ?: return updates
    if (nowMs - session.lastHeardMs > KEEP_SESSION_MS) {
        session.restart(null)
        return updates
    }

    val me = bundle.appState.meName
    val now = Triple(bundle.appState.conversations, me, bundle.reactionIndex)
    if (nowMs < session.shownUntilMs && session.shown == now) return updates
    session.shown = null
    val chats = browserChats.of(bundle.appState, nowMs, bundle.reactionIndex)
    val order = chats.map { it.shown.id }
    val locked = bundle.appState.conversations.filter { it.isLocked && !it.groupOnly }.map { it.id }
    val changed = chats.map { it.shown to it.digest }.filter { (chat, digest) -> session.digests[chat.id] != digest }
    fun upToDate() {
        session.shown = now
        session.shownUntilMs = now.first.minOfOrNull { c -> c.messages.minOfOrNull { it.expiresAtMs ?: Long.MAX_VALUE } ?: Long.MAX_VALUE } ?: Long.MAX_VALUE
    }
    if (changed.isEmpty() && session.has(order, locked, me)) {
        upToDate()
        return updates
    }
    // One more than goes out now, to know whether something is left.
    val batches = BrowserCompanion.batches(changed.map { it.first }, order + locked, most = BrowserCompanion.MAX_UPDATES_AT_ONCE + 1)
        .ifEmpty { listOf(emptyList()) }
    val digests = changed.associate { (chat, digest) -> chat.id to digest }
    for (batch in batches.take(BrowserCompanion.MAX_UPDATES_AT_ONCE)) {
        reply { n ->
            BrowserUpdate(epoch = epoch, n = n, type = "chats", me = me, order = order, locked = locked, chats = batch)
        }
        // Whatever is left still counts as changed and goes out with the next sync.
        batch.forEach { session.digests[it.id] = digests.getValue(it.id) }
    }
    session.digests.keys.retainAll(order.toSet())
    session.order = order
    session.locked = locked
    session.me = me
    if (batches.size <= BrowserCompanion.MAX_UPDATES_AT_ONCE) upToDate()
    return updates
}

/** Null while nobody can say whether the message was saved. */
private suspend fun AndroidHaydnBetaController.sendForBrowserLocked(deviceId: String, request: BrowserRequest, recent: Boolean): Boolean? {
    val link = bundle.browserLinks[deviceId] ?: return false
    if (request.id in link.doneRequestIds) return true
    val chat = bundle.appState.conversations.firstOrNull { it.id == request.chat }
        ?.takeIf { !it.isLocked && !it.groupOnly && !it.isReadOnlyArchive } ?: return false
    fun isSaved() = bundle.appState.conversations.any { it.id == chat.id && it.messages.any { m -> m.eventIdHex == request.id } }
    suspend fun send() = sendTextLocked(chat.id, request.text, request.replyTo, eventId = request.id)
        .orSaved { runCatching { reloadState(); isSaved() } }
        .fold({ true }, { if (it is NotDoneException && it.userMessage == HaydnErrorCopy.SAVE_UNKNOWN) null else false })
    var ok = isSaved() || recent && send() ?: return null
    if (!ok && recent) {
        // A phone that is just being unlocked can't save anything yet, which says nothing about the message.
        if (runCatching { commitBundle(bundle) }.isFailure) return null
        ok = send() ?: return null
    }
    if (ok) {
        val done = (link.doneRequestIds + request.id).takeLast(200)
        commitBundle(bundle.copy(browserLinks = bundle.browserLinks + (deviceId to link.copy(doneRequestIds = done))))
    }
    return ok
}
