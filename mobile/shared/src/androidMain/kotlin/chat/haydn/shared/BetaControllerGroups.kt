package chat.haydn.shared

import org.json.JSONObject

/**
 * Small Encrypted Groups (`2..8` members) tunneled over pairwise verified Coppice post-quantum channels.
 *
 * Security & product invariants (`AGENTS.md` §2.1, §2.3, §2.5):
 * - Every group message, media ref, reaction, and audio-only call signal travels strictly inside
 *   real `coppice-client` post-quantum encrypted 1:1 channels to each member.
 * - Zero multi-member group roster metadata is exposed to relays.
 * - No silent group recreation on owner loss: if the group owner's channel is fenced/revoked,
 *   the group transitions to a read-only archive with an explicit explanation.
 * - Group calls are strictly **audio-only** (`video = false`).
 */

internal fun AndroidHaydnBetaController.findActiveDmMetaForAccount(accountIdHex: String): ConversationCryptoMeta? {
    val activeConvos = bundle.appState.conversations
        .filter { !it.isGroup && !it.isReadOnlyArchive && it.peerAccountIdHex == accountIdHex }
        .map { it.id }
        .toSet()
    return bundle.conversationMeta.values.firstOrNull { meta ->
        meta.groupIdHex in activeConvos && meta.enrollmentComplete && !isConversationFenced(meta.groupIdHex)
    }
}

/** Only when a chat with the group's owner was stopped and there is no other one, which may still be connecting. */
internal fun PersistedBetaBundle.isOwnerLost(owner: String, isFenced: (String) -> Boolean): Boolean {
    val (fenced, others) = appState.conversations.filter { !it.isGroup && it.peerAccountIdHex == owner }.partition { isFenced(it.id) }
    return fenced.isNotEmpty() && others.all { it.isReadOnlyArchive }
}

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
        require(distinctIds.size in 1..7) { "Choose between 1 and 7 contacts (up to 8 people total)." }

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
        val allAccounts = (listOf(meAcct) + selectedConvos.map { it.first.peerAccountIdHex }).distinct()
        require(allAccounts.size in 2..8) { "Small groups require 2 to 8 distinct people." }
        val nameMap = buildMap {
            put(meAcct, meName)
            selectedConvos.forEach { (c, _) -> put(c.peerAccountIdHex, c.title) }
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
        // The invites are saved together with the group. One that can't go out now goes out with a later sync.
        val invite = WaitingGroupEvent(groupIdHex, PlatformCrypto.randomBytes(16).toHexLower(), payloadHex = "", action = GROUP_CREATE)
        val next = bundle.withWaiting(allAccounts - meAcct, invite).copy(
            smallGroups = bundle.smallGroups + (groupIdHex to groupMeta),
            appState = bundle.appState.copy(
                conversations = listOf(groupConvo) + bundle.appState.conversations,
                activeConversationId = groupIdHex,
                realCoppiceEncryptionActive = true,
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

        // Fan out authenticated GroupSync("create") over each member's verified Coppice PQ 1:1 channel!
        deliverInBackground(allAccounts - meAcct)
        groupIdHex
    }
}

private const val NOBODY_REACHABLE = "No active encrypted member chats are reachable for this group."

/** Before a file is prepared and uploaded for nothing. [sendGroupInnerEvent] checks it again. */
internal fun AndroidHaydnBetaController.requireGroupForFile(conversationId: String) {
    requireOpenGroup(conversationId)
    val group = bundle.smallGroups[conversationId] ?: return
    require(group.memberAccountIds.any { it != bundle.appState.meAccountIdHex && it !in group.lostMembers && canGetCopies(it) }) { NOBODY_REACHABLE }
}

internal fun AndroidHaydnBetaController.requireOpenGroup(conversationId: String) {
    val group = bundle.smallGroups[conversationId] ?: return
    require(!group.ownerLostReadOnly) { "This group is read-only because the group owner’s device is no longer active." }
    require(conversationId !in bundle.archivedGroups()) { HaydnErrorCopy.ARCHIVED }
}

/** Fan out a group text, reaction, voice note, file card, or audio-only call signal over pairwise Coppice PQ channels. */
internal suspend fun AndroidHaydnBetaController.sendGroupInnerEvent(
    groupIdHex: String,
    innerEvent: HaydnEvent,
    action: String = "message",
    targetMemberAccountIds: List<String>? = null,
    /** Members who couldn't open this message. It isn't sent to them, and the sender sees who they are. */
    outOfReach: Set<String> = emptySet(),
    /** Saved in the same step as the message, so there is never one without the other. */
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
    localPreviewMessage: ((BetaDeliveryStatus) -> BetaMessage?)? = null,
): Result<Unit> = runCatching {
    val group = bundle.smallGroups[groupIdHex] ?: error("Group not found.")
    require(!group.ownerLostReadOnly) {
        "This group is read-only because the group owner’s device is no longer active."
    }
    val meAcct = bundle.appState.meAccountIdHex
    // Enforce AGENTS.md §2.5: if owner (other than self) has a fenced/revoked channel, fence group read-only!
    if (group.ownerAccountIdHex != meAcct) {
        if (bundle.isOwnerLost(group.ownerAccountIdHex, ::isConversationFenced)) {
            markSmallGroupOwnerLostReadOnly(groupIdHex)
            error("This group is now read-only because the group owner’s account changed.")
        }
    }
    val innerJson = innerEvent.encode().toHexLower()
    require(innerJson.length <= HaydnEvent.MAX_TEXT_BODY_BYTES) { "text body must be shorter in a group" }
    val recipients = (targetMemberAccountIds ?: group.memberAccountIds)
        .filter { it != meAcct }
        .distinct()
    if (action == "message") {
        require(groupIdHex !in bundle.archivedGroups()) { HaydnErrorCopy.ARCHIVED }
        sendGroupMessage(groupIdHex, innerEvent, innerJson, recipients, outOfReach + group.lostMembers, alongside, localPreviewMessage?.invoke(BetaDeliveryStatus.SENDING))
        return@runCatching
    }
    // A call can't wait for members who are still being connected.
    val peerMetas = (recipients - group.lostMembers).mapNotNull { acct -> findActiveDmMetaForAccount(acct) }
    require(peerMetas.isNotEmpty()) { NOBODY_REACHABLE }
    val reached = peerMetas.count { dmMeta ->
        val wrapped = HaydnEvent(
            eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
            createdAtMs = PlatformCrypto.nowEpochMillis(),
            expiresAtMs = innerEvent.expiresAtMs,
            kind = EventKind.GroupSync(groupId = groupIdHex, action = action, payloadJson = innerJson),
        )
        runCatching {
            ensureConversationAuthorizedForSend(dmMeta.groupIdHex)
            enqueueAndTransmitControlEvent(dmMeta, wrapped) != BetaDeliveryStatus.QUARANTINED_REVOKED
        }.getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            false
        }
    }
    require(reached > 0) { "Could not deliver group update to any member right now." }
}

