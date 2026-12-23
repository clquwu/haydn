package chat.haydn.shared

import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

internal fun AndroidHaydnBetaController.spaceClient(): HttpSpaceClient =
    HttpSpaceClient(
        socks5ProxyAddress = bundle.appState.socks5ProxyAddress,
        statementJsonProvider = { bundle.myLatestStatementJson },
        proofSigner = { method, originAuthority, routeTarget, body ->
            signHttpRequestProof(method, originScopedTarget(originAuthority, routeTarget), body)
        },
        tokensByHub = spaceSessionTokens,
        outages = spaceHubUpkeep.outages,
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
        founderDisplayName = app.nameInSpaces,
        known = app.spaces.map { it.id }.toSet(),
    )
    require(app.spaces.none { it.id == manifest.spaceId }) { "The server returned a Space you already have." }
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
    // A link must not move a Space this phone is already in to another server.
    val held = app.spaces.firstOrNull { it.id == requestedSpaceId }
    val hubs = if (held != null) {
        val own = SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(held.activeHubUrl) + held.hubs, emptyList())
        val asked = explicitHub?.let { canonicalizeOperatorOriginUrl(it) }
        require(explicitHub == null || asked in own) { "You’re already in this Space. Leave it before joining it on another server." }
        if (asked == null) own else listOf(asked)
    } else if (explicitHub != null) {
        SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(explicitHub), emptyList())
    } else {
        SpaceHubFailoverPolicy.orderedCandidateHubs(emptyList(), app.spaceHubUrls)
    }
    require(hubs.isNotEmpty()) { "Configure at least one valid Space hub first." }
    val (usedHub, manifest, proof) = try {
        spaceClient().joinSpace(
            hubs = hubs,
            accountIdHex = app.meAccountIdHex,
            spaceId = requestedSpaceId,
            inviteCode = inviteCode.trim(),
            displayName = app.nameInSpaces,
        )
    } catch (e: SpaceHttpStatusException) {
        throw when (e.statusCode) {
            410 -> NotDoneException(HaydnErrorCopy.SPACE_DELETED)
            421 -> NotDoneException(HaydnErrorCopy.SPACE_MOVED)
            else -> e
        }
    }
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
    val initial = runCatching {
        spaceClient().fetchEventsBefore(listOf(usedHub), app.meAccountIdHex, manifest.spaceId, defaultChannel, Long.MAX_VALUE).second
    }.getOrNull()
    // Audit M03: preserve existing local vault links & channel caches when re-joining an already-joined Space.
    val space = (existing ?: BetaSpace(manifest = manifest)).onHub(usedHub).copy(
        manifest = manifest,
        activeChannelId = defaultChannel,
        membershipVerified = true,
    ).let { if (initial == null) it else it.withNewest(defaultChannel, initial) }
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

/** What a hub said about a channel, and the Space as it was when it was asked. */
private class LoadedChannel(val asked: BetaSpace, val hub: String, val newest: SpaceEventsPage?, val catchUp: SpaceCatchUp)

/** Asks the hub without keeping messages and calls waiting for a slow one. */
internal suspend fun AndroidHaydnBetaController.loadSpaceChannel(spaceId: String, channelId: String) {
    fun changed(a: BetaSpace, b: BetaSpace) = a.activeHubUrl != b.activeHubUrl || a.hubs != b.hubs ||
        a.messagesByChannel[channelId] != b.messagesByChannel[channelId] ||
        a.seenSeqByChannel[channelId] != b.seenSeqByChannel[channelId] ||
        a.seenChangeByChannel[channelId] != b.seenChangeByChannel[channelId]
    repeat(3) {
        val loaded = askForChannel(serializedTx { bundle.appState }, spaceId, channelId)
        val done = serializedTx {
            val now = bundle.appState.spaces.firstOrNull { it.id == spaceId }
            when {
                // Left, or the user has gone to another channel.
                now == null || spaceHubUpkeep.opening.let { it != null && it != spaceId to channelId } -> true
                changed(loaded.asked, now) -> false
                else -> {
                    showChannelLocked(loaded, spaceId, channelId)
                    true
                }
            }
        }
        if (done) return
    }
    // The channel is so busy that something changes each time.
    serializedTx { selectSpaceChannelLocked(spaceId, channelId) }
}

