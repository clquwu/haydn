package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException

internal suspend fun AndroidHaydnBetaController.setSpaceHubUrlsLocked(urls: List<String>) {
    val cleaned = urls.mapNotNull { canonicalizeOperatorOriginUrl(it) }.distinct()
    require(cleaned.isNotEmpty()) { "Enter at least one valid Space hub address." }
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(spaceHubUrls = cleaned),
        ),
    )
}

/** Haydn's usual servers take every Space, so they aren't asked. */
internal suspend fun AndroidHaydnBetaController.whoCreatesSpacesNow(hub: String): SpaceCreators? {
    if (hub in SpaceHubFailoverPolicy.orderedCandidateHubs(serverList?.spaceStarters().orEmpty(), emptyList())) return null
    return quietly { HttpSpaceClient(me = "", proxy = { WayOut.current().proxy }).whoCreates(hub) }
}

/** In words for the user, if a server didn't take a Space because of the code for it. */
internal fun Exception.aboutCode(asBackup: Boolean = false): NotDoneException? {
    if (this !is SpaceHttpStatusException) return null
    spaceCode?.let { return SpaceCodeException(it, asBackup) }
    return if (statusCode == 429) NotDoneException(HaydnErrorCopy.MANY_CODES) else null
}

internal suspend fun AndroidHaydnBetaController.createSpaceNow(
    name: String,
    description: String,
    wantedName: String?,
    code: String,
): BetaSpace = spaceHubUpkeep.inTurn("") {
    val app = serializedTx { bundle.appState }
    val myName = wantedName?.let { DisplayNamePolicy.requireValid(it) } ?: app.nameInSpaces
    require(app.isOnboarded && app.meAccountIdHex.isNotBlank()) { "Finish setting up your account first." }
    val hubs = app.hubsForNewSpace(serverList)
    require(hubs.isNotEmpty()) { "Configure at least one Space hub first." }
    val asName = name.trim()
    // Trying again goes on with the same account, which tells whether an earlier try worked.
    val new = serializedTx {
        requireStill(app.meAccountIdHex)
        bundle.newSpaces[asName] ?: NewSpace(newSpaceAccount()).also { commitBundle(bundle.copy(newSpaces = bundle.newSpaces + (asName to it))) }
    }
    val keys = new.account.keys!!
    suspend fun note(change: (NewSpace) -> NewSpace) = serializedTx {
        requireStill(app.meAccountIdHex)
        val before = bundle.newSpaces.getValue(asName)
        val next = change(before)
        if (next != before) commitBundle(bundle.copy(newSpaces = bundle.newSpaces + (asName to next)))
    }
    val (usedHub, manifest) = try {
        spaceClientOf(keys).createSpace(
            hubs = hubs,
            name = asName,
            description = description.trim(),
            founderDisplayName = myName,
            unsure = new.unsureHubs,
            code = cleanSpaceCode(code),
            beforeAsking = { hub -> note { it.copy(account = it.account.knownAt(hub)) } },
            note = { hub, unsure -> note { it.copy(unsureHubs = if (unsure) it.unsureHubs + hub else it.unsureHubs - hub) } },
        )
    } catch (e: IOException) {
        throw e.aboutCode() ?: e
    }
    val defaultChannel = manifest.channels.firstOrNull { it.hostedText }?.channelId ?: "general"
    val space = BetaSpace(
        manifest = manifest,
        manifestHub = usedHub,
        activeHubUrl = usedHub,
        activeChannelId = defaultChannel,
        membershipVerified = true,
        me = keys.accountIdHex,
        myName = myName,
    )
    serializedTx {
        requireStill(app.meAccountIdHex)
        val now = bundle.appState
        require(now.spaces.none { it.id == space.id }) { "The server returned a Space you already have." }
        commitBundle(bundle.copy(
            appState = now.copy(spaces = now.spaces + space, activeSpaceId = space.id, activeSpaceChannelId = defaultChannel),
            spaceAccounts = bundle.spaceAccounts + (space.id to bundle.newSpaces.getValue(asName).account),
            newSpaces = bundle.newSpaces - asName,
        ))
    }
    space
}

/** What a hub said when it let the user in as [me], the Space if it was here before, and the hubs that could be [asked]. */
internal class JoinedSpace(val me: String, val myName: String, val held: BetaSpace?, val asked: List<String>, val hub: String, val manifest: SpaceManifestInfo, val channelId: String, val newest: SpaceEventsPage?) {
    /** [existing] is the Space as it is here by now. */
    fun space(existing: BetaSpace?): BetaSpace {
        // Messages that came meanwhile are newer.
        val page = newest?.takeIf { existing?.messagesByChannel == held?.messagesByChannel }
        // Audit M03: preserve existing local vault links & channel caches when re-joining an already-joined Space.
        // The Space may be on more hubs than the invite says. The user decides about those.
        return (existing ?: BetaSpace(manifest = manifest, agreedHubs = asked)).onHub(hub).copy(
            manifest = manifest,
            manifestHub = hub,
            activeChannelId = channelId,
            membershipVerified = true,
            isOverOnMain = false,
            me = me,
            myName = myName,
        ).let { if (page == null) it else it.withNewest(channelId, page) }
    }
}

internal suspend fun AndroidHaydnBetaController.joinSpaceNow(
    spaceId: String, inviteCode: String, hubUrl: String?, backupHubUrls: List<String>, myName: String? = null, byHand: Boolean = true,
): BetaSpace = spaceHubUpkeep.inTurn(spaceId.trim()) {
    val app = serializedTx { bundle.appState }
    val joined = askToJoin(app, spaceId, inviteCode, hubUrl, backupHubUrls, myName)
    serializedTx {
        requireStill(app.meAccountIdHex)
        saveJoinedLocked(joined, byHand)
    }
}

/** Somebody may have erased the account and started another one while a hub was asked. */
private fun AndroidHaydnBetaController.requireStill(account: String) {
    if (bundle.appState.meAccountIdHex != account) throw CancellationException("The account isn't on this phone any more.")
}

/** [listed] is what [hub] says about a restored Space. */
internal suspend fun AndroidHaydnBetaController.reopenSpace(entry: RecoverySpaceEntry, hub: String, listed: SpaceManifestInfo, evenIfMoved: Boolean) = spaceHubUpkeep.inTurn(entry.spaceId) {
    val app = serializedTx { bundle.appState.takeIf { bundle.pendingSpaceRestores.any { it.spaceId == entry.spaceId } } } ?: return@inTurn
    val space = if (app.spaces.any { it.id == entry.spaceId }) null else try {
        askToJoin(app, entry.spaceId, listed.inviteCode, hub, emptyList()).space(null)
            // The owner chose all of them.
            .let { if (it.isMine) it.copy(agreedHubs = null) else it.copy(isQuietFromSetup = entry.quiet) }
    } catch (e: NotDoneException) {
        if (e.userMessage != HaydnErrorCopy.SPACE_MOVED || !evenIfMoved) throw e
        // It moved since the backup. The user decides about hubs this phone doesn't know.
        BetaSpace(listed, activeHubUrl = hub, membershipVerified = true, agreedHubs = listOf(hub), me = spaceKeys(entry.spaceId).accountIdHex, isQuietFromSetup = entry.quiet)
    }
    serializedTx { commitBundle(bundle.withReopened(entry.spaceId, space)) }
}

