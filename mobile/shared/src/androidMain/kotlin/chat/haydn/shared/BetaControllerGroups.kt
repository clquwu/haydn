package chat.haydn.shared


/**
 * Making a group, what is sent in it, and what arrives. How that travels is in BetaControllerGroupBoxes.
 *
 * - If the phone of the group's owner is lost, the group can only be read until they go on with it on a new one, see
 *   `ChatAgain.kt`. Haydn never makes another group in its place.
 * - Group calls have no video.
 */

/** [phone]: only one with this phone of theirs. Picks the newest: nobody is told when the other person deleted an older one. */
internal fun PersistedBetaBundle.newestActiveDmMeta(
    accountIdHex: String,
    phone: String? = null,
    isFenced: (String) -> Boolean = { false },
): ConversationCryptoMeta? {
    val activeConvos = appState.conversations
        .filter { !it.isGroup && !it.isReadOnlyArchive && it.peerAccountIdHex == accountIdHex }
        .map { it.id }
        .toSet()
    return conversationMeta.values.filter { meta ->
        meta.groupIdHex in activeConvos && meta.enrollmentComplete && !isFenced(meta.groupIdHex) &&
            (phone == null || meta.peerDeviceIdHex.equals(phone, ignoreCase = true))
    }.maxByOrNull { it.startedAtMs }
}

/** [phone]: only one with this phone of theirs. */
internal fun AndroidHaydnBetaController.findActiveDmMetaForAccount(accountIdHex: String, phone: String? = null): ConversationCryptoMeta? =
    bundle.newestActiveDmMeta(accountIdHex, phone, ::isConversationFenced)

internal suspend fun AndroidHaydnBetaController.createSmallGroupInternal(
    title: String,
    memberConversationIds: List<String>,
    /** See [SmallGroupMeta.vault]. */
    vault: String = "",
    /** Saved in the same step as the group. Gets its ID. */
    alongside: PersistedBetaBundle.(String) -> PersistedBetaBundle = { this },
): Result<String> = serializedTx {
    runCatching {
        val cleanTitle = requireNotNull(DisplayNamePolicy.clean(title)) { "Enter a group name." }
        val distinctIds = memberConversationIds.distinct()
        require(distinctIds.isNotEmpty()) { "Choose somebody for the group." }
        require(distinctIds.size < GROUP_LIMIT) { "A group can have up to $GROUP_LIMIT people." }

        val meAcct = bundle.appState.meAccountIdHex
        val meName = bundle.appState.meName.ifBlank { "Me" }
        val selectedConvos = distinctIds.map { cid ->
            val c = bundle.appState.conversations.firstOrNull { it.id == cid && !it.isGroup && !it.isReadOnlyArchive }
                ?: error("One of the selected chats is no longer available.")
            val meta = ensureConversationAuthorizedForSend(cid)
            require(meta.enrollmentComplete) { "Wait for ${c.title}’s chat to finish setting up first." }
            c to meta
        }

        val groupIdHex = PlatformCrypto.randomBytes(32).toHexLower()
        val nowMs = PlatformCrypto.nowEpochMillis()
        // Accounts that don't exist, to measure how large groups behave.
        val extra = if (testBuild) testLines("group-extra")?.firstOrNull()?.toIntOrNull() ?: 0 else 0
        val simulated = (1..extra).associate { PlatformCrypto.randomBytes(32).toHexLower() to "Person $it" }
        val allAccounts = (listOf(meAcct) + selectedConvos.map { it.first.peerAccountIdHex } + simulated.keys).distinct()
        require(allAccounts.size >= 2) { "Choose somebody for the group." }
        val nameMap = buildMap {
            put(meAcct, meName)
            selectedConvos.forEach { (c, _) -> put(c.peerAccountIdHex, c.title) }
            putAll(simulated)
        }
        val memberNamesOrdered = DisplayNamePolicy.distinct(allAccounts.map { nameMap[it] ?: "Contact" })

        val groupMeta = SmallGroupMeta(
            groupIdHex = groupIdHex,
            title = cleanTitle,
            ownerAccountIdHex = meAcct,
            memberAccountIds = allAccounts,
            memberDisplayNames = allAccounts.zip(memberNamesOrdered).toMap(),
            createdAtMs = nowMs,
            vault = vault,
            shared = GroupSecrets.new(nowMs).copy(letIn = selectedConvos.associate { (chat, meta) -> chat.peerAccountIdHex to phoneIn(meta) }),
        )
        val groupConvo = BetaConversation(
            id = groupIdHex,
            coppiceGroupIdHex = groupIdHex,
            title = cleanTitle,
            peerAccountIdHex = "",
            isGroup = true,
            memberNames = memberNamesOrdered,
            trustStatus = if (selectedConvos.all { it.first.trustStatus == BetaTrustStatus.VERIFIED }) {
                BetaTrustStatus.VERIFIED
            } else {
                BetaTrustStatus.UNVERIFIED
            },
            isLocalCoppiceBacked = true,
        )
        // What it needs is in its plans. Whatever can't be done now is done with a later sync.
        val next = bundle.copy(
            smallGroups = bundle.smallGroups + (groupIdHex to groupMeta),
            appState = bundle.appState.copy(
                conversations = listOf(groupConvo) + bundle.appState.conversations,
                activeConversationId = groupIdHex,
                lastSyncLabel = "Group \"$cleanTitle\" created (${allAccounts.size} people)",
                lastError = null,
            ),
        ).alongside(groupIdHex)
        saveOrReload(
            save = { commitBundle(next) },
            reload = { runCatching { reloadState() }.onFailure { throw NotDoneException(HaydnErrorCopy.GROUP_UNKNOWN) } },
            isSaved = { groupIdHex in bundle.smallGroups },
        )
        // The screen shows it next. After reading the disk again, that would still be the chat before it.
        if (bundle.appState.activeConversationId != groupIdHex) {
            bundle = bundle.withOpenChat(groupIdHex)
            publishUiState()
        }

        postInBackground(groupIdHex)
        groupIdHex
    }
}