internal suspend fun AndroidHaydnBetaController.selectSpaceChannelLocked(spaceId: String, channelId: String) =
    showChannelLocked(askForChannel(bundle.appState, spaceId, channelId), spaceId, channelId)

private suspend fun AndroidHaydnBetaController.askForChannel(app: HaydnAppState, spaceId: String, channelId: String): LoadedChannel {
    val target = app.spaces.firstOrNull { it.id == spaceId }
        ?: error("Space not found.")
    require(target.supportsHostedText(channelId))
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    val client = spaceClient()
    val held = target.messagesByChannel[channelId].orEmpty()
    val heldSeq = target.seenSeqByChannel[channelId] ?: 0L
    val catchUp = SpaceCatchUp(held, heldSeq, target.seenChangeByChannel[channelId])
    val changedSinceMs = held.maxOfOrNull { it.editedAtMs ?: it.createdAtMs } ?: 0L
    // Before the newest message counts as reading the latest page.
    suspend fun latest(from: List<String>) =
        client.fetchEventsBefore(from, app.meAccountIdHex, spaceId, channelId, Long.MAX_VALUE)
    var usedHub = ""
    var newest: SpaceEventsPage? = null
    if (held.isEmpty()) latest(hubs).let { (hub, page) -> usedHub = hub; newest = page }
    while (newest == null && !catchUp.isDone) {
        // Each hub numbers messages itself, so all pages have to come from the same one.
        val from = if (usedHub.isEmpty()) hubs else listOf(usedHub)
        val (hub, page) = client.fetchEvents(from, app.meAccountIdHex, spaceId, channelId, catchUp.after, catchUp.change, changedSinceMs)
        usedHub = hub
        val moved = target.activeHubUrl.isNotBlank() && hub != target.activeHubUrl
        if (moved || !catchUp.add(page)) newest = latest(listOf(hub)).second
    }
    return LoadedChannel(target, usedHub, newest, catchUp)
}

private suspend fun AndroidHaydnBetaController.showChannelLocked(loaded: LoadedChannel, spaceId: String, channelId: String) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val held = target.messagesByChannel[channelId].orEmpty()
    val usedHub = loaded.hub
    val catchUp = loaded.catchUp
    val wasOpen = app.activeSpaceId == spaceId && app.activeSpaceChannelId == channelId
    val here = target.onHub(usedHub)
    val page = loaded.newest
    val updatedSpace = when (page) {
        // Somebody may have scrolled up in it.
        null -> here.withMessages(channelId, catchUp.messages(if (wasOpen) maxOf(200, held.size) else 200), catchUp.seq, catchUp.change)
        else -> here.withNewest(channelId, page)
    }.copy(activeChannelId = channelId)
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
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    val text = body.trim()
    val unconfirmed = bundle.unconfirmedPosts
    val post = unconfirmed.forSending(spaceId, channelId, text, replyToEventId, System.currentTimeMillis())
    val (usedHub, committed) = try {
        spaceClient().postMessage(
            clientEventId = post.eventId,
            hubs = hubs,
            accountIdHex = app.meAccountIdHex,
            spaceId = spaceId,
            channelId = channelId,
            bodyText = text,
            privacyTier = chDef.privacyTier,
            replyToEventId = replyToEventId,
        )
    } catch (e: Exception) {
        rememberUnconfirmedLocked(post)
        when ((e as? SpaceHttpStatusException)?.statusCode) {
            429 -> error(HaydnErrorCopy.SLOW_MODE)
            403 -> error(HaydnErrorCopy.NO_POSTING)
            else -> throw e
        }
    }
    // The hub has it. If this phone can't save it now, it comes again with the channel.
    quietly {
        if (post in unconfirmed) commitBundle(bundle.copy(unconfirmedPosts = unconfirmed - post))
        takeInEventLocked(spaceId, channelId, usedHub, committed)
    }
    return committed
}

