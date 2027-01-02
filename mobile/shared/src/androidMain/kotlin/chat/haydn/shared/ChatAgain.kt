package chat.haydn.shared

import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/*
 * A chat goes on after one of the two restored their account on a new phone, without a tap on either side.
 *
 * The keys of messages were only on the old phone, and nobody may use such keys twice. So the two phones set up the chat again,
 * between the same two accounts that it always had: the contact list gives the restored phone the secret of its account in this
 * chat, see [GoesOn]. With that it signs a new device list, without the old phone, and leaves an ordinary invite on the chat's
 * server under a name that only the two can compute. The other phone hears that the contact has a new phone, finds that list
 * and the invite, and answers. Both check that the other one is on the newest signed list of the real account they know.
 *
 * Whoever has the 24 words can do the same. That is what they are for, and the other person sees a line about the new phone.
 *
 * To the server, two accounts that it knows already set up a chat again. If all chats of a person did that at once, it could
 * tell that they belong together. So each has a random time in the hours after a restore. One that is opened goes first.
 */

/** On the phone that stayed: the other one was replaced [sinceMs], and at [askAtMs] this phone looks for the new one. */
@Serializable
data class NewPhone(val sinceMs: Long, val askAtMs: Long = 0)

/** What the user wrote while the chat had no keys. It is only numbered once it goes out. */
@Serializable
data class WaitingSend(val eventIdHex: String, val eventB64: String, val expiresAtMs: Long? = null)

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS
/** As long as an invite can stay on a server. */
private const val WEEK_MS = 7 * DAY_MS
private const val LOOK_FOR_MS = 60 * DAY_MS
private const val MOST_WAITING = 200

/** The chats that wait for new keys, and since when. */
internal fun PersistedBetaBundle.waitsSinceMs(chat: String): Long? =
    restoredChats[chat]?.takeIf { it.sinceMs > 0 && it.goesOn?.side.orEmpty().isNotEmpty() }?.sinceMs
        ?: conversationMeta[chat]?.newPhone?.sinceMs?.takeIf { !isArchived(chat) }

internal fun PersistedBetaBundle.isArchived(chat: String): Boolean = appState.conversations.any { it.id == chat && it.isReadOnlyArchive }

/** The user's account in the old [chat], which it keeps. */
internal fun PersistedBetaBundle.accountForAgain(chat: String): ChatAccount =
    conversationMeta[chat]?.me ?: restoredChats[chat]?.keys ?: throw IOException("This chat has no account")

/** For the screen: somebody can go on writing in it. */
internal fun BetaConversation.waiting(sinceMs: Long?, needsWords: Boolean = false): BetaConversation = if (sinceMs == null || isGroup || blocked) this else copy(
    isReadOnlyArchive = false, archiveDividerNote = null, isLocalCoppiceBacked = false, waitsSinceMs = sinceMs,
    needsWords = needsWords,
    trustStatus = if (trustStatus == BetaTrustStatus.KEY_CHANGED) BetaTrustStatus.UNVERIFIED else trustStatus,
)

/**
 * The name of the invite that [creator], whose device list has the digest [list], leaves for [other]. Both know the chat's
 * first number, which only its servers know besides them, and a new device list gives a new name.
 */
internal fun inviteAgain(name: String, creator: String, other: String, list: String, week: Long): String =
    PlatformCrypto.sha256("haydn.chat.again/1|$name|$creator|$other|$list|$week".encodeToByteArray()).toHexLower().take(32)

/** If both have a new phone, only one of the two invites is answered: that of the smaller account. */
internal fun answersIn(mine: String, theirs: String, haveNewPhone: Boolean): Boolean = !haveNewPhone || mine > theirs

