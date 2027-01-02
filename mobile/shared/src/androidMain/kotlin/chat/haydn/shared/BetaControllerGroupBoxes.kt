package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/*
 * How groups work: everybody in one shares its key. The rules are in `GroupSecrets.kt` and the encryption in `GroupBoxFormat.kt`. This is what
 * phones do with their servers, and what happens with a message that arrives.
 *
 * Nobody waits for a server while holding the account's turn: something is taken from the saved state, sent or fetched,
 * and then what came of it is saved in a turn of its own.
 */

/** Actions of a [WaitingGroupEvent]: the group's key for one member, and the question for it. */
internal const val GROUP_KEYS = "keys"
internal const val GROUP_ASK = "ask"
internal const val GROUP_LEFT = "left"
internal const val GROUP_LIST = "list"

/** A proof has to be good for as long as servers keep the message with it. */
private const val PROOF_SECS = 20L * 86_400
private const val ASK_AGAIN_MS = 3_600_000L
/** The message with the key may still be on its way. */
private const val HOLD_BEFORE_ASKING_MS = 60_000L
private const val RANDOM_ASK_MIN_MS = 3_600_000L
private const val RANDOM_ASK_SPAN_MS = 5 * 3_600_000L
private const val RANDOM_ASK_MAX_MS = RANDOM_ASK_MIN_MS + RANDOM_ASK_SPAN_MS

private fun randomAskAtMs(nowMs: Long): Long {
    val draw = PlatformCrypto.randomBytes(2).fold(0L) { sum, byte -> sum * 256 + (byte.toInt() and 0xff) }
    return nowMs + RANDOM_ASK_MIN_MS + draw * RANDOM_ASK_SPAN_MS / 65_536L
}
private const val ANSWER_AGAIN_MS = 10 * 60_000L
private const val READ_AGAIN_MS = 60_000L
private const val DAY_MS = 24 * 3_600_000L
private const val MOST_PAGES = 40
private const val MOST_NAMES_KEPT = 20

/** What is only remembered while the app runs. */
internal class GroupWork {
    private val posting = ConcurrentHashMap<String, Mutex>()
    private val planning = ConcurrentHashMap<String, Mutex>()
    /** When a group was last read because one of its boxes was full. */
    val readAgainAtMs = ConcurrentHashMap<String, Long>()

    fun posting(group: String): Mutex = posting.getOrPut(group) { Mutex() }
    fun planning(group: String): Mutex = planning.getOrPut(group) { Mutex() }

    private val names = ConcurrentHashMap<String, Set<String>>()

    /** The same few pages are asked about again and again while an old box is read. */
    fun namesIn(page: String, read: () -> List<BetaMessage>?): Set<String> = names[page] ?: read()?.namesOfOthers()?.also {
        if (names.size >= MOST_NAMES_KEPT) names.clear()
        names[page] = it
    } ?: emptySet()
}

/** The server has no room for another message in this box. */
internal class BoxIsFull : IOException("This box is full")

private fun clean(url: String) = url.trim().trimEnd('/')

internal fun PersistedBetaBundle.withSecrets(group: String, change: (GroupSecrets) -> GroupSecrets): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val next = change(meta.shared)
    return if (next == meta.shared) this else copy(smallGroups = smallGroups + (group to meta.copy(shared = next)))
}

/** Those that this phone still takes part in. */
internal fun PersistedBetaBundle.openGroups(): List<SmallGroupMeta> {
    val over = appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    return smallGroups.values.filter { it.groupIdHex !in over }
}

/** Also those that the user left, until the others were told. */
private fun PersistedBetaBundle.groupsWithPosts(): List<SmallGroupMeta> = smallGroups.values.filter { it.shared.posts.isNotEmpty() }

/** Where boxes of groups are, for each server. */
internal fun PersistedBetaBundle.boxesByServer(): Map<String, List<String>> =
    openGroups().flatMap { it.shared.readable }.groupBy({ clean(it.box.server) }, { it.box.id })

internal fun PersistedBetaBundle.boxServers(group: String): List<String> = smallGroups[group]?.shared?.current.orEmpty().map { clean(it.box.server) }.distinct()

/** What the screen shows of a group besides its messages. */
internal fun BetaConversation.withGroup(b: PersistedBetaBundle, mayContact: (String) -> Boolean): BetaConversation {
    val group = b.smallGroups[id] ?: return this
    val me = b.appState.meAccountIdHex
    return copy(
        offeredServer = if (isReadOnlyArchive) "" else b.boxServers(id).firstOrNull { !mayContact(it) }.orEmpty(),
        ownsGroup = group.ownerAccountIdHex == me && !isReadOnlyArchive,
        groupMembers = group.memberAccountIds.map { GroupMember(it, group.memberDisplayNames[it] ?: "Member", isOwner = it == group.ownerAccountIdHex, isMe = it == me) },
    )
}

/** The same on every phone in the group, and on both of its servers. */
internal fun GroupSecrets.wakeChannel(): String? = current.firstOrNull()?.let { wakeChannel(it.box.id, "group") }

/** Where to tell of something new, and on which servers. Phones that don't know the newest boxes listen at those before. */
internal fun GroupSecrets.channelsToWake(nowMs: Long, mayContact: (String) -> Boolean): Map<String, List<String>> =
    boxesToWake(nowMs).associate { boxes -> wakeChannel(boxes.first().id, "group") to boxes.map { clean(it.server) }.distinct().filter(mayContact) }

// --- Proving whose key it is ---

internal fun AndroidHaydnBetaController.introFor(group: String): (ByteArray) -> GroupIntro = { key ->
    val me = bundle.appState.meAccountIdHex
    val until = PlatformCrypto.nowEpochMillis() / 1000 + PROOF_SECS
    val proof = signAsyncDeviceDocument(group, GroupBoxFormat.INTRO_SCOPE, GroupBoxFormat.introTranscript(group, me, key), until, me = null)
    GroupIntro(requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }, proof.toString())
}

