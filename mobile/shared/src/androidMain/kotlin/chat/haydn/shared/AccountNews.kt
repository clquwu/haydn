package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * Haydn's servers know the devices of each account, and phones ask them before they write to somebody. A server that is down,
 * or that hides that a device was removed, would leave contacts in the dark. So a phone whose account changed also leaves the
 * signed change for each contact on Quilibrium nodes, in a letterbox that only the two of them know. This also works for a new
 * phone, which has none of the old chats: the secret comes from a key that the recovery words give back.
 *
 * What the servers say still has to be heard before anything is sent. Only while none of them answers, this counts instead,
 * see [WithoutServers].
 */

/** Of [revision], since [sinceMs], in the letterbox [box]. Without one there was nothing to tell. */
@Serializable
data class ToldNews(val revision: Long, val sinceMs: Long = 0, val box: String = "")

@Serializable
internal data class AccountNewsLetter(val account: String, val statements: List<String>)

private const val HOUR_MS = 3_600_000L
/** The servers are still the first ones to ask, and each look takes connections of its own. */
private const val READ_AGAIN_MS = 6 * HOUR_MS
private const val READ_AGAIN_WITHOUT_SERVERS_MS = 10 * 60_000L
/** While no node takes it. */
private const val SEND_AGAIN_MS = 2 * 60_000L
/** Nodes forget it after days, so it is sent again for this long. A contact who is away longer hears it from the servers. */
private const val TELL_FOR_MS = 30 * 24 * HOUR_MS
/** The contact usually misses only the last one, and otherwise asks the servers. */
private const val MOST_STATEMENTS = 4
private const val MOST_LETTER_BYTES = 1024 * 1024
/** In one round, so that chats don't wait. */
private const val MOST_AT_ONCE = 4
private const val WRITE_TO = 4
private const val READ_FROM = 2
/** While only nodes can tell, one of them alone could hide it. */
private const val BELIEVE_FROM = 2

private val newsJson = Json { ignoreUnknownKeys = true }
private val SECRET = Regex("[0-9a-f]{64}")

internal fun isNewsSecret(secret: String) = SECRET.matches(secret)

/** The same on every phone of this account, and another one for each contact. */
internal fun newsSecret(directoryKey: ByteArray, contact: String): String =
    RecoveryBackupCrypto.hkdfSha256(directoryKey, "haydn account news/1".toByteArray(), contact.lowercase().toByteArray(), 32).toHexLower()

internal fun newsBox(secret: String): String = PlatformCrypto.sha256("haydn account news box/1|$secret".toByteArray()).toHexLower()

private const val LETTER_SEAL = "haydn account news letter/1"

private fun letterKey(secret: String): ByteArray =
    RecoveryBackupCrypto.hkdfSha256(secret.hexToBytes(), LETTER_SEAL.toByteArray(), newsBox(secret).toByteArray(), 32)

/**
 * What the delivery store gets. Its files aren't encrypted, and a letter waits there until it is read, or for weeks if it is this
 * phone's own. So it says nothing without the [secret], which is only in the app's encrypted state.
 */
internal fun sealNews(secret: String, letter: ByteArray): ByteArray {
    val key = letterKey(secret)
    return try { PlatformCrypto.aes256GcmEncrypt(key, letter, LETTER_SEAL.toByteArray()) } finally { key.fill(0) }
}

/** Fails for a letter that somebody without the [secret] wrote. */
internal fun openNews(secret: String, sealed: ByteArray): ByteArray {
    val key = letterKey(secret)
    return try { PlatformCrypto.aes256GcmDecrypt(key, sealed, LETTER_SEAL.toByteArray()) } finally { key.fill(0) }
}

/** Both phones know about the same nodes, but one may have an older list. So more are written to than are read. */
internal fun newsNodes(known: List<KnownNode>, secret: String): List<QuilibriumNode> =
    nodesForChat(known) { PlatformCrypto.sha256("$secret|${it.node.address}".toByteArray()).toHexLower() }

/** What is new after [known], in order and without a gap, or nothing. */
internal fun newerStatements(statements: List<Pair<Long, String>>, known: Long): List<String> {
    val newer = statements.filter { it.first > known }.distinctBy { it.first }.sortedBy { it.first }
    return if (newer.withIndex().all { (index, it) -> it.first == known + 1 + index }) newer.map { it.second } else emptyList()
}

/** Contacts who haven't heard of [revision]. Whoever this phone has a chat with, and no note about, met it as it is now. */
internal fun PersistedBetaBundle.contactsToTell(revision: Long): Pair<List<String>, List<String>> {
    val live = conversationMeta.values.mapTo(HashSet()) { it.peerAccountIdHex }
    val contacts = appState.conversations.filterNot { it.isGroup }.map { it.peerAccountIdHex }.filter { SECRET.matches(it) && it != appState.meAccountIdHex }.distinct()
    return contacts.filter { (accountNews[it]?.revision ?: 0L) < revision }.partition { it in accountNews || it !in live }
}