/** How long the phone that stayed waits until it looks again. Most people restore within a day, and it costs one request. */
internal fun lookAgainAfterMs(ageMs: Long): Long = when {
    ageMs < HOUR_MS -> 2 * MINUTE_MS
    ageMs < DAY_MS -> 10 * MINUTE_MS
    ageMs < WEEK_MS -> HOUR_MS
    else -> 6 * HOUR_MS
}

private const val AGAIN = "again "

/** For [spaceTurns]: when a restored chat or group goes on. */
internal fun goOn(chat: String) = AGAIN + chat

internal fun chatOfTurn(name: String): String? = name.takeIf { it.startsWith(AGAIN) }?.removePrefix(AGAIN)

/** Restored chats that this phone has no keys for yet, whose secret is open, and the user's own groups. */
internal fun PersistedBetaBundle.chatsToOpen(): Set<String> =
    restoredChats.filterValues { it.sinceMs > 0 && (it.opened.isNotEmpty() && it.keys == null || it.goesOn?.members.orEmpty().isNotEmpty()) }.keys

/** Whose list this phone looks for, in this chat: the other person's account and the user's own one. */
internal class Search(val chat: String, val contact: String, val side: String, val me: ChatAccount, val servers: List<String>, val sinceMs: Long)

/** The chat [chat] got new keys and with them the number of [meta]. It stays the same chat, with all of its messages. */
internal fun PersistedBetaBundle.continuedAs(meta: ConversationCryptoMeta, chat: String, peerName: String, iAmNew: Boolean, nowMs: Long): PersistedBetaBundle {
    val old = appState.conversations.first { it.id == chat }
    val new = meta.groupIdHex
    val name = nameOf(chat)
    val before = conversationMeta[chat]
    val shown = old.title.ifBlank { peerName }
    val line = groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), if (iAmNew) "You set up Haydn on a new phone." else "$shown set up Haydn on a new phone.", nowMs, clockTimeOf(nowMs))
    // Numbers of the messages that the old keys never sent mean nothing to the new ones.
    val waiting = waitingSends[chat].orEmpty().filter { it.expiresAtMs == null || it.expiresAtMs > nowMs }
    val numbers = waiting.withIndex().associate { (i, it) -> it.eventIdHex to meta.nextOutboxSequence + i }
    fun String.moved() = if (this == chat) new else this
    fun <T> Map<String, T>.moved(): Map<String, T> = this[chat]?.let { this - chat + (new to it) } ?: this
    var counts = MessageCounts()
    val drafts = waiting.map {
        val event = HaydnEvent.decode(Base64.decode(it.eventB64))
        val counted = copy(messageCounts = mapOf(new to counts)).counted(new, event, nowMs)
        counts = counted.counts
        PersistedOutboxDraft(numbers.getValue(it.eventIdHex), it.eventIdHex, Base64.encode(counted.bytes), "queued", expiresAtMs = it.expiresAtMs, number = counted.number)
    }
    return copy(
        firstIds = firstIds - chat + (new to name),
        conversationMeta = conversationMeta - chat + (new to meta.copy(
            hiddenEventIds = before?.hiddenEventIds.orEmpty(), nextOutboxSequence = meta.nextOutboxSequence + waiting.size,
        )),
        restoredChats = restoredChats - chat,
        spaceTurnsAtMs = spaceTurnsAtMs - goOn(chat),
        waitingSends = waitingSends - chat,
        outboxDrafts = outboxDrafts - chat + if (drafts.isEmpty()) emptyMap() else mapOf(new to drafts),
        messageCounts = messageCounts - chat + if (drafts.isEmpty()) emptyMap() else mapOf(new to counts),
        reactionIndex = reactionIndex.moved(), localHistory = localHistory.moved(), waitingChanges = waitingChanges.moved(), cameToday = cameToday.moved(),
        largeFiles = largeFiles.mapValues { (_, file) -> if (file.chat == chat) file.copy(chat = new) else file },
        givenAgain = givenAgain.mapValues { (_, file) -> if (file.chat == chat) file.copy(chat = new) else file },
        chatsWithOldName = chatsWithOldName - chat + new,
        tellLaterAtMs = tellLaterAtMs - chat, pictureSentTo = pictureSentTo - chat, chatsToTellRead = chatsToTellRead - chat, chatsWithGap = chatsWithGap - chat,
        accountsCheckedAtMs = accountsCheckedAtMs - chat, rowsToDelete = rowsToDelete - chat, expiringRows = expiringRows - chat, historyInBackup = historyInBackup - chat,
        unnotifiedIncomingKeys = unnotifiedIncomingKeys.map { if (it.startsWith("msg|$chat|")) it.replaceFirst(chat, new) else it },
        // Its keys. The messages are all in the state and its pages.
        chatsToErase = if (before == null) chatsToErase else chatsToErase + (chat to emptyList()),
        appState = appState.copy(
            conversations = appState.conversations.map {
                if (it.id != chat) it else it.copy(
                    id = new, coppiceGroupIdHex = new, title = shown, isReadOnlyArchive = false, archiveDividerNote = null, isLocalCoppiceBacked = false,
                    trustStatus = BetaTrustStatus.UNVERIFIED, verifiedDateLabel = "",
                    isNewPhoneSinceCheck = checkedBefore(meta.peerAccountIdHex, meta.peerDeviceIdHex) == CheckedBefore.OTHER_PHONE,
                    toldReadUpTo = "",
                    messages = it.messages.map { m ->
                        val number = numbers[m.eventIdHex]
                        if (number != null) m.copy(outboxSequence = number, delivery = BetaDeliveryStatus.QUEUED_OFFLINE) else m.copy(outboxSequence = null)
                    } + line,
                )
            },
            activeConversationId = appState.activeConversationId?.moved(),
            lostFiles = appState.lostFiles.mapValues { (_, file) -> if (file.chat == chat) file.copy(chat = new) else file },
            chatsCutOff = appState.chatsCutOff - chat,
        ),
    )
}

