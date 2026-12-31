package chat.haydn.shared

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/** A locked phone keeps no opened keys in memory, and loses nothing by that. */
class KeysAtLockTest {
    private class Phone(val lockedAfter: Int, val screenOnAfter: Int = Int.MAX_VALUE, val unlockedAfter: Int = Int.MAX_VALUE, val accountsFreeAfter: Int = 0) {
        val did = CopyOnWriteArrayList<String>()
        val pauses = CopyOnWriteArrayList<Long>()

        fun run() = runBlocking {
            val scope = CoroutineScope(coroutineContext)
            KeysAtLock(
                scope,
                isLocked = { pauses.size in lockedAfter until unlockedAfter },
                isScreenOn = { pauses.size >= screenOnAfter },
                forgetKeys = { did += "forgot" },
                closeAccounts = { (pauses.size >= accountsFreeAfter).also { did += if (it) "closed" else "busy" } },
                pause = { pauses += it; check(pauses.size < 100) },
            ).screenWentOff()
            coroutineContext.job.children.toList().joinAll()
        }
    }

    @Test
    fun keys_go_as_soon_as_the_phone_is_locked() {
        assertEquals(listOf("forgot", "closed"), Phone(lockedAfter = 0).apply { run() }.did.toList())
        val later = Phone(lockedAfter = 10).apply { run() }
        assertEquals(listOf("forgot", "closed"), later.did.toList())
        assertEquals(500L, later.pauses.first())
        assertTrue(later.pauses.all { it <= KeysAtLock.AGAIN_MS })
    }

    @Test
    fun nothing_goes_while_somebody_uses_the_phone() =
        assertEquals(emptyList(), Phone(lockedAfter = 5, screenOnAfter = 2).apply { run() }.did.toList())

    @Test
    fun accounts_stay_open_for_a_call_and_go_after_it() {
        assertEquals(listOf("forgot", "busy", "busy", "closed"), Phone(lockedAfter = 0, accountsFreeAfter = 2).apply { run() }.did.toList())
        assertEquals(listOf("forgot", "busy", "busy"), Phone(lockedAfter = 0, accountsFreeAfter = 9, unlockedAfter = 2).apply { run() }.did.toList(), "and stop trying once the phone is unlocked")
    }

    @Test
    fun an_error_doesnt_keep_the_accounts_open() = runBlocking {
        val closed = CompletableDeferred<Unit>()
        KeysAtLock(CoroutineScope(coroutineContext), { !closed.isCompleted }, { false }, { error("no") }, { closed.complete(Unit) }).screenWentOff()
        closed.await()
    }

    @Test
    fun the_newest_time_counts() = runBlocking {
        var began = 0
        val lock = KeysAtLock(CoroutineScope(coroutineContext), { true }, { false }, { began++; if (began == 1) awaitCancellation() }, { true })
        lock.screenWentOff()
        yield()
        lock.screenWentOff()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(2, began)
    }

    @Test
    fun not_where_a_face_doesnt_open_them_again() =
        assertEquals((28..30) + (35..40), (28..40).filter(KeysAtLock::mayForget))

    private class Thing : AutoCloseable {
        var isClosed = false
        override fun close() { isClosed = true }
    }

    @Test
    fun only_accounts_that_nobody_needs_are_closed() {
        var nowMs = 0L
        val room = SdkRoom(now = { nowMs })
        val things = HashMap<String, Thing>()
        fun use(name: String, work: () -> Unit = {}) =
            room.useKept("account", name, name, 3, make = { Thing().also { things[name] = it } }, isBroken = { false }) { work() }
        use("chat"); use("space"); nowMs = 1_000; use("file")
        nowMs = 5_000
        assertFalse(room.closeUnused(4_500, except = setOf("space")))
        assertEquals(setOf("chat"), things.filterValues { it.isClosed }.keys)
        use("file") {
            nowMs = 50_000
            assertFalse(room.closeUnused(4_500, except = emptySet()))
            assertFalse(things.getValue("file").isClosed, "it signs just now")
        }
        assertFalse(room.closeUnused(4_500, except = emptySet()), "it was used just now")
        assertTrue(room.closeUnused(4_500, except = setOf("space", "file")), "nothing else is left")
        nowMs = 54_500
        assertTrue(room.closeUnused(4_500, except = emptySet()))
        assertEquals(0, room.taken)
        use("chat")
        assertFalse(things.getValue("chat").isClosed, "it opens again")
    }

    @Test
    fun accounts_of_spaces_that_alert_stay() {
        fun space(id: String, alerts: SpaceAlerts) = BetaSpace(SpaceManifestInfo(spaceId = id, name = id), activeHubUrl = "https://one", alerts = alerts)
        fun account(id: String) = SpaceAccount("", keys = testMe.copy(namespace = "of $id"))
        val bundle = PersistedBetaBundle(
            appState = HaydnAppState(isOnboarded = true, spaces = listOf(space("a", SpaceAlerts.ALL), space("b", SpaceAlerts.NONE))),
            spaceAccounts = mapOf("a" to account("a"), "b" to account("b")),
        )
        assertEquals(setOf("of a"), accountsThatAlert(bundle))
    }
}