private const val OWNER_LOST = "This group is read-only because the group owner’s device is no longer active."

internal fun AndroidHaydnBetaController.requireOpenGroup(conversationId: String) {
    val group = bundle.smallGroups[conversationId] ?: return
    require(!group.ownerLostReadOnly) { OWNER_LOST }
    require(conversationId !in bundle.archivedGroups()) { HaydnErrorCopy.ARCHIVED }
}

/** Saves a message, a reaction or a change for everybody in the group. It goes out in the background. */
internal suspend fun AndroidHaydnBetaController.sendGroupInnerEvent(
    groupIdHex: String,
    innerEvent: HaydnEvent,
    /** Saved in the same step as the message, so there is never one without the other. */
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
    localPreviewMessage: ((BetaDeliveryStatus) -> BetaMessage?)? = null,
): Result<Unit> = runCatching {
    val group = groupToSendIn(groupIdHex, innerEvent)
    requireOpenGroup(groupIdHex)
    sendToBoxes(group, innerEvent, alongside, localPreviewMessage?.invoke(BetaDeliveryStatus.SENDING))
}

/** Part of a call for everybody in the group, or only for [to]. */
internal suspend fun AndroidHaydnBetaController.sendGroupCallEvent(groupIdHex: String, kind: EventKind, to: String? = null) {
    val event = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind)
    sendCallToBoxes(groupToSendIn(groupIdHex, event), event, to)
}

private fun AndroidHaydnBetaController.groupToSendIn(groupIdHex: String, event: HaydnEvent): SmallGroupMeta {
    val group = bundle.smallGroups[groupIdHex] ?: error("Group not found.")
    require(!group.ownerLostReadOnly) { OWNER_LOST }
    return group
}

internal fun PersistedBetaBundle.withOwnGroupMessage(groupIdHex: String, message: BetaMessage) = copy(
    smallGroups = smallGroups[groupIdHex]?.let { smallGroups + (groupIdHex to it.copy(answered = true)) } ?: smallGroups,
    appState = appState.copy(
        conversations = appState.conversations.map { if (it.id == groupIdHex) it.copy(messages = it.messages + message) else it },
    ),
)