/** Until when the proof is good that [key] belongs to [account], and whose phone made it. Null if it isn't one. */
private suspend fun AndroidHaydnBetaController.provenUntil(group: String, account: String, key: ByteArray, intro: GroupIntro): Pair<Long, KeyPhone>? = try {
    val given = verifyStatementJsonAndMeta(account, intro.statement, previousJson = null)
    val known = bundle.peerStatementsJson[account]?.let { verifyStatementJsonAndMeta(account, it, previousJson = null) }
    val proof = JSONObject(requireShallowJson(intro.proof))
    if (!mayProve(proof.getLong("statement_revision"), proof.getString("device").lowercase(), given, known)) null
    // Against the statement that came with it, so this never has to ask a server.
    else verifyPeerAsyncDeviceDocument(
        account, intro.statement, proof, group, GroupBoxFormat.INTRO_SCOPE, GroupBoxFormat.introTranscript(group, account, key), PROOF_SECS + 86_400,
    ).second to KeyPhone(proof.getString("device").lowercase(), given.revision)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/**
 * A proof was signed for the statement that it brings, and by a device that is still in the newest one: a phone that was
 * removed from the account since proves nothing any more.
 */
internal fun mayProve(revision: Long, device: String, given: VerifiedStatementInfo, known: VerifiedStatementInfo?): Boolean =
    revision == given.revision && (known == null || known.revision <= given.revision || device in known.deviceIds)

// --- Sending ---

/** Saved together with [alongside]. Then it goes out in the background. */
internal suspend fun AndroidHaydnBetaController.sendToBoxes(
    group: SmallGroupMeta, event: HaydnEvent, alongside: (PersistedBetaBundle) -> PersistedBetaBundle, preview: BetaMessage?,
) {
    val id = group.groupIdHex
    val now = PlatformCrypto.nowEpochMillis()
    val wakes = WakeUps.kindOf(event, now, null)?.name.orEmpty()
    val intro = introFor(id)
    val waiting = bundle.withSecrets(id) { it.withEvent(id, bundle.appState.meAccountIdHex, event.encode(), now, event.eventIdHex, wakes, intro) }
    val next = alongside(if (preview == null) waiting else waiting.withOwnGroupMessage(id, preview))
    saveThenDeliver(event.eventIdHex, { commitBundle(next) }) { postInBackground(id) }
}

/** A call is over before anybody could still want this. */
private const val KEEP_CALL_SECS = 120

/**
 * Part of a call: for everybody, or only for [to]. It can't wait for a server that is down.
 * A ring and its end also reach locked phones. Whoever only leaves or declines ends it for nobody else, so that is [quiet].
 */
internal suspend fun AndroidHaydnBetaController.sendCallToBoxes(group: SmallGroupMeta, event: HaydnEvent, to: String?, quiet: Boolean = false) {
    val id = group.groupIdHex
    refuseToShowAddress(id, event.kind)
    val me = bundle.appState.meAccountIdHex
    val now = PlatformCrypto.nowEpochMillis()
    val secrets = group.shared
    if (event.kind is EventKind.GroupRing) needServerForCall(group)
    check(secrets.current.any { !it.gone }) { "This group is still being set up. Try again in a moment." }
    val bytes = event.encode()
    val letter = if (to == null) GroupLetter.Event(bytes) else {
        val theirs = checkNotNull(secrets.signingKeyOf(to)) { "Their phone hasn’t shown its key yet" }
        GroupBoxFormat.sealFor(id, secrets.key.keyHex.hexToBytes(), secrets.key.number, me, secrets.ownKey(), to, theirs, bytes)
    }
    // Who comes later still has to see that they missed one.
    val keep = if (event.kind is EventKind.GroupRing) 0 else KEEP_CALL_SECS
    val wakes = if (to == null && !quiet) WakeUps.kindOf(event, now, null)?.name.orEmpty() else ""
    // Whoever is in the call has to know whose key this is to answer.
    val next = secrets.withCall(id, me, letter, now, keep, wakes, showsKey = event.kind is EventKind.GroupJoin, introFor(id))
    commitBundle(bundle.withSecrets(id) { next })
    controllerScope.launch { runCatching { postToBoxes(id) } }
}

internal fun AndroidHaydnBetaController.postInBackground(group: String) {
    controllerScope.launch {
        runCatching {
            carryOutPlans(group)
            postToBoxes(group)
            postToNodes(group)
        }
    }
}

/** Each box gets the messages in their order. A server that doesn't answer holds up nobody else. */
@OptIn(ExperimentalEncodingApi::class)
internal suspend fun AndroidHaydnBetaController.postToBoxes(group: String) {
    val account = bundle.appState.meAccountIdHex
    fun secrets() = bundle.takeIf { it.appState.meAccountIdHex == account }?.smallGroups?.get(group)?.shared
    fun settle() {
        if (secrets() != null) bundle.withPostsSettled(group).let { if (it != bundle) commitBundle(it) }
    }
    // A message may still wait although its post was given up.
    if (secrets()?.posts.isNullOrEmpty()) return serializedTx { settle() }
    var isFull = false
    groupWork.posting(group).withLock {
        coroutineScope {
            val boxes = secrets()?.boxes.orEmpty().map { it.box }
            val wakes = RoundWakes(boxes)
            for (box in boxes) launch {
                try {
                    if (!mayContact(box.server) || waitsForNodesInstead(group, box.server)) return@launch
                    while (true) {
                        val post = secrets()?.nextFor(box.id) ?: return@launch
                        val channels = channelsToWake(group)
                        val along = wakes.along(post, clean(box.server), channels.places())
                        // The server wakes before its answer is here.
                        if (along != null) ignoreOwnWake(channels.keys)
                        val number = try {
                            relayClientForChat(box.server).postToBox(box, Base64.decode(post.message), post.keepSeconds, along)
                        } catch (_: BoxIsFull) {
                            val skipped = serializedTx {
                                val next = bundle.withSecrets(group) { it.withFullBox(box.id, post) }
                                (secrets() != null && next != bundle).also { if (it) commitBundle(next) }
                            }
                            if (skipped) continue
                            isFull = true
                            return@launch
                        } catch (_: IOException) {
                            return@launch
                        }
                        val isFirst = serializedTx {
                            if (secrets() == null) return@serializedTx false
                            val isFirst = number != null && secrets()!!.posts.any { it.message == post.message && !it.sent }
                            // Before others can see that it was sent, or the second server would take it for an old one.
                            if (isFirst) wakes.isOut(post)
                            keepOutcome(bundle.withPosted(group, box.id, post, number), savedLater = false)
                            isFirst
                        }
                        if (number != null) {
                            wakes.taken(post, clean(box.server), along)
                            if (along != null) ignoreOwnWake(channels.keys)
                        }
                        if (isFirst) tellOthers(group, wakes)
                        if (isFirst && post.isRoster) inviteNewMembers(group)
                    }
                } finally {
                    wakes.isDone(box)
                    tellOthers(group, wakes)
                }
            }
        }
        serializedTx { settle() }
    }
    if (isFull) readAfterFullBox(group)
}

/** The owner may have closed it. Then the key and the new boxes are in it, and what waits goes there. */
private fun AndroidHaydnBetaController.readAfterFullBox(group: String) {
    val now = PlatformCrypto.nowEpochMillis()
    if (now - (groupWork.readAgainAtMs[group] ?: 0) in 0 until READ_AGAIN_MS) return
    groupWork.readAgainAtMs[group] = now
    controllerScope.launch { runCatching { readGroup(group, news = null) } }
}

/** The box has [post] as its message [number], or is gone itself. */
internal fun PersistedBetaBundle.withPosted(group: String, boxId: String, post: BoxPost, number: Long?): PersistedBetaBundle {
    val next = withSecrets(group) { secrets ->
        val posted = secrets.withPosted(boxId, post, number)
        if (number != null) posted else posted.mapBox(boxId) { it.copy(gone = true) }.withLostBox(isOwner = smallGroups[group]?.ownerAccountIdHex == appState.meAccountIdHex)
    }
    return if (number == null || post.eventIdHex.isEmpty()) next else next.withGroupMessage(group, post.eventIdHex) { it.copy(delivery = BetaDeliveryStatus.SENT_TO_RELAY) }
}

/** Only its owner can make another one. The others ask for it once they can't go on. */
private fun GroupSecrets.withLostBox(isOwner: Boolean): GroupSecrets = if (isOwner) copy(plans = plans.copy(newBoxes = true)) else this

private fun PersistedBetaBundle.withGroupMessage(group: String, eventIdHex: String, change: (BetaMessage) -> BetaMessage) = copy(
    appState = appState.copy(
        conversations = appState.conversations.map { chat ->
            if (chat.id != group) chat else chat.copy(messages = chat.messages.map { if (it.eventIdHex == eventIdHex && it.fromMe) change(it) else it })
        },
    ),
)

/** Says of every own message whether it is still waiting. */
internal fun PersistedBetaBundle.withPostsSettled(group: String): PersistedBetaBundle {
    val secrets = smallGroups[group]?.shared ?: return this
    val open = appState.conversations.firstOrNull { it.id == group }?.messages.orEmpty()
        .filter { it.fromMe && !it.isNotice && (it.delivery == BetaDeliveryStatus.SENDING || it.delivery == BetaDeliveryStatus.QUEUED_OFFLINE) }
    return open.fold(this) { next, message ->
        val post = secrets.posts.firstOrNull { it.eventIdHex == message.eventIdHex }
        val delivery = if (post == null) BetaDeliveryStatus.FAILED else if (post.sent || post.nodes == BoxPost.ON_NODES) BetaDeliveryStatus.SENT_TO_RELAY else BetaDeliveryStatus.QUEUED_OFFLINE
        if (delivery == message.delivery) next else next.withGroupMessage(group, message.eventIdHex) { it.copy(delivery = delivery) }
    }
}

/** Where this group's phones may listen, see 007 for channels without servers. */
private fun AndroidHaydnBetaController.channelsToWake(group: String): Map<String, List<String>> =
    bundle.smallGroups[group]?.shared?.channelsToWake(PlatformCrypto.nowEpochMillis(), ::mayContact).orEmpty()

/** This phone listens there too, and has nothing to tell its user. */
private fun AndroidHaydnBetaController.ignoreOwnWake(channels: Collection<String>) {
    for (channel in channels) readUpTo = readUpTo.withRead(channel, android.os.SystemClock.elapsedRealtime() + OWN_WAKE_MS)
}

/** Servers that don't get the message itself, because other phones may only reach one of those. */
private fun AndroidHaydnBetaController.tellOthers(group: String, wakes: RoundWakes) {
    val channels = channelsToWake(group)
    val toTell = wakes.toTell(channels.places()).ifEmpty { return }
    ignoreOwnWake(channels.keys)
    val relay = relayClient()
    for ((at, kind) in toTell) controllerScope.launch { tellUntilHeard({ kind }) { relay.postWake(at.channel, it, at.server) } }
}

/** A server wakes a little after the message was sent. */
private const val OWN_WAKE_MS = 3_000L

/** The key goes to them through the encrypted chat that the owner has with each. Whoever has none now waits for one. */
internal suspend fun AndroidHaydnBetaController.inviteNewMembers(group: String) {
    val invited = serializedTx {
        val waiting = bundle.smallGroups[group]?.shared?.whoToInvite().orEmpty().filter(::canBeTold)
        // With a new phone since they were let in, or since this one was restored.
        val phones = waiting.filter { it !in bundle.smallGroups[group]?.shared?.letIn.orEmpty() }.mapNotNull { account -> findActiveDmMetaForAccount(account)?.let { account to phoneIn(it) } }
        if (waiting.isNotEmpty()) commitBundle(bundle.withKeysFor(group, waiting).withSecrets(group) { it.copy(toInvite = it.toInvite - waiting.toSet(), letIn = it.letIn + phones) })
        waiting
    }
    if (invited.isNotEmpty()) deliverInBackground(invited)
}

/** Only once the list with them in it is on a server. */
internal fun GroupSecrets.whoToInvite(): Set<String> = if (plans.isEmpty && posts.none { it.isRoster && !it.sent }) toInvite else emptySet()

/** What is sent is the newest key at that time. So one that waits already is enough. */
internal fun PersistedBetaBundle.withKeysFor(group: String, accounts: List<String>): PersistedBetaBundle =
    withWaiting(accounts.filter { account -> waitingGroupEvents[account].orEmpty().none { it.groupIdHex == group && it.action == GROUP_KEYS } },
        WaitingGroupEvent(group, PlatformCrypto.randomBytes(16).toHexLower(), payloadHex = "", action = GROUP_KEYS))

/** What the owner sends [account], or null if that one isn't in the group any more. */
internal fun SmallGroupMeta.keysFor(account: String): EventKind.GroupKeys? {
    val secrets = shared
    val slot = secrets.slots[account] ?: return null
    if (secrets.current.isEmpty()) return null
    return EventKind.GroupKeys(
        groupId = groupIdHex,
        title = DisplayNamePolicy.clean(title) ?: "Group",
        number = secrets.key.number,
        key = secrets.key.keyHex,
        slot = slot,
        ownerKey = secrets.publicKey,
        people = memberAccountIds.size,
        boxes = secrets.current.map { EventKind.GroupKeys.Box(it.box.server, it.box.id, it.box.token, from = secrets.startFor(account, it)) },
        vault = vault.ifEmpty { null },
        older = secrets.olderKeysFor(account).map { EventKind.GroupKeys.Older(it.number, it.keyHex) }.ifEmpty { null },
        confirm = if (account in secrets.oldSlots) true else null,
        again = if (account in secrets.again) true else null,
    )
}

// --- On the owner's phone ---

/** Makes what is missing after a change and tells everybody. What can't be done now is tried again with a later sync. */
internal suspend fun AndroidHaydnBetaController.carryOutPlans(group: String) = groupWork.planning(group).withLock {
    val meta = bundle.openGroups().firstOrNull { it.groupIdHex == group } ?: return@withLock
    val me = bundle.appState.meAccountIdHex
    val plans = meta.shared.plans
    if (meta.ownerAccountIdHex != me || plans.isEmpty) return@withLock
    // A new key keeps whoever was removed out, also in the old boxes. Without a server, the new ones have to wait.
    var boxesLater = false
    val made = if (!plans.newBoxes && !plans.boxesLater && meta.shared.current.isNotEmpty()) null else try {
        if (ownServersAreSilentNow()) throw IOException("No server answers")
        makeBoxes(group)
    } catch (_: IOException) {
        if (!plans.newKey && !plans.roster || !goesOnOverNodes(meta)) return@withLock
        boxesLater = true
        null
    }
    val startedAt = android.os.SystemClock.elapsedRealtime()
    serializedTx {
        val now = bundle.smallGroups[group] ?: return@serializedTx
        val secrets = now.shared
        if (bundle.appState.meAccountIdHex != me) return@serializedTx
        // More may have been decided meanwhile, and all of it is in the list already.
        if (secrets.plans.newBoxes && made == null && !(boxesLater && secrets.plans.newKey)) return@serializedTx
        val intro = introFor(group)
        val nowMs = PlatformCrypto.nowEpochMillis()
        val next = if (secrets.plans.holdsUp || made != null) secrets.changed(group, me, now.roster(), made, nowMs, intro, boxesLater)
        else secrets.withRoster(group, me, now.roster(), nowMs, intro)
        commitBundle(bundle.withSecrets(group) { next })
        if (testBuild) {
            val sizes = next.posts.takeLast(2).map { it.message.length * 3 / 4 }
            android.util.Log.i("HaydnGroups", "${now.memberAccountIds.size} people: change took ${android.os.SystemClock.elapsedRealtime() - startedAt} ms, sends $sizes bytes")
        }
    }
}

private fun AndroidHaydnBetaController.ownServersAreSilentNow(): Boolean {
    val now = PlatformCrypto.nowEpochMillis()
    return bundle.appState.relayUrls.let { own -> own.isNotEmpty() && own.all { serverOutages.isSilentNow(OhttpRoutingPolicy.normalizeOrigin(it), now) } }
}

internal fun SmallGroupMeta.roster() = GroupRoster(
    title = DisplayNamePolicy.clean(title) ?: "Group",
    members = memberAccountIds.map { GroupRoster.Member(it, DisplayNamePolicy.clean(memberDisplayNames[it].orEmpty()) ?: "Member") },
    vault = vault,
)

/** On up to two servers that may be used together. Throws if none makes one, and then the group waits: it is never sent in another way. */
private suspend fun AndroidHaydnBetaController.makeBoxes(group: String): List<GroupBox> {
    val own = bundle.appState.relayUrls.map(::clean).distinct().filter { !isGone(it) }
    val able = own.sortedBy { !hasRoom(it) }
    val boxes = mutableListOf<GroupBox>()
    val tried = mutableSetOf<String>()
    val most = if (bundle.appState.keepChatsOnTwoServers) 2 else 1
    var error: IOException? = null
    while (boxes.size < most) {
        val left = able - tried
        val server = (if (boxes.isEmpty()) serverChoice.startsAt(left, group) { isDown(it) || !hasRoom(it) }
        else serverChoice.partners(boxes[0].server, left.filter(::hasRoom), group, own, ::isDown)).firstOrNull() ?: break
        tried += server
        try {
            var account = accountForBoxes(group, server)
            val box = GroupBox(server, PlatformCrypto.randomBytes(32).toHexLower(), PlatformCrypto.randomBytes(32).toHexLower())
            // Known before it exists, so it is closed if this stops halfway.
            serializedTx { commitBundle(bundle.withSecrets(group) { it.copy(tried = it.tried + box) }) }
            try {
                relayClientForChat(server).makeBox(box) { body -> proofSigner("POST", "/v1/boxes", body, account) }
            } catch (e: IOException) {
                if (e.message != "HTTP 401") throw e
                account = accountForBoxes(group, server, forceRepublish = true)
                relayClientForChat(server).makeBox(box) { body -> proofSigner("POST", "/v1/boxes", body, account) }
            }
            boxes += box
        } catch (e: IOException) {
            error = e
        }
    }
    if (boxes.isEmpty()) throw error ?: IOException("No server for this group")
    return boxes
}

/** An account only for this group's boxes, so the server can't tell whose they are. */
private suspend fun AndroidHaydnBetaController.accountForBoxes(group: String, server: String, forceRepublish: Boolean = false): ChatAccount = serializedTx {
    val meta = requireNotNull(bundle.smallGroups[group])
    val base = if (forceRepublish) meta.me?.copy(on = meta.me.on - clean(server)) else meta.me
    val known = base?.let { publishChatAccount(it, listOf(server)) } ?: takeChatAccount(listOf(server))
    if (known != meta.me) commitBundle(bundle.withoutSpare(known).copy(smallGroups = bundle.smallGroups + (group to meta.copy(me = known))))
    if (clean(server) !in known.on) throw IOException("This server doesn’t know the account of the group")
    known
}

/** Not decided yet: the tests on real phones do. */
internal const val GROUP_LIMIT = GroupBoxFormat.MAX_MEMBERS

/** With every full sync. */
internal suspend fun AndroidHaydnBetaController.tendGroups() {
    for (group in (bundle.openGroups() + bundle.groupsWithPosts()).map { it.groupIdHex }.distinct()) {
        serializedTx {
            val meta = bundle.smallGroups[group] ?: return@serializedTx
            val now = PlatformCrypto.nowEpochMillis()
            val next = bundle.withSecrets(group) { it.tended(isOwner = meta.ownerAccountIdHex == bundle.appState.meAccountIdHex, now, ::boxServersOf) }
                .withLostInGroup(group, now)
            if (next != bundle) commitBundle(next)
        }
        runCatching { askOwnerForKeys(group) }.onFailure { if (it is CancellationException) throw it }
        carryOutPlans(group)
        postToBoxes(group)
        inviteNewMembers(group)
        closeOldBoxes(group)
    }
}

/** What to do about the servers of a group's boxes. */
internal enum class BoxServers { FINE, BETTER_ONES, REPLACE, ALL_GONE }

/** A change is one more message for everybody. So a better pair waits up to a day, and a server that is down an hour after the last change. */
internal fun GroupSecrets.tended(isOwner: Boolean, nowMs: Long, servers: (GroupSecrets) -> BoxServers = { BoxServers.FINE }): GroupSecrets {
    val next = withoutLeftovers(nowMs)
    if (!isOwner || next.plans.holdsUp || next.current.isEmpty()) return next
    val age = nowMs - next.key.madeAtMs
    val found = servers(next)
    val moves = age > when (found) { BoxServers.FINE -> Long.MAX_VALUE; BoxServers.BETTER_ONES -> DAY_MS; else -> HOUR_MS }
    return when {
        // Nobody can read there where the group went, so everybody hears it in the chat with them.
        moves && found == BoxServers.ALL_GONE -> next.withFreshSlots(nowMs).copy(plans = next.plans.copy(newKey = true, newBoxes = true))
        moves -> next.copy(plans = next.plans.copy(newKey = true, newBoxes = true))
        age > GROUP_KEY_LIFE_MS -> next.copy(plans = next.plans.copy(newKey = true))
        else -> next
    }
}

private const val HOUR_MS = 3_600_000L

private fun AndroidHaydnBetaController.boxServersOf(secrets: GroupSecrets): BoxServers {
    val own = bundle.appState.relayUrls.map(::clean).distinct()
    val able = own.filter(::hasRoom)
    val used = secrets.current.map { clean(it.box.server) }.distinct()
    return serverChoice.boxServers(used, able, own, bundle.appState.keepChatsOnTwoServers, statesFor(used.first()))
}

/** Everything in a group is in each of its boxes, so one that answers is enough to go on. */
internal fun ServerChoice.boxServers(used: List<String>, able: List<String>, own: List<String>, onTwo: Boolean, states: ServerStates): BoxServers {
    val others = able.filter { it !in used && !states.isOut(it) && !states.isDown(it) }
    if (used.all(states.isOut)) return when {
        others.isEmpty() -> BoxServers.FINE
        used.all { states.isGone(it) && states.isDown(it) } -> BoxServers.ALL_GONE
        used.any(states.isGone) -> BoxServers.REPLACE
        else -> BoxServers.FINE
    }
    val out = used.any(states.isOut)
    if (!onTwo) return if (out) BoxServers.REPLACE else BoxServers.FINE
    val place = place(used[0], used.getOrElse(1) { "" }, others, used[0], states, own) ?: return BoxServers.FINE
    return when {
        used.any(states.isGone) || out && place.second !in used -> BoxServers.REPLACE
        listOf(place.first, place.second).filter { it.isNotEmpty() }.toSet() != used.toSet() -> BoxServers.BETTER_ONES
        else -> BoxServers.FINE
    }
}

/** Somebody who was removed still knows them, and could fill them up until messages go that others didn't read yet. */
private suspend fun AndroidHaydnBetaController.closeOldBoxes(group: String) = groupWork.planning(group).withLock {
    val meta = bundle.openGroups().firstOrNull { it.groupIdHex == group && it.ownerAccountIdHex == bundle.appState.meAccountIdHex } ?: return@withLock
    val account = meta.me ?: return@withLock
    for (box in meta.shared.toClose()) try {
        if (!mayContact(box.server)) continue
        relayClientForChat(box.server).closeBox(box, proofSigner("POST", "/v1/boxes/${box.id}/close", ByteArray(0), account))
        serializedTx { commitBundle(bundle.withSecrets(group) { it.withClosed(box.id) }) }
    } catch (_: IOException) {
        // With a later sync.
    }
}

/** After more than two weeks without a connection, or when the group's boxes are gone. */
private suspend fun AndroidHaydnBetaController.askOwnerForKeys(group: String) {
    val asked = serializedTx {
        val meta = bundle.smallGroups[group] ?: return@serializedTx null
        val secrets = meta.shared ?: return@serializedTx null
        val now = PlatformCrypto.nowEpochMillis()
        if (!secrets.isStuck(now) || meta.ownerAccountIdHex == bundle.appState.meAccountIdHex || now - secrets.askedOwnerAtMs in 0 until ASK_AGAIN_MS) return@serializedTx null
        val ask = WaitingGroupEvent(group, PlatformCrypto.randomBytes(16).toHexLower(), payloadHex = "", action = GROUP_ASK)
        commitBundle(bundle.withWaiting(listOf(meta.ownerAccountIdHex), ask).withSecrets(group) { it.copy(askedOwnerAtMs = now) })
        meta.ownerAccountIdHex
    }
    if (asked != null) deliverInBackground(listOf(asked))
}

internal fun GroupSecrets.isStuck(nowMs: Long): Boolean =
    current.all { it.gone } || missedAtMs > askedOwnerAtMs || held.any { post ->
        post.needsKeyOf.isEmpty() && (
            ((post.onTwoBoxes || current.any { it.gone } || counts.values.any { it.missing.isNotEmpty() }) && nowMs - post.heldAtMs > HOLD_BEFORE_ASKING_MS) ||
                (post.askAtMs > 0L && nowMs >= post.askAtMs) ||
                (post.askAtMs == 0L && nowMs - post.heldAtMs >= RANDOM_ASK_MAX_MS)
            )
    }

// --- Reading ---

/** The groups that have something new, or all of them if nobody could say. */
internal fun AndroidHaydnBetaController.groupsWithNews(news: News?): List<String> = bundle.openGroups().filter { group ->
    news == null || group.shared.wantsLook(PlatformCrypto.nowEpochMillis()) || group.shared.readable.any { box -> news.chats[box.box.id].let { it == null || changeMemory.watch.hasNews(box.box.id, it) } }
}.map { it.groupIdHex }

/** Whether something has to go out that could go out now. */
internal fun AndroidHaydnBetaController.groupsHaveWork(): Boolean = bundle.groupsWithPosts().any { group ->
    group.shared.nextPosts().keys.any { mayContact(it.box.server) && !serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it.box.server)) }
}

