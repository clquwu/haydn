package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

internal fun AndroidHaydnBetaController.spaceClient(): HttpSpaceClient =
    HttpSpaceClient(
        socks5ProxyAddress = bundle.appState.socks5ProxyAddress,
        statementJsonProvider = { bundle.myLatestStatementJson },
        proofSigner = { method, originAuthority, routeTarget, body ->
            signHttpRequestProof(method, originScopedTarget(originAuthority, routeTarget), body)
        },
        tokensByHub = spaceSessionTokens,
    )

internal suspend fun AndroidHaydnBetaController.setSpaceHubUrlsLocked(urls: List<String>) {
    val cleaned = urls.mapNotNull { canonicalizeOperatorOriginUrl(it) }.distinct()
    require(cleaned.isNotEmpty()) { "Enter at least one valid Space hub address." }
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(spaceHubUrls = cleaned),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.createSpaceLocked(
    name: String,
    description: String,
): BetaSpace {
    val app = bundle.appState
    require(app.isOnboarded && app.meAccountIdHex.isNotBlank()) { "Finish setting up your account first." }
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(app.spaceHubUrls, emptyList())
    require(hubs.isNotEmpty()) { "Configure at least one Space hub first." }
    val (usedHub, manifest) = spaceClient().createSpace(
        hubs = hubs,
        accountIdHex = app.meAccountIdHex,
        name = name.trim(),
        description = description.trim(),
        founderDisplayName = app.meName.ifBlank { "Member" },
    )
    val defaultChannel = manifest.channels.firstOrNull { it.hostedText }?.channelId ?: "general"
    val space = BetaSpace(
        manifest = manifest,
        activeHubUrl = usedHub,
        activeChannelId = defaultChannel,
        membershipVerified = true,
    )
    val updated = app.spaces.filterNot { it.id == space.id } + space
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = updated,
                activeSpaceId = space.id,
                activeSpaceChannelId = defaultChannel,
            ),
        ),
    )
    parkBackgroundSpaceHubsBestEffort(usedHub, updated, app.meAccountIdHex)
    return space
}

internal suspend fun AndroidHaydnBetaController.joinSpaceLocked(
    spaceId: String,
    inviteCode: String,
    hubUrl: String?,
): BetaSpace {
    val app = bundle.appState
    require(app.isOnboarded && app.meAccountIdHex.isNotBlank()) { "Finish setting up your account first." }
    val requestedSpaceId = spaceId.trim()
    // Audit M-01: when an explicit invite hub URL is supplied, NEVER leak the invite code to unrelated fallback hubs!
    val explicitHub = hubUrl?.trim()?.takeIf { it.isNotEmpty() }
    val hubs = if (explicitHub != null) {
        SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(explicitHub), emptyList())
    } else {
        SpaceHubFailoverPolicy.orderedCandidateHubs(emptyList(), app.spaceHubUrls)
    }
    require(hubs.isNotEmpty()) { "Configure at least one valid Space hub first." }
    val (usedHub, manifest, proof) = spaceClient().joinSpace(
        hubs = hubs,
        accountIdHex = app.meAccountIdHex,
        spaceId = requestedSpaceId,
        inviteCode = inviteCode.trim(),
        displayName = app.meName.ifBlank { "Member" },
    )
    // Audit H-06: bind EVERY field of the Merkle membership proof to the requested Space, manifest root, and our account!
    require(
        manifest.spaceId == requestedSpaceId &&
            proof.spaceId == manifest.spaceId &&
            proof.membershipRootHex.equals(manifest.membershipRootHex, ignoreCase = true) &&
            proof.member.accountIdHex.equals(app.meAccountIdHex, ignoreCase = true) &&
            !proof.member.banned &&
            SpaceMerkleVerifier.verify(proof),
    ) {
        "Space hub returned an invalid membership proof."
    }
    val existing = app.spaces.firstOrNull { it.id == manifest.spaceId }
    val defaultChannel = existing?.activeChannelId?.takeIf { cid ->
        manifest.channels.any { it.channelId == cid }
    } ?: manifest.channels.firstOrNull { it.hostedText }?.channelId ?: "general"
    val (_, initialMessages) = runCatching {
        spaceClient().fetchEvents(listOf(usedHub), app.meAccountIdHex, manifest.spaceId, defaultChannel, 0L, 50)
    }.getOrDefault(usedHub to emptyList())
    val maxSeq = initialMessages.maxOfOrNull { it.seq } ?: (existing?.seenSeqByChannel?.get(defaultChannel) ?: 0L)
    val mergedDefault = (initialMessages + existing?.messagesByChannel?.get(defaultChannel).orEmpty())
        .distinctBy { it.eventId }
        .distinctBy { it.seq }
        .sortedBy { it.seq }
        .takeLast(200)
    // Audit M03: preserve existing local vault links & channel caches when re-joining an already-joined Space.
    val space = (existing ?: BetaSpace(manifest = manifest)).copy(
        manifest = manifest,
        activeHubUrl = usedHub,
        activeChannelId = defaultChannel,
        messagesByChannel = existing?.messagesByChannel.orEmpty() + (defaultChannel to mergedDefault),
        seenSeqByChannel = existing?.seenSeqByChannel.orEmpty() + (defaultChannel to maxSeq),
        membershipVerified = true,
    )
    val updated = app.spaces.filterNot { it.id == space.id } + space
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = updated,
                activeSpaceId = space.id,
                activeSpaceChannelId = defaultChannel,
            ),
        ),
    )
    parkBackgroundSpaceHubsBestEffort(usedHub, updated, app.meAccountIdHex)
    return space
}

