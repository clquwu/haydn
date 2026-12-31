package chat.haydn.shared

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A server keeps the usernames of people who were away for long. Looking one up finds nobody, and only asking for it is refused. */
class TakenUsernameTest {
    private val a = "https://a.example"
    private val b = "https://b.example"

    private fun has(name: String, vararg servers: String) = servers.map { PublishedHandleBinding(name, it, 1) }
    private fun wants(name: String, vararg servers: String, instead: String? = null) = servers.map { PendingHandlePublication(name, it, 1, "Ada", instead) }
    private fun loses(name: String, vararg servers: String) = servers.map { PendingHandleRemoval(name, it, 1) }

    private val before = PersistedBetaBundle(
        publishedHandleBindings = has("old", a, b), reconciledHandleDiscoveryOrigins = listOf(a, b), handleDiscoveryReconciled = true,
        appState = HaydnAppState(meHandle = "old", meName = "Ada", relayUrls = listOf(a, b)),
    )
    private val changing = before.copy(
        publishedHandleBindings = emptyList(), pendingHandlePublications = wants("new", a, b, instead = "old"), pendingHandleRemovals = loses("old", a, b),
        appState = before.appState.copy(meHandle = "new"),
    )

    @Test
    fun aRefusalMeansTakenAndNobodyElseIsAsked() {
        for ((first, asked) in listOf("409 Conflict" to 1, "200 OK" to 2, "500 Broken" to 2)) {
            val seen = CopyOnWriteArrayList<String>()
            fun server(name: String, answer: String) = localServer().onRequest { socket, head, _ -> seen += "$name ${head.substringBefore(' ')}"; socket.reply(answer) }
            server("one", first).use { one ->
                server("two", "409 Conflict").use { two ->
                    val relay = HttpRelayClient(listOf(one.url, two.url), autoTwoHopOhttp = false)
                    val taken = assertFailsWith<UsernameTakenException> { runBlocking { relay.registerExactHandle("new", ByteArray(2)) { "{}" } } }
                    assertEquals(listOf("one PUT", "two PUT").take(asked), seen.toList())
                    assertEquals(listOf(one.url).take(asked - 1), taken.mayHaveIt, "it said $first")
                }
            }
        }
    }

    @Test
    fun aRefusedNameIsNotAskedForAgainAndAgain() = runTest {
        suspend fun outcome(answer: () -> Unit) = wants("new", a).single().reconcile("me", canRetry = true, lookup = { null }, lookupOwn = { null }, register = { answer() })
        assertEquals(PendingHandlePublication.Outcome.TAKEN, outcome { throw UsernameTakenException() })
        assertEquals(PendingHandlePublication.Outcome.CONFIRMED, outcome { })
        assertFailsWith<IllegalStateException>("another problem is tried again later") { outcome { error("offline") } }
    }

    @Test
    fun aPhoneThatWasOffForAYearPutsItsUsernameBack() = runTest {
        suspend fun PersistedBetaBundle.lookedAt(vararg answers: Pair<String, Result<String?>>) = checkUsernames(
            answers.map { it.first }, publishedHandleBindings, nowMs = 5,
            ask = { server -> answers.toMap().getValue(server).getOrThrow()?.let { ExactHandleLookup(it, "me", originOperatorUrl = server) } },
            needsNewProof = { false }, isChosenElsewhere = { false }, renew = { _, _ -> }, onProblem = { },
        ).dropped
        val gone = before.lookedAt(a to Result.success(null), b to Result.success(null))
        assertEquals(has("old", a, b), gone)
        fun PersistedBetaBundle.back(lately: Map<String, Long> = emptyMap()) = withPutBack(gone, emptyList(), 1, lately).filter { it.isPutBack }
        assertEquals(wants("old", a, b), before.back().map { it.copy(notBeforeMs = 0) })
        assertTrue(before.back().all { it.isTime(1) })
        assertEquals(emptyList(), changing.back(), "the user removed that one")

        assertEquals(has("old", b), before.lookedAt(a to Result.success("old"), b to Result.success(null)))
        assertEquals(emptyList(), before.lookedAt(a to Result.failure(java.io.IOException()), b to Result.success("other")), "no answer says nothing, and another name stays")
        assertEquals(emptyList(), before.copy(publishedHandleBindings = emptyList()).lookedAt(a to Result.success(null)), "there was none")

        fun with(vararg devices: LinkedDeviceInfo) = before.copy(appState = before.appState.copy(linkedDevices = devices.toList()))
        val phone = LinkedDeviceInfo("01", "Phone", isCurrentDevice = true)
        assertEquals(2, with(phone).back().size)
        assertEquals(emptyList(), with(phone, LinkedDeviceInfo("02", "Browser")).back(), "it may have been removed there")
    }