/** False if a server didn't answer. */
internal suspend fun AndroidHaydnBetaController.readGroups(news: News?): Boolean {
    val groups = serializedTx { groupsWithNews(news) }
    val allRead = if (groups.size <= 1) {
        groups.fold(true) { ok, group -> readGroup(group, news) && ok }
    } else {
        val turns = Semaphore(4)
        coroutineScope {
            groups.map { group ->
                async { turns.withPermit { readGroup(group, news) } }
            }.awaitAll()
        }.all { it }
    }
    serializedTx { noteServersOfGroups() }
    return allRead
}

internal suspend fun AndroidHaydnBetaController.readGroup(group: String, news: News?): Boolean {
    val startedAtMs = PlatformCrypto.nowEpochMillis()
    var allRead = true
    // A new key can bring new boxes.
    var before: List<String>?
    var rounds = 0
    do {
        val boxes = serializedTx { bundle.smallGroups[group]?.shared?.readable.orEmpty().map { it.box } }
        before = boxes.map { it.id }
        for (box in boxes) {
            val mark = news?.chats?.get(box.id)
            if (mark != null && !changeMemory.watch.hasNews(box.id, mark)) continue
            val finished = readBox(group, box)
            allRead = allRead && finished
            if (mark != null) serializedTx { changeMemory.watch.looked(box.id, mark, finished) }
        }
    } while (serializedTx { bundle.smallGroups[group]?.shared?.readable?.map { it.box.id }.orEmpty().any { it !in before.orEmpty() } } && ++rounds < 5)
    serializedTx {
        if (allRead) {
            val next = bundle.withSecrets(group) { it.withLooked(startedAtMs) }.withLostInGroup(group, startedAtMs)
            if (next != bundle) commitBundle(next) else saveOutcomes()
        } else {
            saveOutcomes()
        }
    }
    // Somebody may have left, or asked for something.
    carryOutPlans(group)
    postToBoxes(group)
    return allRead
}

