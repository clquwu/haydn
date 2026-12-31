package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Who is writing right now. In memory only.
 *
 * It travels like a message, inside the encrypted chat, and ends by itself soon after. So nobody tells that they stopped, and
 * nothing of it stays. The other person only hears it if they were here a moment ago: otherwise it would wait for them in vain.
 */
internal class Typing {
    private val _chats = MutableStateFlow(emptySet<String>())
    /** Those where the other person is writing. */
    val chats: StateFlow<Set<String>> = _chats.asStateFlow()

    private val heardAtMs = HashMap<String, Long>()
    private val toldAtMs = HashMap<String, List<Long>>()
    /** The chats where a message went out since they were told last. */
    private val sent = HashSet<String>()
    private val round = HashMap<String, Long>()

    /** Something new came from the other person of [chat]. */
    @Synchronized
    fun heard(chat: String, nowMs: Long) {
        heardAtMs[chat] = nowMs
    }

    /** Whether to tell them now. If so, that counts as done. A node of Quilibrium only takes so many messages in an hour. */
    @Synchronized
    fun mayTell(chat: String, overNodes: Boolean, nowMs: Long): Boolean {
        val heard = heardAtMs[chat] ?: return false
        if (nowMs - heard > HERE_MS) return false
        val told = toldAtMs[chat].orEmpty().filter { nowMs - it < HOUR_MS }
        if (chat !in sent && told.lastOrNull()?.let { nowMs - it < showsMs(overNodes) - EARLIER_MS } == true) return false
        if (overNodes && told.size >= MOST_OVER_NODES) return false
        toldAtMs[chat] = told + nowMs
        sent -= chat
        return true
    }

    /** What was written is on its way, so the next word is news again. It still counts for the hour. */
    @Synchronized
    fun sent(chat: String) {
        sent += chat
    }

    /** The number of this one, for [end]. */
    @Synchronized
    fun begin(chat: String): Long {
        val number = (round[chat] ?: 0) + 1
        round[chat] = number
        _chats.update { it + chat }
        return number
    }

    /** [number] is null when a message came: nobody is writing that one any more. */
    @Synchronized
    fun end(chat: String, number: Long? = null) {
        if (number == null || round[chat] == number) _chats.update { it - chat }
    }

    @Synchronized
    fun clear() {
        heardAtMs.clear()
        toldAtMs.clear()
        sent.clear()
        _chats.value = emptySet()
    }

    companion object {
        /** Over nodes, a message takes longer and there are fewer of them. */
        fun showsMs(overNodes: Boolean) = if (overNodes) MOST_SHOWN_MS else 12_000L
        private const val MOST_SHOWN_MS = 30_000L
        private const val EARLIER_MS = 3_000L
        private const val HERE_MS = 5 * 60_000L
        private const val HOUR_MS = 60 * 60_000L
        const val MOST_OVER_NODES = 20
    }
}

/** Called for every change of the text in [conversationId]. Mostly does nothing. */
suspend fun AndroidHaydnBetaController.tellTyping(conversationId: String) {
    val app = state.value
    val chat = app.conversations.firstOrNull { it.id == conversationId } ?: return
    prepareToSend(conversationId)
    if (!app.typingIndicatorEnabled || !app.relayConnected || chat.isGroup || chat.isReadOnlyArchive || chat.blocked) return
    val overNodes = bundle.conversationMeta[conversationId]?.isOnQuilibrium() ?: return
    if (!typing.mayTell(conversationId, overNodes, SystemClock.elapsedRealtime())) return
    controllerScope.launch {
        serializedTx {
            // What is waiting to be sent is worth more.
            if (bundle.outboxDrafts[conversationId].orEmpty().any { it.status == "queued" }) return@serializedTx
            runCatching {
                ensureConversationAuthorizedForSend(conversationId)
                val now = PlatformCrypto.nowEpochMillis()
                val event = HaydnEvent(
                    eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = now,
                    expiresAtMs = now + Typing.showsMs(overNodes) + 30_000L, kind = EventKind.Typing,
                )
                sendQuietly(conversationId, event) { it }
            }
        }
    }
}

/** One that was on its way for too long says nothing any more. */
internal fun AndroidHaydnBetaController.onTyping(chat: String, sentAtMs: Long, nowMs: Long, overNodes: Boolean) {
    val age = kotlin.math.abs(nowMs - sentAtMs)
    if (!bundle.appState.typingIndicatorEnabled || age > Typing.showsMs(overNodes)) return
    val number = typing.begin(chat)
    controllerScope.launch {
        delay(Typing.showsMs(overNodes))
        typing.end(chat, number)
    }
}

/** The chats where somebody is writing to me right now. */
val AndroidHaydnBetaController.typingChats: StateFlow<Set<String>> get() = typing.chats