/** Only touched inside `serializedTx`. */
internal class NewsMemory {
    /** By letterbox. */
    val readAtMs = mutableMapOf<String, Long>()
    val sentAtMs = mutableMapOf<String, Long>()
}

/** For the word that turns Quilibrium on in a chat. */
internal fun AndroidHaydnBetaController.newsSecretFor(contact: String): String {
    val (directoryKey, archiveKey) = stateStore.readBackupSubkeys(bundle.appState.meAccountIdHex) ?: return ""
    archiveKey.fill(0)
    return try { newsSecret(directoryKey, contact) } finally { directoryKey.fill(0) }
}

/** By letterbox, the secret and the contact who writes there. */
private fun AndroidHaydnBetaController.newsToRead(): Map<String, Pair<String, String>> {
    val archived = bundle.appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    return bundle.conversationMeta.values.filter { it.readsQuilibrium() && isNewsSecret(it.quilibrium.news) && it.groupIdHex !in archived }
        .associate { newsBox(it.quilibrium.news) to (it.quilibrium.news to it.peerAccountIdHex) }
}

private fun AndroidHaydnBetaController.newsBeingTold(): Map<String, ToldNews> {
    val now = PlatformCrypto.nowEpochMillis()
    return bundle.accountNews.filterValues { it.box.isNotEmpty() && now - it.sinceMs in 0 until TELL_FOR_MS }
}

/** The letterboxes that the delivery store has to keep. */
internal fun AndroidHaydnBetaController.newsBoxes(): Set<String> = newsToRead().keys + newsBeingTold().values.map { it.box }

/** Writes a letter for each contact who hasn't heard of the newest change of this account. */
private fun AndroidHaydnBetaController.writeAccountNews() {
    val app = bundle.appState
    val latest = bundle.myLatestStatementJson ?: return
    // First on a server, or the contact would know more than the servers and wait for them.
    if (bundle.pendingStatementPublicationJson != null || bundle.pendingOwnAccountStatements.isNotEmpty()) return
    val info = verifyStatementJsonAndMeta(app.meAccountIdHex, latest, previousJson = null)
    if (app.meDeviceIdHex !in info.deviceIds) return
    val (toTell, met) = bundle.contactsToTell(info.revision)
    if (toTell.isEmpty() && met.isEmpty()) return
    var news = bundle.accountNews + met.associateWith { ToldNews(info.revision) }
    val history = bundle.myHistory.takeIf { it.accountIdHex == app.meAccountIdHex && it.statements.lastOrNull() == latest }?.statements
    val letter = newsJson.encodeToString(AccountNewsLetter(app.meAccountIdHex, (history ?: listOf(latest)).takeLast(MOST_STATEMENTS))).encodeToByteArray()
    val now = PlatformCrypto.nowEpochMillis()
    for (contact in toTell) {
        if (isDeletedContact(contact)) {
            news = news + (contact to ToldNews(info.revision))
            continue
        }
        val secret = newsSecretFor(contact).ifEmpty { return }
        val nodes = newsNodes(knownNodes(), secret).take(WRITE_TO)
        val box = newsBox(secret)
        // What it still says about earlier changes is in the new letter too.
        quilibrium.forget(box)
        quilibrium.setLetterbox(box, secret, isOwner = true, nodes, copies = nodes.size)
        quilibrium.post(box, sealNews(secret, letter))
        news = news + (contact to ToldNews(info.revision, now, box))
        newsMemory.sentAtMs.remove(box)
    }
    commitBundle(bundle.copy(accountNews = news))
    if (testBuild && toTell.isNotEmpty()) android.util.Log.i("HaydnQuilibrium", "tells ${toTell.size} about the account")
}