    /** Or it would ask again right after the next unlock, see [OwnClock]. */
    @Test
    fun aLookWithoutAnAnswerMakesNothingUnknown() {
        fun PersistedBetaBundle.after(answered: Set<String>, published: List<PublishedHandleBinding> = publishedHandleBindings) =
            withUsernames(UsernameCheck(published, answered, emptyList()), listOf(a, b), 5, emptyMap())
        assertFalse(before.hasUrgentOwnWork())
        for (answered in listOf(emptySet(), setOf(a), setOf(a, b))) {
            val after = before.after(answered)
            assertEquals(before, after, "$answered")
            assertFalse(after.hasUrgentOwnWork())
        }
        val none = before.copy(publishedHandleBindings = emptyList(), reconciledHandleDiscoveryOrigins = emptyList(), appState = before.appState.copy(meHandle = ""))
        assertFalse(none.after(emptySet()).hasUrgentOwnWork(), "a new account that never got an answer")

        // After a restore, and while a username is removed, it stays unknown until each of them has answered.
        val restored = none.copy(handleDiscoveryReconciled = false)
        val half = restored.after(setOf(a))
        assertEquals(Triple(true, true, false), Triple(restored.after(emptySet()).waitsForUsername(5), half.waitsForUsername(5), half.after(setOf(b)).waitsForUsername(5)))
        val silent = before.copy(publishedHandleBindings = emptyList(), handleDiscoveryReconciled = false, reconciledHandleDiscoveryOrigins = listOf(b))
        assertEquals("old", silent.after(setOf(a)).appState.meHandle, "only answers can say that it is gone")

        // It is urgent for some minutes after the user asked. Then it waits, whatever the servers say, or don't say.
        val minute = 60_000L
        val asked = 1_000 * minute
        val published = changing.copy(pendingHandleRemovals = emptyList())
        val told = before.copy(unblocksToTell = mapOf("them" to setOf(a)))
        for (work in listOf(restored, half, published, changing.copy(pendingHandlePublications = emptyList()), told)) {
            val now = work.copy(askedOwnAccountAtMs = asked)
            assertEquals(listOf(true, true, false, false), listOf(0L, 14L, 15L, 9_999L).map { now.hasUrgentOwnWork(asked + it * minute) })
            assertFalse(now.hasUrgentOwnWork(asked - 1), "the clock was set back")
        }
        assertFalse(before.copy(askedOwnAccountAtMs = asked).hasUrgentOwnWork(asked))
        // A server shows a username that was given up long ago, and refuses to remove it.
        val gaveUp = before.copy(publishedHandleBindings = emptyList(), askedOwnAccountAtMs = asked, appState = before.appState.copy(meHandle = "")).withGivenUp(listOf("old"), asked)
        val later = asked + 300 * minute
        val shown = gaveUp.withUsernames(UsernameCheck(has("old", a), setOf(a, b), emptyList()), listOf(a, b), later, emptyMap())
        assertEquals(1, shown.pendingHandleRemovals.size)
        assertEquals(false to true, shown.hasUrgentOwnWork(later) to shown.waitsForUsername(later))
        // Nor is one that a server lost and refuses to take back.
        val lost = before.withUsernames(UsernameCheck(has("old", b), setOf(a, b), has("old", a)), listOf(a, b), 5, emptyMap())
        assertTrue(lost.hasUsernameToSend(5))
        assertFalse(lost.copy(askedOwnAccountAtMs = 5).hasUrgentOwnWork(5))
    }

    /** For example because its backup was restored twice. */
    @Test
    fun aServerThatLosesAUsernameTwiceInADayGetsItTheNextDay() {
        val hour = 3_600_000L
        val now = 1_000 * hour
        fun PersistedBetaBundle.after(published: List<PublishedHandleBinding>, dropped: List<PublishedHandleBinding>, at: Long) =
            withUsernames(UsernameCheck(published, setOf(a, b), dropped), listOf(a, b), at, mapOf(a to now - 2 * hour))
        val lost = before.after(has("old", b), dropped = has("old", a), at = now)
        val waiting = lost.pendingHandlePublications.single()
        assertEquals(Triple("old", a, now + 22 * hour), Triple(waiting.handle, waiting.originOperatorUrl, waiting.notBeforeMs))
        assertEquals(false to true, lost.hasUsernameToSend(now) to lost.hasUsernameToSend(now + 22 * hour), "it isn't asked with every sync")
        assertEquals("old", lost.appState.meHandle)
        assertTrue(lost.handleDiscoveryReconciled, "nothing is unknown")
        // The next check doesn't find a username that was there before, and it still waits.
        val later = lost.after(has("old", b), dropped = emptyList(), at = now + hour)
        assertEquals(listOf(waiting), later.pendingHandlePublications)
        assertEquals(emptyList(), later.after(has("old", a, b), dropped = emptyList(), at = now + 2 * hour).pendingHandlePublications, "it is there again")
        val linked = later.copy(appState = later.appState.copy(linkedDevices = listOf(LinkedDeviceInfo("02", "Browser"))))
        assertEquals(emptyList(), linked.after(has("old", b), dropped = emptyList(), at = now + 2 * hour).pendingHandlePublications, "it may be removed there meanwhile")
        assertTrue(waiting.isTime(now - 100 * hour), "the clock was wrong")

        // Another username still has to go from a server that doesn't answer.
        val removing = before.copy(pendingHandleRemovals = loses("older", b)).withPutBack(has("old", a), has("old", b), now, emptyMap())
        assertEquals(listOf("old" to a), removing.map { it.handle to it.originOperatorUrl })
    }

