package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun at(name: String) = "https://$name.example"
private fun listed(name: String, operator: String, known: Boolean = operator == "Haydn", job: String = if (operator == "School") "keeps" else "") =
    ListedServer(at(name), operator, "", "0".repeat(64), known = known, job = job)

/** Three days with these times, by "forwarder>server". */
private fun delays(vararg ms: Pair<String, Int>) = ServerDelays(
    ms.associate { (way, time) -> way.split(">").let { ServerDelays.wayOf(at(it[0]), at(it[1])) } to (1L..3L).associateWith { time } },
)

class ServerChoiceTest {
    /** Club passes requests on, School keeps chats together with us. */
    private val list = ServerList(1, 1, listOf(listed("a", "Haydn"), listed("b", "Haydn"), listed("c", "Club"), listed("d", "Club"), listed("e", "School")))
    private val choice = ServerChoice(list)
    /** As it begins: Club is the only other operator. */
    private val oneOther = ServerChoice(ServerList(1, 1, list.servers.take(3)))
    private val onlyOurs = ServerChoice(ServerList(1, 1, list.servers.take(2)))
    private val all = list.servers.map { it.address }
    private val keepers = listOf(at("a"), at("b"), at("e"))
    private val ours = listOf(at("a"), at("b"))
    private val down = mutableSetOf<String>()
    private val out = mutableSetOf<String>()
    private val gone = mutableSetOf<String>()
    private val states = ServerStates({ it in down }, { it in out || it in gone }, { it in gone })
    private fun stop(vararg names: String) = names.forEach { down += at(it); out += at(it) }
    private fun startAll() { down.clear(); out.clear() }

    private fun place(first: String, second: String, others: List<String> = keepers, choice: ServerChoice = this.choice, bridge: String = "", without: Boolean = false, key: String = "chat") =
        choice.place(at(first), if (second.isEmpty()) "" else at(second), others, key, states, others, if (bridge.isEmpty()) "" else at(bridge), without)

    private fun ChatPlace?.names() = assertNotNull(this).let { listOf(it.first, it.second).map { server -> server.removePrefix("https://").removeSuffix(".example") } }
    private fun forwarders(target: String, own: List<String>, choice: ServerChoice = this.choice, mayAsk: Boolean = true, oursMay: Boolean = true) =
        choice.forwarders(at(target), own.map(::at), { mayAsk }, { oursMay }) { it in down }.map { it.removePrefix("https://").removeSuffix(".example") }.toList()

    @Test
    fun eachOperatorEitherKeepsChatsOrPassesRequestsOn() {
        assertEquals(listOf(at("c"), at("d")), choice.passers)
        assertEquals(listOf(at("c")), oneOther.passers, "with one other operator we keep both copies")
        assertEquals(emptyList(), onlyOurs.passers)
        assertEquals(emptyList(), ServerChoice(null).passers)
        fun passers(vararg servers: ListedServer) = ServerChoice(ServerList(1, 1, servers.toList())).passers.map { it.removePrefix("https://").removeSuffix(".example") }.toSet()
        val a = listed("a", "Haydn")
        val c = listed("c", "Club", job = "passes_on")
        val e = listed("e", "School", job = "keeps")
        // Wherever they stand, and whoever else comes.
        for (order in listOf(listOf(a, c, e), listOf(e, c, a), listOf(e, a, c))) {
            assertEquals(setOf("c"), passers(*order.toTypedArray()))
            assertEquals(setOf("c", "f"), passers(listed("f", "Choir", job = "passes_on"), *order.toTypedArray(), listed("g", "Band", job = "keeps")))
        }
        assertEquals(setOf("c", "f"), passers(a, listed("c", "Club"), listed("f", "Choir", job = "sings")), "without a word, or with an unknown one")
        assertEquals(setOf("c"), passers(a, listed("c", "Club", job = "both")), "nobody else does it")
        assertEquals(setOf("f"), passers(a, listed("c", "Club", job = "both"), listed("f", "Choir", job = "passes_on")))
        assertEquals(setOf("c", "d"), passers(a, listed("c", "Club", job = "keeps"), listed("d", "Club", job = "passes_on")), "the same people can't do both")
        assertEquals(setOf("c"), passers(a, listed("c", "Club", known = true, job = "passes_on")), "also if we know them")
        assertEquals(emptySet(), passers(a, listed("c", "Club", known = true)))
        assertEquals(emptySet(), passers(listed("a", "Haydn", job = "passes_on"), listed("c", "Club")), "somebody has to keep the chats")
    }

