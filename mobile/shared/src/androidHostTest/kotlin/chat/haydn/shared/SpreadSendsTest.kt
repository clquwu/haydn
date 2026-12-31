package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What goes to many people one by one, with a clock. Nobody may see from the time that it is the same person who sends it. */
class SpreadSendsTest {
    private val second = 1_000L
    private val minute = 60 * second
    private val hour = 60 * minute
    private val day = 24 * hour
    private val start = 1_000 * day
    private val group = "ab".repeat(32)
    private val me = "ff".repeat(32)
    private val members = List(249) { it.toString(16).padStart(64, '0') }
    private fun box(n: Int) = GroupBox("https://relay$n.example", n.toString().repeat(64), "f".repeat(64))

    private val full: PersistedBetaBundle by lazy {
        val people = listOf(me) + members
        val secrets = GroupSecrets.new(start).changed(group, me, GroupRoster("Trip", people.map { GroupRoster.Member(it, "Somebody") }, number = 1), listOf(box(1), box(2)), start, { GroupIntro("statement", it.toHexLower()) })
        PersistedBetaBundle(
            smallGroups = mapOf(group to SmallGroupMeta(group, "Trip", me, people, shared = secrets.copy(posts = emptyList(), toInvite = emptySet()))),
            appState = HaydnAppState(meAccountIdHex = me, conversations = listOf(BetaConversation(group, group, "Trip", "", isGroup = true))),
        )
    }

    private class Sent(val atMs: Long, val member: String, val dueMs: Long)

    /** Does what the app does while the phone [isOn], until [end]. Everybody says at once that they have the new secret. */
    private fun PersistedBetaBundle.run(from: Long, end: Long, isOn: (Long) -> Boolean = { true }): List<Sent> {
        val pace = SpreadPace(Random(1))
        var bundle = this
        var now = from
        val sent = mutableListOf<Sent>()
        while (now < end) {
            if (!isOn(now)) { now += minute; continue }
            val due = bundle.overdueSends(now)
            if (due.isEmpty()) { now += minute; continue }
            val wait = bundle.spreadWaitMs(now)
            if (wait > 0) { now += wait; continue }
            val next = due.first()
            sent += Sent(now, next.member, next.atMs)
            bundle = bundle.copy(nextSpreadAtMs = now + pace.pauseMs(due.size, now)).withSecrets(group) { secrets ->
                val fresh = secrets.withFreshSlot(next.member, now)
                fresh.withSlotThere(next.member, GroupBoxFormat.slotName(fresh.slots.getValue(next.member).hexToBytes()))!!.copy(toInvite = emptySet())
            }
            now += second
        }
        return sent
    }

    private fun List<Sent>.leastPause() = zipWithNext { a, b -> b.atMs - a.atMs }.min()
    private fun List<Sent>.mostWithin(ms: Long) = indices.maxOf { i -> drop(i).takeWhile { it.atMs - this[i].atMs < ms }.size }
    /** From when a member got one to the next, or from [start] to the first. */
    private fun List<Sent>.longestLife(from: Long) = groupBy { it.member }.values.maxOf { times -> (listOf(from) + times.map { it.atMs }).zipWithNext { a, b -> b - a }.max() }

    @Test
    fun aPhoneThatIsAlwaysOnReplacesOneNowAndThen() {
        val sent = full.run(start, start + 40 * day)
        assertEquals(members.toSet(), sent.mapTo(HashSet()) { it.member })
        assertTrue(sent.groupBy { it.member }.values.all { it.size in 4..8 })
        assertTrue(sent.none { it.atMs < start + 5 * day }, "making the group told everybody")
        assertTrue(sent.leastPause() >= 12 * second)
        // All 249 in ten minutes is what a server could see before.
        assertTrue(sent.mostWithin(10 * minute) <= 12)
        assertTrue(sent.longestLife(start) <= 9 * day + 12 * hour)
    }