/** Returns once the message is saved. Then its copies go out one after the other. */
private suspend fun AndroidHaydnBetaController.sendGroupMessage(
    groupIdHex: String,
    event: HaydnEvent,
    payloadHex: String,
    recipients: List<String>,
    outOfReach: Set<String>,
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle,
    preview: BetaMessage?,
) {
    val canGetIt = recipients.filter { it !in outOfReach && canGetCopies(it) }
    require(canGetIt.isNotEmpty()) { NOBODY_REACHABLE }
    val waiting = bundle.withWaiting(canGetIt, WaitingGroupEvent(groupIdHex, event.eventIdHex, payloadHex, event.expiresAtMs))
    val next = alongside(
        if (preview == null) waiting
        else waiting.withOwnGroupMessage(groupIdHex, preview.copy(notSentTo = recipients)),
    )
    saveThenDeliver(event.eventIdHex, { commitBundle(next) }) { deliverInBackground(canGetIt) }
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

private fun PersistedBetaBundle.withOwnerLost(groupIdHex: String): PersistedBetaBundle {
    val g = smallGroups[groupIdHex] ?: return this
    if (g.ownerLostReadOnly || groupIdHex in archivedGroups()) return this
    return copy(
        smallGroups = smallGroups + (groupIdHex to g.copy(ownerLostReadOnly = true)),
        appState = appState.copy(
            conversations = appState.conversations.map { c ->
                if (c.id == groupIdHex) c.copy(isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.GROUP_OWNER_LOST) else c
            },
        ),
    )
}

/**
 * The phone of [account] that this one had chats with was replaced, and groups don't come back with a restore. Noted right
 * away, because a new chat with the same person looks as if they could still be reached.
 */
internal fun PersistedBetaBundle.withoutLostPhone(account: String): PersistedBetaBundle {
    val isStillThere = appState.conversations.any { chat ->
        !chat.isGroup && !chat.isReadOnlyArchive && chat.peerAccountIdHex == account &&
            conversationMeta[chat.id]?.let { it.enrollmentComplete && !it.egressFenced } == true
    }
    if (isStillThere) return this
    val groups = smallGroups.values.filter { account in it.memberAccountIds }.map { it.groupIdHex }.toSet()
    if (groups.isEmpty()) return this
    val waiting = waitingGroupEvents[account].orEmpty().filter { it.groupIdHex !in groups }
    val noted = copy(
        smallGroups = smallGroups.mapValues { (id, group) -> if (id in groups) group.copy(lostMembers = group.lostMembers + account) else group },
        waitingGroupEvents = if (waiting.isEmpty()) waitingGroupEvents - account else waitingGroupEvents + (account to waiting),
    )
    return groups.filter { smallGroups.getValue(it).ownerAccountIdHex == account }.fold(noted) { next, id -> next.withOwnerLost(id) }
}

/** One contact can't fill the chat list and the contact backup with groups that the user never writes in. */
internal fun PersistedBetaBundle.hasEnoughGroupsFrom(owner: String): Boolean = unansweredGroupsFrom(owner).size >= MAX_UNANSWERED_GROUPS

private fun PersistedBetaBundle.unansweredGroupsFrom(owner: String): List<SmallGroupMeta> = appState.conversations.mapNotNull { chat ->
    smallGroups[chat.id]?.takeIf { group ->
        !chat.isReadOnlyArchive && group.ownerAccountIdHex == owner && group.answered != true && chat.messages.none { it.fromMe }
    }
}

/** Looks once through the older messages of the groups from [owner] where an earlier version didn't note whether the user wrote. */
internal fun PersistedBetaBundle.withAnswersFromHistory(
    owner: String,
    read: (conversationId: String, file: String) -> List<BetaMessage>?,
): PersistedBetaBundle {
    val looked = unansweredGroupsFrom(owner).filter { it.answered == null }.associate { group ->
        var unread = false
        val answered = localHistory[group.groupIdHex]?.pages.orEmpty().any { page ->
            val messages = read(group.groupIdHex, page.file)
            if (messages == null) unread = true
            messages.orEmpty().any { it.fromMe }
        }
        group.groupIdHex to group.copy(answered = if (!answered && unread) null else answered)
    }
    return copy(smallGroups = smallGroups + looked)
}

internal const val MAX_UNANSWERED_GROUPS = 20

/** Adds a [group] that somebody else made, or keeps it for later if there are enough from its owner. */
internal fun PersistedBetaBundle.withNewGroup(group: SmallGroupMeta): PersistedBetaBundle {
    val held = heldGroups.filter { it.groupIdHex != group.groupIdHex }
    if (hasEnoughGroupsFrom(group.ownerAccountIdHex)) {
        val (same, others) = (held + group).partition { it.ownerAccountIdHex == group.ownerAccountIdHex }
        return copy(heldGroups = others + same.takeLast(MAX_UNANSWERED_GROUPS))
    }
    val chat = BetaConversation(
        id = group.groupIdHex,
        coppiceGroupIdHex = group.groupIdHex,
        title = group.title,
        peerAccountIdHex = "",
        isGroup = true,
        memberNames = group.memberAccountIds.map { group.memberDisplayNames[it] ?: "Member" },
        trustStatus = BetaTrustStatus.UNVERIFIED,
        isLocalCoppiceBacked = true,
    )
    return copy(
        heldGroups = held,
        smallGroups = smallGroups + (group.groupIdHex to group),
        appState = appState.copy(conversations = listOf(chat) + appState.conversations),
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
 * Process an authenticated incoming `EventKind.GroupSync` received over a verified 1:1 Coppice PQ channel. The caller has to
 * save afterwards: a page can bring many messages, and writing everything after each takes long.
 */
internal suspend fun AndroidHaydnBetaController.handleIncomingGroupSync(
    senderAccountIdHex: String,
    senderDisplayName: String,
    syncEvent: EventKind.GroupSync,
    createdAtMs: Long,
    /** When a message that arrived earlier disappears. */
    knownDeadlineMs: Long? = null,
    /** Changes that have to be saved together with a new message. */
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
) {
    val gid = syncEvent.groupId
    val meAcct = bundle.appState.meAccountIdHex
    when (syncEvent.action) {
        "create" -> {
            // Only the authenticated sender may declare themselves owner of a new group!
            val ownerAcct = syncEvent.ownerAccount ?: return
            if (ownerAcct != senderAccountIdHex) return
            if (!canBeGroupOf(syncEvent.memberAccounts, owner = ownerAcct, me = meAcct)) return
            val title = DisplayNamePolicy.clean(syncEvent.title.orEmpty()) ?: return
            // The sender picks the ID, so it must never take the place of a chat that is already here.
            if (gid in bundle.smallGroups || gid in bundle.conversationMeta || bundle.appState.conversations.any { it.id == gid }) return
            if (bundle.heldGroups.any { it.groupIdHex == gid }) return
            // Someone met only through another group can't start groups here.
            if (bundle.appState.conversations.none { !it.isGroup && !it.groupOnly && it.peerAccountIdHex == senderAccountIdHex }) return
            if (bundle.hasEnoughGroupsFrom(senderAccountIdHex)) {
                val looked = bundle.withAnswersFromHistory(senderAccountIdHex, stateStore::readHistoryPage)
                if (looked != bundle) commitBundle(looked)
            }
            // The owner only names the members this phone doesn't know.
            val memberNames = DisplayNamePolicy.distinct(
                syncEvent.memberAccounts.mapIndexed { idx, acct ->
                    if (acct == meAcct) return@mapIndexed bundle.appState.meName.ifBlank { "Me" }
                    bundle.appState.conversations.firstOrNull { !it.isGroup && it.peerAccountIdHex == acct && it.title != NEW_CONTACT }?.title
                        ?: DisplayNamePolicy.clean(syncEvent.memberNames.getOrNull(idx).orEmpty()) ?: "Member"
                },
            )
            val meta = SmallGroupMeta(
                groupIdHex = gid,
                title = title,
                ownerAccountIdHex = ownerAcct,
                memberAccountIds = syncEvent.memberAccounts,
                memberDisplayNames = syncEvent.memberAccounts.zip(memberNames).toMap(),
                createdAtMs = createdAtMs,
                answered = false,
                vault = syncEvent.vault?.takeIf { it.length <= 129 }.orEmpty(),
            )
            commitBundle(bundle.withNewGroup(meta))
            if (gid in bundle.smallGroups) showEarlyMessages(meta)
        }
        "introduce" -> receiveIntroduction(senderAccountIdHex, syncEvent)
        "message", "call", "call_join" -> {
            val group = bundle.smallGroups[gid]
            if (group == null) {
                if (syncEvent.action == "message") keepEarlyGroupEvent(senderAccountIdHex, senderDisplayName, syncEvent, createdAtMs, alongside)
                return
            }
            if (senderAccountIdHex !in group.memberAccountIds) return
            val payloadHex = syncEvent.payloadJson?.takeIf { it.isNotBlank() } ?: return
            val innerEvent = runCatching { HaydnEvent.decode(payloadHex.hexToBytes()) }.getOrNull() ?: return
            val groupConvo = bundle.appState.conversations.firstOrNull { it.id == gid } ?: return
            val senderLabel = group.memberDisplayNames[senderAccountIdHex] ?: senderDisplayName
            val nowMs = PlatformCrypto.nowEpochMillis()
            val safeTs = messageTime(innerEvent.createdAtMs, nowMs)
            val expiresAt = DisappearingMessages.localDeadline(innerEvent, nowMs, knownDeadlineMs)
            if (expiresAt != null && expiresAt <= nowMs) return
            // Goes through every loaded message, and most of what a call sends doesn't need it.
            val known by lazy { GroupMessages(group, meAcct, hydratedOlderMessages[gid].orEmpty() + groupConvo.messages) }
            var newId: String? = null
            /** Null if this message is here already. */
            fun newId() = known.newId(innerEvent.eventIdHex, senderAccountIdHex).also { newId = it }
            // If the app ends before the caller saves, the disk doesn't know that this was read either, so it is read again.
            fun keep(next: PersistedBetaBundle) = keepOutcome(alongside(next.withReusedId(gid, newId)), savedLater = true)
            fun show(message: BetaMessage) = keep(
                bundle.withIncomingMessage(gid, message.copy(senderAccount = senderAccountIdHex), open = foregroundThreadConversationId == gid).withChangesMade(gid),
            )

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
                    val notice = timerNotice(messageId, senderLabel, k.seconds, minOf(safeTs, nowMs)).copy(senderAccount = senderAccountIdHex)
                    groupConvo.withTimer(innerEvent) { timed ->
                        val chat = timed.copy(messages = timed.messages + notice)
                        keep(bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { if (it.id == gid) chat else it })))
                    }
                }
                is EventKind.Reaction -> {
                    val target = known.meant(k.targetIdHex, k.targetSender) ?: return
                    keep(bundle.withReaction(gid, target, senderAccountIdHex, k.emoji, hydratedOlderMessages))
                }
                is EventKind.Edit -> keep(bundle.withGroupChange(gid, MessageChange(k.targetIdHex, senderAccountIdHex, atMs = innerEvent.createdAtMs, text = k.body)))
                is EventKind.Delete -> keep(bundle.withGroupChange(gid, MessageChange(k.targetIdHex, senderAccountIdHex, atMs = innerEvent.createdAtMs)))
                is EventKind.VoiceNote -> {
                    val messageId = newId() ?: return
                    val msg = BetaMessage(
                        eventIdHex = messageId,
                        fromMe = false,
                        senderName = senderLabel,
                        voiceDurationMs = k.durationMs,
                        voiceObjectIdHex = k.objectRef.objectId,
                        voiceKeyHex = k.objectRef.keyHex,
                        voiceSha256Hex = k.objectRef.ciphertextSha256Hex,
                        voiceCaption = k.caption,
                        mediaMirrors = k.objectRef.mirrors,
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
                        isSmallPhoto = k.hasNoPreview(),
                        fileObjectIdHex = k.objectRef.objectId,
                        fileKeyHex = k.objectRef.keyHex,
                        fileSha256Hex = k.objectRef.ciphertextSha256Hex,
                        mediaMirrors = k.objectRef.mirrors,
                        createdAtMs = safeTs,
                        timeLabel = formatTime(safeTs),
                        expiresAtMs = expiresAt,
                    )
                    show(msg)
                }
                is EventKind.CallOffer -> {
                    if (syncEvent.action == "call_join") {
                        if (innerEvent.isCurrentCall(nowMs)) memberJoinedCall(gid, senderAccountIdHex, k)
                        return
                    }
                    val messageId = newId() ?: return
                    val notice = missedCallNotice(messageId, video = false, atMs = safeTs).copy(senderName = senderLabel, senderAccount = senderAccountIdHex)
                    val before = dealtWith(k.callIdHex)
                    // Nobody could answer in a group that is read-only here.
                    val open = !group.ownerLostReadOnly && gid !in bundle.archivedGroups() &&
                        (group.ownerAccountIdHex == meAcct || !bundle.isOwnerLost(group.ownerAccountIdHex, ::isConversationFenced))
                    // Group calls are strictly AUDIO ONLY (ignore any video=true flag)!
                    val incoming = if (before != null || !open || !innerEvent.isCurrentCall(nowMs)) null else {
                        synchronized(callSm) {
                            callSm.onIncomingOffer(
                                callIdHex = k.callIdHex,
                                conversationId = gid,
                                peerName = group.title,
                                video = false,
                                peerRequestsRelayOnly = k.relayOnly,
                                localHideIp = bundle.appState.callsHideIp,
                                sdp = k.sdp,
                                isGroupCall = true,
                                groupParticipants = group.memberDisplayNames.values.toList(),
                                callerAccountIdHex = senderAccountIdHex,
                            )?.also { _activeCall.value = it }
                        }
                    }
                    // Otherwise too late, or on another call.
                    if (incoming == null && before != true) return if (isTurnedAway(senderAccountIdHex, safeTs)) keep(bundle) else show(notice)
                    ifRinging(RingingCall(k.callIdHex, gid, notice))?.let { commitBundle(alongside(settled(bundle).copy(ringing = it))) }
                }
                is EventKind.CallAnswer -> memberAnsweredCall(senderAccountIdHex, k)
                is EventKind.CallIce -> {
                    webRtcEngine.addRemoteIceCandidate(
                        callIdHex = k.callIdHex,
                        peerKey = senderAccountIdHex,
                        sdpMid = k.sdpMid,
                        sdpMLineIndex = k.sdpMlineIndex,
                        candidateSdp = k.candidate,
                    )
                }
                is EventKind.CallEnd -> {
                    val call = synchronized(callSm) { callSm.state }
                    if (call.callIdHex != k.callIdHex || call.conversationId != gid || call.phase != CallPhase.INCOMING_RINGING) {
                        groupCallPeerLeft(k.callIdHex, senderAccountIdHex)
                        return
                    }
                    groupCall.left(k.callIdHex, senderAccountIdHex)
                    // It keeps ringing when another member declines.
                    if (senderAccountIdHex == call.callerAccountIdHex) {
                        endCallFromPeer(k)
                        settleRinging()
                    }
                }
                else -> Unit
            }
        }
        else -> Unit
    }
}