internal suspend fun AndroidHaydnBetaController.selectSpaceChannelLocked(
    spaceId: String,
    channelId: String,
) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId }
        ?: error("Space not found.")
    require(target.supportsHostedText(channelId))
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    val existing = target.messagesByChannel[channelId].orEmpty()
    var cursorSeq = target.seenSeqByChannel[channelId] ?: 0L
    // Audit H11: also request events whose overlays (edit/delete/pin/reaction) changed while offline!
    val sinceMutatedMs = existing.maxOfOrNull { it.editedAtMs ?: it.createdAtMs } ?: 0L
    val client = spaceClient()
    val fetched = mutableListOf<SpaceMessageInfo>()
    var usedHub = target.activeHubUrl.ifBlank { hubs.firstOrNull().orEmpty() }
    // Audit H10: paginate until caught up (bounded to 20 pages / 1000 events) so offline bursts never drop!
    for (page in 0 until 20) {
        val (h, batch) = client.fetchEvents(
            hubs = hubs,
            accountIdHex = app.meAccountIdHex,
            spaceId = spaceId,
            channelId = channelId,
            afterSeq = cursorSeq,
            limit = 50,
            sinceMutatedMs = if (page == 0) sinceMutatedMs else 0L,
        )
        usedHub = h
        if (batch.isEmpty()) break
        fetched.addAll(batch)
        val batchMax = batch.maxOf { it.seq }
        if (batchMax <= cursorSeq || batch.size < 50) {
            if (batchMax > cursorSeq) cursorSeq = batchMax
            break
        }
        cursorSeq = batchMax
    }
    // Audit M-02: put freshly fetched events FIRST so edited/deleted/pinned/reacted server versions overwrite stale cache!
    val merged = (fetched + existing)
        .distinctBy { it.eventId }
        .distinctBy { it.seq }
        .sortedBy { it.seq }
        .takeLast(200)
    val maxSeq = maxOf(cursorSeq, merged.maxOfOrNull { it.seq } ?: 0L)
    val updatedChannels = target.manifest.channels.map { ch ->
        if (ch.channelId == channelId) ch.copy(unreadCount = 0, lastSeq = maxSeq) else ch
    }
    val updatedSpace = target.copy(
        manifest = target.manifest.copy(channels = updatedChannels),
        activeHubUrl = usedHub,
        activeChannelId = channelId,
        messagesByChannel = target.messagesByChannel + (channelId to merged),
        seenSeqByChannel = target.seenSeqByChannel + (channelId to maxSeq),
    )
    val updatedSpaces = app.spaces.map { if (it.id == spaceId) updatedSpace else it }
    if (app.activeSpaceId == spaceId && app.activeSpaceChannelId == channelId && target == updatedSpace) return
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = updatedSpaces,
                activeSpaceId = spaceId,
                activeSpaceChannelId = channelId,
            ),
        ),
    )
    if (app.activeSpaceId != spaceId || target.activeHubUrl != usedHub) {
        parkBackgroundSpaceHubsBestEffort(usedHub, updatedSpaces, app.meAccountIdHex)
    }
}