internal fun AndroidHaydnBetaController.markSmallGroupOwnerLostReadOnly(groupIdHex: String) {
    val next = bundle.withOwnerLost(groupIdHex)
    if (next !== bundle) commitBundle(next)
}

/** Until the owner's new phone goes on with it, see [takesKeysFrom]. Nothing goes out meanwhile: whoever has the old phone could read it. */
internal fun PersistedBetaBundle.withOwnerLost(groupIdHex: String): PersistedBetaBundle {
    val g = smallGroups[groupIdHex] ?: return this
    if (g.ownerLostReadOnly || groupIdHex in archivedGroups()) return this
    return copy(
        smallGroups = smallGroups + (groupIdHex to g.copy(ownerLostReadOnly = true)),
        appState = appState.copy(
            conversations = appState.conversations.map { c ->
                if (c.id == groupIdHex) c.copy(isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.GROUP_OWNER_LOST) else c
            },
        ),
    ).withSecrets(groupIdHex) { it.copy(posts = emptyList(), held = emptyList(), boxes = it.boxes.map { box -> box.copy(gone = true) }) }.withPostsSettled(groupIdHex)
}

/**
 * The phone of [account] that this one had chats with was replaced, and groups don't come back with a restore. Noted right
 * away, because a new chat with the same person looks as if they could still be reached. A group that one of their [devices]
 * signs for as its owner goes on.
 */
internal fun PersistedBetaBundle.withoutLostPhone(account: String, devices: Set<String> = emptySet()): PersistedBetaBundle {
    val isStillThere = appState.conversations.any { chat ->
        !chat.isGroup && !chat.isReadOnlyArchive && chat.peerAccountIdHex == account &&
            conversationMeta[chat.id]?.let { it.enrollmentComplete && !it.egressFenced } == true
    }
    // In the user's own groups, what counts is with which phone they were let in, see [withoutKeysOfGonePhones].
    if (isStillThere) return this
    val groups = smallGroups.values.filter { account in it.memberAccountIds }.map { it.groupIdHex }.toSet()
    if (groups.isEmpty()) return this
    val waiting = waitingGroupEvents[account].orEmpty().filter { it.groupIdHex !in groups }
    val noted = copy(waitingGroupEvents = if (waiting.isEmpty()) waitingGroupEvents - account else waitingGroupEvents + (account to waiting))
    return groups.filter { smallGroups.getValue(it).run { ownerAccountIdHex == account && !shared.isFromOneOf(account, devices) } }.fold(noted) { next, id -> next.withOwnerLost(id) }
}

/** One contact can't fill the chat list and the contact backup with groups that the user never writes in. */
internal fun PersistedBetaBundle.hasEnoughGroupsFrom(owner: String): Boolean = appState.conversations.count { chat ->
    val group = smallGroups[chat.id]
    group != null && !chat.isReadOnlyArchive && group.ownerAccountIdHex == owner && !group.answered && chat.messages.none { it.fromMe }
} >= MAX_UNANSWERED_GROUPS

internal const val MAX_UNANSWERED_GROUPS = 20
private const val BACK_AGAIN = "You’re in this group again. What was written in between isn’t on this phone."

/** The group, if it waits now and didn't in [before]. */
internal fun PersistedBetaBundle.newlyHeld(group: String, owner: String, before: PersistedBetaBundle): SmallGroupMeta? {
    fun PersistedBetaBundle.held() = heldGroups.firstOrNull { it.groupIdHex == group && it.ownerAccountIdHex == owner }
    return held()?.takeIf { before.held() == null }
}

internal fun heldGroupNotice(id: String, owner: String, group: SmallGroupMeta, atMs: Long, timeLabel: String) = BetaMessage(
    eventIdHex = id, fromMe = false, senderName = null,
    text = "$owner added you to the group “${group.title}”. It appears here once you write in one of their other groups or leave one.",
    createdAtMs = atMs, timeLabel = timeLabel, isNotice = true,
)

