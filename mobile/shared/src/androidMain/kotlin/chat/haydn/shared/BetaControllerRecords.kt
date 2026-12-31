package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** The marks of the lists that this phone has, by account. Working one out checks a signature. */
internal class ExpectedMarks {
    private val known = HashMap<String, Pair<String, Long>>()

    @Synchronized
    fun of(account: String, json: String, digest: () -> String): Long {
        known[account]?.takeIf { it.first == json }?.let { return it.second }
        return RecordWatch.markOf(digest()).also { known[account] = json to it }
    }
}

/** Null for somebody whose list this phone doesn't have yet. */
internal fun AndroidHaydnBetaController.expectedMark(account: String): Long? {
    val json = (if (account == bundle.appState.meAccountIdHex) bundle.myLatestStatementJson else bundle.peerStatementsJson[account]) ?: return null
    return expectedMarks.of(account, json) { verifyStatementJsonAndMeta(account, json, previousJson = null).digestHex }
}

/** Whether questions about a list can go one by one. Otherwise all of them come from the same place anyway. */
private fun HttpRelayClient.hasLines(): Boolean = serversForRecords().let { servers -> servers.isNotEmpty() && servers.all(::hasLineTo) }

/**
 * Whether the servers just said that nothing changed since this phone checked the list of the contact [account]. Then nothing has to be
 * fetched, and no server hears that somebody looked. [quiet]: it doesn't have to be from right now, because nothing is sent
 * or read.
 */
internal suspend fun AndroidHaydnBetaController.isListCurrent(account: String, quiet: Boolean = false): Boolean {
    if (account.isEmpty()) return false
    if (bundle.isTooEarlyToAsk(account, PlatformCrypto.nowEpochMillis())) return true
    val expected = expectedMark(account) ?: return false
    val relay = relayClientForPeer(account)
    if (!relay.hasLines()) return false
    val marks = coroutineScope {
        relay.serversForRecords().map { server ->
            async {
                val mark = recordWatch.markLately(server, account).takeIf { quiet } ?: recordWatch.markNow(server, account)
                if (mark != null && vainMarks.isVain(server, account, mark, expected)) expected else mark
            }
        }.awaitAll()
    }
    if (saySame(marks, expected)) return true.also { settleChecks(account) }
    return marks.isNotEmpty() && marks.all { it == RecordWatch.NOT_HERE } && bundle.mayBeUnknown(account, PlatformCrypto.nowEpochMillis())
}

/** Every server has to say it. One that doesn't know a contact at all doesn't count. */
internal fun saySame(marks: List<Long?>, expected: Long): Boolean =
    expected in marks && marks.all { it == expected || it == RecordWatch.NOT_HERE }

/** Fetches the list of a contact, unless the servers just said that there is nothing new. For the user's own see [checkOwnList]. */
internal suspend fun AndroidHaydnBetaController.checkListOf(contact: String, quiet: Boolean = false) {
    if (!isListCurrent(contact, quiet)) fetchListOf(contact)
}

private suspend fun AndroidHaydnBetaController.fetchListOf(contact: String) {
    val servers = bundle.conversationMeta.values.filter { it.peerAccountIdHex == contact }
        .flatMap { listOf(it.originOperatorUrl, it.secondOperatorUrl) }.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    // From before, so that a change in between is still news. Each of these has to answer, or it fails.
    val marks = relayClientForPeer(contact).serversForRecords().mapNotNull { server -> recordWatch.marks(server)[contact]?.let { server to it } }
    val mark = servers.firstNotNullOfOrNull { recordWatch.marks(it)[contact] }
    refreshPeerStatementsStrict(contact)
    expectedMark(contact)?.let { has -> for ((server, said) in marks) vainMarks.note(server, contact, said, has) }
    if (mark == null) changeMemory.fetchedLists -= contact else changeMemory.fetchedLists[contact] = mark
}

