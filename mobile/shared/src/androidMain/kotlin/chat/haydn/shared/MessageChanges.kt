package chat.haydn.shared

import android.util.Base64
import kotlinx.serialization.Serializable
import org.json.JSONObject

/*
 * Editing and deleting messages for everyone. Only the sender of a message can do either. In a chat with one other person that is
 * certain, and in a group the message has to come from the same account.
 */

/** What happened to a message. It waits here if that message isn't loaded, or if it arrives later. */
@Serializable
data class MessageChange(
    /** The ID as it was sent. */
    val target: String,
    /** The other person in a group that sent both. Null in a private chat and for my own messages. */
    val sender: String? = null,
    val mine: Boolean = false,
    /** By the clock of the sender. */
    val atMs: Long,
    /** The new text, or null if the message was deleted. */
    val text: String? = null,
    /** It wasn't among the older messages either. */
    val looked: Boolean = false,
    /** It could be viewed once, and was. */
    val opened: Boolean = false,
) {
    fun isAbout(message: BetaMessage) = !message.isNotice && message.fromMe == mine && sentId(message.eventIdHex) == target &&
        (sender == null || message.senderAccount == sender) && (!opened || message.viewOnce)

    fun of(message: BetaMessage): BetaMessage = when {
        message.isDeleted -> message
        text == null -> message.withoutContent().copy(viewOnce = opened)
        !message.hasEditableText || atMs <= (message.editedAtMs ?: 0L) -> message
        else -> message.copy(text = text, editedAtMs = atMs)
    }
}

/** A deleted message, or an earlier text of it, that is still in the SDK's database of a private chat. */
@Serializable
data class RowsToDelete(val target: String, val mine: Boolean, val sentAtMs: Long, val tries: Int = 0)

private const val MOST_WAITING_CHANGES = 100
private const val MOST_WAITING_CHARS = 200_000
private const val MOST_ROWS_TO_DELETE = 500
private const val MOST_TRIES = 20
/** How far back the rows of a chat are looked through, 32 at a time. */
private const val MOST_ROW_PAGES = 128
private const val CLOCKS_DIFFER_MS = 24 * 3_600_000L

/** A photo or voice note has no text that could be another one. */
val BetaMessage.hasEditableText: Boolean
    get() = !isDeleted && !isNotice && !viewOnce && !text.isNullOrBlank() && fileName == null && voiceDurationMs == null && !isPreEnrollmentPlaintextIntro

/** Somebody else may have it, so there is something to delete for everyone. */
val BetaMessage.canBeDeletedForEveryone: Boolean
    get() = fromMe && !isDeleted && !isNotice && !isPreEnrollmentPlaintextIntro &&
        delivery != BetaDeliveryStatus.FAILED && delivery != BetaDeliveryStatus.QUARANTINED_REVOKED

/** What a sender keeps of a photo that can be viewed once: that there was one. */
internal fun BetaMessage.asSentOnce() = copy(
    viewOnce = true, text = null, fileName = null, fileMimeType = null, fileSizeLabel = null, isSmallPhoto = false,
    fileObjectIdHex = null, fileKeyHex = null, fileSha256Hex = null, mediaMirrors = emptyList(),
)

/** The same on the phone that can open it. */
internal fun BetaMessage.asOnceFrom(photo: EventKind.FileCard) = copy(
    viewOnce = true, text = photo.caption, fileObjectIdHex = photo.objectRef.objectId, fileKeyHex = photo.objectRef.keyHex,
    fileSha256Hex = photo.objectRef.ciphertextSha256Hex, mediaMirrors = photo.objectRef.mirrors,
)