internal suspend fun AndroidHaydnBetaController.sendSpaceMessageLocked(
    spaceId: String,
    channelId: String,
    body: String,
    replyToEventId: String? = null,
): SpaceMessageInfo {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val chDef = target.manifest.channels.firstOrNull { it.channelId == channelId }
        ?: error("Channel not found.")
    require(target.supportsHostedText(channelId)) { "Hosted text messaging is not enabled on this channel." }
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    val (usedHub, committed) = spaceClient().postMessage(
        hubs = hubs,
        accountIdHex = app.meAccountIdHex,
        spaceId = spaceId,
        channelId = channelId,
        bodyText = body.trim(),
        privacyTier = chDef.privacyTier,
        replyToEventId = replyToEventId,
    )
    val existing = target.messagesByChannel[channelId].orEmpty()
    val merged = (existing + committed).distinctBy { it.seq }.sortedBy { it.seq }.takeLast(200)
    val updatedChannels = target.manifest.channels.map { ch ->
        if (ch.channelId == channelId) {
            ch.copy(unreadCount = 0, lastSeq = committed.seq, lastPreview = committed.body.take(80))
        } else ch
    }
    val updatedSpace = target.copy(
        manifest = target.manifest.copy(channels = updatedChannels),
        activeHubUrl = usedHub,
        messagesByChannel = target.messagesByChannel + (channelId to merged),
        seenSeqByChannel = target.seenSeqByChannel + (channelId to target.cursorAfterSend(channelId, committed.seq)),
    )
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) updatedSpace else it },
            ),
        ),
    )
    return committed
}

internal suspend fun AndroidHaydnBetaController.createSpaceChannelLocked(
    spaceId: String,
    channelId: String,
    name: String,
    topic: String,
    kind: SpaceChannelKind,
    privacyTier: SpaceChannelPrivacyTier,
): SpaceManifestInfo {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    val (usedHub, manifest) = spaceClient().createChannel(
        hubs = hubs,
        accountIdHex = app.meAccountIdHex,
        spaceId = spaceId,
        channelId = channelId.trim().lowercase(),
        name = name.trim(),
        topic = topic.trim(),
        kind = kind,
        privacyTier = privacyTier,
    )
    val updatedSpace = target.copy(manifest = manifest, activeHubUrl = usedHub)
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) updatedSpace else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.searchSpaceChannelLocked(
    spaceId: String,
    channelId: String,
    query: String,
): List<SpaceMessageInfo> {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: return emptyList()
    if (query.trim().length < 2) return emptyList()
    require(target.supportsHostedText(channelId))
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    return spaceClient().searchChannel(hubs, app.meAccountIdHex, spaceId, channelId, query).second
}

internal suspend fun AndroidHaydnBetaController.refreshSpacesAndDigestsLocked() {
    val app = bundle.appState
    if (!app.isOnboarded || app.meAccountIdHex.isBlank() || app.spaces.isEmpty()) return
    val byHub = app.spaces.groupBy { it.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() } }
    val client = spaceClient()
    val updated = mutableMapOf<String, BetaSpace>()
    for ((hub, hubSpaces) in byHub) {
        if (hub.isBlank()) continue
        val manifests = runCatching { client.listSpaces(listOf(hub), app.meAccountIdHex).second }
            .getOrDefault(emptyList()).associateBy { it.spaceId }
        val refreshed = hubSpaces.map { sp ->
            val next = manifests[sp.id]
            if (next != null && next.manifestRevision > sp.manifest.manifestRevision) sp.copy(manifest = next) else sp
        }
        val cursors = refreshed.flatMap { sp ->
            sp.manifest.channels.filter { it.hostedText }.map { ch ->
                Triple(sp.id, ch.channelId, sp.seenSeqByChannel[ch.channelId] ?: 0L)
            }
        }
        val digests = cursors.chunked(200).flatMap { page ->
            runCatching { client.fetchDigests(hub, app.meAccountIdHex, page) }.getOrDefault(emptyList())
        }.associateBy { it.spaceId to it.channelId }
        for (sp in refreshed) {
            val channels = sp.manifest.channels.map { ch ->
                val d = digests[sp.id to ch.channelId] ?: return@map ch
                ch.copy(
                    unreadCount = d.unreadCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    lastSeq = d.latestSeq,
                    lastPreview = d.latestPreview.ifEmpty { ch.lastPreview },
                )
            }
            updated[sp.id] = sp.copy(manifest = sp.manifest.copy(channels = channels))
        }
    }
    val updatedSpaces = app.spaces.map { updated[it.id] ?: it }
    if (updatedSpaces == app.spaces) return
    commitBundle(bundle.copy(appState = app.copy(spaces = updatedSpaces)))
}