private fun AndroidHaydnBetaController.rememberUnconfirmedLocked(post: UnconfirmedPost) {
    val recent = bundle.unconfirmedPosts.filter { it != post && post.atMs - it.atMs in 0L..UNCONFIRMED_FOR_MS }.takeLast(19)
    val next = bundle.copy(unconfirmedPosts = recent + post)
    // At least until the app is closed.
    runCatching { commitBundle(next) }.onFailure { bundle = next }
}

private const val UNCONFIRMED_FOR_MS = 3_600_000L

/** A post that no hub confirmed. It may be there all the same, so sending it again must use the same ID. */
@Serializable
data class UnconfirmedPost(
    val spaceId: String, val channelId: String, val body: String, val replyToEventId: String?, val eventId: String, val atMs: Long,
)

/** The same post again if it had no answer the last time, otherwise a new one. */
internal fun List<UnconfirmedPost>.forSending(
    spaceId: String, channelId: String, body: String, replyToEventId: String?, nowMs: Long,
): UnconfirmedPost {
    val same = lastOrNull {
        it.spaceId == spaceId && it.channelId == channelId && it.body == body && it.replyToEventId == replyToEventId &&
            nowMs - it.atMs in 0L..UNCONFIRMED_FOR_MS
    }
    return same ?: UnconfirmedPost(spaceId, channelId, body, replyToEventId, PlatformCrypto.randomBytes(16).toHexLower(), nowMs)
}

/** Shows what [hub] answered to a post or a change. If that isn't the hub the messages here are from, they are loaded again. */
private suspend fun AndroidHaydnBetaController.takeInEventLocked(
    spaceId: String, channelId: String, hub: String, event: SpaceMessageInfo,
) {
    val app = bundle.appState
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: return
    val moved = space.activeHubUrl.isNotBlank() && space.activeHubUrl != hub
    if (space.activeHubUrl != hub) {
        commitBundle(bundle.copy(appState = app.copy(spaces = app.spaces.map { if (it.id == spaceId) it.onHub(hub) else it })))
    }
    // The hub has done it. If the messages don't load now, the open channel tries again by itself.
    if (moved) quietly { selectSpaceChannelLocked(spaceId, channelId) }
    else mergeIncomingSpaceEventLocked(spaceId, channelId, event)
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
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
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
    val updatedSpace = target.copy(manifest = manifest).onHub(usedHub)
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) updatedSpace else it },
            ),
        ),
    )
    return manifest
}

/** Only reads, so it doesn't take the transaction lock: a slow hub must not hold up sending. */
internal suspend fun AndroidHaydnBetaController.searchSpaceNow(
    spaceId: String,
    channelId: String?,
    query: String,
): SpaceSearchPage {
    val app = state.value
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: return SpaceSearchPage()
    if (query.trim().length < 2) return SpaceSearchPage()
    require(channelId == null || target.supportsHostedText(channelId))
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    return try {
        spaceClient().search(hubs, app.meAccountIdHex, spaceId, channelId, query).second
    } catch (e: SpaceHttpStatusException) {
        throw if (e.statusCode == 429) NotDoneException("Too many searches at once. Try again in a minute.") else e
    }
}