internal fun BetaMessage.withoutContent() = BetaMessage(
    eventIdHex = eventIdHex, coppiceMessageIdHex = coppiceMessageIdHex, coppiceCursor = coppiceCursor, outboxSequence = outboxSequence,
    fromMe = fromMe, senderName = senderName, senderAccount = senderAccount, createdAtMs = createdAtMs, timeLabel = timeLabel,
    // Who has it doesn't matter any more, and nothing waits for it.
    delivery = if (fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null, hiddenLocally = hiddenLocally, expiresAtMs = expiresAtMs,
    isDeleted = true,
)

/** These messages with their [changes], also in what others quote of them. The same list if nothing in it changed. */
internal fun List<BetaMessage>.withChanges(changes: List<MessageChange>): List<BetaMessage> {
    val changed = HashMap<String, BetaMessage>()
    val first = map { message ->
        val next = changes.fold(message) { now, change -> if (change.isAbout(message)) change.of(now) else now }
        if (next !== message) changed[message.eventIdHex] = next
        next
    }
    if (changed.isEmpty()) return this
    return first.map { message ->
        val quoted = message.replyToEventIdHex?.let(changed::get)
        if (quoted == null || message.isDeleted) message
        else message.copy(replyPreviewText = message.replyPreviewText?.let { quoted.summary()?.take(80) })
    }
}

internal fun PersistedBetaBundle.withWaitingChange(conversationId: String, change: MessageChange): PersistedBetaBundle {
    val waiting = waitingChanges[conversationId].orEmpty()
    // The last text and a deletion are all that counts.
    val others = waiting.filterNot { it.target == change.target && it.sender == change.sender && it.mine == change.mine && (change.text == null || it.text != null && it.atMs < change.atMs) }
    var room = MOST_WAITING_CHARS
    val kept = (others + change).takeLast(MOST_WAITING_CHANGES).takeLastWhile { room -= it.text?.length ?: 0; room > 0 }
    return copy(waitingChanges = waitingChanges + (conversationId to kept))
}

/** Changes the messages in the saved state that something waits for. */
internal fun PersistedBetaBundle.withChangesMade(conversationId: String): PersistedBetaBundle {
    val waiting = waitingChanges[conversationId] ?: return this
    val chat = appState.conversations.firstOrNull { it.id == conversationId } ?: return copy(waitingChanges = waitingChanges - conversationId)
    val (due, left) = waiting.partition { change -> chat.messages.any(change::isAbout) }
    if (due.isEmpty()) return this
    val next = copy(
        waitingChanges = if (left.isEmpty()) waitingChanges - conversationId else waitingChanges + (conversationId to left),
        appState = appState.copy(
            conversations = appState.conversations.map { if (it.id == conversationId) it.copy(messages = chat.messages.withChanges(due)) else it },
        ),
    )
    return due.fold(next) { bundle, change ->
        chat.messages.filter(change::isAbout).fold(bundle) { b, message -> b.withTraceOf(conversationId, message, change, before = this) }
    }
}

internal fun PersistedBetaBundle.withGroupChange(group: String, change: MessageChange) = withWaitingChange(group, change).withChangesMade(group)

/** What else knows about a [message] that changed: alerts, reactions, the outbox, the backup, and the SDK's database. */
private fun PersistedBetaBundle.withTraceOf(
    conversationId: String, message: BetaMessage, change: MessageChange, before: PersistedBetaBundle,
): PersistedBetaBundle {
    if (message.isDeleted) return this
    val id = message.eventIdHex
    val noted = backupId(conversationId, id)
    if (change.text != null) {
        val inBackup = noted in before.archivedMessageEventIds || noted in before.pendingBackup?.messageIds.orEmpty()
        return if (inBackup) copy(partlySentInBackup = partlySentInBackup + noted) else this
    }
    val rows = RowsToDelete(change.target, message.fromMe, message.createdAtMs)
    return copy(
        unnotifiedIncomingKeys = unnotifiedIncomingKeys - "msg|$conversationId|$id",
        reactionIndex = reactionIndex[conversationId]?.let { reactionIndex + (conversationId to it - id) } ?: reactionIndex,
        hiddenInBackup = if (before.mayBeInBackup(conversationId, id)) hiddenInBackup + (noted to hiddenFrom(message.createdAtMs)) else hiddenInBackup,
        partlySentInBackup = partlySentInBackup - noted,
        rowsToDelete = chatsWithRowsOf(conversationId, change).fold(rowsToDelete) { all, chat ->
            all + (chat to (all[chat].orEmpty() + rows).takeLast(MOST_ROWS_TO_DELETE))
        },
        outboxDrafts = outboxDrafts.mapValues { (_, drafts) ->
            if (!message.fromMe) drafts else drafts.map { if (!it.isWaiting && it.isPartOf(change.target)) it.copy(eventBytesB64 = "") else it }
        },
        waitingGroupEvents = if (!message.fromMe || conversationId !in smallGroups) waitingGroupEvents else waitingGroupEvents.mapValues { (_, events) ->
            events.filterNot { it.groupIdHex == conversationId && it.isPartOf(change.target) }
        }.filterValues { it.isNotEmpty() },
        appState = appState.copy(
            conversations = appState.conversations.map { if (it.id == conversationId) it.withoutUnread(setOf(id)) else it },
        ),
    )
}

/** A group message travels in the private chats between its members. */
private fun PersistedBetaBundle.chatsWithRowsOf(conversationId: String, change: MessageChange): List<String> {
    val group = smallGroups[conversationId] ?: return listOf(conversationId)
    val people = if (change.mine) group.memberAccountIds.toSet() else setOfNotNull(change.sender)
    return appState.conversations.filter { !it.isGroup && it.peerAccountIdHex in people && it.id in conversationMeta }.map { it.id }
}

/** The message [target] itself or a later text of it, alone or as a copy for a group. */
private fun HaydnEvent.isPartOf(target: String): Boolean = when (val k = kind) {
    is EventKind.Edit -> k.targetIdHex == target
    is EventKind.GroupSync -> k.action == "message" && k.payloadJson?.let { runCatching { HaydnEvent.decode(it.hexToBytes()) }.getOrNull() }
        ?.let { it.kind !is EventKind.GroupSync && it.isPartOf(target) } == true
    is EventKind.Delete -> false
    else -> eventIdHex == target
}

private fun WaitingGroupEvent.isPartOf(target: String): Boolean =
    payloadHex.isNotEmpty() && runCatching { HaydnEvent.decode(payloadHex.hexToBytes()).isPartOf(target) }.getOrDefault(false)

private fun PersistedOutboxDraft.isPartOf(target: String): Boolean =
    eventBytesB64.isNotEmpty() && runCatching { HaydnEvent.decode(java.util.Base64.getDecoder().decode(eventBytesB64)).isPartOf(target) }.getOrDefault(false)

/** The pages of [conversationId] with their changes. [found] gets every changed message as it was. */
internal fun PersistedBetaBundle.withChangesInPages(
    conversationId: String,
    changes: List<MessageChange>,
    read: (conversationId: String, file: String) -> List<BetaMessage>?,
    write: (conversationId: String, messages: List<BetaMessage>) -> String,
    rewritten: (old: String, new: String) -> Unit = { _, _ -> },
    found: (MessageChange, BetaMessage) -> Unit,
): PersistedBetaBundle {
    val local = localHistory[conversationId] ?: return this
    var archived = archivedMessageEventIds
    val pages = local.pages.map { page ->
        val messages = read(conversationId, page.file) ?: return@map page
        for (change in changes) messages.filter(change::isAbout).forEach { found(change, it) }
        val next = messages.withChanges(changes)
        if (next === messages) return@map page
        val editedInBackup = page.inBackup && changes.any { it.text != null && messages.any(it::isAbout) }
        // The page is looked at once more. Only what was edited is new in it.
        if (editedInBackup) archived = (archived + messages.map { backupId(conversationId, it.eventIdHex) }).distinct()
        page.writtenTo(write(conversationId, next).also { rewritten(page.file, it) }).copy(inBackup = page.inBackup && !editedInBackup)
    }
    if (pages == local.pages) return this
    return copy(localHistory = localHistory + (conversationId to local.copy(pages = pages)), archivedMessageEventIds = archived)
}

/** Looks for the messages that changes wait for, once also among the older ones, which takes a while in a long chat. */
internal fun AndroidHaydnBetaController.settleChanges() {
    for ((chat, waiting) in bundle.waitingChanges) {
        val new = waiting.filterNot { it.looked }
        if (new.isEmpty()) continue
        val found = mutableListOf<Pair<MessageChange, BetaMessage>>()
        val pages = mutableMapOf<String, String>()
        val searched = bundle.withChangesInPages(chat, new, stateStore::readHistoryPage, stateStore::writeHistoryPage, { old, now -> pages[old] = now }) { change, message ->
            found += change to message
        }
        val left = waiting.filterNot { change -> found.any { it.first == change } }.map { it.copy(looked = true) }
        val before = searched
        val next = found.fold(searched.copy(waitingChanges = if (left.isEmpty()) searched.waitingChanges - chat else searched.waitingChanges + (chat to left))) { b, (change, message) ->
            b.withTraceOf(chat, message, change, before)
        }.withQuotesOf(chat, found)
        commitBundle(next)
        for ((old, now) in pages) if (old in loadedHistoryPages) loadedHistoryPages += now
        hydratedOlderMessages[chat]?.let { hydratedOlderMessages[chat] = it.withChanges(new) }
        publishUiState(bundle)
    }
}

/** Newer messages in the state can quote one in a page. */
private fun PersistedBetaBundle.withQuotesOf(conversationId: String, found: List<Pair<MessageChange, BetaMessage>>): PersistedBetaBundle {
    if (found.isEmpty()) return this
    val now = found.groupBy({ it.second.eventIdHex }, { it }).mapValues { (_, list) -> list.fold(list.first().second) { m, (change, _) -> change.of(m) } }
    return copy(
        appState = appState.copy(
            conversations = appState.conversations.map { chat ->
                if (chat.id != conversationId || chat.messages.none { it.replyToEventIdHex in now }) chat
                else chat.copy(messages = chat.messages.map { m ->
                    val quoted = now[m.replyToEventIdHex]
                    if (quoted == null || m.replyPreviewText == null) m else m.copy(replyPreviewText = quoted.summary()?.take(80))
                })
            },
        ),
    )
}

/** Deletes what the SDK still has of deleted messages. What doesn't work now is tried again with the next sync. */
internal suspend fun AndroidHaydnBetaController.deleteRowsLocked() {
    for ((chat, wanted) in bundle.rowsToDelete) {
        val meta = bundle.conversationMeta[chat]
        val left = if (meta == null || !meta.enrollmentComplete) emptyList() else runCatching {
            withEndpointOffline(meta) { ep ->
                val missing = wanted.toMutableList()
                val rows = mutableListOf<String>()
                fun call(command: JSONObject) = decodeOk(ep.call(command.toString().toByteArray()))
                var end = meta.messageCursor
                var pages = 0
                while (end > 0 && missing.isNotEmpty() && pages++ < MOST_ROW_PAGES) {
                    val start = (end - 32).coerceAtLeast(0L)
                    val list = call(JSONObject().put("op", "messages").put("after", start).put("limit", 32)).optJSONArray("messages")
                    var newestAtMs = 0L
                    for (i in (list?.length() ?: 0) - 1 downTo 0) {
                        val row = list!!.getJSONObject(i)
                        val mine = row.optString("sender") == meta.myMemberIdHex
                        val event = runCatching { HaydnEvent.decode(row.getString("bytes").hexToBytes()) }.getOrNull() ?: continue
                        if (mine) newestAtMs = maxOf(newestAtMs, event.createdAtMs)
                        val part = missing.firstOrNull { it.mine == mine && event.isPartOf(it.target) } ?: continue
                        rows += row.getString("id")
                        // Every later text came after it, so there is nothing more of this one.
                        if (!event.isEditOf(part.target)) missing -= part
                    }
                    end = start
                    // My own rows have the time of this phone.
                    if (newestAtMs > 0L) missing.removeAll { newestAtMs < it.sentAtMs - CLOCKS_DIFFER_MS }
                }
                for (id in rows) call(JSONObject().put("op", "purge_message").put("id", id))
            }
        }.fold({ emptyList() }, { wanted.map { it.copy(tries = it.tries + 1) }.filter { it.tries < MOST_TRIES } })
        val now = bundle.rowsToDelete[chat].orEmpty().filterNot { new -> wanted.any { it.target == new.target && it.mine == new.mine } } + left
        commitBundle(bundle.copy(rowsToDelete = if (now.isEmpty()) bundle.rowsToDelete - chat else bundle.rowsToDelete + (chat to now)))
        runCatching { retireResolvedPrefixIfNeeded(chat, forceIfAny = true) }
    }
}

private fun HaydnEvent.isEditOf(target: String): Boolean = when (val k = kind) {
    is EventKind.Edit -> k.targetIdHex == target
    is EventKind.GroupSync -> k.payloadJson?.let { runCatching { HaydnEvent.decode(it.hexToBytes()) }.getOrNull() }
        ?.let { it.kind !is EventKind.GroupSync && it.isEditOf(target) } == true
    else -> false
}

private fun AndroidHaydnBetaController.myMessage(conversationId: String, eventIdHex: String): BetaMessage {
    val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId } ?: error("Chat not found.")
    require(!chat.isReadOnlyArchive) { HaydnErrorCopy.ARCHIVED }
    val message = (chat.messages + hydratedOlderMessages[conversationId].orEmpty()).firstOrNull { it.eventIdHex == eventIdHex && it.fromMe }
    return requireNotNull(message?.takeUnless { it.isDeleted || it.isExpired(PlatformCrypto.nowEpochMillis()) }) { "This message is no longer here." }
}