/** What waited to be sent, or was just being sent, goes out with the new keys. The new phone never had it. */
internal fun PersistedBetaBundle.withNewPhone(chats: Set<String>, nowMs: Long): PersistedBetaBundle {
    if (chats.isEmpty()) return this
    val waiting = chats.mapNotNull { chat ->
        val drafts = outboxDrafts[chat].orEmpty().filter { it.isWaiting && it.eventBytesB64.isNotEmpty() }.sortedBy { it.sequence }
        if (drafts.isEmpty()) null else chat to waitingSends[chat].orEmpty() + drafts.map { WaitingSend(it.eventIdHex, it.eventBytesB64, it.expiresAtMs) }
    }.toMap()
    val ids = waiting.values.flatten().mapTo(HashSet()) { it.eventIdHex }
    return copy(
        waitingSends = waitingSends + waiting,
        outboxDrafts = outboxDrafts.mapValues { (chat, drafts) -> if (chat in waiting) drafts.filter { it.eventIdHex !in ids } else drafts },
        conversationMeta = conversationMeta.mapValues { (chat, meta) -> if (chat in chats) meta.copy(newPhone = meta.newPhone ?: NewPhone(nowMs)) else meta },
        appState = appState.copy(conversations = appState.conversations.map { chat ->
            if (chat.id !in waiting) chat else chat.copy(messages = chat.messages.map { if (it.eventIdHex in ids) it.copy(delivery = BetaDeliveryStatus.QUEUED_OFFLINE) else it })
        }),
    )
}