/** Asks the hubs without the transaction lock, so a slow one holds up nothing. Only taking in the answers needs it. */
internal suspend fun AndroidHaydnBetaController.refreshSpacesNow() {
    val app = serializedTx { bundle.appState }
    if (!app.isOnboarded || app.meAccountIdHex.isBlank() || app.spaces.isEmpty()) return
    val byHub = app.spaces.groupBy { it.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() } }
    val client = spaceClient()
    val newer = mutableMapOf<String, SpaceManifestInfo>()
    val digests = mutableMapOf<Pair<String, String>, SpaceDigestInfo>()
    val removed = mutableSetOf<String>()
    val deleted = mutableSetOf<String>()
    for ((hub, hubSpaces) in byHub) {
        if (hub.isBlank()) continue
        val listed = try {
            client.listSpaces(listOf(hub), app.meAccountIdHex).second
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e !is SpaceHttpStatusException || e.statusCode >= 500) {
                hubSpaces.filter { it.hubs.size > 1 }.forEach { spaceHubUpkeep.unanswered.tryEmit(it.id) }
                continue
            }
            null
        }
        val manifests = listed.orEmpty().associateBy { it.spaceId }
        // Removed or banned: the hub still has the Space but no longer lists it for this account.
        // A hub that lost its data doesn't know the Space either, and that must not remove anything.
        val missing = if (listed == null) emptyList() else hubSpaces.filter { it.id !in manifests }
        val gone = missing.filter { space ->
            // Only the main hub decides. A backup hub's copy can be older than the membership, and an earlier owner can
            // have deleted only that one.
            val main = space.hubs.firstOrNull() ?: hub
            val mainMisses = main == hub ||
                runCatching { client.listSpaces(listOf(main), app.meAccountIdHex).second.none { it.spaceId == space.id } }.getOrDefault(false)
            if (!mainMisses) return@filter false
            val has = runCatching { client.hasSpace(main, app.meAccountIdHex, space.id) }
            if (has.saysDeleted()) deleted += space.id
            space.id in deleted || has.getOrDefault(false)
        }.map { it.id }.toSet()
        removed += gone
        val cursors = hubSpaces.filterNot { it.id in gone }.flatMap { sp ->
            val next = manifests[sp.id]?.takeIf { it.isNewsFor(sp.manifest) }
            if (next != null) newer[sp.id] = next
            (next ?: sp.manifest).channels.filter { it.hostedText }.map { ch ->
                Triple(sp.id, ch.channelId, sp.seenSeqByChannel[ch.channelId] ?: 0L)
            }
        }
        for (page in cursors.chunked(200)) {
            runCatching { client.fetchDigests(hub, app.meAccountIdHex, page) }.getOrDefault(emptyList())
                .associateByTo(digests) { it.spaceId to it.channelId }
        }
    }
    val asked = app.spaces.associateBy { it.id }
    serializedTx {
        val now = bundle.appState
        val spaces = now.spaces.mapNotNull { sp ->
            // Moved to another hub, joined or left meanwhile: these answers are not about it.
            val before = asked[sp.id]?.takeIf { it.activeHubUrl == sp.activeHubUrl } ?: return@mapNotNull sp
            if (sp.id in removed) return@mapNotNull null
            val manifest = newer[sp.id]?.takeIf { it.isNewsFor(sp.manifest) } ?: sp.manifest
            manifest.channels.fold(sp.copy(manifest = manifest)) { space, ch ->
                // Read meanwhile, so this count is out of date.
                val seenSame = sp.seenSeqByChannel[ch.channelId] == before.seenSeqByChannel[ch.channelId]
                digests[sp.id to ch.channelId]?.takeIf { seenSame }?.let(space::withDigest) ?: space
            }
        }
        val gone = now.spaces.map { it.id }.filter { id -> id in deleted && spaces.none { it.id == id } }
        val noted = gone.fold(now) { app, id -> app.withoutDeletedSpace(id) }
        if (spaces != now.spaces) commitBundle(bundle.copy(appState = noted.copy(spaces = spaces).withActiveSpaceIn(spaces)))
    }
}