internal suspend fun AndroidHaydnBetaController.banSpaceMemberLocked(
    spaceId: String,
    targetAccountIdHex: String,
) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    val (usedHub, manifest) = spaceClient().banMember(hubs, app.meAccountIdHex, spaceId, targetAccountIdHex)
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.rotateSpaceInviteCodeLocked(
    spaceId: String,
): SpaceManifestInfo {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    val (usedHub, manifest) = spaceClient().rotateInviteCode(hubs, app.meAccountIdHex, spaceId)
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.mergeIncomingSpaceEventLocked(
    spaceId: String,
    channelId: String,
    event: SpaceMessageInfo,
) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: return
    val existing = target.messagesByChannel[channelId].orEmpty()
    // Replace existing eventId so live edits, deletions, pins, and reactions update immediately!
    val merged = (existing.filterNot { it.eventId == event.eventId } + event)
        .distinctBy { it.seq }
        .sortedBy { it.seq }
        .takeLast(200)
    val nextSeen = target.cursorAfterSend(channelId, event.seq)
    val updatedChannels = target.manifest.channels.map { ch ->
        if (ch.channelId == channelId) {
            ch.copy(
                unreadCount = 0,
                lastSeq = maxOf(ch.lastSeq, event.seq),
                lastPreview = when {
                    ch.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT -> "Encrypted message"
                    event.deleted -> "Message deleted"
                    else -> event.body.take(80)
                },
            )
        } else ch
    }
    val updatedSpace = target.copy(
        manifest = target.manifest.copy(channels = updatedChannels),
        messagesByChannel = target.messagesByChannel + (channelId to merged),
        seenSeqByChannel = target.seenSeqByChannel + (channelId to nextSeen),
    )
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) updatedSpace else it },
            ),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.applySpaceVoiceSnapshotLocked(snap: SpaceVoiceSnapshot) {
    val app = bundle.appState
    if (app.spaces.none { it.id == snap.spaceId }) return
    val updatedSpaces = app.spaces.map { sp ->
        if (sp.id == snap.spaceId) sp.copy(voiceParticipantsByChannel = snap.channels) else sp
    }
    commitBundle(bundle.copy(appState = app.copy(spaces = updatedSpaces)))
}

internal suspend fun AndroidHaydnBetaController.streamForegroundSpaceChannelLoop(
    spaceId: String,
    channelId: String,
) {
    var backoffMs = 1_000L
    while (true) {
        try {
            val (hub, token, socks5) = serializedTx {
                val app = bundle.appState
                val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found")
                val usedHub = target.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() }
                require(usedHub.isNotBlank()) { "No Space hub configured" }
                val tok = spaceClient().obtainSessionToken(usedHub, app.meAccountIdHex)
                Triple(usedHub, tok, app.socks5ProxyAddress)
            }
            backoffMs = 1_000L
            // Audit H10 & H-10: subscribe BEFORE HTTP catch-up (zero gap window!), trigger catch-up on
            // `resync_required` lag notices, and evict cached token immediately if WS auth is rejected!
            SpaceWebSocketClient(socks5ProxyAddress = socks5).streamSession(
                hubUrl = hub,
                sessionToken = token,
                spaceId = spaceId,
                channelId = channelId,
                onConnected = {
                    runCatching {
                        serializedTx { selectSpaceChannelLocked(spaceId, channelId) }
                    }
                },
                onAuthRejected = {
                    spaceClient().evictSessionToken(hub)
                },
                onResyncRequired = {
                    runCatching {
                        serializedTx { selectSpaceChannelLocked(spaceId, channelId) }
                    }
                },
                onEvent = { incoming ->
                    serializedTx {
                        mergeIncomingSpaceEventLocked(spaceId, channelId, incoming)
                    }
                },
                onVoiceState = { snap ->
                    serializedTx {
                        applySpaceVoiceSnapshotLocked(snap)
                    }
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Reconnect with bounded exponential backoff if hub restarts or network drops.
        }
        delay(backoffMs)
        backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
    }
}

private fun AndroidHaydnBetaController.candidateHubsFor(spaceId: String): Pair<BetaSpace, List<String>> {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.manifest.activeHubs,
        fallbackHubs = app.spaceHubUrls,
    )
    return target to hubs
}