internal suspend fun AndroidHaydnBetaController.editMessageLocked(conversationId: String, eventIdHex: String, body: String): Result<Unit> = runCatching {
    val message = myMessage(conversationId, eventIdHex)
    require(message.hasEditableText && message.canBeDeletedForEveryone) { "This message can’t be edited." }
    val text = body.trim()
    require(text.isNotEmpty()) { "Write something first." }
    if (text == message.text) return@runCatching
    // Later than the last one, also after this phone's clock was set back.
    val atMs = maxOf(PlatformCrypto.nowEpochMillis(), (message.editedAtMs ?: message.createdAtMs) + 1)
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = atMs,
        // It disappears together with the message.
        expiresAtMs = message.expiresAtMs,
        kind = EventKind.Edit(sentId(eventIdHex), text),
        important = true,
    )
    sendChange(conversationId, event, MessageChange(sentId(eventIdHex), mine = true, atMs = atMs, text = text))
}

internal suspend fun AndroidHaydnBetaController.deleteMessageLocked(conversationId: String, eventIdHex: String): Result<Unit> = runCatching {
    val message = myMessage(conversationId, eventIdHex)
    require(message.canBeDeletedForEveryone) { "This message can’t be deleted for everyone." }
    val nowMs = PlatformCrypto.nowEpochMillis()
    val target = sentId(eventIdHex)
    if (!takeBackUnsent(conversationId, target)) {
        val event = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = nowMs, kind = EventKind.Delete(target))
        sendChange(conversationId, event, MessageChange(target, mine = true, atMs = nowMs))
    }
    for (id in listOfNotNull(message.voiceObjectIdHex, message.fileObjectIdHex)) {
        stateStore.mediaCache.forget("file:$id")
        stateStore.directFiles.forget("file:$id")
        stateStore.noteFiles.forget("file:$id")
    }
}

