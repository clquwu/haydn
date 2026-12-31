package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/* What phones do with nodes while no server of a group answers. The rules are in `GroupsOnNodes.kt`. */

private const val MINUTE_MS = 60_000L
private const val DAY_MS = 24 * 60 * MINUTE_MS
/** The group on the screen. */
private const val READ_OPEN_AGAIN_MS = 5_000L
private const val READ_OLD_KEY_AGAIN_MS = 5 * MINUTE_MS
private const val TRY_AGAIN_MS = 20_000L
/** For the second copies, and for those that nodes forget. */
private const val SEND_AGAIN_MS = 10 * MINUTE_MS
/** Saved this often, so it is still known after a restart. */
private const val SAVE_AFTER_MS = 30 * MINUTE_MS
private const val COPIES = 2
/** While only nodes can tell that somebody was removed, one of them alone could hide it. */
private const val BELIEVE_FROM = 2
private const val MOST_AT_ONCE = 8
/** As many as the delivery store holds. Then it stops reading until they were taken. */
private const val FULL_BOX = 64
private const val MOST_LOOKS = 50
private const val MOST_OWN = 500

/** What is only remembered while the app runs. */
internal class GroupsOnNodes {
    val writing = ConcurrentHashMap<String, Mutex>()
    val budget = NodeBudget()
    /** By inbox. */
    val readAtMs = ConcurrentHashMap<String, Long>()
    val sentAtMs = ConcurrentHashMap<String, Long>()
    /** By group. */
    val triedAtMs = ConcurrentHashMap<String, Long>()
    /** This phone's own letters, so that it doesn't alert about them while it is locked. */
    val own: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** By inbox, the last letter that a locked phone knows of. */
    val toldUpTo = ConcurrentHashMap<String, Long>()
    /** Groups with letters that came while the phone was locked. */
    val came: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** By wake channel. For a locked phone, which can't open the saved state. */
    @Volatile var whileLocked: Map<String, LockedGroup> = emptyMap()

    /** The account is erased. What was left on nodes still counts for how much they take. */
    fun forget() {
        for (all in listOf(readAtMs, sentAtMs, triedAtMs, toldUpTo)) all.clear()
        own.clear()
        came.clear()
        whileLocked = emptyMap()
    }
}

internal class LockedGroup(val group: String, val secret: String, val servers: List<String>)

private class Look(val group: String, val key: Long, val secret: String) {
    val box = nodeBox(secret, writes = false)
}

private fun GroupKey.nodeSecret() = GroupBoxFormat.nodeSecret(keyHex.hexToBytes())

private fun AndroidHaydnBetaController.log(text: String) {
    if (testBuild) android.util.Log.i("HaydnQuilibrium", text)
}

/** Whether the last request to [server] failed, or found nobody to pass it on. One that the user didn't allow is never asked, so nobody knows. */
private fun AndroidHaydnBetaController.isSilent(server: String): Boolean = mayContact(server) && OhttpRoutingPolicy.normalizeOrigin(server).let {
    serverOutages.isSilent(it) || serverOutages.isAlone(it, PlatformCrypto.nowEpochMillis())
}

internal fun AndroidHaydnBetaController.isCutOff(group: SmallGroupMeta): Boolean = group.shared.isCutOff(PlatformCrypto.nowEpochMillis(), ::isSilent)

/** A call in a group only goes through its servers. */
internal fun AndroidHaydnBetaController.needServerForCall(group: SmallGroupMeta) {
    val boxes = group.shared.current.filterNot { it.gone }
    if (boxes.isEmpty() || !boxes.all { isSilent(it.box.server) }) return
    log("no call in a group without servers")
    error(GROUP_CALL_NEEDS_SERVER)
}

/** Asking [server] again would only take time, while nodes have what is new. */
internal fun AndroidHaydnBetaController.waitsForNodesInstead(group: String, server: String): Boolean =
    wantsQuilibrium() && serverOutages.isSilentNow(OhttpRoutingPolicy.normalizeOrigin(server), PlatformCrypto.nowEpochMillis()) &&
        bundle.smallGroups[group]?.let(::isCutOff) == true

/** Whether this phone may still write, see [WithoutServers]. */
internal fun AndroidHaydnBetaController.goesOnOverNodes(group: SmallGroupMeta): Boolean {
    val secrets = group.shared ?: return false
    return wantsQuilibrium() && isCutOff(group) &&
        WithoutServers.goesOn(secrets.serversSaidAtMs.takeIf { it > 0 }, secrets.nodesSaidAtMs.takeIf { it > 0 }, PlatformCrypto.nowEpochMillis())
}