internal suspend fun AndroidHaydnBetaController.loadOlderSpaceMessagesLocked(
    spaceId: String,
    channelId: String,
    beforeSeq: Long,
    limit: Int,
): Int {
    val (target, hubs) = candidateHubsFor(spaceId)
    val (usedHub, older) = spaceClient().fetchEventsBefore(
        hubs, bundle.appState.meAccountIdHex, spaceId, channelId, beforeSeq, limit,
    )
    if (older.isEmpty()) return 0
    val existing = target.messagesByChannel[channelId].orEmpty()
    val merged = (older + existing).distinctBy { it.seq }.sortedBy { it.seq }.takeLast(400)
    val updatedSpace = target.copy(
        activeHubUrl = usedHub,
        messagesByChannel = target.messagesByChannel + (channelId to merged),
    )
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) updatedSpace else it },
            ),
        ),
    )
    return older.size
}

internal suspend fun AndroidHaydnBetaController.editSpaceMessageLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
    newBody: String,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, updated) = spaceClient().editMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId, newBody)
    mergeIncomingSpaceEventLocked(spaceId, channelId, updated)
    return updated
}

internal suspend fun AndroidHaydnBetaController.deleteSpaceMessageLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, updated) = spaceClient().deleteMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId)
    mergeIncomingSpaceEventLocked(spaceId, channelId, updated)
    return updated
}

internal suspend fun AndroidHaydnBetaController.toggleSpaceMessagePinLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
    pinned: Boolean,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, updated) = spaceClient().pinMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId, pinned)
    mergeIncomingSpaceEventLocked(spaceId, channelId, updated)
    return updated
}

internal suspend fun AndroidHaydnBetaController.fetchSpacePinnedMessagesLocked(
    spaceId: String,
    channelId: String,
): List<SpaceMessageInfo> {
    val (_, hubs) = candidateHubsFor(spaceId)
    return spaceClient().fetchPinnedMessages(hubs, bundle.appState.meAccountIdHex, spaceId, channelId).second
}

internal suspend fun AndroidHaydnBetaController.toggleSpaceMessageReactionLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
    emoji: String,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, updated) = spaceClient().reactMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId, emoji)
    mergeIncomingSpaceEventLocked(spaceId, channelId, updated)
    return updated
}