/** Without [space] it only stops waiting. The user may have removed it, or joined it again, while its hub was asked. */
internal fun PersistedBetaBundle.withReopened(spaceId: String, space: BetaSpace?): PersistedBetaBundle {
    if (pendingSpaceRestores.none { it.spaceId == spaceId }) return this
    val settled = copy(pendingSpaceRestores = pendingSpaceRestores.filterNot { it.spaceId == spaceId })
    if (space == null || appState.spaces.any { it.id == space.id }) return settled
    val app = appState.copy(spaces = appState.spaces + space)
    val isOpen = appState.spaces.any { it.id == appState.activeSpaceId }
    return settled.copy(appState = if (isOpen) app else app.copy(activeSpaceId = space.id, activeSpaceChannelId = space.activeChannelId))
}

private suspend fun AndroidHaydnBetaController.askToJoin(
    app: HaydnAppState,
    spaceId: String,
    inviteCode: String,
    hubUrl: String?,
    backupHubUrls: List<String>,
    myName: String? = null,
): JoinedSpace {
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
        SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(explicitHub) + backupHubUrls, emptyList())
    } else {
        SpaceHubFailoverPolicy.orderedCandidateHubs(emptyList(), app.spaceHubUrls)
    }
    require(hubs.isNotEmpty()) { "Configure at least one valid Space hub first." }
    val keys = accountToJoin(requestedSpaceId)
    val client = spaceClientOf(keys)
    val (usedHub, manifest, member) = try {
        client.joinSpace(
            hubs = hubs,
            spaceId = requestedSpaceId,
            inviteCode = inviteCode.trim(),
            displayName = myName?.let { DisplayNamePolicy.requireValid(it) } ?: app.nameIn(held),
            // The answer can get lost, and deleting the account has to reach this hub all the same.
            beforeAsking = { hub ->
                serializedTx { bundle.withSpaceAccount(requestedSpaceId) { it.knownAt(hub) }.let { if (it !== bundle) commitBundle(it) } }
            },
        )
    } catch (e: SpaceHttpStatusException) {
        throw when (e.statusCode) {
            410 -> NotDoneException(HaydnErrorCopy.SPACE_DELETED)
            421 -> NotDoneException(HaydnErrorCopy.SPACE_MOVED)
            else -> e
        }
    }
    require(manifest.spaceId == requestedSpaceId && member.accountIdHex.equals(client.me, ignoreCase = true) && !member.banned) {
        "The Space hub answered for another Space or account."
    }
    val defaultChannel = held?.activeChannelId?.takeIf { cid ->
        manifest.channels.any { it.channelId == cid }
    } ?: manifest.channels.firstOrNull { it.hostedText }?.channelId ?: "general"
    val initial = runCatching {
        client.fetchEventsBefore(listOf(usedHub), manifest.spaceId, defaultChannel, Long.MAX_VALUE).second
    }.getOrNull()
    // Whoever was in already keeps the name from then, also on a new phone.
    val nameThere = DisplayNamePolicy.clean(member.displayName).orEmpty()
    return JoinedSpace(client.me, nameThere, held, hubs, usedHub, manifest, defaultChannel, initial)
}

/** [byHand] it becomes the one on the screen, and has alerts. */
private fun AndroidHaydnBetaController.saveJoinedLocked(joined: JoinedSpace, byHand: Boolean = true): BetaSpace {
    val app = bundle.appState
    val held = app.spaces.firstOrNull { it.id == joined.manifest.spaceId }
    val space = joined.space(held).joinedOn(joined.hub).copy(isQuietFromSetup = !byHand && held?.isQuietFromSetup != false)
    val spaces = app.spaces.filterNot { it.id == space.id } + space
    commitBundle(
        bundle.copy(
            appState = app.copy(spaces = spaces).let {
                if (!byHand && app.spaces.any { open -> open.id == app.activeSpaceId }) it else it.copy(activeSpaceId = space.id, activeSpaceChannelId = joined.channelId)
            },
            pendingSpaceRestores = bundle.pendingSpaceRestores.filterNot { it.spaceId == space.id },
            removedSpaces = bundle.removedSpaces - space.id,
        ),
    )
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
    askUntilTaken(ask = { askForChannel(serializedTx { bundle.appState }, spaceId, channelId) }) { loaded ->
        serializedTx {
            val now = bundle.appState.spaces.firstOrNull { it.id == spaceId }
            when {
                // Left, or the user has gone to another channel.
                now == null || spaceHubUpkeep.channelOnScreen(spaceId) != channelId -> true
                changed(loaded.asked, now) -> false
                else -> {
                    showChannelLocked(loaded, spaceId, channelId)
                    true
                }
            }
        }
    }
}

/** Asks again if something changed before [take] could use the answer. A channel that is so busy that it always does is loaded again later. */
internal suspend fun <T> askUntilTaken(ask: suspend () -> T, take: suspend (T) -> Boolean) {
    repeat(10) { if (take(ask())) return }
    throw IOException("Something changed each time")
}

private suspend fun AndroidHaydnBetaController.askForChannel(app: HaydnAppState, spaceId: String, channelId: String): LoadedChannel {
    val target = app.spaces.firstOrNull { it.id == spaceId }
        ?: error("Space not found.")
    require(target.supportsHostedText(channelId))
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(
        manifestHubs = listOf(target.activeHubUrl) + target.hubs,
        fallbackHubs = fallbackFor(target, app),
    )
    val client = spaceClient(spaceId)
    val held = target.messagesByChannel[channelId].orEmpty()
    val heldSeq = target.seenSeqByChannel[channelId] ?: 0L
    val catchUp = SpaceCatchUp(held, heldSeq, target.seenChangeByChannel[channelId])
    // Before the newest message counts as reading the latest page.
    suspend fun latest(from: List<String>) =
        client.fetchEventsBefore(from, spaceId, channelId, Long.MAX_VALUE)
    var usedHub = ""
    var newest: SpaceEventsPage? = null
    if (held.isEmpty()) latest(hubs).let { (hub, page) -> usedHub = hub; newest = page }
    while (newest == null && !catchUp.isDone) {
        // Each hub numbers messages itself, so all pages have to come from the same one.
        val from = if (usedHub.isEmpty()) hubs else listOf(usedHub)
        val (hub, page) = client.fetchEvents(from, spaceId, channelId, catchUp.after, catchUp.change)
        usedHub = hub
        val moved = target.activeHubUrl.isNotBlank() && hub != target.activeHubUrl
        if (moved || !catchUp.add(page)) newest = latest(listOf(hub)).second
    }
    return LoadedChannel(target, usedHub, newest, catchUp)
}