    @Test
    fun theJobComesFromTheSignedList() {
        fun entry(name: String, rest: String) = """{"address":"${at(name)}","operator":"$name","country":"","identity":"${"0".repeat(64)}"$rest}"""
        fun passers(rest: String) = ServerList.parse("""{"version":1,"made_at_ms":1,"servers":[${entry("c", rest)},${entry("a", ",\"known\":true,\"job\":\"both\"")}]}""")!!.let(::ServerChoice).passers
        for (rest in listOf("", ""","job":"passes_on"""", ""","job":"both"""", ""","job":"something new"""")) assertEquals(listOf(at("c")), passers(rest), rest)
        assertEquals(emptyList(), passers(""","job":"keeps""""))
    }

    @Test
    fun oursOnlyHelpOutIfTheListLetsThem() {
        fun rule(job: String, vararg more: ListedServer) = ServerChoice(ServerList(1, 1, listOf(listed("a", "Haydn", job = job), listed("b", "Haydn", job = job)) + more))
        val club = listed("c", "Club", job = "passes_on")
        for (job in listOf("", "both")) assertEquals(listOf("c", "b"), forwarders("a", listOf("a", "b"), rule(job, club)))
        assertEquals(listOf("c"), forwarders("a", listOf("a", "b"), rule("keeps", club)))
        assertEquals(listOf("b"), forwarders("a", listOf("a", "b"), rule("keeps")), "there is nobody else at all")
    }

    /** Whoever is closer to the phone and to the server, not whoever stands first. */
    @Test
    fun ofTwoThatPassOnTheFasterOneIsAsked() {
        val servers = listOf(listed("a", "Haydn"), listed("b", "Haydn"), listed("c", "Club", job = "passes_on"), listed("f", "Choir", job = "passes_on"))
        for ((fast, slow) in listOf("c" to "f", "f" to "c")) {
            val times = delays("$fast>a" to 50, "$slow>a" to 210)
            for (order in listOf(servers, servers.reversed())) {
                val rule = ServerChoice(ServerList(1, 1, order), times)
                repeat(20) { assertEquals(fast, forwarders("a", listOf("a", "b"), rule).first()) }
                down += at(fast)
                assertEquals(slow, forwarders("a", listOf("a", "b"), rule).first())
                down.clear()
            }
        }
    }

    /** For every pair that a chat may be on, and everybody who may pass a request on to one of the two. */
    @Test
    fun nobodyGetsBothTheAddressAndTheChat() {
        for (rule in listOf(choice, oneOther)) for (one in all) for (other in all) {
            if (!rule.isListed(one) || !rule.isListed(other) || rule.keeping(one, other) !in listOf(Pairing.BEST, Pairing.ONLY_OURS)) continue
            for (target in listOf(one, other)) {
                val way = rule.forwarders(target, keepers.filter(rule::isListed), mayAskOurs = { false }) { false }.toList()
                assertTrue(way.isNotEmpty() && way.none { rule.operatorOf(it) in listOf(rule.operatorOf(one), rule.operatorOf(other)) }, "$one and $other, to $target: $way")
            }
        }
    }

    @Test
    fun twoServersOfAChat() {
        assertEquals(Pairing.BEST, choice.keeping(at("a"), at("e")))
        assertEquals(Pairing.ONLY_OURS, choice.keeping(at("a"), at("b")))
        assertEquals(Pairing.KEEPS_AND_PASSES_ON, choice.keeping(at("a"), at("c")))
        assertEquals(Pairing.NEVER, choice.keeping(at("c"), at("d")))
        assertEquals(Pairing.NEVER, choice.keeping(at("a"), at("a") + "/"))
        assertEquals(Pairing.FREE, choice.keeping(at("mine"), at("c")), "entered by the user")
        for (one in all) for (other in all) assertEquals(choice.keeping(one, other), choice.keeping(other, one))
    }

    @Test
    fun theSpellingOfANameMakesNoOtherOperator() {
        val twice = ServerChoice(ServerList(1, 1, listOf(listed("a", "Haydn"), listed("c", "Club"), listed("d", " club "))))
        assertEquals(Pairing.NEVER, twice.keeping(at("c"), at("d")))
        assertEquals(listOf(at("c"), at("d")), twice.passers)
    }

    @Test
    fun aNewChatGetsAnAllowedPair() {
        repeat(30) { n ->
            val chat = "chat $n"
            val first = choice.startsAt(all, chat) { false }.first()
            val pair = choice.place(first, "", all, chat, states, all).let(::assertNotNull)
            assertEquals(Pairing.BEST, choice.keeping(pair.first, pair.second), "$pair")
            assertEquals(setOf("a", "b"), place("a", "", others = listOf("a", "b", "c").map(::at), choice = oneOther, key = chat).names().toSet())
        }
        assertEquals(setOf("a", "b"), (1..40).map { place("e", "", key = "chat $it").names()[1] }.toSet(), "chats are spread")
    }

    @Test
    fun aShortOutageMovesNothing() {
        down += at("a")
        assertEquals(listOf("a", "e"), place("a", "e").names())
        down += at("e")
        assertEquals(listOf("a", "e"), place("a", "e").names())
    }

    @Test
    fun afterAWhileTheOtherOneOfOursTakesOverAndStays() {
        stop("a")
        assertEquals(listOf("e", "b"), place("a", "e").names())
        startAll()
        assertEquals(ChatPlace(at("e"), at("b")), place("e", "b"), "as good as before")
    }

    @Test
    fun theServerThatPassesOnComesAndGoesAndNoChatMoves() {
        for (rule in listOf(choice, oneOther)) for (stopped in listOf(emptyArray(), arrayOf("c", "d"))) {
            startAll()
            stop(*stopped)
            assertEquals(ChatPlace(at("a"), at("b")), place("a", "b", others = ours, choice = rule))
        }
        assertEquals(ChatPlace(at("a"), at("e")), place("a", "e"))
    }

    @Test
    fun oursTogetherOnlyWhileNobodyElseKeepsChats() {
        stop("e")
        assertEquals(listOf("a", "b"), place("a", "e").names())
        assertEquals(ChatPlace(at("a"), at("b")), place("a", "b"))
        startAll()
        val back = assertNotNull(place("a", "b"))
        assertTrue(back.canWait && choice.keeping(back.first, back.second) == Pairing.BEST, "back by itself, but not all at once: $back")
        assertEquals(listOf("a", "b"), place("a", "", others = ours).names(), "the other one is full")
    }

    /** How chats were until now, or after the list changed who does what. */
    @Test
    fun aChatLeavesAServerThatShouldKeepNothingWithoutHaste() {
        for ((first, second) in listOf("a" to "c", "c" to "a")) {
            val next = assertNotNull(place(first, second, others = ours, choice = oneOther))
            assertEquals(listOf("a", "b"), next.names())
            assertTrue(next.canWait)
            assertEquals(ChatPlace(at(first), at(second)), place(first, second, others = listOf(at("a")), choice = oneOther), "no other one has room")
        }
        val alone = assertNotNull(place("c", "", others = ours, choice = oneOther))
        assertTrue(alone.canWait && alone.first in ours && alone.second == at("c"), "the old one tells the other person")
        assertEquals(ChatPlace(alone.first, at("c")), choice.place(alone.first, at("c"), ours, "chat", states, ours, bridge = at("c")))
        assertEquals(ours.toSet(), assertNotNull(oneOther.place(alone.first, at("c"), ours, "chat", states, ours)).let { setOf(it.first, it.second) })
        stop("a")
        assertEquals(false, assertNotNull(place("a", "c", others = ours, choice = oneOther)).canWait, "now it hurries")
    }

    @Test
    fun bothOfOursDownWithOneOther() {
        stop("a", "b")
        assertEquals(ChatPlace(at("a"), at("b")), place("a", "b", others = ours, choice = oneOther), "it waits")
        gone += ours
        assertNull(place("a", "b", others = ours, choice = oneOther), "never at the one that passes on, which would see everything")
        assertEquals(emptyList(), forwarders("c", listOf("a", "b"), oneOther).filter { it !in listOf("a", "b") })
    }

    @Test
    fun bothOfOursDownWithTwoOthers() {
        stop("a", "b")
        assertEquals(ChatPlace(at("a"), at("e")), place("a", "e"), "one is enough, and another one passes on to it")
        assertTrue(forwarders("e", listOf("a", "b", "e")).first() in listOf("c", "d"))
        gone += ours
        assertEquals(ChatPlace(at("e"), ""), place("a", "e", others = keepers))
        startAll(); gone.clear()
        assertEquals(ChatPlace(at("a"), at("e")), place("a", "e"))
        assertTrue(place("e", "").names().let { it[0] == "e" && it[1] in listOf("a", "b") }, "back by itself")
    }

    /** Names are all there is. This is what stays possible. */
    @Test
    fun oneHostWithTwoNamesIsNotNoticed() {
        val tricked = ServerChoice(ServerList(1, 1, listOf(listed("a", "Haydn"), listed("b", "Haydn"), listed("c", "Club"), listed("d", "Club under another name", job = "keeps"))))
        assertEquals(Pairing.BEST, tricked.keeping(at("a"), at("d")))
        assertEquals("c", forwarders("d", listOf("a", "b", "d"), tricked).first())
    }

    @Test
    fun aServerOffTheListIsLeftAtOnce() {
        gone += at("e")
        val next = assertNotNull(place("a", "e", others = ours))
        assertEquals(listOf("a", "b"), next.names())
        assertEquals(false, next.canWait)
        assertEquals(ChatPlace(at("a"), ""), place("a", "e", others = emptyList()), "nobody else, so the chat goes on with one")
        down += at("a")
        assertEquals(listOf("a", "b"), place("a", "e", others = listOf(at("b"))).names(), "the other one is only down for a moment")
    }

    @Test
    fun oneOfOursCanLeaveTheSameWay() {
        gone += at("a")
        assertEquals(listOf("e", "b"), place("a", "e", others = listOf(at("b"), at("e"))).names())
    }

    @Test
    fun bothServersOfAChatLeft() {
        gone += listOf(at("a"), at("c"))
        val others = listOf(at("b"), at("e"))
        assertEquals(listOf("b", "a"), place("a", "c", others).names(), "the old one tells the other person")
        assertEquals(ChatPlace(at("b"), at("a")), place("b", "a", others, bridge = "a"))
        assertEquals(listOf("b", "e"), place("b", "a", others).names(), "after some minutes")
        down += listOf(at("a"), at("c"))
        assertNull(place("a", "c", others), "nobody could tell them")
        assertEquals(listOf("b", "e"), place("a", "c", others, without = true).names(), "Quilibrium can")
    }

    @Test
    fun serversThatPeopleEnteredStay() {
        assertEquals(ChatPlace(at("mine"), at("c")), place("mine", "c"))
        assertEquals(ChatPlace(at("mine"), at("other")), place("mine", "other"))
        val free = ServerChoice(null)
        val own = listOf(at("x"), at("y"), at("z"))
        assertEquals(setOf(at("y"), at("z")), (1..40).map { free.partners(at("x"), own, "chat $it").first() }.toSet())
        assertEquals(listOf("mine2", "c"), forwarders("mine", listOf("mine", "mine2", "c"), mayAsk = false).sortedByDescending { it.length })
        assertEquals(emptyList(), forwarders("mine", listOf("mine")), "nobody else learns of a server that isn't on the list")
    }

    @Test
    fun whoPassesARequestOn() {
        for (mayAsk in listOf(true, false)) {
            assertEquals(listOf("c", "b"), forwarders("a", listOf("a", "b"), oneOther, mayAsk), "ours only after the other one")
            assertEquals(listOf("c"), forwarders("a", listOf("a", "b"), oneOther, mayAsk, oursMay = false))
            assertTrue(forwarders("a", listOf("a", "b", "e"), mayAsk = mayAsk).let { it.size == 2 && it[0] in listOf("c", "d") && it[1] == "b" }, "never the one that keeps chats")
            assertTrue(forwarders("e", listOf("a", "b", "e"), mayAsk = mayAsk, oursMay = false).single() in listOf("c", "d"), "we keep that chat too")
        }
        assertEquals(setOf("c", "d"), (1..60).map { forwarders("a", listOf("a", "b")).first() }.toSet(), "spread")
        assertEquals(listOf("b"), forwarders("a", listOf("a", "b"), onlyOurs), "as before")
        assertEquals(setOf("a", "b"), forwarders("c", listOf("a", "b")).toSet().take(2).toSet(), "a chat that hasn't moved yet, or a call")
        assertTrue("d" !in forwarders("c", listOf("a", "b")), "never two of the same operator")
    }

    @Test
    fun whoPassesOnDuringOutages() {
        down += at("c")
        assertEquals(listOf("b"), forwarders("a", listOf("a", "b"), oneOther))
        // Not for good: it is asked again when it has rested, whether it is known to answer or not.
        assertEquals("c", oneOther.forwarders(at("a"), ours, rests = { false }) { it in down }.first().removePrefix("https://").removeSuffix(".example"))
        down.clear()
        down += ours
        assertTrue(forwarders("e", listOf("a", "b", "e")).first() in listOf("c", "d"), "both of ours are down, and nobody sees both")
        down += listOf(at("c"), at("d"))
        assertEquals(listOf("a", "b"), forwarders("e", listOf("a", "b", "e")).sorted())
        assertTrue("e" !in forwarders("a", listOf("a", "b", "e")), "it would see the address and the chat")
    }

    @Test
    fun aLocalTestServerPassesNothingOn() {
        assertTrue(choice.forwarders(at("a"), listOf("http://127.0.0.1:8787"), { false }) { false }.none { it.startsWith("http:") })
    }

    @Test
    fun theShortestWayDecidesOnlyAmongAllowedPairs() {
        val more = ServerList(1, 1, list.servers + listed("f", "Choir") + listed("g", "Band", job = "keeps"))
        val timed = ServerChoice(more, delays("c>a" to 200, "d>a" to 210, "f>a" to 80, "b>a" to 10, "c>g" to 300, "f>g" to 90, "c>e" to 200, "f>e" to 220))
        repeat(20) {
            assertEquals("f", forwarders("a", listOf("a", "b"), timed).first(), "not the closest one, which is ours")
            assertEquals("g", timed.startsAt(listOf(at("e"), at("g")), "chat $it") { false }.first().removePrefix("https://").removeSuffix(".example"))
        }
        assertEquals(ChatPlace(at("a"), at("e")), place("a", "e", others = keepers + at("g"), choice = timed), "a chat doesn't move for that")
        assertEquals(setOf("e", "g"), (1..40).map { place("a", "", others = keepers + at("g"), choice = ServerChoice(more), key = "chat $it").names()[1] }.toSet(), "nothing known")
    }

    @Test
    fun aNewAccountGetsServersThatKeepThings() {
        assertEquals(listOf("a", "e", "b").map(::at), choice.fillUp(emptyList(), 3))
        assertEquals(listOf("a", "b").map(::at), oneOther.fillUp(emptyList(), 3))
        assertEquals(listOf("e", "a").map(::at), choice.fillUp(listOf(at("e")), 2))
        assertEquals(listOf("mine", "a", "e").map(::at), choice.fillUp(listOf(at("mine")), 3))
        assertEquals(3, choice.fillUp(emptyList(), 9).size)
    }

    /** Whoever enters it wants it. */
    @Test
    fun aServerThatPassesOnCanStillBeEntered() {
        assertEquals(ChatPlace(at("a"), at("c")), place("a", "c", others = listOf(at("a"), at("c"))))
        assertEquals(ChatPlace(at("c"), ""), place("c", "", others = listOf(at("c"))))
        assertEquals(setOf("a", "b"), forwarders("c", listOf("c")).take(1).toSet() + "a" + "b", "one of ours passes on to it")
    }

    @Test
    fun whichServersLeftTheList() {
        val before = all.toSet()
        val now = ServerList(2, 1, list.servers.filter { it.address != at("c") })
        assertEquals(setOf(at("c")), serversOffTheList(now, before, emptySet()))
        assertEquals(emptySet(), serversOffTheList(now, before, setOf(at("c"))), "entered by the user")
        assertEquals(emptySet(), serversOffTheList(now, setOf(at("a")), emptySet()), "never was on one")
        assertEquals(emptySet(), serversOffTheList(null, before, emptySet()))
        assertEquals(emptySet(), serversOffTheList(list, before, emptySet()), "put back")
    }

    /** Otherwise one typo in a signed list would make every phone leave that server. */
    @Test
    fun aServerWithADamagedEntryWasNotTakenOffTheList() {
        val key = "a".repeat(64)
        fun entry(name: String, identity: String = key) = """{"address":"https://$name.example","operator":"$name","identity":"$identity","known":true}"""
        fun read(vararg servers: String) = assertNotNull(ServerList.parse("""{"version":3,"made_at_ms":1,"servers":[${servers.joinToString(",")}]}"""))
        val before = setOf("https://a.example", "https://b.example")
        for (damaged in listOf(entry("b", "typo"), """{"address":"https://B.example/"}""", entry("b") + "," + entry("b", "b".repeat(64)))) {
            val list = read(entry("a"), damaged)
            assertEquals(listOf("https://a.example"), list.servers.map { it.address }, "it isn't used for anything new")
            assertEquals(emptySet(), serversOffTheList(list, before, emptySet()), damaged)
        }
        assertEquals(setOf("https://b.example"), serversOffTheList(read(entry("a"), "7", "{}"), before, emptySet()))
    }
}

class PassingOnTest {
    private var now = 1_000_000L
    private val passing = PassingOn { now }

    @Test
    fun oneAnswerCountsForAMoment() {
        var looks = 0
        fun ask(answer: Boolean) = passing.haveTo("a") { looks++; answer }
        assertEquals(false, ask(false))
        now += 10_000
        assertEquals(false to 1, ask(true) to looks)
        now += 15_000
        assertEquals(true to 2, ask(true) to looks)
        now += 60_000
        assertEquals(true to 2, ask(false) to looks)
        now += 90_000
        assertEquals(false to 3, ask(false) to looks)
    }

    @Test
    fun oneThatOnlyPretendsToPassOnGetsARest() {
        repeat(2) { now += 25_000; passing.refused("c") }
        assertTrue(passing.isFit("c"))
        passing.worked("c")
        repeat(3) { now += 25_000; passing.refused("c") }
        assertTrue(!passing.isFit("c") && passing.isFit("d"))
        now += 11 * 60_000
        assertTrue(passing.isFit("c"), "it gets another chance")
    }
}

class DownTimesTest {
    private val minute = 60_000L
    private fun DownTimes.watch(from: Long, until: Long, vararg down: String) { for (at in from..until step 5) note(down.toSet(), at * minute) }

    @Test
    fun aRestartIsNotEnough() {
        val times = DownTimes()
        times.watch(0, 5, "a")
        assertTrue((1..50).none { times.isOut("a", "$it", 9 * minute) })
        times.watch(5, 5)
        assertTrue((1..50).none { times.isOut("a", "$it", 60 * minute) })
    }

    @Test
    fun downForAnHour() {
        val times = DownTimes()
        times.watch(0, 60, "a")
        assertTrue((1..50).all { times.isOut("a", "$it", 60 * minute) && !times.isOut("b", "$it", 60 * minute) })
        val moved = (1..200).count { times.isOut("a", "$it", 15 * minute) }
        assertTrue(moved in 60..140, "not all at once: $moved")
        times.note(emptySet(), 65 * minute)
        assertTrue((1..50).none { times.isOut("a", "$it", 66 * minute) }, "back")
    }

    @Test
    fun twoOutagesWithASleepingPhoneInBetweenAreNotOne() {
        val times = DownTimes()
        times.note(setOf("a"), 0)
        times.note(setOf("a"), 600 * minute)
        assertTrue((1..50).none { times.isOut("a", "$it", 601 * minute) })
    }
}

class ServerDelaysTest {
    private val way = ServerDelays.wayOf("https://a.example", "https://b.example")
    private fun over(days: LongRange, ms: Int) = days.fold(ServerDelays()) { delays, day -> delays.with(mapOf(way to ms), day) }

    @Test
    fun aTripChangesNothing() {
        assertNull(over(1L..2L, 50).through("https://a.example", "https://b.example"), "too early")
        val home = over(1L..7L, 50)
        val trip = (8L..10L).fold(home) { delays, day -> delays.with(mapOf(way to 300), day) }
        assertEquals(50, trip.through("https://a.example/", "https://b.example"))
        val moved = (11L..12L).fold(trip) { delays, day -> delays.with(mapOf(way to 300), day) }
        assertEquals(300, moved.through("https://a.example", "https://b.example"))
        assertEquals(emptyMap(), moved.with(emptyMap(), 60).ways, "forgotten after a month")
    }

    @Test
    fun onlyAClearDifferenceCounts() {
        assertTrue(ServerDelays.isMuch(140, 100))
        assertTrue(!ServerDelays.isMuch(139, 100) && !ServerDelays.isMuch(60, 21) && !ServerDelays.isMuch(500, 400))
    }

    @Test
    fun aFewTimesADayAreEnough() {
        val watch = DelayWatch()
        listOf(900L, 120, 100, 130, 110, 5).forEach { watch.took("https://a.example", "https://b.example", it, day = 4) }
        assertEquals(mapOf(way to 100) to 4L, watch.take(), "the sixth isn't looked at")
        assertEquals(emptyMap(), watch.take().first)
        watch.took("https://a.example", "https://b.example", 70, day = 5)
        assertEquals(mapOf(way to 70) to 5L, watch.take())
        assertNotEquals(4L, watch.take().second)
    }
}