/** Written in a chat that has no keys yet. It is saved, and says that it waits. */
internal fun AndroidHaydnBetaController.keepForLater(
    chat: String, event: HaydnEvent, alongside: (PersistedBetaBundle) -> PersistedBetaBundle, preview: (Long, BetaDeliveryStatus, String?) -> BetaMessage,
) {
    val waiting = bundle.waitingSends[chat].orEmpty()
    require(waiting.size < MOST_WAITING) { HaydnErrorCopy.FULL_QUEUE }
    val quoted = bundle.quotedMessage(chat, (event.kind as? EventKind.Text)?.replyToHex, hydratedOlderMessages)
    val message = preview(0, BetaDeliveryStatus.QUEUED_OFFLINE, quoted?.summary()?.take(80)).copy(replyExpiresAtMs = quoted?.expiresAtMs, outboxSequence = null)
    val sends = waiting + WaitingSend(event.eventIdHex, Base64.encode(event.encode()), event.expiresAtMs)
    commitBundle(alongside(bundle.copy(waitingSends = bundle.waitingSends + (chat to sends)).withChat(chat) { it.copy(messages = it.messages + message) }))
    goOnSoon(chat)
}

/** The user opened this chat or wrote in it, so it doesn't wait for its time. */
internal fun AndroidHaydnBetaController.goOnSoon(chat: String) {
    val isRestored = bundle.restoredChats[chat]?.run { goesOn != null && sinceMs > 0 } == true
    if (!isRestored && bundle.conversationMeta[chat]?.newPhone == null) return
    controllerScope.launch {
        if (isRestored) runCatching { goOnNow(chat) }
        if (!isRestored || bundle.restoredChats[chat]?.keys != null) runCatching { serializedTx { lookForNewPhones(only = chat) } }
    }
}

/** The first step of a restored chat: new keys for its account, and an invite for the other phone. Fails if a server has to answer first. */
internal suspend fun AndroidHaydnBetaController.goOnNow(chat: String) = goingOn.withLock {
    val restored = serializedTx { bundle.restoredChats[chat] }?.takeIf { it.sinceMs > 0 } ?: return@withLock
    val on = restored.goesOn ?: return@withLock
    if (on.side.isEmpty()) {
        serializedTx { commitBundle(bundle.withOwnGroupAgain(chat, PlatformCrypto.nowEpochMillis())) }
        return@withLock postInBackground(chat)
    }
    if (restored.keys == null && restored.opened.isEmpty()) return@withLock
    // Computing takes a while, so nobody waits for it in a turn.
    val made = publishChatAccount(restored.keys ?: accountAgain(on, restored.opened), on.servers)
    serializedTx {
        // Deleted, blocked or archived meanwhile. Then nobody needs these keys, and they are erased with the unused ones.
        val now = bundle.restoredChats[chat]?.takeIf { it.goesOn == on } ?: return@serializedTx
        commitBundle(bundle.copy(restoredChats = bundle.restoredChats + (chat to now.copy(keys = made.copy(locked = on.locked), opened = ""))).withoutTurn(goOn(chat)))
        offerAgain(chat)
    }
}

/**
 * The user made [group] on the phone before. This one makes a new key for it and new boxes, and gives both to each member once
 * the chat with them goes on. Their phones only take them from the one phone that the account has now.
 */