private fun AndroidHaydnBetaController.showChannelLocked(loaded: LoadedChannel, spaceId: String, channelId: String) {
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
}

/** The channel's text goes to the group of a vault, or waits here for the hub. */
internal suspend fun AndroidHaydnBetaController.sendInVault(groupId: String, body: String, replyToEventId: String?): Result<Unit> =
    sendText(groupId, body, replyToEventIdHex = replyToEventId).orSaved { reconcileUncertainSendEvent(groupId, it) }

/** Only the disk knows whether some messages were saved. One that was is sent, and the user must not send it again. */
suspend fun Result<Unit>.orSaved(isSaved: suspend (eventId: String) -> Result<Boolean>): Result<Unit> {
    val unsure = exceptionOrNull() as? UncertainAdmissionException ?: return this
    return isSaved(unsure.eventIdHex).fold({ if (it) Result.success(Unit) else this }) { Result.failure(NotDoneException(HaydnErrorCopy.SAVE_UNKNOWN)) }
}

/** Saves a post before it is sent. From then on it is one post, whatever happens to the app, the connection or the hub. */
internal fun AndroidHaydnBetaController.addPostLocked(spaceId: String, channelId: String, body: String, replyToEventId: String?, mentions: List<SpaceMention> = emptyList(), files: List<SpacePostFile> = emptyList()) {
    val target = bundle.appState.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    require(target.supportsHostedText(channelId)) { "Hosted text messaging is not enabled on this channel." }
    require(files.isNotEmpty() && body.isBlank() || body.trim().fitsIntoPost(mentions)) { "text body must be 1 to $MAX_POST_BYTES bytes" }
    val eventId = PlatformCrypto.randomBytes(16).toHexLower()
    saveOrReload(
        save = { changeSpaceLocked(spaceId) { it.withPost(channelId, body.trim(), replyToEventId, System.currentTimeMillis(), eventId, mentions, files) } },
        reload = { runCatching { reloadState() }.onFailure { throw NotDoneException(HaydnErrorCopy.SAVE_UNKNOWN) } },
        isSaved = { bundle.appState.spaces.any { space -> space.waitingPosts.any { it.eventId == eventId } } },
    )
}

/** What a hub takes: the text, and all that is sent with it. */
private const val MAX_POST_BYTES = 8192
internal const val MAX_POST_REQUEST_BYTES = 16 * 1024

/** Quotation marks and line breaks take twice the room when they are sent. The rest around the text is short. */
internal fun String.fitsIntoPost(mentions: List<SpaceMention> = emptyList()): Boolean =
    encodeToByteArray().size in 1..MAX_POST_BYTES && JsonPrimitive(this).toString().encodeToByteArray().size +
        mentions.sumOf { 32 + it.account.length + JsonPrimitive(it.name).toString().encodeToByteArray().size } <= MAX_POST_REQUEST_BYTES - 256

internal fun BetaSpace.withPost(channelId: String, body: String, replyToEventId: String?, nowMs: Long, eventId: String, mentions: List<SpaceMention> = emptyList(), files: List<SpacePostFile> = emptyList()): BetaSpace =
    copy(waitingPosts = waitingPosts + WaitingPost(channelId, body, replyToEventId, eventId, nowMs, mentions = mentions, files = files))

internal fun AndroidHaydnBetaController.changeSpaceLocked(spaceId: String, change: (BetaSpace) -> BetaSpace) {
    val app = bundle.appState
    val spaces = app.spaces.map { if (it.id == spaceId) change(it) else it }
    if (spaces != app.spaces) commitBundle(bundle.copy(appState = app.copy(spaces = spaces)))
}

/** Sends what waits in a Space. The hub is asked without the transaction lock, so a slow one holds up nothing else. */
internal fun AndroidHaydnBetaController.sendWaitingPosts(spaceId: String) = controllerScope.launch {
    spaceHubUpkeep.sending.computeIfAbsent(spaceId) { PostSender() }.send {
        true == quietly {
            sendInOrder(
                next = { serializedTx { bundle.appState.spaces.firstOrNull { it.id == spaceId }?.waitingPosts?.firstOrNull { it.problem == null } } },
                send = { post ->
                    val (target, hubs) = serializedTx { candidateHubsFor(spaceId) }
                    val channel = target.manifest.channels.firstOrNull { it.channelId == post.channelId && target.supportsHostedText(it.channelId) }
                        ?: throw SpaceHttpStatusException(404, "Channel not found.")
                    val (hub, event) = spaceClient(spaceId).postMessage(
                        clientEventId = post.eventId,
                        hubs = hubs,
                        spaceId = spaceId,
                        channelId = post.channelId,
                        bodyText = post.body,
                        privacyTier = channel.privacyTier,
                        replyToEventId = post.replyToEventId,
                        mentions = post.mentions,
                        files = post.files,
                        partOf = { file, part -> stateStore.keptPart(file.id, part) },
                    )
                    val reload = serializedTx {
                        val r = takeInEventLocked(target, post.channelId, hub, event)
                        changeSpaceLocked(spaceId) { it.notingSentAway(hub, post.channelId, post.eventId, post.body, post.replyToEventId) }
                        r
                    }
                    val cacheTurn = stateStore.mediaCache.turn
                    for (file in post.files) {
                        for (part in 0 until FilePieces.partsIn(file.size)) {
                            val name = partName(file.id, part)
                            stateStore.postFiles.get(name)?.let { bytes ->
                                stateStore.mediaCache.put(name, bytes, cacheTurn)
                                stateStore.postFiles.forget(name)
                            }
                        }
                    }
                    if (reload != null) quietly { loadSpaceChannel(spaceId, reload) }
                },
                refuse = { post, why -> serializedTx { changePostLocked(spaceId, post.eventId) { it.copy(problem = why) } } },
                tooFast = { post ->
                    whyTooFast(post.channelId, { serializedTx { bundle.appState.spaces.firstOrNull { it.id == spaceId } } }) {
                        val asked = serializedTx { candidateHubsFor(spaceId) }.space
                        val manifest = spaceClient(spaceId).manifest(asked.activeHubUrl, spaceId)
                        serializedTx { changeSpaceLocked(spaceId) { it.withAnswer(asked, asked.activeHubUrl, manifest) } }
                    }
                },
                timeout = { whyTimeout(spaceId) },
            )
        }
    }
}

internal fun AndroidHaydnBetaController.changePostLocked(spaceId: String, eventId: String, change: (WaitingPost) -> WaitingPost) =
    changeSpaceLocked(spaceId) { space -> space.copy(waitingPosts = space.waitingPosts.map { if (it.eventId == eventId) change(it) else it }) }