    /** With a second phone, this one still never signs what was removed here. That phone may choose it again. */
    @Test
    fun aRemovedUsernameStaysRemovedHereWithASecondPhone() = runTest {
        val day = 24 * 3_600_000L
        val now = 1_000 * day
        val removedAt = now - 10 * day
        val removed = before.withGivenUp(listOf("old"), removedAt).copy(
            publishedHandleBindings = emptyList(),
            appState = before.appState.copy(meHandle = "", linkedDevices = listOf(LinkedDeviceInfo("01", "Phone", isCurrentDevice = true), LinkedDeviceInfo("02", "Other phone"))),
        )
        assertTrue(removed.isGivenUp("old"))
        fun shown(device: String, signedAt: Long) =
            ExactHandleLookup("old", "me", sealedIntroProofJson = """{"device":"$device","expires":${signedAt / 1_000 + 365 * 86_400}}""", originOperatorUrl = b)
        suspend fun PersistedBetaBundle.sees(found: ExactHandleLookup): Pair<PersistedBetaBundle, Int> {
            var signed = 0
            val check = checkUsernames(
                listOf(b), publishedHandleBindings, now, ask = { found }, needsNewProof = { !isGivenUp(it.handle) },
                isChosenElsewhere = { isChosenElsewhere(it) }, renew = { _, _ -> signed++ }, onProblem = { },
            )
            return withUsernames(check, listOf(b), now, emptyMap()) to signed
        }
        for (old in listOf(shown("01", removedAt - day), shown("01", now), shown("02", removedAt - day), shown("03", now), shown("02", now).copy(sealedIntroProofJson = ""))) {
            val (after, signed) = removed.sees(old)
            assertEquals(0 to "", signed to after.appState.meHandle)
            assertEquals(listOf("old" to b), after.pendingHandleRemovals.map { it.handle to it.originOperatorUrl }, "it goes there")
        }
        val (chosen, signed) = removed.sees(shown("02", now - day))
        assertEquals(0, signed, "that phone signs it, not this one")
        assertEquals("old" to emptyList(), chosen.appState.meHandle to chosen.pendingHandleRemovals)
        assertEquals(has("old", b).map { it.handle }, chosen.publishedHandleBindings.map { it.handle })
        assertTrue(chosen.isGivenUp("old"))
        // No answer: it stays as it was.
        assertEquals(chosen.publishedHandleBindings, chosen.withUsernames(UsernameCheck(chosen.publishedHandleBindings, emptySet(), emptyList()), listOf(b), now, emptyMap()).publishedHandleBindings)
        assertEquals(emptyList(), chosen.withPutBack(chosen.publishedHandleBindings, emptyList(), now, emptyMap()))
        val alone = chosen.copy(appState = chosen.appState.copy(linkedDevices = emptyList()))
        assertEquals(emptyList(), alone.withPutBack(alone.publishedHandleBindings, emptyList(), now, emptyMap()), "nor after that phone is gone")
        // Removed here once more.
        assertEquals(listOf("old"), chosen.withGivenUp(listOf("old"), now).sees(shown("02", now - day)).first.pendingHandleRemovals.map { it.handle })
    }

