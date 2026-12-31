package chat.haydn.shared

import java.util.IdentityHashMap
import org.coppice.client.CoppiceFailure

/*
 * The SDK opens at most 8 things in the whole app: accounts, chats, the owner's keys of a chat, and requests to be let into one.
 * It refuses the ninth with "busy", also if one of the others is only kept open to be faster next time.
 *
 * So everything that is opened goes through here. If there is no room, the account that wasn't used for longest is closed. If all
 * are in use, it waits until one of them is closed.
 */
internal class SdkRoom(
    private val most: Int = 8,
    private val waitMs: Long = 30_000,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Kept(val id: String, val thing: AutoCloseable, var users: Int = 0, var usedAtMs: Long = 0)

    private val lock = Object()
    /** Only what kind of thing it is. */
    private val opened = IdentityHashMap<AutoCloseable, String>()
    private var opening = 0
    /** By name. The one that wasn't used for longest is first. */
    private val kept = LinkedHashMap<String, Kept>()
    private val closing = HashSet<String>()

    /** Everything that takes a place, for the log. */
    override fun toString(): String = synchronized(lock) {
        (opened.values.groupingBy { it }.eachCount().map { (kind, count) -> "$count $kind" } + "$opening being opened").joinToString()
    }

    val taken: Int get() = synchronized(lock) { opened.size + opening }

    /**
     * Whoever calls this has to [close] it, see [use]. It leaves [free] places for others. That is for what can wait, because what
     * holds one place already and needs another one must always get it.
     */
    fun <T : AutoCloseable> open(kind: String, free: Int = 0, make: () -> T): T {
        val until = now() + waitMs
        while (true) {
            takePlace(kind, free, until)
            val from = now()
            val thing = try {
                make()
            } catch (e: Throwable) {
                synchronized(lock) { opening--; lock.notifyAll() }
                // Then something is open that isn't known here.
                if ((e as? CoppiceFailure)?.code != BUSY) throw e
                log("The SDK refused to open: $kind. Known to be open: $this")
                if (now() >= until) throw e
                if (!closeOneNotInUse()) synchronized(lock) { lock.wait(RETRY_MS) }
                continue
            }
            synchronized(lock) { opening--; opened[thing] = kind }
            log("Opened in ${now() - from} ms: $kind")
            return thing
        }
    }

    /** Says whether its place is free now. Never throws, because nobody could do anything about it. */
    fun close(thing: AutoCloseable): Boolean {
        try {
            thing.close()
        } catch (e: CoppiceFailure) {
            // From inside a call of the SDK it can't be closed. It keeps its place until somebody else needs that.
            if (e.code == REENTRANT) {
                log("Couldn't be closed from inside a call: ${synchronized(lock) { opened[thing] }}")
                synchronized(lock) { if (thing in opened) kept["left ${System.identityHashCode(thing)}"] = Kept("", thing) }
                return false
            }
        } catch (_: Exception) {
            // The SDK has let go of it anyway.
        }
        synchronized(lock) { opened.remove(thing); lock.notifyAll() }
        return true
    }

    inline fun <T : AutoCloseable, R> use(kind: String, free: Int = 0, noinline make: () -> T, block: (T) -> R): R {
        val thing = open(kind, free, make)
        try {
            return block(thing)
        } finally {
            close(thing)
        }
    }

    /** One that stays open afterwards, but not more than [atMost] of them. One with another [id] under this [name] is closed first. */
    @Suppress("UNCHECKED_CAST")
    fun <T : AutoCloseable, R> useKept(kind: String, name: String, id: String, atMost: Int, make: () -> T, isBroken: (Throwable) -> Boolean, block: (T) -> R): R {
        val found = synchronized(lock) {
            waitWhileClosing(name)
            // It goes to the end.
            kept[name]?.takeIf { it.id == id }?.also { kept.remove(name); kept[name] = it; it.users++ }
        }
        val one = found ?: run {
            closeKept(name)
            while (synchronized(lock) { kept.size } >= atMost) if (!closeOneNotInUse()) break
            Kept(id, open(kind, make = make), users = 1).also { synchronized(lock) { kept[name] = it } }
        }
        var broken = false
        try {
            return block(one.thing as T)
        } catch (e: Throwable) {
            broken = isBroken(e)
            throw e
        } finally {
            synchronized(lock) { one.users--; one.usedAtMs = now(); lock.notifyAll() }
            if (broken) closeKept(name)
        }
    }

    /** Afterwards it isn't open, also if somebody else was just closing it. */
    fun closeKept(name: String) {
        val one = synchronized(lock) {
            waitWhileClosing(name)
            kept.remove(name)?.also { closing += name }
        } ?: return
        close(name, one)
    }

    fun closeAllKept() = synchronized(lock) { kept.keys.toList() }.forEach(::closeKept)

    /** Those that nobody used for [ms], but none of [except]. False if some are left that it may close later. */
    fun closeUnused(ms: Long, except: Set<String>): Boolean {
        val unused = synchronized(lock) { kept.filter { (name, one) -> name !in except && one.users == 0 && now() - one.usedAtMs >= ms }.keys }
        for (name in unused) {
            val one = synchronized(lock) { kept[name]?.takeIf { it.users == 0 }?.also { kept.remove(name); closing += name } } ?: continue
            close(name, one)
        }
        return synchronized(lock) { kept.keys.all { it in except } }
    }

    private fun close(name: String, one: Kept): Boolean = try {
        close(one.thing)
    } finally {
        synchronized(lock) { closing -= name; lock.notifyAll() }
    }

    private fun waitWhileClosing(name: String) {
        while (name in closing) lock.wait()
    }

    private fun takePlace(kind: String, free: Int, until: Long) {
        var waited = false
        while (true) {
            synchronized(lock) {
                if (opened.size + opening < most - free) {
                    opening++
                    return
                }
            }
            if (closeOneNotInUse()) continue
            if (!waited) log("No room for: $kind. Open: $this")
            waited = true
            synchronized(lock) {
                val left = until - now()
                if (left <= 0) {
                    log("Gave up waiting for room for: $kind. Open: $this")
                    throw CoppiceFailure(3, BUSY)
                }
                if (opened.size + opening >= most - free) lock.wait(minOf(left, RETRY_MS))
            }
        }
    }

    private fun closeOneNotInUse(): Boolean {
        val (name, one) = synchronized(lock) {
            val first = kept.entries.firstOrNull { it.value.users == 0 } ?: return false
            (first.key to first.value).also { kept.remove(it.first); closing += it.first }
        }
        return close(name, one)
    }

    private companion object {
        const val BUSY = "busy"
        const val REENTRANT = "reentrant"
        const val RETRY_MS = 200L
    }
}
