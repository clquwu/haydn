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

internal suspend fun AndroidHaydnBetaController.createSmallGroupInternal(
    title: String,
    memberConversationIds: List<String>,
): Result<String> = serializedTx {
    runCatching {
        val cleanTitle = title.trim().take(64)
        require(cleanTitle.isNotEmpty()) { "Enter a group name." }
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
        commitBundle(
            bundle.copy(
                smallGroups = bundle.smallGroups + (groupIdHex to groupMeta),
                appState = bundle.appState.copy(
                    conversations = listOf(groupConvo) + bundle.appState.conversations,
                    activeConversationId = groupIdHex,
                    realCoppiceEncryptionActive = true,
                    lastSyncLabel = "Group \"$cleanTitle\" created (${allAccounts.size} people)",
                    lastError = null,
                ),
            ),
        )

        // Fan out authenticated GroupSync("create") over each member's verified Coppice PQ 1:1 channel!
        for ((_, dmMeta) in selectedConvos) {
            val ev = HaydnEvent(
                eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                createdAtMs = nowMs,
                kind = EventKind.GroupSync(
                    groupId = groupIdHex,
                    action = "create",
                    title = cleanTitle,
                    ownerAccount = meAcct,
                    memberAccounts = allAccounts,
                    memberNames = memberNamesOrdered,
                ),
            )
            enqueueAndTransmitControlEvent(dmMeta, ev)
        }
        groupIdHex
    }
}

/** Fan out a group text, reaction, voice note, file card, or audio-only call signal over pairwise Coppice PQ channels. */
internal suspend fun AndroidHaydnBetaController.sendGroupInnerEvent(
    groupIdHex: String,
    innerEvent: HaydnEvent,
    action: String = "message",
    targetMemberAccountIds: List<String>? = null,
    localPreviewMessage: ((BetaDeliveryStatus) -> BetaMessage?)? = null,
): Result<Unit> = runCatching {
    val group = bundle.smallGroups[groupIdHex] ?: error("Group not found.")
    require(!group.ownerLostReadOnly) {
        "This group is read-only because the group owner’s device is no longer active."
    }
    val meAcct = bundle.appState.meAccountIdHex
    // Enforce AGENTS.md §2.5: if owner (other than self) has a fenced/revoked channel, fence group read-only!
    if (group.ownerAccountIdHex != meAcct) {
        val ownerDm = bundle.conversationMeta.values.firstOrNull { it.peerAccountIdHex == group.ownerAccountIdHex }
        if (ownerDm != null && isConversationFenced(ownerDm.groupIdHex)) {
            markSmallGroupOwnerLostReadOnly(groupIdHex)
            error("This group is now read-only because the group owner’s account changed.")
        }
    }
    val innerJson = innerEvent.encode().toHexLower()
    require(innerJson.length <= HaydnEvent.MAX_TEXT_BODY_BYTES) { "text body must be shorter in a group" }
    val recipients = (targetMemberAccountIds ?: group.memberAccountIds)
        .filter { it != meAcct }
        .distinct()
    val peerMetas = recipients.mapNotNull { acct -> findActiveDmMetaForAccount(acct) }
    // A message waits for members who are still being connected. A call cannot.
    val waitingFor = if (action == "message") recipients.filter(::isStillConnecting) else emptyList()
    require(peerMetas.isNotEmpty() || waitingFor.isNotEmpty()) { "No active encrypted member chats are reachable for this group." }

    val previewMsg = localPreviewMessage?.invoke(BetaDeliveryStatus.SENDING)
    if (previewMsg != null) {
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(
                    conversations = bundle.appState.conversations.map { c ->
                        if (c.id == groupIdHex) c.copy(messages = c.messages + previewMsg) else c
                    },
                ),
            ),
        )
    }

    keepForLater(waitingFor, WaitingGroupEvent(groupIdHex, innerEvent.eventIdHex, innerJson, innerEvent.expiresAtMs))
    var sentAny = false
    var waiting = waitingFor.isNotEmpty()
    for (dmMeta in peerMetas) {
        val wrapped = HaydnEvent(
            eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
            createdAtMs = PlatformCrypto.nowEpochMillis(),
            // The envelope carries the deadline so each pairwise copy is deleted on time.
            expiresAtMs = innerEvent.expiresAtMs,
            kind = EventKind.GroupSync(
                groupId = groupIdHex,
                action = action,
                payloadJson = innerJson,
            ),
        )
        runCatching {
            ensureConversationAuthorizedForSend(dmMeta.groupIdHex)
            when (enqueueAndTransmitControlEvent(dmMeta, wrapped)) {
                BetaDeliveryStatus.SENT_TO_RELAY -> sentAny = true
                // Already in the outbox, which marks the message as sent once it gets through.
                BetaDeliveryStatus.QUEUED_OFFLINE -> waiting = true
                else -> Unit
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            // Goes out with the next sync that gets through. Phones ignore a message they already have.
            if (action == "message" && !isConversationFenced(dmMeta.groupIdHex)) {
                keepForLater(listOf(dmMeta.peerAccountIdHex), WaitingGroupEvent(groupIdHex, innerEvent.eventIdHex, innerJson, innerEvent.expiresAtMs))
                waiting = true
            }
        }
    }
    if (previewMsg != null) {
        val finalStatus = when {
            sentAny -> BetaDeliveryStatus.SENT_TO_RELAY
            waiting -> BetaDeliveryStatus.QUEUED_OFFLINE
            else -> BetaDeliveryStatus.FAILED
        }
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(
                    conversations = bundle.appState.conversations.map { c ->
                        if (c.id == groupIdHex) {
                            c.copy(
                                messages = c.messages.map { m ->
                                    if (m.eventIdHex == previewMsg.eventIdHex) m.copy(delivery = finalStatus) else m
                                },
                            )
                        } else c
                    },
                ),
            ),
        )
    }
    require(sentAny || waiting) { "Could not deliver group update to any member right now." }
}