private fun AndroidHaydnBetaController.spacesWithWaitingPosts() = state.value.spaces.filter { space -> space.waitingPosts.any { it.problem == null } }

/** Called with every sync. */
internal fun AndroidHaydnBetaController.sendAllWaitingPosts() {
    val waiting = spacesWithWaitingPosts()
    val tries = spaceHubUpkeep.postTries
    if (waiting.isEmpty()) return tries.nothingWaits()
    if (!tries.isDue(SystemClock.elapsedRealtime(), NetworkWatch.returns.value)) return
    for (space in waiting) if (spaceHubUpkeep.sending[space.id]?.isBusy != true) sendWaitingPosts(space.id)
}

/** How long until posts that wait should be tried again, or null if none do. */
internal fun AndroidHaydnBetaController.postsWaitMs(): Long? =
    if (spacesWithWaitingPosts().isEmpty()) null else spaceHubUpkeep.postTries.waitMs(SystemClock.elapsedRealtime())

/** Somebody may have turned on slow mode a moment ago. The hub knows that before this phone does. */
internal suspend fun whyTooFast(channelId: String, space: suspend () -> BetaSpace?, reload: suspend () -> Unit): String {
    if (space()?.tooFast(channelId) != HaydnErrorCopy.SLOW_MODE) quietly { reload() }
    return space()?.tooFast(channelId) ?: HaydnErrorCopy.TOO_FAST
}

/** Sends one post after the other until all are through, or returns false if no hub answers. What a hub turned down doesn't hold up the others. */
internal suspend fun sendInOrder(
    next: suspend () -> WaitingPost?,
    send: suspend (WaitingPost) -> Unit,
    refuse: suspend (WaitingPost, why: String) -> Unit,
    tooFast: suspend (WaitingPost) -> String,
    timeout: suspend () -> String = { HaydnErrorCopy.TIMEOUT },
): Boolean {
    while (true) {
        val post = next() ?: return true
        try {
            send(post)
        } catch (e: SpaceHttpStatusException) {
            when (e.statusCode) {
                429 -> refuse(post, tooFast(post))
                403 -> refuse(post, HaydnErrorCopy.NO_POSTING)
                423 -> refuse(post, timeout())
                401, 408 -> return false
                in 400..499 -> refuse(post, HaydnErrorCopy.NOT_POSTED)
                507 -> refuse(post, HaydnErrorCopy.SPACE_FULL)
                else -> return false
            }
        } catch (e: NotDoneException) {
            refuse(post, e.userMessage)
        }
    }
}

/**
 * Takes in what [hub] answered to a post or a change. If that isn't the hub the messages here are from, the others are
 * loaded when they open, and this returns the channel on the screen, which has to be loaded again now.
 */
private fun AndroidHaydnBetaController.takeInEventLocked(asked: BetaSpace, channelId: String, hub: String, event: SpaceMessageInfo): String? {
    val space = bundle.appState.spaces.firstOrNull { it.id == asked.id } ?: return null
    if (event.spaceId != space.id || event.channelId != channelId) return null
    val open = spaceHubUpkeep.channelOnScreen(space.id)
    // A post can be from a channel that the user has left.
    val next = space.withAnswer(asked, hub, event, onScreen = open == channelId)
    changeSpaceLocked(space.id) { next }
    return open.takeIf { space.activeHubUrl.isNotBlank() && next.activeHubUrl != space.activeHubUrl }
}

/**
 * Asks a Space's hub to change something, and saves its answer. Only that takes the transaction lock, so a slow hub holds
 * up nothing but further changes in the same Space. Those wait, so that a second tap on a reaction takes it back.
 */
private suspend fun <T, R> AndroidHaydnBetaController.changeOnHub(
    spaceId: String,
    ask: suspend HttpSpaceClient.(AskedSpace) -> Pair<String, T>,
    save: suspend (asked: BetaSpace, hub: String, answer: T) -> R,
): Pair<T, R> = spaceHubUpkeep.inTurn(spaceId) {
    val asked = serializedTx { candidateHubsFor(spaceId) }
    val (hub, answer) = sayingTimeout { spaceClient(spaceId).ask(asked) }
    answer to serializedTx { save(asked.space, hub, answer) }
}

private suspend fun AndroidHaydnBetaController.changeMessage(
    spaceId: String,
    channelId: String,
    onDone: (String, SpaceMessageInfo) -> Unit = { _, _ -> },
    ask: suspend HttpSpaceClient.(AskedSpace) -> Pair<String, SpaceMessageInfo>,
): SpaceMessageInfo {
    val (event, reload) = changeOnHub(spaceId, ask) { asked, hub, event ->
        takeInEventLocked(asked, channelId, hub, event).also { onDone(hub, event) }
    }
    // The hub has done it. If the messages don't load now, the open channel tries again by itself.
    if (reload != null) quietly { loadSpaceChannel(spaceId, reload) }
    return event
}

private suspend fun AndroidHaydnBetaController.changeSettings(
    spaceId: String,
    ask: suspend HttpSpaceClient.(AskedSpace) -> Pair<String, SpaceManifestInfo>,
): SpaceManifestInfo = changeOnHub(spaceId, ask) { asked, hub, manifest ->
    changeSpaceLocked(spaceId) { it.withAnswer(asked, hub, manifest) }
}.first

internal suspend fun AndroidHaydnBetaController.createSpaceChannelNow(
    spaceId: String,
    channelId: String,
    name: String,
    topic: String,
    kind: SpaceChannelKind,
    privacyTier: SpaceChannelPrivacyTier,
    onlyRoles: List<String>,
): SpaceManifestInfo = changeSettings(spaceId) { (space, hubs) ->
    // A hub only compares the IDs, and every new channel has its own.
    require(space.manifest.channels.none { it.name.equals(name.trim(), ignoreCase = true) }) { "There is a channel with this name already." }
    createChannel(hubs, spaceId, channelId.trim().lowercase(), name.trim(), topic.trim(), kind, privacyTier, onlyRoles)
}.also {
    if (!it.isOnlyFor(onlyRoles, channelId.trim().lowercase())) {
        // Nobody may write there who takes it for a private one.
        deleteSpaceChannelNow(spaceId, channelId.trim().lowercase())
        throw NotDoneException(HaydnErrorCopy.NOT_PRIVATE)
    }
}

/** The hub has to say itself who gets in. One that ignores it would show everything to everybody. */
internal fun SpaceManifestInfo.isOnlyFor(roles: List<String>, channelId: String): Boolean =
    channels.any { it.channelId == channelId && it.onlyRoles.toSet() == roles.toSet() }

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
    val hubs = target.hubsToAsk(app)
    return try {
        spaceClient(spaceId).search(hubs, spaceId, channelId, query).second
    } catch (e: SpaceHttpStatusException) {
        throw if (e.statusCode == 429) NotDoneException("Too many searches at once. Try again in a minute.") else e
    }
}