internal suspend fun AndroidHaydnBetaController.banSpaceMemberLocked(
    spaceId: String,
    targetAccountIdHex: String,
) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    val (usedHub, manifest) = spaceClient().banMember(hubs, app.meAccountIdHex, spaceId, targetAccountIdHex)
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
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
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    val (usedHub, manifest) = spaceClient().rotateInviteCode(hubs, app.meAccountIdHex, spaceId)
    commitBundle(
        bundle.copy(
            appState = app.copy(
                spaces = app.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.mergeIncomingSpaceEventLocked(
    spaceId: String,
    channelId: String,
    event: SpaceMessageInfo,
    save: Boolean = true,
) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: return
    if (event.spaceId != spaceId || event.channelId != channelId) return
    val updatedSpace = target.withEvent(event)
    if (updatedSpace == target) return
    val next = bundle.copy(appState = app.copy(spaces = app.spaces.map { if (it.id == spaceId) updatedSpace else it }))
    if (save) return commitBundle(next)
    // The hub keeps these messages and sends them again from the last saved position.
    bundle = next.copy(appState = next.appState.withSpaceMessagesInRoom(app))
    publishUiState(bundle)
}


internal suspend fun AndroidHaydnBetaController.applySpaceVoiceSnapshotLocked(snap: SpaceVoiceSnapshot) {
    val app = bundle.appState
    val space = app.spaces.firstOrNull { it.id == snap.spaceId } ?: return
    if (space.voiceParticipantsByChannel == snap.channels) return
    val updatedSpaces = app.spaces.map { sp ->
        if (sp.id == snap.spaceId) sp.copy(voiceParticipantsByChannel = snap.channels) else sp
    }
    // Who is in a room is only true right now, so it is not worth a write.
    bundle = bundle.copy(appState = app.copy(spaces = updatedSpaces))
    publishUiState()
}

/** Replaces what the phone has of a channel. */
private fun BetaSpace.withNewest(channelId: String, page: SpaceEventsPage): BetaSpace {
    val seq = maxOf(page.events.maxOfOrNull { it.seq } ?: 0L, page.latestSeq ?: 0L)
    return withMessages(channelId, page.events.sortedBy { it.seq }, seq, page.latestChange.takeIf { page.latestSeq != null })
}

private fun BetaSpace.withMessages(channelId: String, messages: List<SpaceMessageInfo>, seq: Long, change: Long?): BetaSpace = copy(
    manifest = manifest.copy(channels = manifest.channels.map {
        if (it.channelId == channelId) it.copy(unreadCount = 0, lastSeq = seq) else it
    }),
    messagesByChannel = messagesByChannel + (channelId to messages),
    seenSeqByChannel = seenSeqByChannel + (channelId to seq),
    seenChangeByChannel = if (change == null) seenChangeByChannel - channelId else seenChangeByChannel + (channelId to change),
)

/** Shows live messages at once and saves them together when the channel closes. */
internal suspend fun AndroidHaydnBetaController.streamForegroundSpaceChannelLoop(
    spaceId: String,
    channelId: String,
) {
    val unsaved = java.util.concurrent.atomic.AtomicBoolean()
    try {
        streamSpaceChannel(spaceId, channelId, unsaved)
    } finally {
        // The hub sends them again if this fails, for example because the phone was just locked.
        if (unsaved.get()) withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { serializedTx { if (bundle.appState.isOnboarded) commitBundle(bundle) } }
        }
    }
}

private suspend fun AndroidHaydnBetaController.streamSpaceChannel(
    spaceId: String,
    channelId: String,
    unsaved: java.util.concurrent.atomic.AtomicBoolean,
) {
    var backoffMs = 1_000L
    while (true) {
        try {
            val (hub, account, socks5) = serializedTx {
                val app = bundle.appState
                val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found")
                val usedHub = target.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() }
                require(usedHub.isNotBlank()) { "No Space hub configured" }
                Triple(usedHub, app.meAccountIdHex, app.socks5ProxyAddress)
            }
            val token = spaceClient().obtainSessionToken(hub, account)
            // Audit H10 & H-10: subscribe BEFORE HTTP catch-up (zero gap window!), trigger catch-up on
            // `resync_required` lag notices, and evict cached token immediately if WS auth is rejected!
            whileOnHub(spaceId, channelId, hub) { SpaceWebSocketClient(socks5ProxyAddress = socks5).streamSession(
                hubUrl = hub,
                sessionToken = token,
                spaceId = spaceId,
                channelId = channelId,
                onConnected = {
                    // If this fails, messages are missing, and only a new connection asks for them again.
                    loadSpaceChannel(spaceId, channelId)
                    backoffMs = 1_000L
                },
                onAuthRejected = {
                    spaceClient().evictSessionToken(hub)
                },
                onResyncRequired = { loadSpaceChannel(spaceId, channelId) },
                onEvent = { incoming ->
                    serializedTx {
                        // A deletion or edit is saved at once, so the old text doesn't stay on the phone.
                        val save = incoming.deleted || incoming.editedAtMs != null
                        mergeIncomingSpaceEventLocked(spaceId, channelId, incoming, save)
                        unsaved.set(!save)
                    }
                },
                onVoiceState = { snap ->
                    serializedTx {
                        applySpaceVoiceSnapshotLocked(snap)
                    }
                },
            ) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Reconnect with bounded exponential backoff if hub restarts or network drops.
            // Reading the channel also moves the Space to a backup hub if this one stays silent.
            quietly { loadSpaceChannel(spaceId, channelId) }
        }
        delay(backoffMs)
        backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
    }
}

private suspend fun AndroidHaydnBetaController.whileOnHub(spaceId: String, channelId: String, hub: String, stream: suspend () -> Unit) =
    streamWhileOnHub(
        awaitMove = {
            state.first { app -> app.spaces.firstOrNull { it.id == spaceId }?.activeHubUrl.let { !it.isNullOrBlank() && it != hub } }
        },
        unanswered = spaceHubUpkeep.unanswered.filter { it == spaceId },
        // Asks the same hub once more, and moves the Space only if that fails too.
        load = { loadSpaceChannel(spaceId, channelId) },
        stream = stream,
    )

/**
 * Runs [stream] until it ends or the Space moves to another hub. A connection to a hub that hangs is just silent, so
 * [load] asks for the messages as soon as another request stays [unanswered].
 */
internal suspend fun streamWhileOnHub(
    awaitMove: suspend () -> Unit,
    unanswered: Flow<*>,
    load: suspend () -> Unit,
    stream: suspend () -> Unit,
) = coroutineScope {
    val streaming = launch { stream() }
    val moved = launch {
        awaitMove()
        streaming.cancel()
    }
    val asking = launch { unanswered.conflate().collect { quietly { load() } } }
    streaming.join()
    moved.cancel()
    asking.cancel()
}

/** Hubs from the settings that are not the Space's own get nothing that is written, searched or managed in it. */
private fun fallbackFor(space: BetaSpace, app: HaydnAppState): List<String> =
    if (space.activeHubUrl.isBlank() && space.hubs.isEmpty()) app.spaceHubUrls else emptyList()

private fun AndroidHaydnBetaController.candidateHubsFor(spaceId: String): Pair<BetaSpace, List<String>> {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    return target to hubs
}

/** Returns how many more messages are here now. */
internal suspend fun AndroidHaydnBetaController.loadOlderSpaceMessagesLocked(
    spaceId: String,
    channelId: String,
    beforeSeq: Long,
    limit: Int,
): Int {
    val (target, hubs) = candidateHubsFor(spaceId)
    val (usedHub, page) = spaceClient().fetchEventsBefore(
        hubs, bundle.appState.meAccountIdHex, spaceId, channelId, beforeSeq, limit,
    )
    val older = page.events
    if (older.isEmpty()) return 0
    if (target.activeHubUrl.isNotBlank() && usedHub != target.activeHubUrl) {
        // The number to read from belongs to the hub that went away.
        selectSpaceChannelLocked(spaceId, channelId)
        return bundle.appState.spaces.firstOrNull { it.id == spaceId }?.messagesByChannel?.get(channelId).orEmpty().size
    }
    val next = bundle.appState.withOlderMessages(spaceId, channelId, older)
        ?: throw NotDoneException("This phone can’t show more of this channel. Search finds older messages.")
    commitBundle(bundle.copy(appState = next.copy(spaces = next.spaces.map { if (it.id == spaceId) it.onHub(usedHub) else it })))
    val here = bundle.appState.spaces.firstOrNull { it.id == spaceId }?.messagesByChannel?.get(channelId).orEmpty()
    return here.size - target.messagesByChannel[channelId].orEmpty().size
}

internal suspend fun AndroidHaydnBetaController.editSpaceMessageLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
    newBody: String,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, updated) = spaceClient().editMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId, newBody)
    takeInEventLocked(spaceId, channelId, usedHub, updated)
    return updated
}