internal fun PersistedBetaBundle.withOwnGroupAgain(group: String, nowMs: Long): PersistedBetaBundle {
    val marks = restoredChats[group]?.goesOn?.members.orEmpty().toSet()
    val chat = appState.conversations.firstOrNull { it.id == group && it.isGroup && it.isReadOnlyArchive } ?: return copy(restoredChats = restoredChats - group)
    val me = appState.meAccountIdHex
    val people = appState.conversations.filter { !it.isGroup && it.peerAccountIdHex !in blockedAccounts && GoesOn.memberMark(it.peerAccountIdHex) in marks }
        .distinctBy { it.peerAccountIdHex }
    val accounts = listOf(me) + people.map { it.peerAccountIdHex }
    val names = DisplayNamePolicy.distinct(listOf(appState.meName.ifBlank { "Me" }) + people.map { it.title.ifBlank { "Member" } })
    // Nobody knows the last numbers any more. These are higher, also after another restore.
    val number = nowMs / MINUTE_MS
    val secrets = GroupSecrets.new(nowMs).let { new ->
        new.copy(
            keys = new.keys.map { it.copy(number = number) },
            rosterNumber = number,
            again = people.map { it.peerAccountIdHex }.toSet(),
            savedListNumber = restoredChats[group]?.goesOn?.rosterNumber ?: 0,
        )
    }
    val others = names.drop(1).joinToString()
    val line = "You set up Haydn on a new phone. " +
        if (people.isEmpty()) "Nobody else is in this group now." else "In this group, once your chats with them are set up again: $others."
    return copy(
        restoredChats = restoredChats - group,
        smallGroups = smallGroups + (group to SmallGroupMeta(group, chat.title, me, accounts, accounts.zip(names).toMap(), createdAtMs = nowMs, answered = true, shared = secrets)),
    ).withoutTurn(goOn(group)).withChat(group) {
        it.copy(
            isReadOnlyArchive = false, archiveDividerNote = null, isLocalCoppiceBacked = true, memberNames = names,
            messages = it.messages + groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), line, nowMs, clockTimeOf(nowMs)),
        )
    }
}

/** With keys of this phone only. The phone before isn't on the account's list any more. */
internal suspend fun AndroidHaydnBetaController.accountAgain(on: GoesOn, opened: String): ChatAccount {
    val (before, earlier) = historyOf(on.account, on.servers)
    val secret = Base64.decode(opened)
    val made = try { accountFrom(secret, before) } finally { secret.fill(0) }
    if (made.accountIdHex == on.account) return made.copy(earlierStatements = earlier)
    eraseChatAccount(made.namespace)
    throw IOException("This isn't the secret of the account")
}

/** Null if none of [servers] knows the [account]. */
private suspend fun AndroidHaydnBetaController.newestListOf(account: String, servers: List<String>): String? {
    val relay = relayClientFor(servers.filter(::mayContact).ifEmpty { throw IOException("No server of this chat") }, through = bundle.appState.relayUrls)
    return when (val found = relay.fetchLatestAccountStatementChecked(account, statementVerifier(), requireAllOperators = false, allowOutage = true)) {
        is StatementFetchResult.Found -> found.statementJson
        is StatementFetchResult.NotFound -> null
        else -> throw IOException("The servers of this chat don't answer")
    }
}

/** Latest statement (null if none of [servers] knows [account]) plus earlier signed revisions to replay on a new server. */
private suspend fun AndroidHaydnBetaController.historyOf(account: String, servers: List<String>): Pair<String?, List<String>> {
    val relay = relayClientFor(servers.filter(::mayContact).ifEmpty { throw IOException("No server of this chat") }, through = bundle.appState.relayUrls)
    val latest = when (val found = relay.fetchLatestAccountStatementChecked(account, statementVerifier(), requireAllOperators = false, allowOutage = true)) {
        is StatementFetchResult.Found -> found.statementJson
        is StatementFetchResult.NotFound -> null
        else -> throw IOException("The servers of this chat don't answer")
    }
    if (latest == null) return null to emptyList()
    val earlier = (relay.fetchAccountStatementsFrom(account, fromRevision = 1L) + latest).distinct()
    return latest to earlier
}

private fun AndroidHaydnBetaController.digestOf(account: String, list: String) = verifyStatementJsonAndMeta(account, list, previousJson = null).digestHex