/**
 * Asks the hubs without the transaction lock, so a slow one holds up nothing. Only taking in the answers needs it. With
 * [onlyOn] it asks this hub alone: it had news while the user was elsewhere in the app, and the others needn't hear of that.
 */
internal suspend fun AndroidHaydnBetaController.refreshSpacesNow(onlyOn: String? = null, open: String? = null) {
    val app = serializedTx { bundle.appState }
    if (!app.isOnboarded || app.meAccountIdHex.isBlank() || app.spaces.isEmpty()) return
    val askedAtMs = spaceHubUpkeep.askedAtMs
    val now = SystemClock.elapsedRealtime()
    askedAtMs.keys.retainAll(app.spaces.mapTo(HashSet()) { it.id })
    val places = app.spaces.toAsk(open, askedAtMs, now)
        .filter { onlyOn == null || it.alertsNow != SpaceAlerts.NONE }
        .associateWith { it.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() } }
        .filterValues { it.isNotBlank() && (onlyOn == null || it == onlyOn) }
    val ids = places.keys.map { it.id }
    // Also for a hub that doesn't answer, or it would hold up the open Space each time.
    for (id in ids) askedAtMs[id] = now
    var isDone = false
    try {
        takeNewsOf(app, places)
        isDone = true
    } finally {
        // Another Space was opened meanwhile, so these answers were lost.
        if (!isDone) ids.forEach(askedAtMs::remove)
    }
}

private suspend fun AndroidHaydnBetaController.takeNewsOf(app: HaydnAppState, places: Map<BetaSpace, String>) {
    val refresh = SpacesRefresh(app.spaces)
    val listings = spaceListings()
    listings.askAll(places.map { (space, hub) -> hub to space.id })
    for ((space, hub) in places) {
        val listing = listings.of(hub, space.id)
        val failure = listing.exceptionOrNull()
        if (failure != null && (failure !is SpaceHttpStatusException || failure.statusCode >= 500)) {
            if (space.hubs.size > 1) spaceHubUpkeep.unanswered.tryEmit(space.id)
            continue
        }
        val client = spaceClient(space.id)
        val listed = listing.getOrNull()?.firstOrNull { it.spaceId == space.id }
        // Removed or banned: the hub still has the Space but no longer lists it for this account.
        // A hub that lost its data doesn't know the Space either, and that must not remove anything.
        if (listing.isSuccess && listed == null) {
            // Only the main hub decides. A backup hub's copy can be older than the membership, and an earlier owner can
            // have deleted only that one.
            val main = space.hubs.firstOrNull() ?: hub
            if (main == hub || listings.of(main, space.id).getOrNull()?.none { it.spaceId == space.id } == true) {
                val there = runCatching { client.manifest(main, space.id) }
                // The hub lost it, so this phone goes on where a copy is. An admin's phone brings it back to the main hub first.
                if (main == hub && there.saysUnknown() && !space.isAdmin()) {
                    space.hubs.drop(1).firstOrNull { other ->
                        runCatching { client.manifest(other, space.id) }.getOrNull()?.let { it.spaceId == space.id && it.isForMember } == true
                    }?.let { refresh.movedTo[space.id] = it }
                }
                // A hub that still answers as to a member only forgot it in the list.
                if (there.saysDeleted() || there.getOrNull()?.let { it.spaceId == space.id && !it.isForMember } == true) {
                    refresh.overOnMain[space.id] = true
                    if (isOverOnOthers(client, space, main)) {
                        if (there.saysDeleted()) refresh.deleted += space.id
                        refresh.removed += space.id
                    }
                    continue
                }
            }
        }
        if (listed != null && hub == space.hubs.firstOrNull()) refresh.overOnMain[space.id] = false
        val next = listed?.takeIf { space.hasNews(hub, it) }
        if (next != null) refresh.newer[space.id] = hub to next
        val cursors = (next ?: space.manifest).channels.filter { it.hostedText }.map { Triple(space.id, it.channelId, space.seenSeqByChannel[it.channelId] ?: 0L) }
        for (page in cursors.chunked(200)) {
            runCatching { client.fetchDigests(hub, page) }.getOrDefault(emptyList())
                .forEach { refresh.digests.getOrPut(it.spaceId) { mutableMapOf() }[it.channelId] = it }
        }
    }
    serializedTx {
        val now = bundle.appState
        val next = refresh.takenInto(now)
        if (next.spaces != now.spaces) commitBundle(bundle.copy(appState = next))
        if (next.deletedSpaces != now.deletedSpaces) spaceHubUpkeep.nextCleanUpAtMs.set(0)
    }
    lookForLeavers()
}

/** The main hub says that a Space is over. The others are asked again after 15 seconds, then after twice as long each time, up to an hour. */
internal suspend fun AndroidHaydnBetaController.isOverOnOthers(client: HttpSpaceClient, space: BetaSpace, main: String): Boolean {
    // This phone asked for it, and goes on asking those that haven't done it yet.
    if (space.isMine && space.deletionAsked) return true
    val name = "over ${space.id}"
    if (!spaceHubUpkeep.restorePauses.isOver(name, System.currentTimeMillis())) return false
    val isOver = client.isOverOn(space.hubs - main, space.id)
    if (isOver) spaceHubUpkeep.restorePauses.end(name)
    else spaceHubUpkeep.restorePauses.failed(name, System.currentTimeMillis(), offline = !state.value.relayConnected, firstMs = 15_000L)
    return isOver
}

internal fun AndroidHaydnBetaController.spaceListings(runningCalls: RunningCalls? = null) =
    SpaceListings { hub, spaceId -> spaceClientOf(spaceKeys(spaceId), runningCalls).listSpaces(listOf(hub)).second }

/** What each hub lists for the account of each Space, for one refresh. Asked once, also when it doesn't answer. */
internal class SpaceListings(private val ask: suspend (hub: String, spaceId: String) -> List<SpaceManifestInfo>) {
    private val answers = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Result<List<SpaceManifestInfo>>>()
    private val turns = Semaphore(6)

    /** At the same time, so that one that doesn't answer doesn't hold up the others. */
    suspend fun askAll(places: Collection<Pair<String, String>>) = coroutineScope {
        places.forEach { (hub, spaceId) -> launch { turns.withPermit { of(hub, spaceId) } } }
    }

