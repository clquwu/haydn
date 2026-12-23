package chat.haydn.shared

/** Live state for one linked browser. Losing it is safe: the browser asks for everything again. */
internal class BrowserSession {
    var epoch: String? = null
    var cursor = 0L
    var sent = 0L
    var lastHeardMs = 0L
    var order: List<String> = emptyList()
    var me: String? = null
    val digests = mutableMapOf<String, String>()

    /** Everything the browser's copy was made from, only to compare, and until when nothing in it expires. */
    var shown: Any? = null
    var shownUntilMs = 0L

    fun restart(newEpoch: String?) {
        epoch = newEpoch
        sent = 0L
        order = emptyList()
        me = null
        digests.clear()
        shown = null
    }

    /** Whether the browser already has this list of chats and this name. */
    fun has(newOrder: List<String>, newMe: String) = order == newOrder && me == newMe
}

/** Browsers slow a hidden tab down to one request a minute. Starting over each time would send every chat again. */
private const val KEEP_SESSION_MS = 150_000L

/**
 * Serves linked browsers: carries out their requests, then sends them the chats that changed.
 * Runs inside the controller's lock at the start of each sync. A failure never stops the sync.
 */
internal suspend fun AndroidHaydnBetaController.serveLinkedBrowsersLocked() {
    if (bundle.browserLinks.isEmpty() || !bundle.appState.relayConnected) return
    val relay = relayClient()
    for ((deviceId, link) in bundle.browserLinks) {
        val session = browserSessions.getOrPut(deviceId) { BrowserSession() }
        runCatching { serveBrowserLocked(relay, deviceId, link, session) }
            // Start over on the next request instead of guessing what arrived.
            .onFailure { session.restart(null) }
    }
}

private suspend fun AndroidHaydnBetaController.serveBrowserLocked(
    relay: HttpRelayClient,
    deviceId: String,
    link: BrowserLink,
    session: BrowserSession,
) {
    val nowMs = PlatformCrypto.nowEpochMillis()
    suspend fun reply(update: (Long) -> BrowserUpdate) {
        relay.postCompanion("browser", link.tokenHex, BrowserCompanion.sealUpdate(link, update(session.sent + 1).copy(now = nowMs)), link.relayUrl)
        session.sent++
    }
    for ((seq, bytes) in relay.pollCompanion("phone", link.tokenHex, session.cursor, link.relayUrl)) {
        session.cursor = seq
        // Skip anything that does not open with this browser's key.
        val request = runCatching { BrowserCompanion.openRequest(link, bytes) }.getOrNull() ?: continue
        if (request.type == "bye") {
            commitBundle(bundle.copy(browserLinks = bundle.browserLinks - deviceId))
            browserSessions.remove(deviceId)
            return
        }
        session.lastHeardMs = nowMs
        if (!link.used && bundle.browserLinks[deviceId]?.used == false) {
            commitBundle(syncLinkedDevicesState(bundle.copy(browserLinks = bundle.browserLinks + (deviceId to link.copy(used = true)))))
        }
        if (request.type == "hello" || session.epoch != request.epoch) session.restart(request.epoch)
        when (request.type) {
            "ping" -> reply { n -> BrowserUpdate(epoch = request.epoch, n = n, type = "pong") }
            "send" -> {
                val recent = kotlin.math.abs(nowMs - request.at) < BrowserCompanion.MAX_REQUEST_AGE_MS
                val ok = recent && sendForBrowserLocked(deviceId, request)
                reply { n -> BrowserUpdate(epoch = request.epoch, n = n, type = "sent", id = request.id, ok = ok) }
            }
        }
    }
    val epoch = session.epoch ?: return
    if (nowMs - session.lastHeardMs > KEEP_SESSION_MS) return session.restart(null)

    val me = bundle.appState.meName
    val now = Triple(bundle.appState.conversations, me, bundle.reactionIndex)
    if (nowMs < session.shownUntilMs && session.shown == now) return
    session.shown = null
    val chats = BrowserCompanion.chatsFor(bundle.appState, nowMs, bundle.reactionIndex)
    val order = chats.map { it.id }
    val changed = chats.map { it to BrowserCompanion.digest(it) }.filter { (chat, digest) -> session.digests[chat.id] != digest }
    fun upToDate() {
        session.shown = now
        session.shownUntilMs = now.first.minOfOrNull { c -> c.messages.minOfOrNull { it.expiresAtMs ?: Long.MAX_VALUE } ?: Long.MAX_VALUE } ?: Long.MAX_VALUE
    }
    if (changed.isEmpty() && session.has(order, me)) return upToDate()
    val batches = BrowserCompanion.batches(changed.map { it.first }).ifEmpty { listOf(emptyList()) }
    val digests = changed.associate { (chat, digest) -> chat.id to digest }
    for (batch in batches.take(BrowserCompanion.MAX_UPDATES_AT_ONCE)) {
        reply { n ->
            BrowserUpdate(epoch = epoch, n = n, type = "chats", me = me, order = order, chats = batch)
        }
        // Whatever is left still counts as changed and goes out with the next sync.
        batch.forEach { session.digests[it.id] = digests.getValue(it.id) }
    }
    session.digests.keys.retainAll(order.toSet())
    session.order = order
    session.me = me
    if (batches.size <= BrowserCompanion.MAX_UPDATES_AT_ONCE) upToDate()
}

private suspend fun AndroidHaydnBetaController.sendForBrowserLocked(deviceId: String, request: BrowserRequest): Boolean {
    val link = bundle.browserLinks[deviceId] ?: return false
    if (request.id in link.doneRequestIds) return true
    val chat = bundle.appState.conversations.firstOrNull { it.id == request.chat }
        ?.takeIf { !it.isLocked && !it.groupOnly && !it.isReadOnlyArchive } ?: return false
    val ok = chat.messages.any { it.eventIdHex == request.id } ||
        sendTextLocked(chat.id, request.text, request.replyTo, eventId = request.id).isSuccess
    if (ok) {
        val done = (link.doneRequestIds + request.id).takeLast(200)
        commitBundle(bundle.copy(browserLinks = bundle.browserLinks + (deviceId to link.copy(doneRequestIds = done))))
    }
    return ok
}
