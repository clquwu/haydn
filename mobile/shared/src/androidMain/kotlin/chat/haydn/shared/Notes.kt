package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal enum class NoteFile { SAVED, FORGET, KEEP }

/** [isThere]: whether the note is in what was read from the disk, or null if that couldn't be read. */
internal fun afterFailedNote(wasCutOff: Boolean, isThere: Boolean?): NoteFile = when {
    !wasCutOff -> NoteFile.FORGET
    isThere == null -> NoteFile.KEEP
    isThere -> NoteFile.SAVED
    else -> NoteFile.FORGET
}

internal fun notesChat() = BetaConversation(
    id = NOTES_CHAT,
    coppiceGroupIdHex = NOTES_CHAT,
    title = "Note to self",
    peerAccountIdHex = "",
    // There is nobody to wait for.
    isLocalCoppiceBacked = true,
)

internal fun PersistedBetaBundle.withNotes(): PersistedBetaBundle =
    if (appState.conversations.any { it.isNotes }) this
    else copy(appState = appState.copy(conversations = listOf(notesChat()) + appState.conversations))

internal fun PersistedBetaBundle.withNote(note: BetaMessage): PersistedBetaBundle = withNotes().let { b ->
    b.copy(appState = b.appState.copy(conversations = b.appState.conversations.map { if (it.isNotes) it.copy(messages = it.messages + note) else it }))
}

internal suspend fun AndroidHaydnBetaController.openNotesNow(): Result<Unit> = runCatching {
    serializedTx {
        check(bundle.appState.isOnboarded) { "Finish setting up your account first." }
        commitBundle(bundle.withNotes().withOpenChat(NOTES_CHAT))
        publishUiState(bundle)
    }
}

private fun AndroidHaydnBetaController.newNote(replyTo: String? = null): BetaMessage {
    val now = PlatformCrypto.nowEpochMillis()
    val quoted = bundle.quotedMessage(NOTES_CHAT, replyTo, hydratedOlderMessages, now)
    return BetaMessage(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), fromMe = true, senderName = null, createdAtMs = now, timeLabel = formatTime(now),
        replyToEventIdHex = replyTo.takeIf { quoted != null }, replyPreviewText = quoted?.summary()?.take(80),
    )
}

internal fun AndroidHaydnBetaController.addNoteLocked(text: String, replyTo: String?): Result<Unit> = runCatching {
    require(text.encodeToByteArray().size <= HaydnEvent.MAX_TEXT_BODY_BYTES) { "text body must be shorter" }
    commitBundle(bundle.withNote(newNote(replyTo).copy(text = text)))
}

/** Keeps [content] encrypted on this phone only. [note] fills in what it is. */
internal suspend fun AndroidHaydnBetaController.addNoteFile(account: String, content: ByteArray, isPhoto: Boolean = false, note: BetaMessage.(ChatFile) -> BetaMessage) {
    val files = stateStore.noteFiles
    val turn = files.turn
    val sealed = sealFile(NOTES_CHAT, content, isPhoto)
    try {
        check(files.keep(sealed, turn)) { HaydnErrorCopy.PHONE_FULL }
        serializedTx {
            check(bundle.appState.meAccountIdHex == account) { "The account changed." }
            commitBundle(bundle.withNote(newNote().note(sealed.file)))
        }
    } catch (e: Throwable) {
        val wasCutOff = stateStore.needsReload
        val isThere = if (!wasCutOff) null else withContext(NonCancellable) {
            serializedTx {
                val reloaded = runCatching { if (stateStore.needsReload) reloadState() }.isSuccess
                if (!reloaded) null
                else bundle.appState.conversations.firstOrNull { it.isNotes }?.messages.orEmpty().any { it.file?.id == sealed.file.id }
            }
        }
        when (afterFailedNote(wasCutOff, isThere)) {
            NoteFile.SAVED -> if (e is CancellationException) throw e
            NoteFile.FORGET -> {
                stateStore.forgetFile(NOTES_CHAT, sealed.file)
                throw e
            }
            NoteFile.KEEP -> throw e
        }
    }
}