    /** A server that was off when the user removed the username, or that has an old backup, shows it again later. */
    @Test
    fun aUsernameThatTheUserRemovedNeverComesBack() {
        val removed = before.withGivenUp(listOf("old"), 1).copy(publishedHandleBindings = emptyList(), appState = before.appState.copy(meHandle = ""))
        assertEquals(true to false, removed.isGivenUp("old") to removed.isGivenUp("other"))
        // Even if everything else said that it is theirs.
        assertEquals(emptyList(), before.withGivenUp(listOf("old"), 1).withPutBack(has("old", a), emptyList(), 1, emptyMap()))
        assertEquals("Waiting to remove username", removed.appState.copy(pendingHandleUnpublishOrigins = listOf(b)).usernameStatus())

        // The second server is back, and still has it. Until it is gone there, nothing says that it is.
        fun PersistedBetaBundle.after(published: List<PublishedHandleBinding>, dropped: List<PublishedHandleBinding> = emptyList()) =
            withUsernames(UsernameCheck(published, setOf(a, b), dropped), listOf(a, b), 5, emptyMap())
        val seen = removed.after(has("old", b))
        assertEquals(listOf("old" to b), seen.pendingHandleRemovals.map { it.handle to it.originOperatorUrl })
        assertEquals(Triple(emptyList(), emptyList(), false), Triple(seen.publishedHandleBindings, seen.pendingHandlePublications, seen.handleDiscoveryReconciled))
        val done = seen.copy(pendingHandleRemovals = emptyList()).after(emptyList(), dropped = has("old", b))
        assertEquals(Triple("", emptyList(), true), Triple(done.appState.meHandle, done.pendingHandlePublications, done.handleDiscoveryReconciled))

        // One that the user still wants goes back, and is shown meanwhile.
        val lost = before.after(emptyList(), dropped = has("old", a, b))
        assertEquals("old" to listOf(a, b), lost.appState.meHandle to lost.pendingHandlePublications.map { it.originOperatorUrl })
        assertEquals(before, before.after(has("old", a, b)))

        val changed = changing.withGivenUp(listOf("old"), 1)
        val undone = changed.withUsernameFrom(before, "new", listOf(a), 5)
        assertEquals(listOf("new"), listOf("old", "new").filter(undone::isGivenUp), "the old one is wanted again, and a server that still has the new one has to remove it")
        assertEquals(before, changed.withUsernameFrom(before, "new", emptyList(), 5))
        val refused = changed.copy(pendingHandlePublications = emptyList()).withOldUsernameAfter(wants("new", a, b, instead = "old"), 5)
        assertEquals("old" to emptyMap(), refused.appState.meHandle to refused.givenUpUsernameHashesAtMs)

        // None is forgotten, or a server could bring it back.
        val many = (1..3_000).fold(before) { state, i -> state.withGivenUp(listOf("n$i"), i.toLong()) }.withGivenUp(listOf("n1"), 9_999)
        assertEquals(emptyList(), (1..3_000).filterNot { many.isGivenUp("n$it") })
        assertEquals(Triple(9_999L, 2L, null), Triple(many.givenUpAtMs("n1"), many.givenUpAtMs("n2"), many.givenUpAtMs("n3001")))
        assertEquals(setOf(16), many.givenUpUsernameHashesAtMs.keys.map { it.length }.toSet(), "only a short hash of each")
    }

    @Test
    fun everythingIsAsBeforeWhenTheFirstServerRefuses() = assertEquals(before, changing.withUsernameFrom(before, "new", emptyList(), 5))

    @Test
    fun aServerThatTookTheNewNameGetsTheOldOneBack() {
        val after = changing.withUsernameFrom(before, "new", listOf(a), 5)
        assertEquals("old", after.appState.meHandle)
        assertEquals(has("old", b), after.publishedHandleBindings)
        assertEquals(listOf("new" to a), after.pendingHandleRemovals.map { it.handle to it.originOperatorUrl })
        assertEquals(listOf("old" to a), after.pendingHandlePublications.map { it.handle to it.originOperatorUrl })
        assertEquals(false, after.handleDiscoveryReconciled)

        // The name was theirs on one server already. There it stays.
        val had = before.copy(publishedHandleBindings = has("new", a), appState = before.appState.copy(meHandle = "new"))
        assertEquals(had, had.withUsernameFrom(had, "new", listOf(a), 5))
    }

    @Test
    fun nobodyIsLeftWithoutAName() {
        // Both refused only after the old name was gone.
        val none = changing.copy(pendingHandlePublications = emptyList(), pendingHandleRemovals = loses("old", b))
        val after = none.withOldUsernameAfter(wants("new", a, b, instead = "old"), 5)
        assertEquals("old", after.appState.meHandle)
        assertEquals(listOf("old" to a, "old" to b), after.pendingHandlePublications.map { it.handle to it.originOperatorUrl })
        assertEquals(emptyList(), after.pendingHandleRemovals, "or the old name would go again")

        val refused = wants("new", b, instead = "old")
        val onOne = none.copy(publishedHandleBindings = has("new", a))
        assertEquals(onOne, onOne.withOldUsernameAfter(refused, 5), "one server has the new name")
        val waiting = none.copy(pendingHandlePublications = wants("new", a, instead = "old"))
        assertEquals(waiting, waiting.withOldUsernameAfter(refused, 5), "one server hasn't answered yet")
        assertEquals(none, none.withOldUsernameAfter(wants("new", a), 5), "there was no name before")
        val chosen = none.copy(appState = none.appState.copy(meHandle = ""))
        assertEquals(chosen, chosen.withOldUsernameAfter(refused, 5), "they gave up the new name themselves")
    }
}
