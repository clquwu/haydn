package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

/*
 * Somebody who is banned or removed from a Space stays in its private vaults: people have other accounts there, and no phone
 * can tell who is who. So whoever made a vault gets a line in it, with the name from the Space, and decides.
 */

/** What the phone of a vault's maker has read of the log for moderators, and the last line with those who are gone. */
@Serializable
data class VaultLeavers(
    /** By hub, when the newest entry was made there. */
    val readUntilMs: Map<String, Long> = emptyMap(),
    val lineId: String = "",
    val lineAtMs: Long = 0,
    /** Their names by their account in the Space, the last one first. */
    val names: Map<String, String> = emptyMap(),
)

private const val ONE_LINE_FOR_MS = 24L * 3_600_000
private const val MOST_NAMES = 200
private const val CLOCK_OFF_MS = 10L * 60_000

/**
 * Reads what the [log] of [hub] says since the last time. Those who are gone share one line a day, so that a hub that
 * invents bans can't fill the vault.
 */
internal fun PersistedBetaBundle.withLeaversNoted(group: String, hub: String, log: SpaceDesk, nowMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val before = meta.leavers
    val latest = nowMs + CLOCK_OFF_MS
    val since = before.readUntilMs[hub]?.takeIf { it <= latest } ?: meta.createdAtMs
    val news = log.log.filter { it.atMs in since + 1..latest }.sortedByDescending { it.atMs }
    if (news.isEmpty()) return this
    val read = before.copy(readUntilMs = before.readUntilMs + (hub to news.first().atMs))
    // What was done last to each of them counts.
    val gone = news.filter { it.whom.isNotEmpty() && it.what in setOf("ban", "kick", "unban") }.distinctBy { it.whom }.filter { it.what != "unban" }
    if (gone.isEmpty()) return copy(smallGroups = smallGroups + (group to meta.copy(leavers = read)))
    val line = before.lineId.takeIf { id -> nowMs - before.lineAtMs in 0 until ONE_LINE_FOR_MS && appState.conversations.any { chat -> chat.id == group && chat.messages.any { it.eventIdHex == id } } }
    val added = gone.associate { it.whom to (DisplayNamePolicy.clean(log.nameOf(it).orEmpty()) ?: "Somebody") }
    val names = (added + (if (line == null) emptyMap() else before.names - added.keys)).entries.take(MOST_NAMES).associate { it.toPair() }
    val said = if (names.size == 1) {
        "${names.values.first()} was ${if (gone.first().what == "ban") "banned" else "removed"} from this Space. If they are in this vault, remove them here."
    } else {
        "${names.values.toList().inWords()} were banned or removed from this Space. If any of them are in this vault, remove them here."
    }
    val notice = groupNotice(PlatformCrypto.randomBytes(16).toHexLower(), said, nowMs, clockTimeOf(nowMs)).copy(opensMembers = true)
    val noted = read.copy(lineId = notice.eventIdHex, lineAtMs = if (line == null) nowMs else before.lineAtMs, names = names)
    return copy(smallGroups = smallGroups + (group to meta.copy(leavers = noted)))
        .withChat(group) { chat -> chat.copy(messages = chat.messages.filter { it.eventIdHex != line } + notice) }
}

private fun List<String>.inWords(): String = if (size > 4) "${take(3).joinToString()} and ${size - 3} more" else "${dropLast(1).joinToString()} and ${last()}"

/** When this phone last asked about a Space, and whether every hub answered. */
internal class LeaversLooks {
    private class Look(val revision: Long, val atMs: Long, val done: Boolean)

    private val looks = ConcurrentHashMap<String, Look>()

    /** Somebody new in a large Space changes its settings too, and that must not fetch the log each time. */
    fun isDue(space: BetaSpace, nowMs: Long): Boolean = looks[space.id].let {
        it == null || nowMs - it.atMs >= PAUSE_MS && !(it.done && it.revision == space.manifest.manifestRevision)
    }

    fun looked(space: BetaSpace, nowMs: Long, done: Boolean) {
        looks[space.id] = Look(space.manifest.manifestRevision, nowMs, done)
    }

    fun lookAgain(spaceId: String) {
        looks.remove(spaceId)
    }

    private companion object {
        const val PAUSE_MS = 5L * 60_000
    }
}

/** For the vaults that this user made. Each hub only knows what was done there. */
internal suspend fun AndroidHaydnBetaController.lookForLeavers() {
    val now = serializedTx { bundle }
    val me = now.appState.meAccountIdHex
    val own = now.openGroups().filter { it.vault.isNotEmpty() && it.ownerAccountIdHex == me }.groupBy({ it.vault.substringBefore('/') }, { it.groupIdHex })
    for (space in now.appState.spaces) {
        val vaults = own[space.id] ?: continue
        val nowMs = SystemClock.elapsedRealtime()
        if (!leaversLooks.isDue(space, nowMs)) continue
        var done = true
        for (hub in space.hubs.ifEmpty { listOf(space.activeHubUrl) }) {
            val log = try {
                spaceClient(space.id).desk(listOf(hub), space.id).second
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only moderators can read it, and whoever isn't one any more has nothing to wait for.
                if ((e as? SpaceHttpStatusException)?.statusCode !in listOf(403, 404)) done = false
                continue
            }
            serializedTx {
                val next = vaults.fold(bundle) { all, group -> all.withLeaversNoted(group, hub, log, PlatformCrypto.nowEpochMillis()) }
                if (next != bundle && bundle.appState.meAccountIdHex == me) commitBundle(next)
            }
        }
        leaversLooks.looked(space, nowMs, done)
    }
}

/** The vaults of a Space that this user is in, except those that they made: without them, those would be over for everybody. */
internal fun PersistedBetaBundle.vaultsToLeave(spaceId: String): List<String> = openGroups()
    .filter { it.vaultAdmin.isNotEmpty() && it.vault.substringBefore('/') == spaceId && it.ownerAccountIdHex != appState.meAccountIdHex }
    .map { it.groupIdHex }