private suspend fun AndroidHaydnBetaController.readBox(group: String, box: GroupBox): Boolean {
    if (!mayContact(box.server)) return true
    if (waitsForNodesInstead(group, box.server)) return false
    repeat(MOST_PAGES) {
        val after = serializedTx { bundle.smallGroups[group]?.shared?.boxes?.firstOrNull { it.box.id == box.id }?.read } ?: return true
        val page = try {
            relayClientForChat(box.server).readBox(box, after)
        } catch (_: IOException) {
            return false
        }
        serializedTx {
            if (page == null) commitBundle(
                bundle.withSecrets(group) { secrets ->
                    secrets.mapBox(box.id) { it.copy(gone = true) }.let {
                        if (secrets.current.any { each -> each.box.id == box.id }) it.withLostBox(bundle.smallGroups[group]?.ownerAccountIdHex == bundle.appState.meAccountIdHex) else it
                    }
                },
            ) else receivePage(group, box.id, after, page)
        }
        if (page == null || !page.more) return true
    }
    return false
}

private suspend fun AndroidHaydnBetaController.receivePage(group: String, boxId: String, after: Long, page: GroupBoxFormat.Page) {
    // Another round can have read this one meanwhile.
    if (bundle.smallGroups[group]?.shared?.boxes?.firstOrNull { it.box.id == boxId }?.read != after) return
    val now = PlatformCrypto.nowEpochMillis()
    val noted = bundle.withSecrets(group) { it.withPageRead(boxId, isLost = page.lost > after) }.withMissedNoted(group, now)
    if (noted != bundle) commitBundle(noted)
    var hadNew = false
    for (arrived in page.messages) skipUnlessUnsaved {
        val seenBefore = bundle.smallGroups[group]?.shared?.let { secrets ->
            GroupBoxFormat.tagOf(arrived.message) == null || secrets.hasSeen(secrets.hashOf(arrived.message))
        } ?: true
        if (!seenBefore) hadNew = true
        receiveFromBox(group, arrived.message, arrived.atMs, boxId = boxId)
    }
    val last = page.messages.lastOrNull()?.number ?: page.lost
    keepOutcome(bundle.withSecrets(group) { it.withRead(boxId, last) }, savedLater = !hadNew)
}

/** Servers deleted messages before this phone read them, and no other server has them either. */
internal fun PersistedBetaBundle.withMissedNoted(group: String, nowMs: Long): PersistedBetaBundle {
    val secrets = smallGroups[group]?.shared?.takeIf { it.hasMissed } ?: return this
    val next = withSecrets(group) { it.copy(boxes = it.boxes.map { box -> box.copy(skipped = false) }) }
    // The boxes that the owner names then can have lost something too, and that was said already.
    if (secrets.missedAtMs != 0L && nowMs - secrets.missedAtMs < DAY_MS) return next.withSecrets(group) { it.copy(counts = emptyMap()) }
    val notice = groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), "Some messages are missing, because this phone was away for too long.", nowMs, clockTimeOf(nowMs))
    return next.withSecrets(group) { it.copy(missedAtMs = nowMs, counts = emptyMap()) }.withChat(group) { it.copy(messages = it.messages + notice) }
}

