package chat.haydn.shared

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/*
 * What both sides do when the servers lost a file, see `SendAgain.kt` for the rules. Not in Spaces: there a copy goes from one
 * server of the Space to the others anyway.
 */

/** The other phone brings it again. */
internal class FileComesAgainException : NotDoneException(HaydnErrorCopy.FILE_COMES_AGAIN)

/** A message with this file that somebody can still see. */
private fun AndroidHaydnBetaController.messageWith(chat: String, file: String, mine: Boolean): BetaMessage? {
    val now = PlatformCrypto.nowEpochMillis()
    val shown = bundle.appState.conversations.firstOrNull { it.id == chat } ?: return null
    val hidden = bundle.hiddenMessageIds(chat)
    return (shown.messages.asReversed() + hydratedOlderMessages[chat].orEmpty()).firstOrNull {
        it.file?.id == file && it.fromMe == mine && !it.isDeleted && !it.viewOnce && !it.hiddenLocally && !it.isExpired(now) && it.eventIdHex !in hidden
    }
}

private fun PersistedBetaBundle.withLost(id: String, lost: LostFile): PersistedBetaBundle =
    copy(appState = appState.copy(lostFiles = SendAgain.trimLost(appState.lostFiles + (id to lost), PlatformCrypto.nowEpochMillis())))

private fun PersistedBetaBundle.withGiven(id: String, given: GivenAgain): PersistedBetaBundle =
    copy(givenAgain = SendAgain.trimGiven(givenAgain + (id to given), PlatformCrypto.nowEpochMillis()))

/** Where a file is now. */
internal fun AndroidHaydnBetaController.serversOf(file: ChatFile): List<String> = bundle.appState.lostFiles[file.id]?.servers?.ifEmpty { null } ?: file.servers.ifEmpty { bundle.largeFiles[file.id]?.servers.orEmpty() }

// --- The phone that misses a file ---

/**
 * All servers of [file] say that it is gone, or with [isSilent] they don't answer while others do. True if the other phone
 * brings it again. A photo that only passes by is asked for while it is new: an old chat doesn't ask for all of its photos.
 */
internal suspend fun AndroidHaydnBetaController.isComingAgain(chat: String, file: ChatFile, isOpened: Boolean, isSilent: Boolean): Boolean {
    if (SpaceChat.of(chat) != null || chat == NOTES_CHAT) return false
    var isNew = false
    serializedTx {
        val now = PlatformCrypto.nowEpochMillis()
        val message = messageWith(chat, file.id, mine = false)
        val before = bundle.appState.lostFiles[file.id]
        if (message == null || !isOpened && now - message.createdAtMs > SendAgain.HOPE_MS) return@serializedTx
        if (isSilent && !SendAgain.isOutForLong(before, now)) {
            if (before == null) commitBundle(bundle.withLost(file.id, LostFile(chat, silentSinceMs = now)))
            return@serializedTx
        }
        val lost = SendAgain.toAsk(bundle.appState.lostFiles, file.id, chat, chat in bundle.smallGroups, Random.nextDouble(), now) ?: return@serializedTx
        commitBundle(bundle.withLost(file.id, lost))
        isNew = true
    }
    if (isNew) inBackground { askFor(file.id) }
    return SendAgain.search(bundle.appState.lostFiles[file.id], PlatformCrypto.nowEpochMillis()) == FileSearch.COMING
}

private suspend fun AndroidHaydnBetaController.askFor(id: String) {
    val askAt = bundle.appState.lostFiles[id]?.askAtMs ?: return
    delay((askAt - PlatformCrypto.nowEpochMillis()).coerceIn(0, SendAgain.LONGEST_WAIT_MS))
    serializedTx {
        val lost = bundle.appState.lostFiles[id]
        if (!SendAgain.isDue(lost) || messageWith(checkNotNull(lost).chat, id, mine = false) == null) return@serializedTx
        sendWord(lost.chat, EventKind.FileLost(id)) { it.withLost(id, lost.copy(askedAtMs = PlatformCrypto.nowEpochMillis())) }
        tell("asked for a lost file")
    }
}

/** The new copy is there. Only whoever sent the file may say so. */
internal fun AndroidHaydnBetaController.withNewCopy(chat: String, sender: String?, copy: EventKind.FileAgain): PersistedBetaBundle {
    val message = messageWith(chat, copy.fileId, mine = false)?.takeIf { sender == null || it.senderAccount == sender } ?: return bundle
    val file = checkNotNull(message.file)
    if (file.partNames(chat).indices.all { stateStore.hasPart(file.id, it) }) return bundle
    return bundle.withLost(file.id, SendAgain.found(bundle.appState.lostFiles[file.id], chat, copy.servers, PlatformCrypto.nowEpochMillis()))
}

// --- The phone that sent it ---