/** Nothing happens in this chat, and the question about the contact will be asked soon. So it can wait for that. */
internal fun AndroidHaydnBetaController.canWaitForList(contact: String): Boolean {
    if (bundle.isTooEarlyToAsk(contact, PlatformCrypto.nowEpochMillis())) return false
    val relay = relayClientForPeer(contact)
    return relay.hasLines() && relay.serversForRecords().any { recordWatch.isOnItsWay(it, contact) && recordWatch.markLately(it, contact) == null }
}

/**
 * Before several chats are read, for example after the start. Otherwise each question would begin right before its chat is
 * read, and tell the server which contact belongs to which chat.
 */
internal suspend fun AndroidHaydnBetaController.askAboutListsFirst(chats: Collection<String>) {
    val contacts = serializedTx {
        chats.filter { !isConversationFenced(it) && !isQuiet(it) }.mapNotNull { bundle.conversationMeta[it]?.peerAccountIdHex }
            .filter { it.isNotEmpty() && !isDeletedContact(it) && !bundle.isTooEarlyToAsk(it, PlatformCrypto.nowEpochMillis()) }.distinct().takeIf { it.size > 1 }.orEmpty()
            .shuffled().map { it to relayClientForPeer(it) }.filter { (_, relay) -> relay.hasLines() }
    }
    coroutineScope {
        for ((contact, relay) in contacts) for (server in relay.serversForRecords()) launch { recordWatch.markNow(server, contact) }
    }
}

/**
 * Both accounts of a chat, before anything is sent. Most of the time this asks nothing, see [RecordWatch] and [checkOwnList].
 * Without a server in between, or with a proxy, the contact's list is fetched as always.
 */
internal suspend fun AndroidHaydnBetaController.refreshStatementsStrict(peerAccount: String) {
    checkOwnList()
    if (!bundle.isTooEarlyToAsk(peerAccount, PlatformCrypto.nowEpochMillis())) checkListOf(peerAccount)
}

/**
 * The accounts whose lists are watched on [server]: those of the people in [chats], the latest chats first, and at the end
 * [archivedMembers]. The user's own has a clock of its own. New contacts are there from the start, and [RecordWatch] waits for the
 * time planned for them.
 */
internal fun AndroidHaydnBetaController.listsToWatch(server: String, chats: List<ConversationCryptoMeta>): List<String> {
    val latest = bundle.appState.conversations.associate { it.id to (it.messages.lastOrNull()?.createdAtMs ?: 0L) }
    val now = PlatformCrypto.nowEpochMillis()
    val contacts = chats.sortedByDescending { latest[it.groupIdHex] ?: 0L }.map { it.peerAccountIdHex }.filter { it.isNotEmpty() }
    return (contacts + bundle.archivedMembersOn(server, now)).filterNot(::isDeletedContact).distinct()
}

/** Whether a server has another list of this contact than this phone. */
internal fun AndroidHaydnBetaController.hasNewList(contact: String, marks: Map<String, Long>): Boolean {
    val mark = marks[contact] ?: return false
    return mark != RecordWatch.NOT_HERE && !isDeletedContact(contact) && mark != changeMemory.fetchedLists[contact] && mark != expectedMark(contact)
}

/** The user opened this chat, or writes in it. So a message doesn't have to wait for the questions. */
internal fun AndroidHaydnBetaController.prepareToSend(conversationId: String, opened: Boolean = false) {
    val contact = bundle.conversationMeta[conversationId]?.peerAccountIdHex?.takeIf { it.isNotEmpty() } ?: return
    val now = SystemClock.elapsedRealtime()
    if (!opened && now - preparedAtMs in 0 until PREPARE_AGAIN_MS) return
    preparedAtMs = now
    controllerScope.launch {
        runCatching {
            if (bundle.isTooEarlyToAsk(contact, PlatformCrypto.nowEpochMillis())) return@runCatching
            val relay = relayClientForPeer(contact)
            if (!relay.hasLines()) return@runCatching
            for (server in relay.serversForRecords()) if (opened) recordWatch.markNow(server, contact) else recordWatch.proveSoon(server)
        }
    }
}

private const val PREPARE_AGAIN_MS = 5_000L