/** Leaves the invite, once a week until somebody answered. */
private suspend fun AndroidHaydnBetaController.offerAgain(chat: String) {
    val restored = bundle.restoredChats[chat] ?: return
    val me = restored.keys ?: return
    val side = restored.goesOn?.side?.ifEmpty { null } ?: return
    val now = PlatformCrypto.nowEpochMillis()
    if (now - restored.sinceMs > LOOK_FOR_MS || bundle.appState.conversations.none { it.id == chat && it.peerAccountIdHex !in bundle.blockedAccounts }) return
    val token = inviteAgain(bundle.nameOf(chat), me.accountIdHex, side, digestOf(me.accountIdHex, me.statementJson), now / WEEK_MS)
    val known = bundle.publishedInviteOffers[token]
    if (known != null) {
        if (known.originOperatorUrl.isNotEmpty()) return
        // Its answer got lost.
        val server = me.on.firstOrNull { server ->
            val there = relayClientForChat(server).previewInvite(token, strictOperatorUrl = server) ?: return@firstOrNull false
            PlatformCrypto.sha256(there.creatorOfferJson.toByteArray()).toHexLower() == known.offerSha256
        }
        if (server != null) {
            commitBundle(bundle.copy(publishedInviteOffers = bundle.publishedInviteOffers + (token to known.copy(originOperatorUrl = server))))
            markIntroductionOfferPublished(known.slot, known.offerIdHex, me)
            return
        }
    }
    publishOffer(token, me, now + WEEK_MS, again = chat)
}

/** Those of restored chats whose week is over, or that no server took yet. What fails for one says nothing about the others. */
internal suspend fun AndroidHaydnBetaController.renewOffers() = renewEach(
    bundle.restoredChats.mapNotNull { (chat, it) -> it.keys?.let { me -> chat to me.on } }.toMap(),
    isDown = { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) },
) { chat -> skipUnlessUnsaved { offerAgain(chat) } }

internal suspend fun renewEach(chats: Map<String, List<String>>, isDown: (String) -> Boolean, renew: suspend (String) -> Unit) {
    for ((chat, servers) in chats) if (servers.isEmpty() || !servers.all(isDown)) try {
        renew(chat)
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        Unit
    }
}

/**
 * Somebody answered the invite that this phone left for an old chat. Only the same person may, from a phone on the newest list
 * that the servers have. Another one can be a phone that was lost.
 */
internal suspend fun AndroidHaydnBetaController.letBackIn(asks: VerifiedIntroductionRecord, chat: String) {
    val restored = bundle.restoredChats[chat]
    val contact = bundle.appState.conversations.firstOrNull { it.id == chat }?.peerAccountIdHex
    if (contact == null || asks.senderAccount != contact || asks.peer.side != restored?.goesOn?.side || contact in bundle.blockedAccounts) return forgetAnswer(asks.token)
    refreshPeerStatementsStrict(contact)
    val list = bundle.peerStatementsJson[contact]?.let { verifyStatementJsonAndMeta(contact, it, previousJson = null) } ?: throw IOException("Can't check who answered")
    if (list.deviceIds.none { it.equals(asks.peer.device, ignoreCase = true) }) return forgetAnswer(asks.token)
    acceptInviteRequest(asks.token)
}

/** The next invite is made in another week. */
private fun AndroidHaydnBetaController.forgetAnswer(token: String) = commitBundle(bundle.copy(verifiedIntroductions = bundle.verifiedIntroductions - token))

private fun PersistedBetaBundle.searches(nowMs: Long, only: String?): List<Search> {
    val answered = pendingOutgoingInvites.values.mapTo(HashSet()) { it.again }
    fun isDue(chat: String, askAtMs: Long, sinceMs: Long) = chat == only || only == null && nowMs >= askAtMs && nowMs - sinceMs < LOOK_FOR_MS
    val stayed = conversationMeta.values.mapNotNull { meta ->
        val new = meta.newPhone?.takeIf { isDue(meta.groupIdHex, it.askAtMs, it.sinceMs) } ?: return@mapNotNull null
        Search(meta.groupIdHex, meta.peerAccountIdHex, meta.peerSide, meta.me, listOf(meta.originOperatorUrl, meta.secondOperatorUrl).filter { it.isNotEmpty() }, new.sinceMs)
    }
    val restored = restoredChats.mapNotNull { (chat, it) ->
        val on = it.goesOn?.takeIf { on -> on.side.isNotEmpty() && isDue(chat, it.askAtMs, it.sinceMs) } ?: return@mapNotNull null
        val me = it.keys?.takeIf { me -> answersIn(me.accountIdHex, on.side, haveNewPhone = true) } ?: return@mapNotNull null
        Search(chat, appState.conversations.firstOrNull { it.id == chat }?.peerAccountIdHex.orEmpty(), on.side, me, on.servers, it.sinceMs)
    }
    return (stayed + restored).filter { it.contact.isNotEmpty() && it.contact !in blockedAccounts && it.chat !in answered && waitsSinceMs(it.chat) != null }
}