/** True if no server has the message yet. Then nobody has to hear of it, and it is gone here too. */
private fun AndroidHaydnBetaController.takeBackUnsent(conversationId: String, target: String): Boolean {
    val meta = bundle.conversationMeta[conversationId] ?: return false
    val parts = bundle.outboxDrafts[conversationId].orEmpty().filter { it.isWaiting && it.isPartOf(target) }
    if (parts.isEmpty() || isConversationFenced(conversationId)) return false
    val stopped = if (!meta.enrollmentComplete) parts else runCatching {
        // The latest first, so that no change is left for a message that is gone.
        withEndpointOffline(meta) { ep -> parts.sortedByDescending { it.sequence }.filter { part -> runCatching { takeBack(ep, part.sequence) }.getOrDefault(false) } }
    }.getOrDefault(emptyList())
    val left = bundle.withoutSends(conversationId, stopped)
    if (stopped.none { it.eventIdHex == target }) {
        if (stopped.isNotEmpty()) commitBundle(left)
        return false
    }
    commitBundle(
        left.let { b ->
            b.copy(
                appState = b.appState.copy(
                    conversations = b.appState.conversations.map { chat ->
                        if (chat.id == conversationId) chat.copy(messages = chat.messages.filterNot { it.fromMe && it.eventIdHex == target }) else chat
                    },
                ),
            )
        },
    )
    return true
}

