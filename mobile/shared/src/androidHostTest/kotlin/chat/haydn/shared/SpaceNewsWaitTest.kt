package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** When the servers of Spaces hear from this phone by itself. Otherwise the time would show whose accounts these are. */
class SpaceNewsWaitTest {
    private val second = 1_000L
    private val minute = 60 * second
    private val a = "https://a.example"
    private val b = "https://b.example"

    private fun waits(times: Int = 500, startMs: Long = 0L) = List(times) { SpaceNewsWait(random = Random(it)).apply { follow(1, startMs) } }

    @Test
    fun afterAStartEachServerHasItsOwnTime() {
        val phones = waits(startMs = 7 * minute)
        val times = phones.map { it.leftMs(a, 7 * minute) to it.leftMs(b, 7 * minute) }
        for (part in listOf(times.map { it.first }, times.map { it.second })) {
            assertTrue(part.all { it in minute..15 * minute })
            assertTrue(part.min() < 2 * minute && part.max() > 14 * minute)
        }
        assertTrue(times.count { (one, other) -> kotlin.math.abs(one - other) > minute } > 350)
        val one = phones.first()
        val left = one.leftMs(a, 7 * minute)
        assertEquals(left - 30 * second, one.leftMs(a, 7 * minute + 30 * second), "its time stays")
        assertEquals(0L, one.leftMs(a, 7 * minute + left))
    }

    @Test
    fun aNewNetworkStartsTheWaitAgain() {
        for (phone in waits()) {
            phone.leftMs(a, 0)
            phone.asks(a)
            assertEquals(0L, phone.leftMs(a, 20 * minute), "the server may close the connection as often as it likes")
            phone.follow(1, 21 * minute)
            assertEquals(0L, phone.leftMs(a, 21 * minute), "that is the same network")
            phone.follow(2, 22 * minute)
            assertTrue(phone.leftMs(a, 22 * minute) in minute..15 * minute)
        }
    }

    @Test
    fun aNetworkThatKeepsChangingDoesNotPutItOffForEver() {
        for (phone in waits(200)) {
            var network = 1
            var askedAtMs: Long? = null
            for (now in 0L..16 * minute step 20 * second) {
                if (askedAtMs == null && phone.leftMs(a, now) == 0L) askedAtMs = now
                phone.follow(++network, now)
            }
            assertEquals(15 * minute, askedAtMs)
        }
        // One change in the middle leaves it its quiet minute, and the latest time stays.
        for (phone in waits()) {
            phone.leftMs(a, 0)
            phone.follow(2, 5 * minute)
            assertTrue(phone.leftMs(a, 5 * minute) in minute..10 * minute)
        }
        // Away for long: when it comes back, nobody waited all the time.
        for (phone in waits()) {
            phone.leftMs(a, 0)
            phone.follow(2, 40 * minute)
            assertTrue(phone.leftMs(a, 40 * minute) in minute..15 * minute)
        }
    }

    @Test
    fun whoeverOpensTheSpacesWaitsForNothingUntilTheNextStart() {
        val phone = waits(1).single()
        assertEquals(minute, phone.quietMs(0))
        assertTrue(phone.asideMs() >= 5 * second)
        phone.open()
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(phone.leftMs(a, 0), phone.leftMs(b, 0), phone.quietMs(0), phone.asideMs()))
        phone.follow(2, minute)
        assertTrue(phone.leftMs(a, minute) >= minute && phone.quietMs(minute) == minute)
        val inTests = SpaceNewsWait(0, 0).apply { follow(1, 0) }
        assertEquals(listOf(0L, 0L, 0L), listOf(inTests.leftMs(a, 0), inTests.quietMs(0), inTests.asideMs()))
    }

    @Test
    fun openingTheSpacesOrAVoiceChannelEndsTheWaitAtOnce() = runTest {
        suspend fun asksAfter(phone: SpaceNewsWait, voice: Flow<Boolean>, meanwhile: suspend () -> Unit): Long {
            val began = currentTime
            coroutineScope {
                launch { meanwhile() }
                phone.awaitTurn(a, voice) { currentTime - began }
                coroutineContext.cancelChildren()
            }
            return currentTime - began
        }
        val nobody = flowOf(false)
        for (phone in waits(50)) assertTrue(asksAfter(phone, nobody) {} in minute..15 * minute)
        for (phone in waits(50)) assertEquals(10 * second, asksAfter(phone, nobody) { delay(10 * second); phone.open() })
        for (phone in waits(50)) assertEquals(20 * second, asksAfter(phone, flow { emit(false); delay(20 * second); emit(true) }) {})
    }

    private fun space(id: String, owner: String = "olga", hubs: List<String> = listOf(a)) = BetaSpace(
        SpaceManifestInfo(spaceId = id, name = id, founderAccountHex = owner, adminAccounts = listOf(owner), activeHubs = hubs), activeHubUrl = hubs.first(), me = "me",
    )

    @Test
    fun theSpaceFromTheSetupIsQuietUntilTheUserWantsItsAlerts() {
        val quiet = space("haydn").copy(isQuietFromSetup = true)
        fun watched(space: BetaSpace) = HaydnAppState(isOnboarded = true, spaces = listOf(space, space("club"))).watchedSpaces().values.flatten().map { it.id }
        assertEquals(SpaceAlerts.NONE, quiet.alertsNow)
        assertEquals(listOf("club"), watched(quiet))
        assertEquals(listOf("club", "haydn"), watched(space("haydn")), "joined by hand")
        assertEquals(listOf("club", "haydn"), watched(space("haydn", owner = "me").copy(isQuietFromSetup = true)), "its owner hears of it")
        val bundle = PersistedBetaBundle(appState = HaydnAppState(isOnboarded = true, spaces = listOf(quiet)))
        for (alerts in SpaceAlerts.entries) {
            val chosen = bundle.withSpaceAlerts("haydn", alerts).appState.spaces.single()
            assertEquals(alerts to false, chosen.alertsNow to chosen.isQuietFromSetup)
        }
    }

    /** Nor does it look whether its main server is back, or copy anything. */
    @Test
    fun theSpaceFromTheSetupIsLeftAloneAlsoLater() {
        val phone = waits(1).single()
        val quiet = space("haydn", hubs = listOf(a, b)).copy(isQuietFromSetup = true, activeHubUrl = b)
        val other = space("club", hubs = listOf(a, b))
        assertTrue(quiet.isLeftAlone(0, phone) && other.isLeftAlone(0, phone))
        assertTrue(quiet.isLeftAlone(60 * minute, phone))
        assertFalse(other.isLeftAlone(15 * minute, phone))
    }

    @Test
    fun itStaysQuietOnANewPhone() {
        val account = { SpaceAccount("secret", listOf(a)) }
        val before = PersistedBetaBundle(
            appState = HaydnAppState(isOnboarded = true, spaces = listOf(space("haydn").copy(isQuietFromSetup = true), space("club"))),
            spaceAccounts = mapOf("haydn" to account(), "club" to account()),
        )
        val list = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 1, writer = "one", spaces = before.spacesToRestore())
        assertFalse("\"quiet\":false" in Json.encodeToString(list))
        val waiting = PersistedBetaBundle().withDirectory(Json.decodeFromString(Json.encodeToString(list)), late = false, nowMs = 1)
        assertEquals(mapOf("haydn" to true, "club" to false), waiting.pendingSpaceRestores.associate { it.spaceId to it.quiet })
        // It isn't open yet, and the list is saved again.
        assertEquals(before.spacesToRestore(), waiting.spacesToRestore())
    }
}