/** What the delivery store has to keep. */
internal fun AndroidHaydnBetaController.groupBoxesOnNodes(): Set<String> {
    if (!wantsQuilibrium()) return emptySet()
    val now = PlatformCrypto.nowEpochMillis()
    return bundle.smallGroups.values.mapNotNull { it.shared }.filter { it.onNodesAtMs != 0L && now - it.onNodesAtMs in 0 until DAY_MS }
        .flatMapTo(HashSet()) { secrets -> secrets.keysOnNodes(now).flatMap { key -> key.nodeSecret().let { listOf(nodeBox(it, true), nodeBox(it, false)) } } }
}

/** After a round with the servers. */
internal fun AndroidHaydnBetaController.noteServersOfGroups() {
    val now = PlatformCrypto.nowEpochMillis()
    val heard = bundle.openGroups().filter { group ->
        now - group.shared.serversSaidAtMs !in 0 until SAVE_AFTER_MS &&
            group.shared.current.any { !it.gone && mayContact(it.box.server) && !isSilent(it.box.server) }
    }
    if (heard.isNotEmpty()) commitBundle(heard.fold(bundle) { next, group -> next.withSecrets(group.groupIdHex) { it.copy(serversSaidAtMs = now) } })
}

// --- Reading ---

private fun AndroidHaydnBetaController.isDue(group: SmallGroupMeta, look: Look, isCurrent: Boolean, now: Long): Boolean {
    val id = group.groupIdHex
    val newest = bundle.appState.conversations.firstOrNull { it.id == id }?.messages?.maxOfOrNull { it.createdAtMs } ?: 0L
    val wait = when {
        !isCurrent -> READ_OLD_KEY_AGAIN_MS
        id == foregroundThreadConversationId -> READ_OPEN_AGAIN_MS
        else -> readAgainAfterMs(serversTell = false, now - newest)
    }
    return id in groupsOnNodes.came || now - (groupsOnNodes.readAtMs[look.box] ?: 0L) !in 0 until wait
}

private fun AndroidHaydnBetaController.looksOf(group: SmallGroupMeta, now: Long): List<Look> {
    val keys = group.shared.keysOnNodes(now)
    return keys.map { Look(group.groupIdHex, it.number, it.nodeSecret()) }.filterIndexed { i, look -> isDue(group, look, isCurrent = i == 0, now) }
}

/** Whether a group has to be read or written on nodes now, so that an open app doesn't wait for a server's news instead. */
internal fun AndroidHaydnBetaController.groupsAreDueOnNodes(): Boolean {
    if (!wantsQuilibrium()) return false
    val now = PlatformCrypto.nowEpochMillis()
    return bundle.openGroups().filter(::isCutOff).any { looksOf(it, now).isNotEmpty() || (hasLettersForNodes(it) && isTimeToTry(it.groupIdHex, now)) }
}

private fun AndroidHaydnBetaController.hasLettersForNodes(group: SmallGroupMeta) = goesOnOverNodes(group) && group.shared.postsForNodes(::isSilent).isNotEmpty()

private fun AndroidHaydnBetaController.isTimeToTry(group: String, now: Long) = now - (groupsOnNodes.triedAtMs[group] ?: 0L) !in 0 until TRY_AGAIN_MS

/** Reads and writes for the groups that are cut off. What doesn't work now is tried again in the next round. */
internal suspend fun AndroidHaydnBetaController.syncGroupsOnNodes() = try {
    readAndWriteOnNodes()
} catch (e: IOException) {
    log("groups wait for the next round: ${e.message}")
}