internal suspend fun AndroidHaydnBetaController.deleteSpaceMessageLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, updated) = spaceClient().deleteMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId)
    takeInEventLocked(spaceId, channelId, usedHub, updated)
    return updated
}

internal suspend fun AndroidHaydnBetaController.toggleSpaceMessagePinLocked(
    spaceId: String,
    channelId: String,
    eventId: String,
    pinned: Boolean,
): SpaceMessageInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, updated) = spaceClient().pinMessage(hubs, bundle.appState.meAccountIdHex, spaceId, channelId, eventId, pinned)
    takeInEventLocked(spaceId, channelId, usedHub, updated)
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
    val (target, hubs) = candidateHubsFor(spaceId)
    val me = bundle.appState.meAccountIdHex
    // What is on the screen decides, so that asking twice doesn't undo it.
    val shown = target.messagesByChannel[channelId]?.firstOrNull { it.eventId == eventId }
    val on = shown?.let { me !in it.reactions[emoji].orEmpty() }
    val (usedHub, updated) = spaceClient().reactMessage(hubs, me, spaceId, channelId, eventId, emoji, on)
    takeInEventLocked(spaceId, channelId, usedHub, updated)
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
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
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
                        // The rest of what is here of the channel goes when this is saved.
                        sp.copy(
                            manifest = manifest,
                            vaultConversationIdByChannel = sp.vaultConversationIdByChannel - channelId,
                        ).onHub(usedHub)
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
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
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
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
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
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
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
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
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
            appState = bundle.appState.copy(spaces = remaining).withActiveSpaceIn(remaining),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.transferSpaceOwnerLocked(
    spaceId: String,
    newOwnerAccountHex: String,
): SpaceManifestInfo {
    val (_, hubs) = candidateHubsFor(spaceId)
    val (usedHub, manifest) = spaceClient().transferOwner(hubs, bundle.appState.meAccountIdHex, spaceId, newOwnerAccountHex)
    // Only the old owner may do this, so the hubs with a copy have to hear it from this phone too.
    for (hub in hubs - usedHub) runCatching { spaceClient().transferOwner(listOf(hub), bundle.appState.meAccountIdHex, spaceId, newOwnerAccountHex) }
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                spaces = bundle.appState.spaces.map { if (it.id == spaceId) it.copy(manifest = manifest).onHub(usedHub) else it },
            ),
        ),
    )
    return manifest
}

internal suspend fun AndroidHaydnBetaController.refreshVoiceOf(spaceId: String): SpaceVoiceSnapshot {
    val (me, hubs) = serializedTx { bundle.appState.meAccountIdHex to candidateHubsFor(spaceId).second }
    val (usedHub, snap) = spaceClient().fetchVoiceSnapshot(hubs, me, spaceId)
    if (usedHub != hubs.first()) spaceHubUpkeep.unanswered.tryEmit(spaceId)
    serializedTx { applySpaceVoiceSnapshotLocked(snap) }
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
        linked to SpaceVaultBindingPolicy.vaultTitle(target.name, ch.name)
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
        latestAnchor = verifiedAnchor ?: target.latestAnchor?.takeIf {
            SpaceManifestVerifier.verifyAnchor(it, target.manifest)
        },
    ).onHub(usedHub)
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
    val updatedSpace = target.copy(latestAnchor = anchor).onHub(usedHub)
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