internal suspend fun AndroidHaydnBetaController.syncAccountNews(serversTell: Boolean) {
    val memory = newsMemory
    val (read, send) = serializedTx {
        val app = bundle.appState
        if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || stateStore.needsReload || !wantsQuilibrium()) return@serializedTx null
        runCatching { writeAccountNews() }.onFailure { if (testBuild) android.util.Log.w("HaydnQuilibrium", "can't tell contacts now: ${it.message}") }
        val now = PlatformCrypto.nowEpochMillis()
        val wait = if (serversTell) READ_AGAIN_MS else READ_AGAIN_WITHOUT_SERVERS_MS
        val boxes = newsToRead()
        memory.readAtMs.keys.retainAll(boxes.keys)
        // Not all of them right after each start of the app.
        for (box in boxes.keys) memory.readAtMs.getOrPut(box) { if (serversTell) now - (0L until wait).random() else 0L }
        // Those first where something waits to be sent, and then those that waited longest.
        val waiting = if (serversTell) emptySet() else bundle.conversationMeta.values.filter { hasUnsent(it.groupIdHex) }.mapTo(HashSet()) { it.peerAccountIdHex }
        val read = boxes.filterKeys { now - memory.readAtMs.getValue(it) !in 0 until wait }.entries
            .sortedWith(compareBy({ it.value.second !in waiting }, { memory.readAtMs.getValue(it.key) })).take(MOST_AT_ONCE).associate { it.toPair() }
        for ((box, from) in read) {
            quilibrium.setLetterbox(box, from.first, isOwner = false, newsNodes(knownNodes(), from.first).take(if (serversTell) READ_FROM else WRITE_TO), copies = 1)
            memory.readAtMs[box] = now
        }
        val send = newsBeingTold().filterValues { now - (memory.sentAtMs[it.box] ?: 0L) !in 0 until HOUR_MS }.entries.take(MOST_AT_ONCE)
        for ((contact, told) in send) {
            val secret = newsSecretFor(contact)
            val nodes = newsNodes(knownNodes(), secret).take(WRITE_TO)
            quilibrium.setLetterbox(told.box, secret, isOwner = true, nodes, copies = nodes.size)
            memory.sentAtMs[told.box] = now
        }
        (read to send.map { it.value.box }).takeIf { read.isNotEmpty() || send.isNotEmpty() }
    } ?: return
    val (letters, looked) = withContext(Dispatchers.IO) {
        val unsent = send.filterNot { box -> runCatching { quilibrium.sendLetters(box) }.getOrDefault(false) }
        serializedTx { for (box in unsent) memory.sentAtMs[box] = PlatformCrypto.nowEpochMillis() - HOUR_MS + SEND_AGAIN_MS }
        if (testBuild && send.isNotEmpty()) android.util.Log.i("HaydnQuilibrium", "left news in ${send.size - unsent.size} of ${send.size} letterboxes")
        if (read.isEmpty()) return@withContext emptyMap<String, List<Letter>>() to emptySet<String>()
        val round = try { quilibrium.receive(read.keys) } catch (_: IOException) { QuilibriumRound(unread = read.keys) }
        val soon = PlatformCrypto.nowEpochMillis() - READ_AGAIN_MS + READ_AGAIN_WITHOUT_SERVERS_MS
        serializedTx { if (serversTell) for (box in round.unread) memory.readAtMs[box] = soon }
        val all = read.mapValues { (box, _) -> runCatching { quilibrium.letters(box) }.getOrNull() }
        all.mapValues { it.value.orEmpty() } to read.keys.filter { it !in round.unread && all[it] != null && (round.readFrom[it] ?: 0) >= BELIEVE_FROM }.toSet()
    }
    for ((box, all) in letters) serializedTx {
        val (secret, contact) = read.getValue(box)
        for (letter in all) {
            try {
                require(letter.body.size <= MOST_LETTER_BYTES) { "too long" }
                hearAccountNews(contact, openNews(secret, letter.body))
            } catch (e: IOException) {
                // It couldn't be saved or used yet, so it stays in the box.
                runCatching { waitForServers(contact) }
                return@serializedTx
            } catch (e: Exception) {
                if (testBuild) android.util.Log.w("HaydnQuilibrium", "news that nobody signed: ${e.message}")
            } catch (e: StackOverflowError) {
                // Or the same letter would end the app after each start.
                if (testBuild) android.util.Log.w("HaydnQuilibrium", "news that is too deep")
            }
            runCatching { quilibrium.took(box, letter.number) }
        }
        if (!serversTell && box in looked) runCatching { noteNewsRead(contact) }
    }
}

private suspend fun AndroidHaydnBetaController.hearAccountNews(contact: String, letter: ByteArray) {
    val news = newsJson.decodeFromString<AccountNewsLetter>(letter.decodeToString())
    require(news.account == contact && news.statements.size <= 2 * MOST_STATEMENTS) { "about somebody else" }
    val known = bundle.peerStatementsJson[contact] ?: return
    val revision = verifyStatementJsonAndMeta(contact, known, previousJson = null).revision
    val told = news.statements.map { verifyStatementJsonAndMeta(contact, it, previousJson = null).revision to it }
    val newer = newerStatements(told, revision)
    if (newer.isEmpty()) {
        // This phone missed so many changes that a server has to fill the gap first.
        if (told.any { it.first > revision }) throw IOException("some changes in between are missing")
        return
    }
    noteStatements(contact, newer)
    if (testBuild) android.util.Log.i("HaydnQuilibrium", "heard about an account")
}