    suspend fun of(hub: String, spaceId: String): Result<List<SpaceManifestInfo>> = answers.getOrPut(hub to spaceId) {
        try { Result.success(ask(hub, spaceId)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    }
}

internal suspend fun AndroidHaydnBetaController.banSpaceMemberNow(spaceId: String, targetAccountIdHex: String, deleteFiles: Boolean) {
    changeSettings(spaceId) { (_, hubs) -> banMember(hubs, spaceId, targetAccountIdHex, deleteFiles) }
    leaversLooks.lookAgain(spaceId)
    copyToOtherHubsNow(spaceId)
}

internal suspend fun AndroidHaydnBetaController.rotateSpaceInviteCodeNow(spaceId: String): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> rotateInviteCode(hubs, spaceId) }

internal suspend fun AndroidHaydnBetaController.mergeIncomingSpaceEventLocked(
    spaceId: String,
    channelId: String,
    event: SpaceMessageInfo,
    save: Boolean = true,
    onScreen: Boolean = true,
) {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: return
    if (event.spaceId != spaceId || event.channelId != channelId) return
    val updatedSpace = target.withEvent(event, onScreen)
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
    val seq = maxOf(page.events.maxOfOrNull { it.seq } ?: 0L, page.latestSeq)
    return withMessages(channelId, page.events.sortedBy { it.seq }, seq, page.latestChange)
}

private fun BetaSpace.withMessages(
    channelId: String, messages: List<SpaceMessageInfo>, seq: Long, change: Long,
): BetaSpace = withoutPosts(messages.mapTo(HashSet()) { it.eventId }).copy(
    manifest = manifest.copy(channels = manifest.channels.map {
        if (it.channelId == channelId) it.copy(unreadCount = 0, unreadMentions = 0, lastSeq = seq) else it
    }),
    messagesByChannel = messagesByChannel + (channelId to messages),
    seenSeqByChannel = seenSeqByChannel + (channelId to seq),
    seenChangeByChannel = seenChangeByChannel + (channelId to change),
)

/** Shows live messages at once and saves them together when the channel closes. */
internal suspend fun AndroidHaydnBetaController.streamForegroundSpaceChannelLoop(
    spaceId: String,
    channelId: String,
) {
    val unsaved = java.util.concurrent.atomic.AtomicBoolean()
    try {
        spaceHubUpkeep.whileOnScreen(spaceId, channelId) { streamSpaceChannel(spaceId, channelId, unsaved) }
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
            val (hub, socks5) = serializedTx {
                val app = bundle.appState
                val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found")
                val usedHub = target.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() }
                require(usedHub.isNotBlank()) { "No Space hub configured" }
                usedHub to app.socks5ProxyAddress
            }
            val token = spaceClient(spaceId).obtainSessionToken(hub)
            // Audit H10 & H-10: subscribe BEFORE HTTP catch-up (zero gap window!), trigger catch-up on
            // `resync_required` lag notices, and evict cached token immediately if WS auth is rejected!
            whileOnHub(spaceId, channelId, hub, socks5) { SpaceWebSocketClient(socks5ProxyAddress = socks5).streamSession(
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
                    spaceClient(spaceId).evictSessionToken(hub)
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
            // The screen doesn't ask for this while the channel is open.
            val channels = state.value.spaces.firstOrNull { it.id == spaceId }?.manifest?.channels.orEmpty()
            if (channels.any { it.kind == SpaceChannelKind.AUDIO_STAGE }) quietly { refreshVoiceOf(spaceId) }
        }
        delay(backoffMs)
        backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
    }
}

private suspend fun AndroidHaydnBetaController.whileOnHub(spaceId: String, channelId: String, hub: String, proxy: String, stream: suspend () -> Unit) =
    streamWhileOnHub(
        awaitMove = {
            state.first { app ->
                app.socks5ProxyAddress != proxy || app.spaces.firstOrNull { it.id == spaceId }?.activeHubUrl.let { !it.isNullOrBlank() && it != hub }
            }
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

/** A Space as it was when its hubs were asked, and those hubs in order. */
internal data class AskedSpace(val space: BetaSpace, val hubs: List<String>)

internal fun AndroidHaydnBetaController.candidateHubsFor(spaceId: String): AskedSpace {
    val app = bundle.appState
    val target = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
    return AskedSpace(target, target.hubsToAsk(app))
}

internal fun BetaSpace.hubsToAsk(app: HaydnAppState): List<String> = SpaceHubFailoverPolicy.orderedCandidateHubs(
    manifestHubs = listOf(activeHubUrl) + hubs,
    fallbackHubs = fallbackFor(this, app),
)

/** Without the transaction lock, for what only reads. */
internal fun AndroidHaydnBetaController.spaceHubsFor(spaceId: String): List<String> =
    state.value.let { app -> app.spaces.firstOrNull { it.id == spaceId }?.hubsToAsk(app) }.orEmpty()

/** Returns how many more messages are here now. */
internal suspend fun AndroidHaydnBetaController.loadOlderSpaceMessagesNow(
    spaceId: String,
    channelId: String,
    beforeSeq: Long,
    limit: Int,
): Int {
    fun BetaSpace?.held() = this?.messagesByChannel?.get(channelId).orEmpty()
    fun here() = bundle.appState.spaces.firstOrNull { it.id == spaceId }
    var before = beforeSeq
    lateinit var asked: BetaSpace
    lateinit var usedHub: String
    return loadOlder(
        ask = {
            val (space, hubs) = serializedTx { candidateHubsFor(spaceId) }
            val (hub, page) = spaceClient(spaceId).fetchEventsBefore(hubs, spaceId, channelId, before, limit)
            asked = space
            usedHub = hub
            page.events.takeIf { space.activeHubUrl.isBlank() || hub == space.activeHubUrl }
        },
        reload = {
            loadSpaceChannel(spaceId, channelId)
            before = serializedTx { here().held().firstOrNull()?.seq ?: 0L }
        },
        add = { older ->
            serializedTx {
                val now = here()
                val held = now.held()
                // Loaded again meanwhile, so these would no longer be the ones right before it.
                if (now?.activeHubUrl != asked.activeHubUrl || held.firstOrNull()?.seq != asked.held().firstOrNull()?.seq) {
                    before = held.firstOrNull()?.seq ?: 0L
                    return@serializedTx null
                }
                val next = bundle.appState.withOlderMessages(spaceId, channelId, older)
                    ?: throw NotDoneException("This phone can’t show more of this channel. Search finds older messages.")
                commitBundle(bundle.copy(appState = next.copy(spaces = next.spaces.map { if (it.id == spaceId) it.onHub(usedHub) else it })))
                here().held().size - held.size
            }
        },
    )
}

/**
 * [ask] is null if another hub answered. That one numbers messages itself, so its answer says nothing about the messages
 * here, also not when it is empty. They are loaded from there, and it is asked for the ones before those. [add] is null if
 * others are the oldest here by now, so these have to be asked for again too.
 */
internal suspend fun loadOlder(
    ask: suspend () -> List<SpaceMessageInfo>?, reload: suspend () -> Unit, add: suspend (List<SpaceMessageInfo>) -> Int?,
): Int {
    repeat(2) {
        val older = ask()
        if (older == null) reload()
        else if (older.isEmpty()) return 0
        else add(older)?.let { return it }
    }
    throw IOException("Another hub answers each time, or the messages change")
}

internal suspend fun AndroidHaydnBetaController.editSpaceMessageNow(
    spaceId: String, channelId: String, eventId: String, newBody: String, found: SpaceMessageInfo?,
): SpaceMessageInfo {
    var replyTo: String? = null
    return changeMessage(
        spaceId,
        channelId,
        onDone = { hub, _ -> changeSpaceLocked(spaceId) { it.notingSentAway(hub, channelId, eventId, newBody, replyTo) } },
    ) { (space, hubs) ->
        if (!newBody.fitsIntoPost()) throw NotDoneException(HaydnErrorCopy.LONG_EDIT)
        val channel = space.manifest.channels.firstOrNull { it.channelId == channelId } ?: error("Channel not found.")
        val shown = found ?: space.messagesByChannel[channelId]?.firstOrNull { it.eventId == eventId } ?: throw NotDoneException(HaydnErrorCopy.POST_GONE)
        replyTo = shown.replyToEventId
        editMessage(hubs, spaceId, channelId, eventId, newBody, channel.privacyTier, shown)
    }
}

internal suspend fun AndroidHaydnBetaController.deleteSpaceMessageNow(spaceId: String, channelId: String, eventId: String): SpaceMessageInfo =
    changeMessage(
        spaceId,
        channelId,
        onDone = { _, _ -> changeSpaceLocked(spaceId) { it.forgettingSentAway(eventId) } },
    ) { (_, hubs) -> deleteMessage(hubs, spaceId, channelId, eventId) }

internal suspend fun AndroidHaydnBetaController.toggleSpaceMessagePinNow(spaceId: String, channelId: String, eventId: String, pinned: Boolean): SpaceMessageInfo =
    changeMessage(spaceId, channelId) { (_, hubs) -> pinMessage(hubs, spaceId, channelId, eventId, pinned) }

internal suspend fun AndroidHaydnBetaController.fetchSpacePinnedMessagesNow(spaceId: String, channelId: String): List<SpaceMessageInfo> {
    val (_, hubs) = serializedTx { candidateHubsFor(spaceId) }
    return spaceClient(spaceId).fetchPinnedMessages(hubs, spaceId, channelId).second
}

internal suspend fun AndroidHaydnBetaController.toggleSpaceMessageReactionNow(
    spaceId: String, channelId: String, eventId: String, emoji: String, found: SpaceMessageInfo?,
): SpaceMessageInfo =
    changeMessage(spaceId, channelId) { (space, hubs) ->
        reactMessage(hubs, spaceId, channelId, eventId, emoji, on = space.wantsReaction(channelId, eventId, emoji, found))
    }

/** What is on the screen decides, so that asking twice doesn't undo it. [found] is what a search shows. */
internal fun BetaSpace.wantsReaction(channelId: String, eventId: String, emoji: String, found: SpaceMessageInfo?): Boolean {
    val shown = found ?: messagesByChannel[channelId]?.firstOrNull { it.eventId == eventId } ?: throw NotDoneException(HaydnErrorCopy.POST_GONE)
    return me !in shown.reactions[emoji].orEmpty()
}

internal suspend fun AndroidHaydnBetaController.updateSpaceNow(
    spaceId: String, name: String?, description: String?, icon: ByteArray?, newMembersWaitHours: Int?,
): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> updateSpace(hubs, spaceId, name?.trim(), description?.trim(), icon, newMembersWaitHours) }
        .also { if (icon != null && it.icon.isNotEmpty()) stateStore.mediaCache.put("icon:${it.icon}", icon) }

internal suspend fun AndroidHaydnBetaController.sortSpaceChannelsNow(spaceId: String, channels: List<PlacedChannel>): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> sortChannels(hubs, spaceId, channels) }

/** Only reads, so it doesn't take the transaction lock. */
internal suspend fun AndroidHaydnBetaController.spaceIconNow(spaceId: String): ByteArray? {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: return null
    val id = space.manifest.icon.ifEmpty { return null }
    withContext(Dispatchers.IO) { stateStore.mediaCache.get("icon:$id") }?.let { return it }
    return spaceClient(spaceId).picture(space.hubsToAsk(app), spaceId, id)
        ?.also { withContext(Dispatchers.IO) { stateStore.mediaCache.put("icon:$id", it) } }
}

internal suspend fun AndroidHaydnBetaController.updateSpaceChannelNow(
    spaceId: String,
    channelId: String,
    name: String?,
    topic: String?,
    slowModeSecs: Int?,
    minSendPerm: Long?,
    onlyRoles: List<String>?,
    keepFilesDays: Int?,
): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> updateChannel(hubs, spaceId, channelId, name, topic, slowModeSecs, minSendPerm, onlyRoles, keepFilesDays) }
        .also {
            if (minSendPerm != null && !it.lets(minSendPerm, channelId)) throw NotDoneException(HaydnErrorCopy.NOT_LIMITED)
            if (onlyRoles != null && !it.isOnlyFor(onlyRoles, channelId)) throw NotDoneException(HaydnErrorCopy.NOT_LIMITED)
        }