private suspend fun AndroidHaydnBetaController.readAndWriteOnNodes() {
    val memory = groupsOnNodes
    val groups = serializedTx {
        val app = bundle.appState
        if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || stateStore.needsReload || !wantsQuilibrium()) return@serializedTx emptyList()
        // Also those that the user left and nobody heard of yet.
        val cutOff = bundle.smallGroups.values.filter { isCutOff(it) }
        val open = bundle.openGroups().mapTo(HashSet()) { it.groupIdHex }
        cutOff.filter { it.groupIdHex in open }.forEach(::beginOnNodes)
        cutOff.map { it.groupIdHex }.filter { it in open || bundle.smallGroups[it]?.shared?.posts?.isNotEmpty() == true }
    }
    if (groups.isEmpty()) return
    val looked = HashSet<String>()
    val complete = HashMap<String, Look>()
    // A letter can bring the next key, and with it another inbox.
    for (round in 0 until MOST_LOOKS) {
        val looks = serializedTx {
            val now = PlatformCrypto.nowEpochMillis()
            bundle.openGroups().filter { it.groupIdHex in groups }.flatMap { looksOf(it, now) }.filter { it.box !in looked }.onEach {
                quilibrium.setLetterbox(it.box, it.secret, isOwner = false, newsNodes(knownNodes(), it.secret), copies = 1)
            }
        }
        if (looks.isEmpty()) break
        val found = try {
            withContext(Dispatchers.IO) { quilibrium.receive(looks.map { it.box }) }
        } catch (_: IOException) {
            QuilibriumRound(unread = looks.mapTo(HashSet()) { it.box })
        }
        // The oldest key first, because it brings the next one.
        for (look in looks.sortedBy { it.key }) {
            val took = takeLetters(look)
            if (took == FULL_BOX) continue
            looked += look.box
            memory.readAtMs[look.box] = PlatformCrypto.nowEpochMillis()
            if (took != null && look.box !in found.unread && (found.readFrom[look.box] ?: 0) >= BELIEVE_FROM) complete[look.group] = look
        }
    }
    serializedTx {
        memory.came -= groups.toSet()
        for ((group, look) in complete) noteNodesRead(group, look.key)
    }
    for (group in groups) {
        carryOutPlans(group)
        postToNodes(group)
    }
}

/** At the start of an outage. */
private fun AndroidHaydnBetaController.beginOnNodes(group: SmallGroupMeta) {
    val now = PlatformCrypto.nowEpochMillis()
    val secrets = group.shared
    if (now - secrets.onNodesAtMs in 0 until SAVE_AFTER_MS) return
    val isFirst = secrets.onNodesAtMs <= secrets.serversSaidAtMs
    commitBundle(bundle.withSecrets(group.groupIdHex) {
        (if (isFirst && group.ownerAccountIdHex == bundle.appState.meAccountIdHex) it.withKeyAgain(group.groupIdHex, group.ownerAccountIdHex, now) else it).copy(onNodesAtMs = now)
    })
}

/** They showed everything that was written with the current key, so also whether somebody was removed. */
private fun AndroidHaydnBetaController.noteNodesRead(group: String, key: Long) {
    val secrets = bundle.smallGroups[group]?.shared ?: return
    val now = PlatformCrypto.nowEpochMillis()
    val before = secrets.nodesSaidAtMs.takeIf { it > 0 }
    if (key != secrets.key.number || (before != null && now - before in 0 until SAVE_AFTER_MS)) return
    if (WithoutServers.showsAll(secrets.serversSaidAtMs.takeIf { it > 0 }, before, now)) commitBundle(bundle.withSecrets(group) { it.copy(nodesSaidAtMs = now) })
}

/** How many there were, or null if they couldn't be saved now. Then they stay for the next round. */
private suspend fun AndroidHaydnBetaController.takeLetters(look: Look): Int? = serializedTx {
    try {
        val letters = quilibrium.letters(look.box)
        val now = PlatformCrypto.nowEpochMillis()
        for (letter in letters) NodeLetter.decode(letter.body)?.let {
            skipUnlessUnsaved { receiveFromBox(look.group, it.letter, it.atMs.coerceIn(now - 8 * DAY_MS, now), fromNodes = true) }
        }
        if (letters.isNotEmpty()) {
            // What it brought is saved before the store forgets it.
            saveOutcomes()
            quilibrium.took(look.box, letters.last().number)
            log("took ${letters.size} letters of a group from nodes")
        }
        letters.size
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("letters of a group stay for now: ${e.javaClass.simpleName}: ${e.message}")
        null
    }
}

// --- Writing ---

