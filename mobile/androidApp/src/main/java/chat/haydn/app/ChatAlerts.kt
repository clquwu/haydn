package chat.haydn.app

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.StorageInitState
import chat.haydn.shared.summary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What an alert says about the new messages of one chat. */
internal data class ChatAlert(val chatId: String, val title: String, val isGroup: Boolean, val lines: List<Line>) {
    data class Line(val sender: String, val text: String, val atMs: Long, val endsAtMs: Long?)
}

private const val MOST_LINES = 5

/**
 * The new messages of [chats], for alerts on an unlocked phone. Empty if alerts may not show any: then they only say that
 * something may have come.
 */
internal fun HaydnAppState.chatAlerts(chats: Collection<String>, screenLocked: Boolean): List<ChatAlert> {
    if (!messagesInAlerts || screenLocked || AuthRequirementPolicy.requiresAppLock(this)) return emptyList()
    return conversations.filter { it.id in chats && !it.blocked && !it.muted && !it.isLocked }.mapNotNull { chat ->
        val unread = chat.unreadIds.toSet()
        val lines = chat.messages
            .filter { it.eventIdHex in unread && !it.fromMe && !it.hiddenLocally && !it.isDeleted }
            .takeLast(MOST_LINES)
            .mapNotNull { message ->
                message.summary()?.let { ChatAlert.Line(message.senderName?.ifBlank { null } ?: chat.title, it.take(400), message.createdAtMs, message.expiresAtMs) }
            }
        if (lines.isEmpty()) null else ChatAlert(chat.id, chat.title, chat.isGroup, lines)
    }
}

/** Alerts with the messages in them, one for each chat, which can be answered. */
internal object ChatAlerts {
    private const val NOTIFICATION = 1003
    const val GROUP = "messages"
    const val ACTION_ANSWER = "chat.haydn.app.ANSWER_CHAT"
    const val ACTION_READ = "chat.haydn.app.READ_CHAT"
    const val EXTRA_CHAT = "chat"
    const val KEY_TEXT = "text"

    /** What is up right now, by chat. */
    private val shown = HashMap<String, ChatAlert>()

    /** Replies from alerts that did not finish sending yet. Memory only, cleared when the app locks. */
    private val unsent = HashMap<String, MutableList<String>>()

    /** Replies from alerts whose send is currently running, so they are not offered as drafts while in flight. */
    private val sending = HashMap<String, MutableList<String>>()

    @Synchronized
    fun markSending(chat: String, text: String) {
        sending.getOrPut(chat) { mutableListOf() }.add(text)
    }

    @Synchronized
    fun finishSending(chat: String, text: String) {
        val list = sending[chat] ?: return
        val at = list.lastIndexOf(text)
        if (at >= 0) list.removeAt(at)
        if (list.isEmpty()) sending.remove(chat)
    }

    @Synchronized
    fun keepUnsent(chat: String, text: String) {
        val list = unsent.getOrPut(chat) { mutableListOf() }
        if (list.lastOrNull() != text) list.add(text)
    }

    @Synchronized
    fun forgetUnsent(chat: String, text: String) {
        val list = unsent[chat] ?: return
        val at = list.lastIndexOf(text)
        if (at >= 0) list.removeAt(at)
        if (list.isEmpty()) unsent.remove(chat)
    }

    @Synchronized
    fun takeUnsent(chat: String): String? {
        val list = unsent.remove(chat) ?: return null
        val inFlight = sending[chat].orEmpty().toMutableList()
        val kept = mutableListOf<String>()
        for (item in list) {
            if (inFlight.remove(item)) continue
            kept.add(item)
        }
        return kept.joinToString("\n").ifEmpty { null }
    }

    @Synchronized
    fun clearUnsent() {
        unsent.clear()
    }

    fun isLocked(context: Context) = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

    @Synchronized
    fun post(context: Context, channel: String, alerts: List<ChatAlert>, silent: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for (alert in alerts) {
            if (shown[alert.chatId] == alert) continue
            shown[alert.chatId] = alert
            manager.notify(alert.chatId, NOTIFICATION, build(context, channel, alert, silent))
        }
    }