private suspend fun AndroidHaydnBetaController.sendChange(conversationId: String, event: HaydnEvent, change: MessageChange) {
    val change = { b: PersistedBetaBundle -> b.withWaitingChange(conversationId, change).withChangesMade(conversationId) }
    if (conversationId == NOTES_CHAT) commitBundle(change(bundle))
    else if (conversationId in bundle.smallGroups) sendGroupInnerEvent(conversationId, event, alongside = change).getOrThrow()
    else sendQuietly(conversationId, event, change)
    // From here on the others will hear of it, whatever happens to the older messages on this phone.
    runCatching { settleChanges() }
}

/** For what isn't a message of its own, such as a reaction. Saved together with [alongside], then sent in the background. */
internal suspend fun AndroidHaydnBetaController.sendQuietly(
    conversationId: String, event: HaydnEvent, alongside: (PersistedBetaBundle) -> PersistedBetaBundle,
) {
    // Audit Codex R10-M08: validate & prepare outbox admission BEFORE mutating local state,
    // and commit BOTH the projection AND immutable control draft in ONE atomic commitBundle!
    val encodedB64 = Base64.encodeToString(event.encode(), Base64.NO_WRAP)
    prepareOutboxAdmission(conversationId, candidateDraftB64Len = encodedB64.length)
    val meta = ensureConversationLocallySendable(conversationId, candidateDraftB64Len = encodedB64.length)
    val chat = meta.groupIdHex
    val draft = PersistedOutboxDraft(
        sequence = meta.nextOutboxSequence, eventIdHex = event.eventIdHex, eventBytesB64 = encodedB64, status = "queued", expiresAtMs = event.expiresAtMs,
    )
    val next = meta.copy(nextOutboxSequence = meta.nextOutboxSequence + 1, unretiredSinceLastRetire = meta.unretiredSinceLastRetire + 1)
    val changed = alongside(bundle)
    commitBundle(
        changed.copy(
            conversationMeta = changed.conversationMeta + (chat to next),
            outboxDrafts = changed.outboxDrafts + (chat to (changed.outboxDrafts[chat].orEmpty() + draft)),
        ),
    )
    if (!next.enrollmentComplete || isConversationFenced(chat)) return
    val account = bundle.appState.meAccountIdHex
    sendInBackground(chat, account)
}