/** What somebody writes who was blocked here isn't shown, and their calls don't ring. The group itself goes on. */
internal fun GroupLetter.isHiddenIfBlocked(): Boolean = this is GroupLetter.Event || this is GroupLetter.Private

/** [again]: it was held before. Returns false if it has to wait here. */
internal suspend fun AndroidHaydnBetaController.receiveFromBox(
    group: String,
    message: ByteArray,
    atMs: Long,
    again: Boolean = false,
    fromNodes: Boolean = false,
    boxId: String = "",
): Boolean {
    val secrets = bundle.openGroups().firstOrNull { it.groupIdHex == group }?.shared ?: return true
    val hash = secrets.hashOf(message)
    if (GroupBoxFormat.tagOf(message) == null) return true
    if (!again && secrets.hasSeen(hash)) {
        val marked = secrets.withHeldSeenOnBox(message, boxId)
        if (marked !== secrets) keepOutcome(bundle.withSecrets(group) { marked }, savedLater = true)
        return true
    }
    // Only marked afterwards: if the app is closed in between, the message comes again.
    return takenIn({ handleFromBox(group, message, atMs, fromNodes, boxId) }) {
        if (!again) keepOutcome(bundle.withSecrets(group) { it.withSeen(hash) }, savedLater = true)
    }
}

internal suspend fun takenIn(handle: suspend () -> Boolean, mark: () -> Unit): Boolean = handle().also { mark() }

private suspend fun AndroidHaydnBetaController.handleFromBox(group: String, message: ByteArray, atMs: Long, fromNodes: Boolean, boxId: String): Boolean {
    // It can become read-only between two messages.
    val meta = bundle.openGroups().firstOrNull { it.groupIdHex == group } ?: return true
    val secrets = meta.shared
    val me = bundle.appState.meAccountIdHex
    val now = PlatformCrypto.nowEpochMillis()
    fun keep(change: (GroupSecrets) -> GroupSecrets) = keepOutcome(bundle.withSecrets(group, change), savedLater = true)
    val (key, letter) = secrets.open(group, message) ?: run {
        keep { it.withHeld(message, atMs, now, fromNodes = fromNodes, boxId = boxId, askAtMs = randomAskAtMs(now)) }
        return false
    }
    val sender = letter.sender
    if (sender == me) return true
    if (sender !in meta.memberAccountIds) {
        // Somebody new, whose message overtook the list with them in it. Whoever was removed doesn't have the newest key.
        if (key.number == secrets.key.number) {
            keep { it.withHeld(message, atMs, now, needsKeyOf = sender, fromNodes = fromNodes) }
            return false
        }
        return true
    }
    val shown = letter.publicKey
    if (shown != null && !(secrets.signingKeyOf(sender)?.contentEquals(shown) ?: false) && letter.isSignedWith(shown)) {
        provenUntil(group, sender, shown, letter.intro!!)?.let { (until, phone) ->
            keep { if (it.mayBeKeyOf(sender, until, phone, isOwner = sender == meta.ownerAccountIdHex)) it.withKeyOf(sender, shown, until, phone) else it }
        }
    }
    val theirs = bundle.smallGroups[group]?.shared?.signingKeyOf(sender) ?: run {
        askForKeyOf(group, sender, message, atMs, fromNodes)
        return false
    }
    if (!letter.isSignedWith(theirs)) return true
    noteCount(group, sender, letter, atMs, now, fromNodes)
    if (sender in bundle.blockedAccounts && letter.letter.isHiddenIfBlocked()) return true
    val isOwner = sender == meta.ownerAccountIdHex
    if (isOwner && shown != null && letter.intro != null && shown.contentEquals(theirs)) {
        val encoded = Base64.encode(theirs)
        if (secrets.ownerIntro != letter.intro || secrets.ownerKey != encoded) keep { it.copy(ownerIntro = letter.intro, ownerKey = encoded) }
    }
    when (val what = letter.letter) {
        is GroupLetter.Event -> receiveInGroup(group, sender, what.bytes)
        is GroupLetter.Private -> if (what.to == me) {
            val event = GroupBoxFormat.openFrom(group, key.keyHex.hexToBytes(), key.number, sender, theirs, me, secrets.ownKey(), what) ?: return true
            receiveInGroup(group, sender, event)
        }
        is GroupLetter.NewKey -> if (isOwner) receiveNewKey(group, what)
        is GroupLetter.Roster -> if (isOwner) {
            val listed = bundle.withRoster(group, what.roster, atMs)
            commitBundle(if (listed === bundle) listed else listed.withSecrets(group) { it.copy(listLetter = Base64.encode(message)) })
            val new = bundle.smallGroups[group]?.memberAccountIds.orEmpty() - meta.memberAccountIds.toSet()
            settleCallIn(group)
            lookAtHeld(group) { it.needsKeyOf in new }
        }
        GroupLetter.Leave -> {
            commitBundle(bundle.withMemberLeft(group, sender, atMs))
            settleCallIn(group)
        }
        is GroupLetter.AskKey -> if (what.of == me) commitBundle(
            bundle.withSecrets(group) {
                if (now - it.shownAtMs in 0 until ANSWER_AGAIN_MS) it
                else it.copy(shownWith = 0).withLetter(group, me, GroupLetter.MyKey, now, introFor(group))
            },
        )
        GroupLetter.MyKey, GroupLetter.Unknown -> Unit
    }
    if (shown != null) lookAtHeld(group) { it.needsKeyOf == sender }
    return true
}

private fun AndroidHaydnBetaController.noteCount(group: String, sender: String, letter: SignedLetter, atMs: Long, nowMs: Long, fromNodes: Boolean) {
    val counts = bundle.smallGroups[group]?.shared?.withCount(sender, letter, atMs, nowMs, fromNodes)?.counts?.get(sender) ?: return
    keepOutcome(bundle.withCountsInGroup(group, sender, counts, nowMs), savedLater = true)
}

@OptIn(ExperimentalEncodingApi::class)
internal fun GroupSecrets.ownKey(): ByteArray = Base64.decode(privateKey)

private suspend fun AndroidHaydnBetaController.receiveInGroup(group: String, sender: String, event: ByteArray) {
    val inner = runCatching { HaydnEvent.decode(event) }.getOrNull() ?: return
    receiveGroupEvent(bundle.smallGroups[group] ?: return, sender, inner)
}

private fun AndroidHaydnBetaController.askForKeyOf(group: String, sender: String, message: ByteArray, atMs: Long, fromNodes: Boolean) {
    val me = bundle.appState.meAccountIdHex
    val now = PlatformCrypto.nowEpochMillis()
    commitBundle(
        bundle.withSecrets(group) {
            val held = it.withHeld(message, atMs, now, needsKeyOf = sender, fromNodes = fromNodes)
            if (now - (it.askedAtMs[sender] ?: 0) in 0 until ASK_AGAIN_MS) held
            else held.copy(askedAtMs = held.askedAtMs + (sender to now)).withLetter(group, me, GroupLetter.AskKey(sender), now, introFor(group))
        },
    )
}

private suspend fun AndroidHaydnBetaController.receiveNewKey(group: String, letter: GroupLetter.NewKey) {
    val next = bundle.smallGroups[group]?.shared?.withNewKey(group, letter, PlatformCrypto.nowEpochMillis())
    if (next == null) {
        commitBundle(bundle.withoutGroup(group, "You are no longer in this group."))
        return settleCallIn(group)
    }
    commitBundle(bundle.withSecrets(group) { next })
    lookAtHeld(group) { it.needsKeyOf.isEmpty() }
}