/** The hub has to say itself who can post now. */
internal fun SpaceManifestInfo.lets(minSendPerm: Long, channelId: String): Boolean {
    // Every channel needs this one, and a hub adds it.
    val send = 1L shl 1
    return channels.any { it.channelId == channelId && it.minSendPerm or send == minSendPerm or send }
}

internal suspend fun AndroidHaydnBetaController.deleteSpaceChannelNow(spaceId: String, channelId: String): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> deleteChannel(hubs, spaceId, channelId) }

internal suspend fun AndroidHaydnBetaController.upsertSpaceRoleNow(spaceId: String, role: SpaceRoleInfo): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> upsertRole(hubs, spaceId, role) }

internal suspend fun AndroidHaydnBetaController.deleteSpaceRoleNow(spaceId: String, roleId: String): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> deleteRole(hubs, spaceId, roleId) }

internal suspend fun AndroidHaydnBetaController.assignSpaceMemberRolesNow(spaceId: String, targetAccountIdHex: String, roleIds: List<String>): SpaceManifestInfo =
    changeSettings(spaceId) { (_, hubs) -> assignMemberRoles(hubs, spaceId, targetAccountIdHex, roleIds) }

internal suspend fun AndroidHaydnBetaController.kickSpaceMemberNow(spaceId: String, targetAccountIdHex: String) {
    changeSettings(spaceId) { (_, hubs) -> kickMember(hubs, spaceId, targetAccountIdHex) }
    leaversLooks.lookAgain(spaceId)
    copyToOtherHubsNow(spaceId)
}