/** Adds a [group] that somebody else made, or keeps it for later if there are enough from its owner. */
internal fun PersistedBetaBundle.withNewGroup(group: SmallGroupMeta, devices: Set<String> = emptySet()): PersistedBetaBundle {
    val held = heldGroups.filter { it.groupIdHex != group.groupIdHex }
    // After a restore it goes on where it was, with what was written before.
    val old = if (mayComeBack(group.groupIdHex, group.ownerAccountIdHex, group.shared.keyPhones[group.ownerAccountIdHex]?.device.orEmpty(), devices)) appState.conversations.first { it.id == group.groupIdHex } else null
    // A contact list that was found later brought the group from before, and this isn't the phone that made it.
    if (old == null && appState.conversations.any { it.id == group.groupIdHex }) return copy(heldGroups = held)
    if (old == null && hasEnoughGroupsFrom(group.ownerAccountIdHex)) {
        val (same, others) = (held + group).partition { it.ownerAccountIdHex == group.ownerAccountIdHex }
        return copy(heldGroups = others + same.takeLast(MAX_UNANSWERED_GROUPS))
    }
    val chat = (old ?: BetaConversation(group.groupIdHex, group.groupIdHex, group.title, "")).copy(
        title = group.title,
        peerAccountIdHex = "",
        isGroup = true,
        memberNames = group.memberAccountIds.map { group.memberDisplayNames[it] ?: "Member" },
        trustStatus = BetaTrustStatus.UNVERIFIED,
        isLocalCoppiceBacked = true,
        isReadOnlyArchive = false,
        archiveDividerNote = null,
        messages = old?.messages.orEmpty() + listOfNotNull(old?.let { groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), BACK_AGAIN, group.createdAtMs, clockTimeOf(group.createdAtMs)) }),
    )
    return copy(
        restoredChats = restoredChats - group.groupIdHex,
        heldGroups = held,
        smallGroups = smallGroups + (group.groupIdHex to group),
        appState = appState.copy(conversations = listOf(chat) + appState.conversations.filter { it.id != chat.id }),
    )
}

/** Adds the held groups that have room now, because the user wrote in another one or archived it. */
internal fun PersistedBetaBundle.withHeldGroupsThatFit(): PersistedBetaBundle = heldGroups.fold(this) { next, group ->
    when {
        // Without a chat with its owner, a group would be read-only right away.
        appState.conversations.none { !it.isGroup && !it.isReadOnlyArchive && it.peerAccountIdHex == group.ownerAccountIdHex } ->
            next.copy(heldGroups = next.heldGroups - group)
        next.hasEnoughGroupsFrom(group.ownerAccountIdHex) -> next
        else -> next.withNewGroup(group)
    }
}

/**
 * [innerEvent] is from [sender], whose signature was checked. The caller has to save afterwards: a page can bring many
 * messages, and writing everything after each takes long.
 */