internal suspend fun handleHeld(
    posts: List<HeldPost>,
    lookingAt: MutableSet<String>,
    handle: suspend (HeldPost) -> Boolean,
    remove: (HeldPost) -> Unit,
) {
    for (post in posts) {
        if (!lookingAt.add(post.message)) continue
        try {
            if (handle(post)) remove(post)
        } finally {
            lookingAt -= post.message
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
private suspend fun AndroidHaydnBetaController.lookAtHeld(group: String, which: (HeldPost) -> Boolean) {
    val now = bundle.smallGroups[group]?.shared?.held.orEmpty().filter(which)
    if (now.isEmpty()) return
    handleHeld(
        posts = now,
        lookingAt = lookingAtHeld,
        handle = { post ->
            var isDone = true
            skipUnlessUnsaved { isDone = receiveFromBox(group, Base64.decode(post.message), post.atMs, again = true, fromNodes = post.fromNodes) }
            isDone
        },
        remove = { post ->
            keepOutcome(bundle.withSecrets(group) { it.copy(held = it.held.filter { held -> held.message != post.message }) }, savedLater = true)
        },
    )
}

// --- Who is in it ---

internal fun groupNotice(id: String, text: String, atMs: Long, time: String) =
    BetaMessage(eventIdHex = id, fromMe = false, senderName = null, text = text, createdAtMs = atMs, timeLabel = time, isNotice = true)

/** What the owner says about the group. Names that the user knows somebody by stay. */
internal fun PersistedBetaBundle.withRoster(group: String, roster: GroupRoster, atMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val me = appState.meAccountIdHex
    val accounts = roster.members.map { it.account }
    if (me !in accounts || meta.ownerAccountIdHex !in accounts) return this
    if (meta.shared.hasRoster && roster.number <= meta.shared.rosterNumber) return this
    val given = roster.members.associate { it.account to it.name }
    val names = accounts.zip(DisplayNamePolicy.distinct(accounts.map { nameOfMember(it, given[it].orEmpty()) })).toMap()
    val title = DisplayNamePolicy.clean(roster.title) ?: meta.title
    val isFirst = !meta.shared.hasRoster
    val changes = if (isFirst) emptyList() else buildList {
        (accounts - meta.memberAccountIds.toSet()).forEach { add("${names[it]} was added.") }
        (meta.memberAccountIds - accounts.toSet()).forEach { add("${meta.memberDisplayNames[it] ?: "Somebody"} is no longer in this group.") }
        // Nobody turns into somebody else unseen.
        for (account in accounts) {
            val before = meta.memberDisplayNames[account] ?: continue
            if (account != me && before != names[account]) add("$before is now called ${names[account]}")
        }
        if (title != meta.title) add("The group is now called “$title”.")
    }
    return withMembers(group, title, names, changes, atMs).withSecrets(group) { secrets ->
        secrets.copy(hasRoster = true, rosterNumber = roster.number).withKeysOnlyOf(names.keys, atMs)
    }
}

private fun PersistedBetaBundle.nameOfMember(account: String, given: String): String =
    if (account == appState.meAccountIdHex) appState.meName.ifBlank { "Me" }
    else appState.conversations.firstOrNull { !it.isGroup && it.peerAccountIdHex == account && it.title != NEW_CONTACT }?.title
        ?: DisplayNamePolicy.clean(given) ?: "Member"

internal fun PersistedBetaBundle.withMembers(group: String, title: String, names: Map<String, String>, notices: List<String>, atMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val time = clockTimeOf(atMs)
    val lines = notices.map { groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), it, atMs, time) }
    return copy(
        smallGroups = smallGroups + (group to meta.copy(title = title, memberAccountIds = names.keys.toList(), memberDisplayNames = names)),
        appState = appState.copy(
            conversations = appState.conversations.map {
                if (it.id == group) it.copy(title = title, memberNames = names.values.toList(), messages = it.messages + lines) else it
            },
        ),
    )
}

/** Somebody left. Without its owner, a group can only be read. */
internal fun PersistedBetaBundle.withMemberLeft(group: String, account: String, atMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val name = meta.memberDisplayNames[account] ?: "Somebody"
    if (account == meta.ownerAccountIdHex) return withoutGroup(group, "$name closed this group.", atMs)
    val left = withMembers(group, meta.title, meta.memberDisplayNames.filterKeys { it in meta.memberAccountIds && it != account }, listOf("$name left."), atMs)
    return if (meta.ownerAccountIdHex != appState.meAccountIdHex) left else left.withSecrets(group) { it.withoutSlot(account).copy(plans = GroupPlans(roster = true, newKey = true, newBoxes = true)) }
}

/** What was written stays, but nothing comes or goes any more. The chat says [why], also after the user was added again. */
internal fun PersistedBetaBundle.withoutGroup(group: String, why: String, atMs: Long = PlatformCrypto.nowEpochMillis()): PersistedBetaBundle = withSecrets(group) { secrets ->
    secrets.copy(posts = emptyList(), held = emptyList(), boxes = secrets.boxes.map { it.copy(gone = true) }, plans = GroupPlans(), toInvite = emptySet())
}.withChat(group) {
    it.copy(isReadOnlyArchive = true, archiveDividerNote = why, messages = it.messages + groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), why, atMs, clockTimeOf(atMs)))
}.withPostsSettled(group)

/** Whoever is no longer in the group is no longer in its call either. That can be this phone. */
private fun AndroidHaydnBetaController.settleCallIn(group: String, gone: String = "") {
    val call = synchronized(callSm) { callSm.state }
    if (call.conversationId != group || call.callIdHex.isEmpty()) return
    val members = bundle.smallGroups[group]?.memberAccountIds.orEmpty() - gone
    // One that still rings here has nobody in it but its caller.
    val isOver = bundle.openGroups().none { it.groupIdHex == group } || (!groupCall.isIn(call.callIdHex) && call.callerAccountIdHex.isNotEmpty() && call.callerAccountIdHex !in members)
    if (isOver) controllerScope.launch { endActiveCall("no longer in the group", call.callIdHex) }
    else for (account in groupCall.strangers(members)) groupCallPeerLeft(call.callIdHex, account)
}

// --- What comes through the chat with somebody ---

/** The owner's phone gives this one the key of a group: a new one, one it was added to again, or one that it had lost. */
internal suspend fun AndroidHaydnBetaController.receiveGroupKeys(sender: String, phone: String, keys: EventKind.GroupKeys, atMs: Long) {
    val id = keys.groupId
    val known = bundle.smallGroups[id]
    val record = bundle.peerStatementsJson[sender]?.let { verifyStatementJsonAndMeta(sender, it, previousJson = null) }
    val devices = record?.deviceIds.orEmpty()
    // Whatever its number is: only being added again brings a group back.
    if ((keys.again == true || keys.confirm == true) && (bundle.isDeleted(id) || id in bundle.archivedGroups() && known?.ownerAccountIdHex == sender)) {
        val left = WaitingGroupEvent(id, PlatformCrypto.randomBytes(16).toHexLower(), payloadHex = "", action = GROUP_LEFT)
        commitBundle(bundle.withWaiting(listOf(sender), left))
        return deliverInBackground(listOf(sender))
    }
    if (!bundle.takesKeysFrom(sender, id, phone, devices)) return
    // The one who made the group set up Haydn on a new phone, and goes on with it there.
    val isNewPhone = known != null && !known.shared.isFromOneOf(sender, setOf(phone))
    val ownerPhone = KeyPhone(
        phone.lowercase(),
        // A new phone can be here before the record that it is in.
        record?.run { if (deviceIds.any { it.equals(phone, ignoreCase = true) }) revision else revision + 1 } ?: 0,
    )
    val now = PlatformCrypto.nowEpochMillis()
    val boxes = keys.boxes.map { GroupBox(it.server, it.id, it.token) }
    val from = keys.boxes.associate { it.id to it.from }
    if (known == null && (bundle.staysDeleted(id, keys.number) || !bundle.takesNewGroupFrom(sender, id, phone, devices))) return
    val before = known?.shared
    // An older one that arrives late.
    if (before != null && keys.number < before.key.number) return
    val isOver = bundle.appState.conversations.any { it.id == id && it.isReadOnlyArchive }
    // Whoever left or was removed only comes back with a new key.
    if (before != null && isOver && keys.number == before.key.number) return
    // A member can't send an older list again, not even after this phone was away.
    val fresh = GroupSecrets.joining(keys.number, keys.key, keys.slot, boxes, from, sender, keys.ownerKey, now, ownerPhone).withOlderKeys(keys.older.orEmpty(), now).let {
        if (before == null) it else it.copy(rosterNumber = before.rosterNumber, memberKeys = before.memberKeys + it.memberKeys, keysUntil = before.keysUntil, keyPhones = before.keyPhones + it.keyPhones, numbered = before.numbered)
    }
    val secrets = if (before == null || isOver) fresh else before.withKeysAgain(fresh, now)
    val vaultAdmin = vaultAdminOf(keys, sender)
    val sendsOldList = keys.again == true && isNewPhone && (!isOver || known?.ownerLostReadOnly == true)
    val listEvent = if (sendsOldList) before?.oldList(id, sender)?.let {
        WaitingGroupEvent(
            id,
            PlatformCrypto.randomBytes(16).toHexLower(),
            payloadHex = HaydnEvent.EventJson.encodeToString(EventKind.GroupAsk.OldList.serializer(), it).encodeToByteArray().toHexLower(),
            action = GROUP_LIST,
        )
    } else null
    val nextSecrets = if (sendsOldList) secrets.copy(listLetter = "", ownerIntro = null, ownerKey = "") else secrets
    if (known == null) {
        val me = bundle.appState.meAccountIdHex
        val names = listOf(sender, me).associateWith { bundle.nameOfMember(it, "") }
        commitBundle(
            bundle.withNewGroup(
                SmallGroupMeta(
                    groupIdHex = id, title = DisplayNamePolicy.clean(keys.title) ?: return, ownerAccountIdHex = sender, memberAccountIds = names.keys.toList(),
                    memberDisplayNames = names, createdAtMs = atMs, vault = keys.vault?.takeIf { it.length <= 129 }.orEmpty(),
                    vaultAdmin = vaultAdmin, shared = nextSecrets,
                ),
                devices,
            ),
        )
    } else commitBundle(
        // Also one that this phone wasn't in for a while.
        bundle.copy(smallGroups = bundle.smallGroups + (id to known.copy(shared = nextSecrets, vaultAdmin = vaultAdmin.ifEmpty { known.vaultAdmin }, ownerLostReadOnly = false)))
            .withChat(id) {
                val line = if (isNewPhone) "${known.memberDisplayNames[sender] ?: "Somebody"} set up Haydn on a new phone. This group goes on there." else null
                it.copy(
                    isReadOnlyArchive = false, archiveDividerNote = null,
                    messages = it.messages + listOfNotNull(line?.let { text -> groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), text, now, clockTimeOf(now)) }),
                )
            }
            .let {
                val withList = if (listEvent != null) it.withWaiting(listOf(sender), listEvent) else it
                // Then the owner's phone forgets the slot from before.
                val there = WaitingGroupEvent(id, PlatformCrypto.randomBytes(16).toHexLower(), payloadHex = GroupBoxFormat.slotName(keys.slot.hexToBytes()), action = GROUP_ASK)
                if (keys.confirm == true) withList.withWaiting(listOf(sender), there) else withList
            },
    )
    if (before != null) lookAtHeld(id) { it.needsKeyOf.isEmpty() }
    if (known != null && (keys.confirm == true || listEvent != null)) deliverInBackground(listOf(sender))
    controllerScope.launch { runCatching { readGroups(null) } }
}