/** Looks for the invites of contacts who have a new phone, and answers them. Call it in a turn, once the own list was checked. */
internal suspend fun AndroidHaydnBetaController.lookForNewPhones(only: String? = null) {
    val now = PlatformCrypto.nowEpochMillis()
    for (search in bundle.searches(now, only).shuffled().take(MOST_AT_ONCE)) {
        val next = now + lookAgainAfterMs(now - search.sinceMs)
        commitBundle(bundle.copy(
            conversationMeta = bundle.conversationMeta.mapValues { (id, meta) -> if (id == search.chat) meta.copy(newPhone = meta.newPhone?.copy(askAtMs = next)) else meta },
            restoredChats = bundle.restoredChats.mapValues { (id, it) -> if (id == search.chat) it.copy(askAtMs = next) else it },
        ))
        try {
            answerNewPhone(search, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (testBuild) android.util.Log.w("HaydnAccounts", "can't answer a new phone: ${e.message}")
        }
    }
}

private const val MOST_AT_ONCE = 2

internal suspend fun AndroidHaydnBetaController.answerNewPhone(search: Search, now: Long) {
    val list = newestListOf(search.side, search.servers) ?: return
    val new = verifyStatementJsonAndMeta(search.side, list, previousJson = null)
    val known = bundle.peerStatementsJson[search.side]?.let { verifyStatementJsonAndMeta(search.side, it, previousJson = null) }
    // Their new phone didn't come to this chat yet. An older list than the known one is from a server that is behind, or lies.
    if (known != null && (new.revision < known.revision || new.revision == known.revision && (new.digestHex != known.digestHex || new.revision == 1L))) return
    for (week in listOf(now / WEEK_MS, now / WEEK_MS - 1)) for (server in search.servers.filter(::mayContact)) {
        val token = inviteAgain(bundle.nameOf(search.chat), search.side, search.me.accountIdHex, new.digestHex, week)
        val invite = relayClientForChat(server).previewInvite(token, strictOperatorUrl = server) ?: continue
        if (invite.creatorAccount != search.side) continue
        // A server can't put its own offer in there: the account on this list has to have signed it.
        if (new.digestHex != known?.digestHex) commitBundle(bundle.copy(peerStatementsJson = bundle.peerStatementsJson + (search.side to list)))
        val offer = PlatformCrypto.sha256(invite.creatorOfferJson.toByteArray()).toHexLower()
        reserveInviteInternal(token, "New phone", search.side, offer, server, creatorReal = search.contact, again = search.chat)
        return
    }
}

/** For a chat that went on as [next], in the same step on the screen. */
internal fun AndroidHaydnBetaController.commitContinued(next: PersistedBetaBundle, chat: String, new: String, commit: (PersistedBetaBundle) -> Unit) {
    hydratedOlderMessages[chat]?.let { hydratedOlderMessages[new] = it }
    val isOpen = foregroundThreadConversationId == chat
    if (isOpen) foregroundThreadConversationId = new
    try {
        commit(next)
    } catch (e: Throwable) {
        hydratedOlderMessages.remove(new)
        if (isOpen) foregroundThreadConversationId = chat
        throw e
    }
    hydratedOlderMessages.remove(chat)
}