/** Somebody misses a file. If it isn't from this phone, somebody else in the group asked, and this phone doesn't have to. */
internal fun AndroidHaydnBetaController.withLostFile(chat: String, lost: EventKind.FileLost): PersistedBetaBundle {
    val now = PlatformCrypto.nowEpochMillis()
    val mine = messageWith(chat, lost.fileId, mine = true)?.file
    if (mine == null) {
        val file = messageWith(chat, lost.fileId, mine = false)?.file ?: return bundle
        if (stateStore.hasPart(file.id, 0)) return bundle
        return bundle.withLost(file.id, SendAgain.heardQuestion(bundle.appState.lostFiles[file.id], chat, now))
    }
    if (!mayGiveIn(chat) || !SendAgain.mayGive(bundle.givenAgain, mine.id, chat, mine.sizeBytes, now)) return bundle
    if (mine.partNames(chat).ifEmpty { return bundle }.indices.any { !stateStore.hasPart(mine.id, it) }) return bundle
    inBackground { giveAgain(mine.id) }
    return bundle.withGiven(mine.id, GivenAgain(chat, now, mine.sizeBytes))
}

private fun AndroidHaydnBetaController.mayGiveIn(chat: String): Boolean {
    bundle.smallGroups[chat]?.let { return !it.ownerLostReadOnly && chat !in bundle.archivedGroups() }
    val meta = bundle.conversationMeta[chat] ?: return false
    return meta.enrollmentComplete && !meta.egressFenced && meta.peerAccountIdHex !in bundle.blockedAccounts
}

private val giving = Turns()

private suspend fun AndroidHaydnBetaController.giveAgain(id: String): Unit = giving.oneAtATime(id) {
    // It is in the state once the question is saved.
    delay(1_000)
    var file: ChatFile? = null
    serializedTx {
        val given = bundle.givenAgain[id] ?: return@serializedTx
        if (!SendAgain.isWaiting(given, NetworkWatch.isMetered, PlatformCrypto.nowEpochMillis()) || !mayGiveIn(given.chat)) return@serializedTx
        file = messageWith(given.chat, id, mine = true)?.file
        if (file != null) commitBundle(bundle.withGiven(id, given.copy(tries = given.tries + 1)))
    }
    val sent = file ?: return@oneAtATime
    val chat = checkNotNull(bundle.givenAgain[id]).chat
    val key = sent.keyHex.hexToBytes()
    val stored = try {
        uploadParts(chat, key, sent.pieces(chat), { stateStore.keptPart(id, it) ?: error("A part of the file is gone") }, lostBy = sent.servers)
    } finally {
        key.fill(0)
    }
    serializedTx {
        val given = bundle.givenAgain[id] ?: return@serializedTx
        // It may have been deleted meanwhile, or the contact blocked.
        val servers = serversToName(stored.servers)
        if (servers.isEmpty() || messageWith(chat, id, mine = true) == null || !mayGiveIn(chat)) return@serializedTx
        sendWord(chat, EventKind.FileAgain(id, servers)) { it.withGiven(id, given.copy(isDone = true)) }
        tell("sent a lost file again")
    }
}

/** Something small for everybody in the chat, saved together with [alongside]. */
private suspend fun AndroidHaydnBetaController.sendWord(chat: String, kind: EventKind, alongside: (PersistedBetaBundle) -> PersistedBetaBundle) {
    val event = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind)
    try {
        if (chat in bundle.smallGroups) sendGroupInnerEvent(chat, event, alongside = alongside).getOrThrow() else sendQuietly(chat, event, alongside)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // With the next sync.
    }
}

/** With every full sync: what couldn't be asked or sent yet. */
internal fun AndroidHaydnBetaController.tendLostFiles() {
    val now = PlatformCrypto.nowEpochMillis()
    bundle.appState.lostFiles.filterValues { SendAgain.isDue(it) && now >= checkNotNull(it.askAtMs) }.keys.forEach { inBackground { askFor(it) } }
    bundle.givenAgain.filterValues { SendAgain.isWaiting(it, NetworkWatch.isMetered, now) }.keys.forEach { inBackground { giveAgain(it) } }
    if (!NetworkWatch.isMetered) inBackground { loadWhatGoesSoon() }
}

private val triedBeforeTheyGo = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
private const val MOST_AT_A_TIME = 4

/** On Wi-Fi: photos and voice notes that nobody opened, before the servers delete them. Most lost files would be from chats that were left alone for a week. */
private suspend fun AndroidHaydnBetaController.loadWhatGoesSoon() = giving.oneAtATime("what goes soon") {
    val now = PlatformCrypto.nowEpochMillis()
    val soon = bundle.appState.conversations.filter { it.id != NOTES_CHAT }.flatMap { chat ->
        val hidden = bundle.hiddenMessageIds(chat.id)
        chat.messages.filter {
            !it.fromMe && it.file != null && SendAgain.goesSoon(now - it.createdAtMs) && (it.voiceDurationMs != null || it.fileMimeType?.startsWith("image/") == true) &&
                !it.isDeleted && !it.viewOnce && !it.isExpired(now) && it.eventIdHex !in hidden
        }.map { chat.id to checkNotNull(it.file) }
    }
    val missing = soon.asSequence().filter { (chat, file) -> file.id !in triedBeforeTheyGo && file.partNames(chat).indices.any { !stateStore.hasPart(file.id, it) } }
    for ((chat, file) in missing.take(MOST_AT_A_TIME).toList()) {
        triedBeforeTheyGo += file.id
        runCatching {
            val whole = FileLoad(this, chat, file, isOpened = false, asks = false).whole(goesOn = { !NetworkWatch.isMetered })
            if (whole != null) whole.fill(0) else triedBeforeTheyGo -= file.id
        }.onFailure { if (it is CancellationException) throw it }
    }
}