    @Test
    fun twentyMinutesADayAreEnoughForTheLargestGroup() {
        val sent = full.run(start, start + 60 * day) { it % day < 20 * minute }
        assertTrue(sent.groupBy { it.atMs / day }.values.all { it.size <= 60 })
        assertEquals(members.toSet(), sent.mapTo(HashSet()) { it.member })
        assertTrue(sent.leastPause() >= 12 * second)
        // The time that is planned is up to 9 days.
        assertTrue(sent.longestLife(start) <= 14 * day)
    }

    @Test
    fun afterTwoWeeksAwayTheyGoOneByOneTheLongestOverdueFirst() {
        val back = start + 14 * day
        val sent = full.run(back, back + 3 * day)
        val first = sent.take(members.size)
        assertEquals(members.toSet(), first.mapTo(HashSet()) { it.member })
        assertEquals(first.sortedBy { it.dueMs }.map { it.member }, first.map { it.member })
        assertTrue(sent.leastPause() >= 12 * second)
        assertTrue(first.last().atMs - back in 4 * hour..day)
        // Also for somebody who only looks in for a short while each day.
        val short = full.run(back, back + 20 * day) { it % day < 20 * minute }
        val done = short.take(members.size)
        assertEquals(members.toSet(), done.mapTo(HashSet()) { it.member })
        assertTrue(done.last().atMs - back <= 9 * day)
    }

    @Test
    fun aRestartOrAWrongClockNeitherHurriesNorStopsThem() {
        val away = full.copy(nextSpreadAtMs = start + 14 * day + 30 * second)
        assertEquals(20 * second, away.spreadWaitMs(start + 14 * day + 10 * second), "saved, so a new start doesn't send one at once")
        assertEquals(0L, away.spreadWaitMs(start + 13 * day), "the clock was turned back")
        assertEquals(members.size, full.overdueSends(start - 30 * day).size)
        assertTrue(full.overdueSends(start + 14 * day) { it == members[7] }.map { it.member } == listOf(members[7]), "only those who can be told")
        val changing = full.withSecrets(group) { it.copy(plans = GroupPlans(newKey = true)) }
        assertTrue(changing.overdueSends(start + 14 * day).isEmpty(), "whoever is removed is locked out first")
    }

    private fun chats(count: Int) = List(count) { "chat$it" }.let { ids ->
        PersistedBetaBundle(
            conversationMeta = ids.associateWith { ConversationCryptoMeta(it, true, "", "", "peer$it", enrollmentComplete = true, me = testMe, peerSide = "side", peerDeviceIdHex = "phone") },
            appState = HaydnAppState(meAccountIdHex = me, conversations = ids.map { BetaConversation(it, it, it, "peer$it") }), chatsWithOldName = ids.toSet(),
        )
    }

    @Test
    fun aNewNameReachesEachChatAtATimeOfItsOwn() {
        val told = chats(50).run { tellingLater(conversationMeta.keys, start, Random(3)) }
        val times = told.tellLaterAtMs.values.map { it - start }.sorted()
        assertTrue(times.size == 50 && times.first() >= 0 && times.last() in 4 * hour until 6 * hour)
        assertTrue(told.conversationMeta.keys.none(told::owesProfileNow) && told.owesProfile("chat1"))
        assertTrue(told.withoutTellingLater("chat1").owesProfileNow("chat1"), "where the user writes, it goes out with that")
        assertEquals(told.tellLaterAtMs, told.tellingLater(told.conversationMeta.keys, start + hour).tellLaterAtMs, "another change puts nothing off")
        assertEquals(told.tellLaterAtMs.minBy { it.value }.key, told.overdueSends(start + 6 * hour).first().chat)
        assertTrue(chats(1).run { tellingLater(conversationMeta.keys, start) }.owesProfileNow("chat0"), "one chat shows nothing")
        val over = told.copy(appState = told.appState.copy(conversations = told.appState.conversations.map { it.copy(isReadOnlyArchive = it.id != "chat2") }))
        assertEquals(listOf("chat2"), over.overdueSends(start + 6 * hour).map { it.chat })
    }
}