/** Leaves what waits for boxes on nodes. It stays in line for the boxes. */
@OptIn(ExperimentalEncodingApi::class)
internal suspend fun AndroidHaydnBetaController.postToNodes(group: String) {
    val memory = groupsOnNodes
    class Batch(val secret: String, val posts: List<BoxPost>) {
        val box = nodeBox(secret, writes = true)
    }

    fun mark(posts: List<BoxPost>, nodes: Int) = bundle.withSecrets(group) { it.withNodes(posts.mapTo(HashSet()) { post -> post.message }, nodes) }
    memory.writing.getOrPut(group) { Mutex() }.withLock {
        while (true) {
            val batch = serializedTx {
                val meta = bundle.smallGroups[group]?.takeIf { goesOnOverNodes(it) } ?: return@serializedTx null
                val now = PlatformCrypto.nowEpochMillis()
                val waiting = meta.shared.postsForNodes(::isSilent)
                val key = waiting.firstOrNull()?.first ?: meta.shared.key.takeIf { now - (memory.sentAtMs[nodeBox(it.nodeSecret(), true)] ?: now) >= SEND_AGAIN_MS } ?: return@serializedTx null
                memory.triedAtMs[group] = now
                // Each key has its own inbox. What was handed over before is there already, and took its room then.
                val posts = waiting.takeWhile { it.first == key }.take(MOST_AT_ONCE).map { it.second }
                    .takeWhile { it.nodes == BoxPost.HANDED_TO_NODES || memory.budget.take(it.message.length / 4 * 3, now) }
                if (posts.isEmpty() && waiting.isNotEmpty()) return@serializedTx null
                val next = Batch(key.nodeSecret(), posts)
                // Known before it can be there, so that one that is deleted now isn't taken for one that nobody has.
                mark(posts, BoxPost.HANDED_TO_NODES).let { if (it != bundle) commitBundle(it) }
                val nodes = newsNodes(knownNodes(), next.secret)
                quilibrium.setLetterbox(next.box, next.secret, isOwner = true, nodes, copies = minOf(COPIES, nodes.size))
                for (post in posts) {
                    val letter = Base64.decode(post.message)
                    if (memory.own.size >= MOST_OWN) memory.own.clear()
                    memory.own += letterHash(letter)
                    quilibrium.post(next.box, NodeLetter(letter, post.createdAtMs, alerts = post.wakes == WakeKind.MESSAGE.name).encode())
                }
                next
            } ?: return@withLock
            val isThere = withContext(Dispatchers.IO) { runCatching { quilibrium.sendLetters(batch.box) }.getOrDefault(false) }
            if (!isThere) return@withLock log("no node takes letters of a group now")
            memory.sentAtMs[batch.box] = PlatformCrypto.nowEpochMillis()
            if (batch.posts.isEmpty()) return@withLock
            serializedTx { mark(batch.posts, BoxPost.ON_NODES).withPostsSettled(group).let { if (it != bundle) commitBundle(it) } }
            log("left ${batch.posts.size} letters of a group on nodes")
        }
    }
}

// --- While the phone is locked ---

/** What it needs to look then. */
internal fun AndroidHaydnBetaController.groupsToWatchOnNodes(): Map<String, LockedGroup> =
    if (!wantsQuilibrium()) emptyMap()
    else bundle.openGroups().mapNotNull { group ->
        val secrets = group.shared
        val servers = secrets.current.filterNot { it.gone }.map { it.box.server }.ifEmpty { return@mapNotNull null }
        secrets.wakeChannel()?.let { it to LockedGroup(group.groupIdHex, secrets.key.nodeSecret(), servers) }
    }.toMap()

/** The groups of these [channels] whose servers are all silent, ready to be read. */
internal fun AndroidHaydnBetaController.lockedGroupsOnNodes(channels: List<String>): Map<String, LockedGroup> =
    groupsOnNodes.whileLocked.filter { (channel, group) -> channel in channels && group.servers.all(::isSilent) }.onEach { (_, group) ->
        quilibrium.setLetterbox(nodeBox(group.secret, false), group.secret, isOwner = false, newsNodes(knownNodes(), group.secret), copies = 1)
    }

/** Whether somebody else wrote something that this phone didn't tell about yet. It can only be shown once the phone is unlocked. */
internal fun AndroidHaydnBetaController.hasNewsToTell(group: LockedGroup): Boolean {
    val memory = groupsOnNodes
    val box = nodeBox(group.secret, false)
    val new = quilibrium.letters(box).filter { it.number > (memory.toldUpTo[box] ?: 0L) }
    if (new.isEmpty()) return false
    memory.toldUpTo[box] = new.last().number
    memory.came += group.group
    return new.mapNotNull { NodeLetter.decode(it.body) }.any { it.alerts && letterHash(it.letter) !in memory.own }
}