internal suspend fun AndroidHaydnBetaController.updateSpaceChannelLocked(
    spaceId: String,
    channelId: String,
    name: String?,
    topic: String?,
    slowModeSecs: Int?,
): SpaceManifestInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().updateChannel(
        hubs, bundle.appState.meAccountIdHex, spaceId, channelId, name, topic, slowModeSecs,
    )
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.deleteSpaceChannelLocked(
    spaceId: String,
    channelId: String,
): SpaceManifestInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().deleteChannel(hubs, bundle.appState.meAccountIdHex, spaceId, channelId)
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { sp ->
                    if (sp.id == spaceId) {
                        // Audit H09: clear ALL per-channel client caches on delete so a recreated channel starts clean!
                        sp.copy(
                            manifest = manifest,
                            activeHubUrl = usedHub,
                            activeChannelId = if (sp.activeChannelId == channelId) "general" else sp.activeChannelId,
                            messagesByChannel = sp.messagesByChannel - channelId,
                            seenSeqByChannel = sp.seenSeqByChannel - channelId,
                            voiceParticipantsByChannel = sp.voiceParticipantsByChannel - channelId,
                            vaultConversationIdByChannel = sp.vaultConversationIdByChannel - channelId,
                        )
                    } else sp
                },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.upsertSpaceRoleLocked(
    spaceId: String,
    role: SpaceRoleInfo,
): SpaceManifestInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().upsertRole(hubs, bundle.appState.meAccountIdHex, spaceId, role)
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.assignSpaceMemberRolesLocked(
    spaceId: String,
    targetAccountIdHex: String,
    roleIds: List<String>,
): SpaceManifestInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().assignMemberRoles(
        hubs, bundle.appState.meAccountIdHex, spaceId, targetAccountIdHex, roleIds,
    )
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.kickSpaceMemberLocked(
    spaceId: String,
    targetAccountIdHex: String,
) {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().kickMember(hubs, bundle.appState.meAccountIdHex, spaceId, targetAccountIdHex)
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.unbanSpaceMemberLocked(
    spaceId: String,
    targetAccountIdHex: String,
) {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().unbanMember(hubs, bundle.appState.meAccountIdHex, spaceId, targetAccountIdHex)
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.leaveSpaceLocked(spaceId: String) {
    val (_, hubs) = candidateHubsFor(spaceId)
    spaceClient().leaveSpace(hubs, bundle.appState.meAccountIdHex, spaceId)
    val remaining = bundle.appState.spaces.filterNot { it.id == spaceId }
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = remaining,
                activeSpaceId = if (bundle.appState.activeSpaceId == spaceId) remaining.firstOrNull()?.id else bundle.appState.activeSpaceId,
            ),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.transferSpaceOwnerLocked(
    spaceId: String,
    newOwnerAccountHex: String,
): SpaceManifestInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().transferOwner(hubs, bundle.appState.meAccountIdHex, spaceId, newOwnerAccountHex)
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest, activeHubUrl = usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.refreshSpaceVoiceLocked(spaceId: String): SpaceVoiceSnapshot {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, snap) = spaceClient().fetchVoiceSnapshot(hubs, bundle.appState.meAccountIdHex, spaceId)
    applySpaceVoiceSnapshotLocked(snap)
    return snap
}

/**
 * Phase 3: Activate a `PrivateVault` channel by linking a genuine `coppice-client` post-quantum
 * end-to-end encrypted group (`createSmallGroup`) so zero plaintext ever leaves the device.
 */
internal suspend fun AndroidHaydnBetaController.activateSpacePrivateVaultFlow(
    spaceId: String,
    channelId: String,
    memberConversationIds: List<String>,
): String = spaceVaultMutex.withLock {
    val (existing, vaultTitle) = serializedTx {
        val app = bundle.appState
        val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
        val ch = target.manifest.channels.firstOrNull {
            it.channelId == channelId && it.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT
        } ?: error("Private vault channel not found.")
        val linked = target.vaultConversationIdByChannel[channelId]?.takeIf { cid ->
            app.conversations.any { it.id == cid && it.isLocalCoppiceBacked }
        }
        linked to "${target.name} · #${ch.name}"
    }
    if (existing != null) return existing
    require(memberConversationIds.isNotEmpty()) {
        "Select at least one verified contact to open this encrypted private vault."
    }
    val groupId = createSmallGroup(vaultTitle, memberConversationIds).getOrThrow()
    serializedTx {
        val latestApp = bundle.appState
        val updatedSpaces = latestApp.spaces.map { sp ->
            if (sp.id == spaceId) {
                sp.copy(vaultConversationIdByChannel = sp.vaultConversationIdByChannel + (channelId to groupId))
            } else sp
        }
        commitBundle(bundle.copy(appState = latestApp.copy(spaces = updatedSpaces)))
    }
    return groupId
}

/**
 * Phase 5: Replicate the Space manifest, Merkle roster, and channel logs from the active primary hub
 * to all standby backup hubs listed in `manifest.activeHubs` / `spaceHubUrls`.
 */
internal suspend fun AndroidHaydnBetaController.replicateSpaceToBackupHubsLocked(spaceId: String): Int {
    val target = bundle.appState.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    // Audit H-K3: restrict replication strictly to hubs explicitly listed in `manifest.activeHubs`
    // so invite codes, membership rosters, and history are NEVER leaked to unrelated global hubs!
    val manifestHubs = SpaceHubFailoverPolicy.orderedCandidateHubs(target.manifest.activeHubs, emptyList())
    val primary = target.activeHubUrl.ifBlank { manifestHubs.firstOrNull().orEmpty() }
    require(primary.isNotBlank()) { "No primary Space hub configured." }
    val backups = manifestHubs.filterNot { it == primary }
    if (backups.isEmpty()) return 0
    val client = spaceClient()
    val snapJson = client.exportReplicationSnapshot(primary, bundle.appState.meAccountIdHex, spaceId)
    var synced = 0
    for (b in backups) {
        if (runCatching { client.applyReplicationSnapshot(b, bundle.appState.meAccountIdHex, spaceId, snapJson) }.isSuccess) {
            synced++
        }
    }
    return synced
}

internal suspend fun AndroidHaydnBetaController.setSpaceVoiceRoleLocked(
    spaceId: String,
    channelId: String,
    targetAccountIdHex: String,
    role: VoiceStageRole,
) {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, snap) = spaceClient().setStageRole(
        hubs, bundle.appState.meAccountIdHex, spaceId, channelId, targetAccountIdHex, role,
    )
    applySpaceVoiceSnapshotLocked(snap)
}