/** What the maker's phone before said last about who is in the group. Null if this phone can't prove it. */
@OptIn(ExperimentalEncodingApi::class)
internal fun GroupSecrets.oldList(group: String, owner: String): EventKind.GroupAsk.OldList? {
    val intro = ownerIntro ?: return null
    val (key, _) = listLetter.takeIf { it.isNotEmpty() }?.let { open(group, Base64.decode(it)) } ?: return null
    val keyB64 = memberKeys[owner] ?: ownerKey.takeIf { it.isNotEmpty() } ?: return null
    return EventKind.GroupAsk.OldList(listLetter, key.keyHex, key.number, keyB64, intro.statement, intro.proof)
}

/** A group that this phone isn't in yet. Only from somebody it has a chat with, and never in place of something else. */
internal fun PersistedBetaBundle.takesNewGroupFrom(sender: String, group: String, phone: String, devices: Set<String> = emptySet()): Boolean =
    group !in conversationMeta && heldGroups.none { it.groupIdHex == group } &&
        (appState.conversations.none { it.id == group } || mayComeBack(group, sender, phone, devices)) &&
        appState.conversations.any { !it.isGroup && it.peerAccountIdHex == sender }

/**
 * Whether [group] is only here to read after a restore, and [sender] made it with this [phone], or has only this one now. Then
 * it goes on as the same chat.
 */
internal fun PersistedBetaBundle.mayComeBack(group: String, sender: String, phone: String, devices: Set<String> = emptySet()): Boolean =
    phone.isNotEmpty() && (restoredChats[group]?.makerPhone == MakerPhone.of(phone) || isOnly(phone, devices)) &&
        sender.isNotEmpty() && sender != appState.meAccountIdHex && restoredChats[group]?.maker == sender &&
        appState.conversations.any { it.id == group && it.isGroup && it.isReadOnlyArchive && !it.isLocalCoppiceBacked }

/** [account] now has only these [devices]. If none of them made a group that is only here to read after a restore, it stays like that. */
internal fun PersistedBetaBundle.withRestoredGroupsOver(account: String, devices: Set<String>): PersistedBetaBundle {
    if (account == appState.meAccountIdHex) return this
    val there = devices.mapTo(HashSet(), MakerPhone::of)
    val over = restoredChats.filterValues { it.maker == account && it.makerPhone !in there }.keys
    if (over.isEmpty()) return this
    return copy(appState = appState.copy(conversations = appState.conversations.map {
        if (it.id in over && it.isGroup && it.isReadOnlyArchive && !it.isLocalCoppiceBacked) it.copy(archiveDividerNote = HaydnErrorCopy.GROUP_OWNER_LOST) else it
    }))
}

/**
 * Only its owner hands out the keys of a group, with the [phone] that made it. Once that one is gone, only the phone that took
 * its place does. Whoever left the group before stays out. [devices]: those on the owner's newest signed list.
 */
internal fun PersistedBetaBundle.takesKeysFrom(sender: String, group: String, phone: String, devices: Set<String> = emptySet()): Boolean = smallGroups[group].let {
    it == null || it.ownerAccountIdHex == sender &&
        (!it.ownerLostReadOnly && it.shared.isFromOneOf(sender, setOf(phone)) || it.vault.isEmpty() && group !in archivedGroups() && isOnly(phone, devices))
}

/** With two on the list, nobody can say which one is theirs. */
private fun isOnly(phone: String, devices: Set<String>): Boolean = devices.singleOrNull()?.equals(phone, ignoreCase = true) == true

internal fun GroupSecrets.withOlderKeys(older: List<EventKind.GroupKeys.Older>, nowMs: Long): GroupSecrets =
    copy(keys = keys + older.sortedByDescending { it.number }.map { GroupKey(it.number, it.key, replacedAtMs = nowMs) })

/** The same group with what the owner sent again. This phone's own signing key stays, and so does what it read. */
internal fun GroupSecrets.withKeysAgain(new: GroupSecrets, nowMs: Long): GroupSecrets {
    val known = boxes.associateBy { it.box.id }
    val ids = new.boxes.mapTo(HashSet()) { it.box.id }
    val isSameKey = new.key.number == key.number
    val all = (keys + new.keys).distinctBy { it.number }.sortedByDescending { it.number }
    val opens = all.mapTo(HashSet()) { GroupBoxFormat.tag(it.keyHex.hexToBytes()).toHexLower() }
    return copy(
        keys = all.mapIndexed { i, each -> if (i > 0 && each.replacedAtMs == 0L) each.copy(replacedAtMs = nowMs) else each },
        boxes = new.boxes.map { box -> known[box.box.id]?.copy(gone = false, replacedAtMs = 0) ?: box } +
            boxes.filter { it.box.id !in ids }.map { if (it.replacedAtMs == 0L) it.copy(replacedAtMs = nowMs) else it },
        slot = new.slot,
        memberKeys = memberKeys + new.memberKeys, keyPhones = keyPhones + new.keyPhones,
        // What it still can't open now, although it asked since, is nothing that was for it.
        held = if (!isSameKey) held else held.filter { it.needsKeyOf.isNotEmpty() || it.heldAtMs > askedOwnerAtMs || it.tag() in opens },
        // Somebody may have come while this phone didn't have the key.
        shownWith = if (isSameKey) shownWith else 0,
        // This phone was away, and what went by meanwhile may be older than what servers keep.
        counts = if (isSameKey) counts else emptyMap(),
    )
}

@OptIn(ExperimentalEncodingApi::class)
private fun HeldPost.tag(): String = GroupBoxFormat.tagOf(Base64.decode(message))?.toHexLower().orEmpty()

/** A member misses the group's key, says that they have it, left, or shares the maker's previous list. */
internal suspend fun AndroidHaydnBetaController.receiveGroupAsk(sender: String, ask: EventKind.GroupAsk) {
    val group = ask.groupId
    val meta = bundle.openGroups().firstOrNull { it.groupIdHex == group } ?: return
    val me = bundle.appState.meAccountIdHex
    if (meta.ownerAccountIdHex != me || sender !in meta.memberAccountIds) return
    if (ask.left == true) {
        commitBundle(bundle.withMemberLeft(group, sender, PlatformCrypto.nowEpochMillis()).withoutWaitingKeys(group, sender))
        settleCallIn(group)
        return postInBackground(group)
    }
    ask.list?.let { return takeOldList(meta, it) }
    if (meta.keysFor(sender) == null) return
    val there = ask.has?.let { meta.shared.withSlotThere(sender, it) }
    if (there != null) return commitBundle(bundle.withSecrets(group) { there })
    commitBundle(bundle.withKeysFor(group, listOf(sender)))
    deliverInBackground(listOf(sender))
}

private fun AndroidHaydnBetaController.takeOldList(meta: SmallGroupMeta, old: EventKind.GroupAsk.OldList) {
    val group = meta.groupIdHex
    val roster = rosterFrom(group, old) ?: return
    val next = bundle.withOldList(group, roster, PlatformCrypto.nowEpochMillis())
    if (next === bundle) return
    commitBundle(next)
    if (next.smallGroups[group]?.shared?.plans?.isEmpty == false) {
        settleCallIn(group)
        postInBackground(group)
    }
}

/**
 * Only ever takes out people who are here because the saved contact list named them, and never adds anybody.
 */
internal fun PersistedBetaBundle.withOldList(group: String, roster: GroupRoster, nowMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val shared = meta.shared
    if (shared.savedListNumber == 0L || roster.number <= shared.savedListNumber) return this
    val onList = roster.members.mapTo(HashSet()) { it.account }
    val out = (shared.again - onList).intersect(meta.memberAccountIds.toSet())
    if (out.isEmpty()) return withSecrets(group) { it.copy(savedListNumber = roster.number) }
    val names = meta.memberDisplayNames.filterKeys { it in meta.memberAccountIds && it !in out }
    val notices = out.map { "${meta.memberDisplayNames[it] ?: "Somebody"} is no longer in this group." }
    return out.fold(withMembers(group, meta.title, names, notices, nowMs)) { next, account ->
        next.withoutWaitingKeys(group, account)
    }.withSecrets(group) {
        it.copy(savedListNumber = roster.number, plans = GroupPlans(roster = true, newKey = true, newBoxes = true))
    }
}