internal suspend fun AndroidHaydnBetaController.openPhotoOnce(conversationId: String, eventIdHex: String): Result<ByteArray> = runCatching {
    val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId } ?: error("Chat not found.")
    fun find() = (bundle.appState.conversations.firstOrNull { it.id == conversationId }?.messages.orEmpty() + hydratedOlderMessages[conversationId].orEmpty())
        .firstOrNull { it.eventIdHex == eventIdHex && it.viewOnce && !it.fromMe && !it.isDeleted && !it.isExpired(PlatformCrypto.nowEpochMillis()) }
    val message = requireNotNull(find()) { HaydnErrorCopy.PHOTO_GONE }
    val photo = downloadAndDecryptMedia(
        chat.coppiceGroupIdHex, message.fileObjectIdHex.orEmpty(), message.fileKeyHex.orEmpty(), message.fileSha256Hex.orEmpty(), message.mediaMirrors,
    ).getOrThrow()
    try {
        // First it is gone, then it shows. Otherwise closing the app at the right moment would keep it.
        serializedTx {
            requireNotNull(find()) { HaydnErrorCopy.PHOTO_GONE }
            val nowMs = PlatformCrypto.nowEpochMillis()
            val target = sentId(eventIdHex)
            val opened = MessageChange(target, sender = message.senderAccount.takeIf { conversationId in bundle.smallGroups }, atMs = nowMs, opened = true)
            val change = { b: PersistedBetaBundle -> b.withWaitingChange(conversationId, opened).withChangesMade(conversationId) }
            val word = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = nowMs, kind = EventKind.Opened(target))
            // In a group, nobody hears who opened it. A chat that is read-only can't tell either.
            val told = conversationId !in bundle.smallGroups && runCatching { sendQuietly(conversationId, word, change) }.isSuccess
            if (!told) commitBundle(change(bundle))
            settleChanges()
            check(find() == null) { "Couldn’t open the photo. Try again." }
            message.fileObjectIdHex?.let {
                stateStore.mediaCache.forget("file:$it")
                stateStore.directFiles.forget("file:$it")
            }
            runCatching { deleteRowsLocked() }
        }
        photo
    } catch (e: Throwable) {
        photo.fill(0)
        throw e
    }
}