internal suspend fun AndroidHaydnBetaController.unbanSpaceMemberNow(spaceId: String, targetAccountIdHex: String) {
    changeSettings(spaceId) { (_, hubs) -> unbanMember(hubs, spaceId, targetAccountIdHex) }
}

internal suspend fun AndroidHaydnBetaController.leaveSpaceNow(spaceId: String) = spaceHubUpkeep.inTurn(spaceId) {
    val (_, hubs) = serializedTx { candidateHubsFor(spaceId) }
    try {
        spaceClient(spaceId).postAt(hubs, spaceId, "leave")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw if (isRefusal((e as? SpaceHttpStatusException)?.statusCode)) e
        else SpaceHubSilentException("The server didn’t confirm it. Check your connection and try again, or remove the Space from this phone anyway.")
    }
    val vaults = serializedTx {
        val remaining = bundle.appState.spaces.filterNot { it.id == spaceId }
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(spaces = remaining).withActiveSpaceIn(remaining),
                removedSpaces = bundle.removedSpaces + spaceId,
            ),
        )
        bundle.vaultsToLeave(spaceId)
    }
    vaults.forEach { leaveGroupInternal(it) }
}

internal suspend fun AndroidHaydnBetaController.transferSpaceOwnerNow(spaceId: String, newOwnerAccountHex: String): SpaceManifestInfo {
    var step: Int? = null
    return changeOnHub(spaceId, { (_, hubs) ->
        step = handoverStep(hubs, spaceId)
        transferOwner(hubs, spaceId, newOwnerAccountHex, step)
    }) { asked, hub, manifest ->
        // Saved together with the answer, so that closing the app now doesn't leave the other hubs with the old owner.
        val waiting = asked.hubs - hub
        val handover = step?.takeIf { waiting.isNotEmpty() }?.let { SpaceHandover(newOwnerAccountHex, waiting, it) }
        changeSpaceLocked(spaceId) { it.withAnswer(asked, hub, manifest, isOwnChange = true).copy(handover = handover) }
    }.first.also { quietly { finishHandover(spaceId, spaceListings()) } }
}

internal suspend fun AndroidHaydnBetaController.refreshVoiceOf(spaceId: String): SpaceVoiceSnapshot {
    val (_, hubs) = serializedTx { candidateHubsFor(spaceId) }
    val (usedHub, snap) = spaceClient(spaceId).fetchVoiceSnapshot(hubs, spaceId)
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
        // Other phones only take a group of an admin.
        require(linked != null || target.isAdmin()) { "Only an admin can activate this vault." }
        linked to SpaceVaultBindingPolicy.vaultTitle(target.name, ch.name)
    }
    if (existing != null) return existing
    require(memberConversationIds.isNotEmpty()) {
        "Select at least one verified contact to open this encrypted private vault."
    }
    // Saved in one step. Otherwise the next try would make a second group, and invite everybody again.
    return createSmallGroupInternal(vaultTitle, memberConversationIds, SpaceVaultBindingPolicy.vaultId(spaceId, channelId)) { group ->
        val admin = spaceAccounts[spaceId]?.keys?.accountIdHex.orEmpty()
        withVault(spaceId, channelId, group).copy(smallGroups = smallGroups + (group to smallGroups.getValue(group).copy(vaultAdmin = admin)))
    }.getOrThrow()
}

internal fun PersistedBetaBundle.withVault(spaceId: String, channelId: String, groupId: String): PersistedBetaBundle =
    copy(appState = appState.copy(spaces = appState.spaces.map { space ->
        if (space.id != spaceId) space
        else space.copy(vaultConversationIdByChannel = space.vaultConversationIdByChannel + (channelId to groupId))
    }))

/** The hub also sends the room to everybody in it, so a room that changed meanwhile is newer or followed by this answer. */
private suspend fun AndroidHaydnBetaController.changeVoice(
    spaceId: String, ask: suspend HttpSpaceClient.(AskedSpace) -> Pair<String, SpaceVoiceSnapshot>,
) {
    changeOnHub(spaceId, ask) { asked, _, snap ->
        val now = bundle.appState.spaces.firstOrNull { it.id == spaceId }
        if (now?.voiceParticipantsByChannel == asked.voiceParticipantsByChannel) applySpaceVoiceSnapshotLocked(snap)
    }
}

internal suspend fun AndroidHaydnBetaController.setSpaceVoiceRoleNow(spaceId: String, channelId: String, targetAccountIdHex: String, role: VoiceStageRole) =
    changeVoice(spaceId) { (_, hubs) -> setStageRole(hubs, spaceId, channelId, targetAccountIdHex, role) }

internal suspend fun AndroidHaydnBetaController.modMuteSpaceVoiceNow(spaceId: String, channelId: String, targetAccountIdHex: String, muted: Boolean) =
    changeVoice(spaceId) { (_, hubs) -> modMuteStage(hubs, spaceId, channelId, targetAccountIdHex, muted) }

/** Asks for a Space's Quilibrium checkpoint, and checks that it is about the settings here, but not who signed it. */
internal suspend fun AndroidHaydnBetaController.refreshSpaceAnchorNow(spaceId: String): SpaceAnchorStatusInfo {
    val (asked, hubs) = serializedTx { candidateHubsFor(spaceId) }
    val (usedHub, status) = spaceClient(spaceId).fetchSpaceAnchor(hubs, spaceId)
    val verifiedAnchor = status.anchor?.takeIf { SpaceManifestVerifier.verifyAnchor(it, asked.manifest) }
    serializedTx {
        changeSpaceLocked(spaceId) { now ->
            // Moved meanwhile, so this answer is not about it.
            if (now.activeHubUrl != asked.activeHubUrl) now
            else now.copy(latestAnchor = listOfNotNull(verifiedAnchor, now.latestAnchor).firstOrNull { SpaceManifestVerifier.verifyAnchor(it, now.manifest) }).onHub(usedHub)
        }
    }
    return status.copy(
        matchesCurrentManifest = verifiedAnchor != null && status.matchesCurrentManifest,
        anchor = verifiedAnchor,
    )
}

/** Phase 7: Publish a Falcon-signed Quilibrium L1 manifest anchor checkpoint (admin only). */
internal suspend fun AndroidHaydnBetaController.publishSpaceManifestAnchorNow(spaceId: String): SpaceManifestAnchorInfo =
    changeOnHub(spaceId, { (space, hubs) -> publishSpaceAnchor(hubs, space.manifest) }) { asked, hub, anchor ->
        require(SpaceManifestVerifier.verifyAnchor(anchor, asked.manifest)) {
            "Space hub returned an invalid manifest anchor."
        }
        changeSpaceLocked(spaceId) { now ->
            if (now.activeHubUrl != asked.activeHubUrl || !SpaceManifestVerifier.verifyAnchor(anchor, now.manifest)) now
            else now.copy(latestAnchor = anchor).onHub(hub)
        }
    }.first