/** It only ever takes people out. Whoever has the old phone could sign one too, and must not bring anybody in. */
@OptIn(ExperimentalEncodingApi::class)
private fun AndroidHaydnBetaController.rosterFrom(group: String, old: EventKind.GroupAsk.OldList): GroupRoster? = runCatching {
    val me = bundle.appState.meAccountIdHex
    val ownerKey = Base64.decode(old.ownerKey)
    val letter = requireNotNull(GroupBoxFormat.open(group, old.key.hexToBytes(), old.number, Base64.decode(old.message)))
    require(letter.sender == me && letter.isSignedWith(ownerKey))
    val proof = JSONObject(requireShallowJson(old.proof))
    val list = verifyStatementJsonAndMeta(me, old.statement, previousJson = null)
    require(proof.getLong("statement_revision") == list.revision && proof.getString("device").lowercase() in list.deviceIds)
    // Not whether it has ended: the phone that signed it is gone.
    requireDeviceSignature(me, old.statement, proof, group, GroupBoxFormat.INTRO_SCOPE, GroupBoxFormat.introTranscript(group, me, ownerKey))
    (letter.letter as GroupLetter.Roster).roster
}.getOrNull()

// --- What the user changes ---

private fun AndroidHaydnBetaController.ownGroup(group: String): SmallGroupMeta {
    val meta = requireNotNull(bundle.openGroups().firstOrNull { it.groupIdHex == group }) { "Group not found." }
    require(meta.ownerAccountIdHex == bundle.appState.meAccountIdHex) { "Only the person who made this group can change it." }
    return meta
}

internal suspend fun AndroidHaydnBetaController.renameGroupInternal(group: String, title: String): Result<Unit> = changeGroup(group) { meta ->
    val clean = requireNotNull(DisplayNamePolicy.clean(title)) { "Enter a group name." }
    if (clean == meta.title) bundle else bundle.withMembers(group, clean, meta.memberDisplayNames, listOf("You named the group “$clean”."), PlatformCrypto.nowEpochMillis())
        .withSecrets(group) { it.copy(plans = it.plans.copy(roster = true)) }
}

internal suspend fun AndroidHaydnBetaController.addToGroupInternal(group: String, chats: List<String>): Result<Unit> = changeGroup(group) { meta ->
    val people = chats.distinct().map { id ->
        val chat = requireNotNull(bundle.appState.conversations.firstOrNull { it.id == id && !it.isGroup && !it.isReadOnlyArchive }) { "One of the selected chats is no longer available." }
        require(ensureConversationAuthorizedForSend(id).enrollmentComplete) { "Wait for ${chat.title}’s chat to finish setting up first." }
        chat
    }.filter { it.peerAccountIdHex !in meta.memberAccountIds }
    require(people.isNotEmpty()) { "They are in this group already." }
    require(meta.memberAccountIds.size + people.size <= GROUP_LIMIT) { "A group can have up to $GROUP_LIMIT people." }
    val accounts = meta.memberAccountIds + people.map { it.peerAccountIdHex }
    val names = accounts.zip(DisplayNamePolicy.distinct(meta.memberAccountIds.map { meta.memberDisplayNames[it] ?: "Member" } + people.map { it.title })).toMap()
    bundle.withMembers(group, meta.title, names, people.map { "You added ${names[it.peerAccountIdHex]}." }, PlatformCrypto.nowEpochMillis())
        .withSecrets(group) {
            it.copy(
                again = it.again - people.map { chat -> chat.peerAccountIdHex }.toSet(),
                plans = it.plans.copy(roster = true, newKey = true),
                letIn = it.letIn + people.associate { chat -> chat.peerAccountIdHex to phoneIn(bundle.conversationMeta.getValue(chat.id)) },
            )
        }
}

internal suspend fun AndroidHaydnBetaController.removeFromGroupInternal(group: String, account: String): Result<Unit> = changeGroup(group) { meta ->
    require(account != meta.ownerAccountIdHex && account in meta.memberAccountIds) { "They are not in this group." }
    val name = meta.memberDisplayNames[account] ?: "Somebody"
    bundle.withMembers(group, meta.title, meta.memberDisplayNames.filterKeys { it in meta.memberAccountIds && it != account }, listOf("You removed $name."), PlatformCrypto.nowEpochMillis())
        .withoutWaitingKeys(group, account)
        .withSecrets(group) { it.copy(plans = GroupPlans(roster = true, newKey = true, newBoxes = true)) }
}

private fun PersistedBetaBundle.withoutWaitingKeys(group: String, account: String): PersistedBetaBundle =
    waitingGroupEvents[account].orEmpty().filter { it.groupIdHex == group }.fold(this) { next, event -> next.withoutWaiting(account, event) }

private suspend fun AndroidHaydnBetaController.changeGroup(group: String, change: suspend (SmallGroupMeta) -> PersistedBetaBundle): Result<Unit> = urgentTx {
    runCatching {
        val next = change(ownGroup(group))
        if (next != bundle) {
            commitBundle(next)
            settleCallIn(group)
            postInBackground(group)
        }
    }
}

/** Before the account is deleted. Whoever can't be told now sees it when they next write to this account. */
internal suspend fun AndroidHaydnBetaController.leaveGroups() {
    for (group in bundle.openGroups().map { it.groupIdHex }) runCatching {
        leaveGroupInternal(group).getOrThrow()
        postToBoxes(group)
    }
}

/** The phone at the other end of [chat]. A new phone can be here before the record that it is in. */
internal fun AndroidHaydnBetaController.phoneIn(chat: ConversationCryptoMeta): KeyPhone {
    val record = bundle.peerStatementsJson[chat.peerAccountIdHex]?.let { verifyStatementJsonAndMeta(chat.peerAccountIdHex, it, previousJson = null) }
    return KeyPhone(chat.peerDeviceIdHex, record?.run { if (deviceIds.any { it.equals(chat.peerDeviceIdHex, ignoreCase = true) }) revision else revision + 1 } ?: 0)
}

/**
 * The phone of [account], with which the user let them into their own [group], was replaced. Whoever has the old one must not
 * read on. The new one gets the key once the chat with it is set up, see [inviteNewMembers].
 */
private fun PersistedBetaBundle.withoutReplacedPhone(group: String, account: String, atMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group]?.takeIf { account in it.memberAccountIds && account != it.ownerAccountIdHex } ?: return this
    val name = meta.memberDisplayNames[account] ?: "Somebody"
    val notice = "$name has a new phone and is in again once your chat with them is set up there. If it isn’t theirs, take $name out."
    return withMembers(group, meta.title, meta.memberDisplayNames, listOf(notice), atMs)
        .withoutWaitingKeys(group, account)
        .withSecrets(group) { it.withoutSlot(account).copy(plans = GroupPlans(roster = true, newKey = true, newBoxes = true)) }
}

/**
 * [account] now has only these [devices], according to its record number [revision]. Whoever copied a phone that isn't among
 * them can still write into the boxes, but nothing counts that is signed with a key of that phone. Without its owner's phone a
 * group can only be read, also if there is a chat with a new phone already.
 */
internal fun PersistedBetaBundle.withoutKeysOfGonePhones(account: String, devices: Set<String>, revision: Long): PersistedBetaBundle {
    val cut = groupsCutOff(account, devices, revision)
    val waiting = heldGroups.filterNot { it.ownerAccountIdHex == account && it.shared.isFromGonePhone(account, devices, revision) }
    if (cut.isEmpty() && waiting.size == heldGroups.size) return this
    return cut.fold(copy(heldGroups = waiting)) { next, group ->
        val without = next.withSecrets(group) { it.withoutKeyOfGonePhone(account, revision) }
        when (smallGroups.getValue(group).ownerAccountIdHex) {
            account -> without.withOwnerLost(group)
            appState.meAccountIdHex -> without.withoutReplacedPhone(group, account, PlatformCrypto.nowEpochMillis())
            else -> without
        }
    }
}

internal fun PersistedBetaBundle.groupsCutOff(account: String, devices: Set<String>, revision: Long): Set<String> =
    smallGroups.filterValues { it.shared.isFromGonePhone(account, devices, revision) }.keys

/** Saves [next], which has the newest record of [account] that this phone knows, and ends what a removed phone of theirs could do. */
internal fun AndroidHaydnBetaController.commitWithRecordOf(account: String, next: PersistedBetaBundle) {
    val record = next.peerStatementsJson[account]?.let { verifyStatementJsonAndMeta(account, it, previousJson = null) } ?: return commitBundle(next)
    val cut = next.groupsCutOff(account, record.deviceIds, record.revision)
    commitBundle(next.withoutKeysOfGonePhones(account, record.deviceIds, record.revision).withRestoredGroupsOver(account, record.deviceIds))
    cut.forEach { settleCallIn(it, gone = account) }
}

/** The others hear of it, and the owner's phone then makes a key without this one. If the owner leaves, the group is over. */
internal suspend fun AndroidHaydnBetaController.leaveGroupInternal(group: String): Result<Unit> = urgentTx {
    runCatching {
        val meta = requireNotNull(bundle.openGroups().firstOrNull { it.groupIdHex == group }) { "Group not found." }
        val now = PlatformCrypto.nowEpochMillis()
        val told = meta.shared.withLetter(group, bundle.appState.meAccountIdHex, GroupLetter.Leave, now, introFor(group))
        val note = if (meta.ownerAccountIdHex == bundle.appState.meAccountIdHex) "You closed this group." else "You left this group."
        commitBundle(
            bundle.withoutGroup(group, note).withSecrets(group) { it.copy(boxes = told.boxes, posts = told.posts.takeLast(1).filter { _ -> told.posts.size > meta.shared.posts.size }) },
        )
        settleCallIn(group)
        postInBackground(group)
    }
}