internal suspend fun AndroidHaydnBetaController.receiveGroupEvent(group: SmallGroupMeta, sender: String, innerEvent: HaydnEvent) {
    val gid = group.groupIdHex
    val meAcct = bundle.appState.meAccountIdHex
    val groupConvo = bundle.appState.conversations.firstOrNull { it.id == gid } ?: return
    val senderLabel = group.memberDisplayNames[sender] ?: "Member"
    val nowMs = PlatformCrypto.nowEpochMillis()
    val safeTs = messageTime(innerEvent.createdAtMs, nowMs)
    val expiresAt = DisappearingMessages.localDeadline(innerEvent, nowMs)
    // Goes through every loaded message, and most of what a call sends doesn't need it.
    val known by lazy { GroupMessages(group, meAcct, hydratedOlderMessages[gid].orEmpty() + groupConvo.messages) }
    var newId: String? = null
    /** Null if this message is here already. A second server can bring it much later. */
    fun newId(): String? {
        val isOld = bundle.isInHistory(gid, innerEvent.eventIdHex, sender, safeTs) { page ->
            groupWork.namesIn(page) { stateStore.readHistoryPage(gid, page) }
        }
        return if (isOld) null else known.newId(innerEvent.eventIdHex, sender).also { newId = it }
    }
    // If the app ends before the caller saves, the disk doesn't know that this was read either, so it is read again.
    fun keep(next: PersistedBetaBundle) = keepOutcome(next.withReusedId(gid, newId), savedLater = true)
    fun show(message: BetaMessage) = keep(
        bundle.withIncomingMessage(gid, message.copy(senderAccount = sender), open = foregroundThreadConversationId == gid).withChangesMade(gid),
    )

    if (expiresAt != null && expiresAt <= nowMs) {
        val until = DisappearingMessages.endedEarly(innerEvent, nowMs) ?: return
        if (groupConvo.messages.lastOrNull()?.text == DisappearingMessages.ENDED_EARLY) return
        val notice = groupNotice(newId() ?: return, DisappearingMessages.ENDED_EARLY, nowMs, formatTime(nowMs)).copy(expiresAtMs = until)
        val chat = groupConvo.copy(messages = groupConvo.messages + notice)
        keep(bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { if (it.id == gid) chat else it })))
        return
    }

    when (val k = innerEvent.kind) {
        is EventKind.Text -> {
            val messageId = newId() ?: return
            val replyTo = k.replyToHex?.let { known.meant(it, k.replyToSender) }
            val quoted = bundle.quotedMessage(gid, replyTo, hydratedOlderMessages, nowMs)
            val msg = BetaMessage(
                eventIdHex = messageId,
                fromMe = false,
                senderName = senderLabel,
                text = k.body,
                replyToEventIdHex = replyTo,
                replyPreviewText = quoted?.summary()?.take(80),
                replyExpiresAtMs = quoted?.expiresAtMs,
                createdAtMs = safeTs,
                timeLabel = formatTime(safeTs),
                expiresAtMs = expiresAt,
            )
            show(msg)
        }
        is EventKind.Unknown -> if (innerEvent.important) {
            newId()?.let { show(updateNeededNotice(it, senderLabel, safeTs)) }
        }
        is EventKind.DisappearingTimer -> {
            val messageId = newId() ?: return
            val notice = timerNotice(messageId, senderLabel, k.seconds, minOf(safeTs, nowMs)).copy(senderAccount = sender)
            groupConvo.withTimer(innerEvent) { timed ->
                val chat = timed.copy(messages = timed.messages + notice)
                keep(bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { if (it.id == gid) chat else it })))
            }
        }
        is EventKind.Reaction -> {
            val target = known.meant(k.targetIdHex, k.targetSender) ?: return
            val currentGroup = bundle.smallGroups[gid] ?: group
            val nextTimes = currentGroup.reactionTimes.withNewerReactionTime(target, sender, innerEvent.createdAtMs) ?: return
            keep(
                bundle.withReaction(gid, target, sender, k.emoji, hydratedOlderMessages).let { next ->
                    val current = next.smallGroups[gid] ?: currentGroup
                    next.copy(smallGroups = next.smallGroups + (gid to current.copy(reactionTimes = nextTimes)))
                },
            )
        }
        is EventKind.Edit -> keep(bundle.withGroupChange(gid, MessageChange(k.targetIdHex, sender, atMs = innerEvent.createdAtMs, text = k.body)))
        is EventKind.Delete -> keep(bundle.withGroupChange(gid, MessageChange(k.targetIdHex, sender, atMs = innerEvent.createdAtMs)))
        is EventKind.VoiceNote -> {
            val messageId = newId() ?: return
            val msg = BetaMessage(
                eventIdHex = messageId,
                fromMe = false,
                senderName = senderLabel,
                voiceDurationMs = k.durationMs,
                voiceCaption = k.caption,
                file = k.file,
                createdAtMs = safeTs,
                timeLabel = formatTime(safeTs),
                expiresAtMs = expiresAt,
            )
            show(msg)
        }
        is EventKind.ViewOnce -> {
            val messageId = newId() ?: return
            show(
                BetaMessage(eventIdHex = messageId, fromMe = false, senderName = senderLabel, createdAtMs = safeTs, timeLabel = formatTime(safeTs), expiresAtMs = expiresAt)
                    .asOnceFrom(k.photo),
            )
        }
        is EventKind.FileCard -> {
            val messageId = newId() ?: return
            val msg = BetaMessage(
                eventIdHex = messageId,
                fromMe = false,
                senderName = senderLabel,
                text = k.caption,
                fileName = safeAttachmentName(k.displayName),
                fileMimeType = k.mimeType,
                fileSizeLabel = sizeLabel(k.sizeBytes),
                video = k.video,
                file = k.file,
                createdAtMs = safeTs,
                timeLabel = formatTime(safeTs),
                expiresAtMs = expiresAt,
            )
            show(msg)
        }
        is EventKind.LargeFile -> {
            val messageId = newId() ?: return
            val before = bundle
            show(k.asMessage(messageId, senderLabel, safeTs, formatTime(safeTs), expiresAt))
            // The key is worth nothing without the message, so a file that is lost here only can't be opened.
            if (bundle !== before) keepOutcome(bundle.withNewLargeFile(k.asEntry(gid, messageId, expiresAt, safeTs)), savedLater = true)
        }
        is EventKind.FileLost -> keep(withLostFile(gid, k))
        is EventKind.FileAgain -> keep(withNewCopy(gid, sender, k))
        is EventKind.GroupJoin -> if (innerEvent.isCurrentCall(nowMs)) memberCameToCall(gid, sender, k.callIdHex)
        is EventKind.CallOffer -> if (innerEvent.isCurrentCall(nowMs)) memberJoinedCall(gid, sender, k)
        is EventKind.GroupRing -> {
            val messageId = newId() ?: return
            val notice = missedCallNotice(messageId, video = false, atMs = safeTs).copy(senderName = senderLabel, senderAccount = sender)
            val before = dealtWith(k.callIdHex)
            // Nobody could answer in a group that is read-only here.
            val open = !group.ownerLostReadOnly && gid !in bundle.archivedGroups()
            val incoming = if (before != null || !open || !innerEvent.isCurrentCall(nowMs)) null else {
                synchronized(callSm) {
                    callSm.onIncomingOffer(
                        callIdHex = k.callIdHex,
                        conversationId = gid,
                        peerName = group.title,
                        video = false,
                        peerRequestsRelayOnly = k.relayOnly,
                        localHideIp = bundle.appState.callsHideIp,
                        sdp = "",
                        isGroupCall = true,
                        groupParticipants = group.memberDisplayNames.values.toList(),
                        callerAccountIdHex = sender,
                    )?.also { _activeCall.value = it }
                }
            }
            // Otherwise too late, or on another call.
            if (incoming == null && before != true) return if (isTurnedAway(sender, safeTs, gid)) keep(bundle) else show(notice)
            ifRinging(RingingCall(k.callIdHex, gid, notice))?.let { commitBundle(settled(bundle).copy(ringing = it)) }
        }
        is EventKind.CallAnswer -> memberAnsweredCall(sender, k)
        is EventKind.CallIce -> {
            webRtcEngine.addRemoteIceCandidate(
                callIdHex = k.callIdHex,
                peerKey = sender,
                sdpMid = k.sdpMid,
                sdpMLineIndex = k.sdpMlineIndex,
                candidateSdp = k.candidate,
            )
        }
        is EventKind.CallEnd -> {
            val call = synchronized(callSm) { callSm.state }
            if (call.callIdHex != k.callIdHex || call.conversationId != gid || call.phase != CallPhase.INCOMING_RINGING) {
                groupCallPeerLeft(k.callIdHex, sender)
                return
            }
            groupCall.left(k.callIdHex, sender)
            // It keeps ringing when another member declines.
            if (sender == call.callerAccountIdHex) {
                endCallFromPeer(k)
                settleRinging()
            }
        }
        else -> Unit
    }
}