    /** Messages that were read elsewhere, deleted, changed or have disappeared also do so in the alerts. */
    @Synchronized
    fun follow(context: Context, channel: String, state: HaydnAppState) {
        if (shown.isEmpty()) return
        // While the screen is locked, they are out of sight and stay as they are, unless there is nothing left in them.
        val now = state.chatAlerts(shown.keys.toList(), screenLocked = false).associateBy { it.chatId }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for ((chat, before) in shown.toList()) {
            val alert = now[chat]
            // New ones come with a sound of their own, from the service.
            val lines = alert?.lines?.filter { line -> before.lines.any { it.atMs == line.atMs && it.sender == line.sender } }.orEmpty()
            when {
                alert == null || lines.isEmpty() -> cancel(context, chat)
                lines != before.lines -> alert.copy(lines = lines).let {
                    shown[chat] = it
                    manager.notify(chat, NOTIFICATION, build(context, channel, it, silent = true))
                }
            }
        }
    }

    @Synchronized
    fun cancel(context: Context, chat: String) {
        shown.remove(chat)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(chat, NOTIFICATION)
        // The one for the lock screen stands for all of them.
        if (manager.activeNotifications.none { it.id == NOTIFICATION && it.tag != chat }) manager.cancel(HaydnAlerts.MESSAGE_NOTIFICATION)
    }

    /** Android keeps an alert that was just answered, until the app has shown it once more. */
    @Synchronized
    fun cancelAnswered(context: Context, channel: String, chat: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager?.activeNotifications.orEmpty().any { it.id == NOTIFICATION && it.tag == chat }) {
            val alert = shown[chat] ?: ChatAlert(chat, "Haydn", false, emptyList())
            manager?.notify(chat, NOTIFICATION, build(context, channel, alert, silent = true))
        }
        cancel(context, chat)
    }

    /** Also those of before the app was started again. */
    @Synchronized
    fun cancelAll(context: Context) {
        shown.clear()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications.filter { it.id == NOTIFICATION }.forEach { manager.cancel(it.tag, it.id) }
    }

    /** The answer didn't go out. It stays there to be read and copied. */
    @Synchronized
    fun notSent(context: Context, channel: String, chat: String, text: String) {
        val alert = shown[chat] ?: ChatAlert(chat, "Haydn", false, emptyList())
        context.getSystemService(NotificationManager::class.java)?.notify(chat, NOTIFICATION, build(context, channel, alert, silent = false, notSent = text))
    }

    private fun build(context: Context, channel: String, alert: ChatAlert, silent: Boolean, notSent: String? = null): Notification {
        val me = Person.Builder().setName("You").build()
        val style = NotificationCompat.MessagingStyle(me).setGroupConversation(alert.isGroup)
        if (alert.isGroup) style.setConversationTitle(alert.title)
        for (line in alert.lines) style.addMessage(line.text, line.atMs, Person.Builder().setName(line.sender).build())
        if (notSent != null) style.addMessage("Not sent: $notSent", System.currentTimeMillis(), me)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(chat.haydn.ui.R.drawable.haydn_mark)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            // Not on the lock screen. There, the one that says nothing stands for them.
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setGroup(GROUP)
            // Not to watches and other devices, and no replies that Android thought up after reading along.
            .setLocalOnly(true)
            .setAllowSystemGeneratedContextualActions(false)
            .setSilent(silent)
            .setAutoCancel(true)
            .setContentIntent(HaydnConnectionService.openChat(context, alert.chatId))
        alert.lines.mapNotNull { it.endsAtMs }.minOrNull()?.let { builder.setTimeoutAfter((it - System.currentTimeMillis()).coerceAtLeast(1L)) }
        val answer = NotificationCompat.Action.Builder(0, "Answer", action(context, ACTION_ANSWER, alert.chatId, PendingIntent.FLAG_MUTABLE))
            .addRemoteInput(RemoteInput.Builder(KEY_TEXT).setLabel("Write an answer").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false).setShowsUserInterface(false).setAuthenticationRequired(true).build()
        val read = NotificationCompat.Action.Builder(0, "Mark as read", action(context, ACTION_READ, alert.chatId, PendingIntent.FLAG_IMMUTABLE))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false).setAuthenticationRequired(true).build()
        return builder.addAction(answer).addAction(read).build()
    }

    /** Each chat has its own, which Android tells apart by the address. Only this app can receive them. */
    private fun action(context: Context, name: String, chat: String, kind: Int): PendingIntent = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, HaydnAnswerReceiver::class.java).setAction(name).setData(Uri.fromParts("haydn-chat", chat, null)).putExtra(EXTRA_CHAT, chat),
        // Before Android 12 everything can be changed unless it says otherwise.
        (if (kind == PendingIntent.FLAG_MUTABLE && Build.VERSION.SDK_INT < 31) 0 else kind) or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** Answers a chat or marks it as read from its alert, without opening the app. */
class HaydnAnswerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val chat = intent.getStringExtra(ChatAlerts.EXTRA_CHAT) ?: return
        val action = intent.action
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(ChatAlerts.KEY_TEXT)?.toString()?.trim()
        val app = context.applicationContext
        val pending = goAsync()
        val isReply = action == ChatAlerts.ACTION_ANSWER && !text.isNullOrEmpty()
        if (isReply) ChatAlerts.markSending(chat, text!!)
        // Keep the send running even if Android's broadcast window runs out.
        val work = replyScope.async {
            try {
                runCatching { act(app, action, chat, text) }.getOrDefault(false)
            } finally {
                if (isReply) ChatAlerts.finishSending(chat, text!!)
            }
        }
        replyScope.launch {
            try {
                // Android gives this ten seconds. Never dismiss a reply unless sendText actually succeeded.
                val done = withTimeoutOrNull(8_500L) { work.await() }
                if (isReply) {
                    if (done == true) {
                        ChatAlerts.forgetUnsent(chat, text!!)
                        ChatAlerts.cancelAnswered(app, HaydnAlerts.MESSAGE_CHANNEL, chat)
                    } else if (done == false) {
                        if (!AuthRequirementPolicy.requiresAppLock(HaydnAppControllerHolder.get(app).state.value)) {
                            ChatAlerts.keepUnsent(chat, text!!)
                        }
                        ChatAlerts.notSent(app, HaydnAlerts.MESSAGE_CHANNEL, chat, text!!)
                    } else {
                        ChatAlerts.notSent(app, HaydnAlerts.MESSAGE_CHANNEL, chat, text!!)
                        replyScope.launch {
                            if (work.await()) {
                                ChatAlerts.forgetUnsent(chat, text)
                                ChatAlerts.cancelAnswered(app, HaydnAlerts.MESSAGE_CHANNEL, chat)
                            } else if (!AuthRequirementPolicy.requiresAppLock(HaydnAppControllerHolder.get(app).state.value)) {
                                ChatAlerts.keepUnsent(chat, text)
                            }
                        }
                    }
                } else {
                    ChatAlerts.cancelAnswered(app, HaydnAlerts.MESSAGE_CHANNEL, chat)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun act(context: Context, action: String?, chat: String, text: String?): Boolean {
        val controller = HaydnAppControllerHolder.get(context)
        if (controller.state.value.storageInitState != StorageInitState.READY) runCatching { controller.initialize() }
        val state = controller.state.value
        // The lock can have come on since the alert.
        if (AuthRequirementPolicy.requiresAppLock(state) || ChatAlerts.isLocked(context)) return false
        if (state.conversations.none { it.id == chat && !it.blocked && !it.isReadOnlyArchive }) return false
        if (action == ChatAlerts.ACTION_ANSWER) {
            if (text.isNullOrEmpty()) return true
            if (controller.sendText(chat, text, null).isFailure) return false
            ChatAlerts.forgetUnsent(chat, text)
            replyScope.launch { runCatching { controller.markRead(chat) } }
            return true
        }
        return runCatching { controller.markRead(chat) }.isSuccess
    }

    private companion object {
        val replyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
