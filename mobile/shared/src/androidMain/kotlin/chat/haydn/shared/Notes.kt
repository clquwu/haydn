package chat.haydn.shared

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
internal suspend fun AndroidHaydnBetaController.addNoteFile(account: String, content: ByteArray, note: BetaMessage.(EncryptedMediaRef) -> BetaMessage) {
    val files = stateStore.noteFiles
    val turn = files.turn
    val id = PlatformCrypto.randomBytes(32).toHexLower()
    val key = PlatformCrypto.randomBytes(32)
    val padded = MediaBlobPadding.pad(content)
    val (keyHex, sealed) = try {
        key.toHexLower() to PlatformCrypto.aes256GcmEncrypt(key, padded, mediaAad(NOTES_CHAT, id))
    } finally {
        key.fill(0)
        padded.fill(0)
        content.fill(0)
    }
    files.put("file:$id", sealed, turn)
    if (!files.has("file:$id")) error(HaydnErrorCopy.PHONE_FULL)
    val ref = EncryptedMediaRef(transport = "sia", objectId = id, keyHex = keyHex, ciphertextSha256Hex = PlatformCrypto.sha256(sealed).toHexLower())
    try {
        serializedTx {
            check(bundle.appState.meAccountIdHex == account) { "The account changed." }
            commitBundle(bundle.withNote(newNote().note(ref)))
        }
    } catch (e: Throwable) {
        files.forget("file:$id")
        throw e
    }
}