internal suspend fun AndroidHaydnBetaController.modMuteSpaceVoiceLocked(
    spaceId: String,
    channelId: String,
    targetAccountIdHex: String,
    muted: Boolean,
) {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (_, snap) = spaceClient().modMuteStage(
        hubs, bundle.appState.meAccountIdHex, spaceId, channelId, targetAccountIdHex, muted,
    )
    applySpaceVoiceSnapshotLocked(snap)
}

/** Phase 7: Fetch and cryptographically verify a Space's Quilibrium L1 manifest anchor status. */
internal suspend fun AndroidHaydnBetaController.refreshSpaceAnchorLocked(spaceId: String): SpaceAnchorStatusInfo {
    val (target, hubs) = candidateHubsFor(spaceId)
    val (usedHub, status) = spaceClient().fetchSpaceAnchor(hubs, bundle.appState.meAccountIdHex, spaceId)
    val verifiedAnchor = status.anchor?.takeIf { SpaceManifestVerifier.verifyAnchor(it, target.manifest) }
    val updatedSpace = target.copy(
        activeHubUrl = usedHub,
        latestAnchor = verifiedAnchor ?: target.latestAnchor?.takeIf {
            SpaceManifestVerifier.verifyAnchor(it, target.manifest)
        },
    )
    if (updatedSpace != target) {
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(
                    spaces = bundle.appState.spaces.map { if (it.id == spaceId) updatedSpace else it },
                ),
            ),
        )
    }
    return status.copy(
        matchesCurrentManifest = verifiedAnchor != null && status.matchesCurrentManifest,
        anchor = verifiedAnchor,
    )
}

/** Phase 7: Publish a Falcon-signed Quilibrium L1 manifest anchor checkpoint (admin only). */
internal suspend fun AndroidHaydnBetaController.publishSpaceManifestAnchorLocked(spaceId: String): SpaceManifestAnchorInfo {
    val (target, hubs) = candidateHubsFor(spaceId)
    val (usedHub, anchor) = spaceClient().publishSpaceAnchor(hubs, bundle.appState.meAccountIdHex, target.manifest)
    require(SpaceManifestVerifier.verifyAnchor(anchor, target.manifest)) {
        "Space hub returned an invalid manifest anchor."
    }
    val updatedSpace = target.copy(activeHubUrl = usedHub, latestAnchor = anchor)
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) updatedSpace else it },
            ),
        ),
    )
    return anchor
}

private suspend fun AndroidHaydnBetaController.parkBackgroundSpaceHubsBestEffort(
    activeHub: String,
    spaces: List<BetaSpace>,
    accountIdHex: String,
) {
    val plan = SpaceHubFailoverPolicy.planSelectiveHibernation(
        activeSpaceHub = activeHub,
        allJoinedSpaceHubs = spaces.map { it.activeHubUrl },
    )
    val client = spaceClient()
    for (parkedHub in plan.parkedHubs) {
        client.parkHubSession(parkedHub, accountIdHex)
    }
}
