package chat.haydn.shared

/** Everybody this account already chats with still has to hear about the new name. */
internal fun AndroidHaydnBetaController.updateDisplayNameLocked(newName: String) {
    val updated = bundle.appState.withUpdatedDisplayName(newName)
    if (updated.meName == bundle.appState.meName) return
    commitBundle(
        bundle.copy(appState = updated, chatsWithOldName = bundle.conversationMeta.keys)
            .withNameInGroups(updated.meAccountIdHex, updated.meName),
    )
}

/** Sends the name inside the encrypted chat, like a message. Offline it waits in the outbox. */
internal suspend fun AndroidHaydnBetaController.sendNewName(meta: ConversationCryptoMeta) {
    ensureConversationAuthorizedForSend(meta.groupIdHex)
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.Profile(DisplayNamePolicy.requireValid(bundle.appState.meName)),
    )
    enqueueAndTransmitControlEvent(meta, event)
    // After a crash before this line it goes out twice, which nobody notices.
    commitBundle(bundle.copy(chatsWithOldName = bundle.chatsWithOldName - meta.groupIdHex))
}

/** Shown in the chat, so nobody can turn into somebody else unseen. */
internal fun newNameNotice(before: String, now: String, atMs: Long, timeLabel: String) = BetaMessage(
    // Not the ID that was sent. With that of another message, the notice would stay unseen.
    eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
    fromMe = false,
    senderName = before,
    text = "$before is now called $now",
    createdAtMs = atMs,
    timeLabel = timeLabel,
    isNotice = true,
)

/** For something a newer app sent and this one can't show. */
internal fun AndroidHaydnBetaController.updateNeededNotice(eventIdHex: String, who: String, atMs: Long) = BetaMessage(
    eventIdHex = eventIdHex,
    fromMe = false,
    senderName = who,
    text = "$who sent something that this version can’t show. Update Haydn to see new messages like this.",
    createdAtMs = atMs,
    timeLabel = formatTime(atMs),
    isNotice = true,
)

/** Names from others that an older version saved as they came. */
internal fun PersistedBetaBundle.withCleanNames(): PersistedBetaBundle {
    fun clean(name: String) = if (name.isBlank()) name else DisplayNamePolicy.clean(name) ?: NEW_CONTACT
    // Of two members with the same name, one has a number behind it.
    fun inGroup(name: String) = if (name.isBlank()) name else DisplayNamePolicy.clean(name, maxBytes = 80) ?: NEW_CONTACT
    return copy(
        smallGroups = smallGroups.mapValues { (_, group) ->
            group.copy(title = clean(group.title), memberDisplayNames = group.memberDisplayNames.mapValues { inGroup(it.value) })
        },
        verifiedIntroductions = verifiedIntroductions.mapValues { it.value.copy(senderDisplayName = clean(it.value.senderDisplayName)) },
        appState = appState.copy(
            conversations = appState.conversations.map { chat ->
                chat.copy(
                    title = clean(chat.title),
                    memberNames = chat.memberNames.map(::inGroup),
                    messages = chat.messages.map { message ->
                        val name = message.senderName?.let(::inGroup)
                        if (name == message.senderName) message else message.copy(senderName = name)
                    },
                )
            },
            pendingRequests = appState.pendingRequests.map { it.copy(joinerDisplayName = clean(it.joinerDisplayName)) },
            pendingHandleRequests = appState.pendingHandleRequests.map { it.copy(senderDisplayName = clean(it.senderDisplayName)) },
        ),
    )
}

/**
 * [notice] goes into every group the account is in. There, a name that looks like another member's gets a number.
 */
internal fun PersistedBetaBundle.withNameInGroups(account: String, newName: String, notice: ((before: String, now: String) -> BetaMessage)? = null): PersistedBetaBundle {
    val groups = smallGroups.mapValues { (_, group) ->
        if (account !in group.memberAccountIds) return@mapValues group
        val name = if (account == appState.meAccountIdHex) newName
        else DisplayNamePolicy.distinctFrom(newName, (group.memberDisplayNames - account).values)
        group.copy(memberDisplayNames = group.memberDisplayNames + (account to name))
    }
    val chats = appState.conversations.map { chat ->
        val group = groups[chat.id] ?: return@map chat
        val now = group.memberDisplayNames[account] ?: return@map chat
        val before = smallGroups.getValue(chat.id).memberDisplayNames[account]
        val at = group.memberAccountIds.indexOf(account)
        chat.copy(
            memberNames = if (at !in chat.memberNames.indices) chat.memberNames else chat.memberNames.toMutableList().also { it[at] = now },
            messages = if (notice == null || before == null || before == now) chat.messages else chat.messages + notice(before, now),
        )
    }
    return copy(smallGroups = groups, appState = appState.copy(conversations = chats))
}