internal fun AndroidHaydnBetaController.markSmallGroupOwnerLostReadOnly(groupIdHex: String) {
    val g = bundle.smallGroups[groupIdHex] ?: return
    if (g.ownerLostReadOnly) return
    val note = "Group owner is no longer active. Haydn never silently recreates groups. Start a new group if needed."
    commitBundle(
        bundle.copy(
            smallGroups = bundle.smallGroups + (groupIdHex to g.copy(ownerLostReadOnly = true)),
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.map { c ->
                    if (c.id == groupIdHex) c.copy(isReadOnlyArchive = true, archiveDividerNote = note) else c
                },
            ),
        ),
    )
}

/** Process an authenticated incoming `EventKind.GroupSync` received over a verified 1:1 Coppice PQ channel. */
internal suspend fun AndroidHaydnBetaController.handleIncomingGroupSync(
    senderAccountIdHex: String,
    senderDisplayName: String,
    syncEvent: EventKind.GroupSync,
    createdAtMs: Long,
) {
    val gid = syncEvent.groupId
    val meAcct = bundle.appState.meAccountIdHex
    when (syncEvent.action) {
        "create" -> {
            // Only the authenticated sender may declare themselves owner of a new group!
            val ownerAcct = syncEvent.ownerAccount ?: return
            if (ownerAcct != senderAccountIdHex) return
            if (meAcct !in syncEvent.memberAccounts) return
            if (syncEvent.memberAccounts.size !in 2..8) return
            val title = syncEvent.title?.filterNot(DisplayNamePolicy::isInvisibleControl)?.trim()?.takeIf { it.isNotEmpty() } ?: return
            // The sender picks the ID, so it must never take the place of a chat that is already here.
            if (gid in bundle.smallGroups || gid in bundle.conversationMeta || bundle.appState.conversations.any { it.id == gid }) return
            // Someone met only through another group can't start groups here.
            if (bundle.appState.conversations.none { !it.isGroup && !it.groupOnly && it.peerAccountIdHex == senderAccountIdHex }) return
            // The owner only names the members this phone doesn't know.
            val memberNames = DisplayNamePolicy.distinct(
                syncEvent.memberAccounts.mapIndexed { idx, acct ->
                    if (acct == meAcct) return@mapIndexed bundle.appState.meName.ifBlank { "Me" }
                    bundle.appState.conversations.firstOrNull { !it.isGroup && it.peerAccountIdHex == acct && it.title != NEW_CONTACT }?.title
                        ?: runCatching { DisplayNamePolicy.requireValid(syncEvent.memberNames.getOrNull(idx).orEmpty()) }.getOrDefault("Member")
                },
            )
            val meta = SmallGroupMeta(
                groupIdHex = gid,
                title = title,
                ownerAccountIdHex = ownerAcct,
                memberAccountIds = syncEvent.memberAccounts,
                memberDisplayNames = syncEvent.memberAccounts.zip(memberNames).toMap(),
                createdAtMs = createdAtMs,
            )
            val convo = BetaConversation(
                id = gid,
                coppiceGroupIdHex = gid,
                title = title,
                peerAccountIdHex = "",
                isGroup = true,
                memberNames = memberNames,
                trustStatus = BetaTrustStatus.UNVERIFIED,
                isLocalCoppiceBacked = true,
            )
            commitBundle(
                bundle.copy(
                    smallGroups = bundle.smallGroups + (gid to meta),
                    appState = bundle.appState.copy(
                        conversations = listOf(convo) + bundle.appState.conversations.filterNot { it.id == gid },
                    ),
                ),
            )
            replayEarlyGroupEvents(gid)
        }
        "introduce" -> receiveIntroduction(senderAccountIdHex, syncEvent)
        "message", "call", "call_join" -> {
            val group = bundle.smallGroups[gid]
            if (group == null) {
                if (syncEvent.action == "message") keepEarlyGroupEvent(senderAccountIdHex, senderDisplayName, syncEvent, createdAtMs)
                return
            }
            if (senderAccountIdHex !in group.memberAccountIds) return
            val payloadHex = syncEvent.payloadJson?.takeIf { it.isNotBlank() } ?: return
            val innerEvent = runCatching { HaydnEvent.decode(payloadHex.hexToBytes()) }.getOrNull() ?: return
            val groupConvo = bundle.appState.conversations.firstOrNull { it.id == gid } ?: return
            val senderLabel = group.memberDisplayNames[senderAccountIdHex] ?: senderDisplayName
            val nowMs = PlatformCrypto.nowEpochMillis()
            val safeTs = innerEvent.createdAtMs.takeIf { it in 1L..(nowMs + 300_000L) } ?: nowMs
            val expiresAt = DisappearingMessages.localDeadline(innerEvent, nowMs)
            if (expiresAt != null && expiresAt <= nowMs) return

            when (val k = innerEvent.kind) {
                is EventKind.Text -> {
                    if (groupConvo.messages.any { it.eventIdHex == innerEvent.eventIdHex }) return
                    val replyPrev = k.replyToHex?.let { tid ->
                        groupConvo.messages.firstOrNull { it.eventIdHex == tid }?.text?.take(80)
                    }
                    val msg = BetaMessage(
                        eventIdHex = innerEvent.eventIdHex,
                        fromMe = false,
                        senderName = senderLabel,
                        text = k.body,
                        replyToEventIdHex = k.replyToHex,
                        replyPreviewText = replyPrev,
                        createdAtMs = safeTs,
                        timeLabel = formatTime(safeTs),
                        expiresAtMs = expiresAt,
                    )
                    addIncomingMessage(gid, msg)
                }
                is EventKind.Unknown -> if (innerEvent.important && groupConvo.messages.none { it.eventIdHex == innerEvent.eventIdHex }) {
                    addIncomingMessage(gid, updateNeededNotice(innerEvent.eventIdHex, senderLabel, safeTs))
                }
                is EventKind.DisappearingTimer -> {
                    if (groupConvo.messages.any { it.eventIdHex == innerEvent.eventIdHex }) return
                    val notice = timerNotice(innerEvent.eventIdHex, senderLabel, k.seconds, safeTs)
                    commitBundle(
                        bundle.copy(
                            appState = bundle.appState.copy(
                                conversations = bundle.appState.conversations.map { c ->
                                    if (c.id == gid) c.withIncomingTimer(k.seconds, safeTs, notice) else c
                                },
                            ),
                        ),
                    )
                }
                is EventKind.Reaction -> {
                    val chatMap = bundle.reactionIndex[gid].orEmpty().toMutableMap()
                    val msgMap = chatMap[k.targetIdHex].orEmpty().toMutableMap()
                    // Anyone can react to a message that does not exist.
                    if (chatMap.size > 1_000) chatMap.keys.retainAll(groupConvo.messages.map { it.eventIdHex }.toSet() + k.targetIdHex)
                    if (k.emoji == null) msgMap.remove(senderAccountIdHex) else msgMap[senderAccountIdHex] = k.emoji
                    if (msgMap.isEmpty()) chatMap.remove(k.targetIdHex) else chatMap[k.targetIdHex] = msgMap
                    commitBundle(bundle.copy(reactionIndex = bundle.reactionIndex + (gid to chatMap)))
                }
                is EventKind.VoiceNote -> {
                    if (groupConvo.messages.any { it.eventIdHex == innerEvent.eventIdHex }) return
                    val msg = BetaMessage(
                        eventIdHex = innerEvent.eventIdHex,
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
                    addIncomingMessage(gid, msg)
                }
                is EventKind.FileCard -> {
                    if (groupConvo.messages.any { it.eventIdHex == innerEvent.eventIdHex }) return
                    val msg = BetaMessage(
                        eventIdHex = innerEvent.eventIdHex,
                        fromMe = false,
                        senderName = senderLabel,
                        fileName = sanitizeAttachmentName(k.displayName),
                        fileMimeType = k.mimeType,
                        fileSizeLabel = formatBytes(k.sizeBytes),
                        fileObjectIdHex = k.objectRef.objectId,
                        fileKeyHex = k.objectRef.keyHex,
                        fileSha256Hex = k.objectRef.ciphertextSha256Hex,
                        mediaMirrors = k.objectRef.mirrors,
                        createdAtMs = safeTs,
                        timeLabel = formatTime(safeTs),
                        expiresAtMs = expiresAt,
                    )
                    addIncomingMessage(gid, msg)
                }
                is EventKind.CallOffer -> {
                    if (syncEvent.action == "call_join") {
                        if (kotlin.math.abs(nowMs - innerEvent.createdAtMs) <= 60_000L) memberJoinedCall(gid, senderAccountIdHex, k)
                        return
                    }
                    // Group calls are strictly AUDIO ONLY (ignore any video=true flag)!
                    if (kotlin.math.abs(nowMs - innerEvent.createdAtMs) <= 60_000L) {
                        val incoming = synchronized(callSm) {
                            callSm.onIncomingOffer(
                                callIdHex = k.callIdHex,
                                conversationId = gid,
                                peerName = group.title,
                                video = false,
                                peerRequestsRelayOnly = k.relayOnly,
                                localHideIp = bundle.appState.hideIpFromContacts,
                                sdp = k.sdp,
                                isGroupCall = true,
                                groupParticipants = group.memberDisplayNames.values.toList(),
                                callerAccountIdHex = senderAccountIdHex,
                            )
                        }
                        if (incoming != null) {
                            _activeCall.value = incoming
                            return
                        }
                    }
                    // Too late, or on another call.
                    if (groupConvo.messages.none { it.eventIdHex == innerEvent.eventIdHex }) {
                        addIncomingMessage(gid, missedCallNotice(innerEvent.eventIdHex, video = false, atMs = safeTs))
                    }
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
                        addIncomingMessage(gid, missedCallNotice(innerEvent.eventIdHex, video = false, atMs = safeTs))
                    }
                }
                else -> Unit
            }
        }
        else -> Unit
    }
}
