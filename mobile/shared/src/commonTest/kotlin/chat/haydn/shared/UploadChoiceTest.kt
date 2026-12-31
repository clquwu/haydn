package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** One phone with the servers "ours" and "other", and a clock that only moves when something is sent. */
private class PhoneThatUploads(seed: Int, var nowMs: Long = 0) {
    val rooms = HashMap<String, Room>()
    /** Milliseconds for a MB. Null refuses, and 0 doesn't answer. */
    val speeds = hashMapOf<String, Int?>("ours" to 500, "other" to 500, "ours2" to 500, "far" to 500)
    var network = 1
    val choice = UploadChoice(Random(seed))
    var servers = listOf("other", "ours")
    /** What somebody waited for. */
    var tookMs = 0L

    fun now() = UploadChoice.Now(nowMs, network, { "between > $it" }, { rooms[it] ?: Room.FREE }, { it.startsWith("ours") })

    /** Where the file is in the end, and who was asked before. */
    fun send(bytes: Int = 1_600_000, name: String = "f$nowMs", recipients: Map<String, Set<String>> = mapOf("p" to servers.toSet())): List<String> = runBlocking {
        val now = now()
        val started = nowMs
        val placement = MediaPlacement(recipients, servers, UploadChoice.COPIES, order = { choice.order(it, bytes, now) }, mayTake = { choice.mayTake(it, now) })
        val refused = mutableListOf<String>()
        while (true) {
            val server = placement.next() ?: break
            val speed = speeds[server]
            choice.during(bytes) { upload ->
                val ms = (speed ?: 200).toLong() * bytes / 1_000_000
                nowMs += ms
                if (speed == null) refused += server
                else {
                    upload.arrived(server, name, bytes, ms, now())
                    placement.accepted += server
                }
            }
        }
        if (placement.accepted.isNotEmpty()) refused.forEach { choice.refused(it, now()) }
        tookMs = nowMs - started
        nowMs += 60_000
        refused + placement.accepted
    }

    fun later(hours: Double) { nowMs += (hours * 3_600_000).toLong() }
}

class UploadChoiceTest {
    private fun phones(count: Int = 50, look: (PhoneThatUploads) -> Unit) = repeat(count) { look(PhoneThatUploads(it)) }

    @Test
    fun equallyFastOnesUseOurs() = phones { phone ->
        assertEquals(listOf("ours"), phone.send())
        // Slower, but nobody would notice, or it could be chance.
        phone.speeds["ours"] = 900
        val sent = List(200) { phone.send().also { phone.later(0.2) } }
        assertTrue(sent.count { it == listOf("ours") } >= 200 - 42, "once an hour it looks whether the other one is faster")
        phone.speeds["ours"] = 300
        phone.speeds["other"] = 100
        assertTrue(List(100) { phone.send() }.count { it != listOf("ours") } <= 2, "a third of the time, but only 0.3 seconds")
    }

    @Test
    fun aClearlyFasterOneIsUsedAfterThreeFilesAndWithoutGoingBackAndForth() = phones { phone ->
        phone.speeds["ours"] = 5_000
        assertEquals(listOf("ours", "other", "ours", "other", "other"), List(5) { phone.send().single() })
        // Until it gets another chance, which costs one file.
        val day = List(24 * 6) { phone.send().single().also { phone.later(1 / 6.0) } }
        assertTrue(day.count { it == "ours" } in 1..6, "${day.count { it == "ours" }}")
        phone.speeds["ours"] = 500
        val better = List(24 * 6) { phone.send().single().also { phone.later(1 / 6.0) } }
        assertTrue(better.takeLast(36).count { it == "ours" } >= 30, "it is good again")
        assertTrue(better.zipWithNext().count { (a, b) -> a != b } <= 2 * 24 + 1)
    }

    @Test
    fun oneBadMomentChangesNothing() = phones { phone ->
        repeat(5) { phone.send() }
        phone.speeds["ours"] = 20_000
        phone.send()
        phone.speeds["ours"] = 500
        repeat(3) { phone.send() }
        assertEquals(listOf("ours"), phone.send())
    }

    @Test
    fun onlyNumbersFromTheSameConnectionAreCompared() = phones { phone ->
        phone.send()
        phone.send()
        phone.speeds["ours"] = 6_000
        phone.speeds["other"] = 6_000
        phone.network = 2
        assertTrue(List(20) { phone.send().single() }.count { it == "other" } <= 1)
    }

    @Test
    fun aFullServerIsLeftOutAndATightOneByMostPhones() {
        phones { phone ->
            phone.rooms["ours"] = Room.FULL
            assertEquals(listOf("other"), phone.send())
            phone.rooms["other"] = Room.FULL
            phone.speeds["ours"] = null
            phone.speeds["other"] = null
            assertEquals(setOf("ours", "other"), phone.send().toSet(), "both are asked, because room can come back at any time")
        }
        val left = (1..1000).count { PhoneThatUploads(it).run { rooms["ours"] = Room.TIGHT; send() == listOf("other") } }
        assertTrue(left in 700..800, "$left")
    }

    @Test
    fun phonesComeBackOneAfterTheOther() {
        val all = List(1000) { PhoneThatUploads(it).apply { rooms["ours"] = Room.TIGHT; send() } }
        all.forEach { it.rooms["ours"] = Room.FREE }
        val stillAway = (0..20 step 2).map { all.count { phone -> phone.nowMs = it * 3_600_000L + 120_000; phone.send() == listOf("other") } }
        assertTrue(stillAway[2] > 700 && stillAway[5] in 350..600 && stillAway[10] == 0, "$stillAway")
        assertTrue(stillAway.zipWithNext().all { (a, b) -> a - b <= 200 }, "$stillAway")
    }

    @Test
    fun whoeverSaysThatItHasRoomAndRefusesIsAskedLessAndLess() = phones { phone ->
        phone.speeds["ours"] = null
        val day = List(24 * 6) { phone.send().also { phone.later(1 / 6.0) } }
        assertTrue(day.all { it.last() == "other" })
        assertTrue(day.count { "ours" in it } in 4..12, "${day.count { "ours" in it }}")
        phone.speeds["ours"] = 500
        phone.later(8.0)
        assertEquals(listOf("ours"), phone.send())
    }

    @Test
    fun twoUploadsAtOnceSayNothingAboutTheSpeed() = runBlocking {
        val phone = PhoneThatUploads(1)
        repeat(4) {
            phone.choice.during(1_000_000) { one ->
                phone.choice.during(1_000_000) { two -> two.arrived("ours", "b$it", 1_000_000, 90_000, phone.now()) }
                one.arrived("ours", "a$it", 1_000_000, 90_000, phone.now())
            }
        }
        assertEquals(listOf("ours"), phone.send(), "nothing is known, so nobody else is tried")
        assertTrue(phone.choice.isThere("ours", "a1", phone.nowMs) && !phone.choice.isThere("other", "a1", phone.nowMs))
        phone.later(1.0)
        assertFalse(phone.choice.isThere("ours", "a1", phone.nowMs))
    }

    @Test
    fun aGroupUsesAsFewServersAsReachEverybody() = phones(10) { phone ->
        phone.servers = listOf("other", "ours", "ours2", "far")
        val shared = mapOf("a" to setOf("other", "ours"), "b" to setOf("other", "ours2"), "c" to setOf("other", "far"))
        assertEquals(listOf("other"), phone.send(recipients = shared))
        phone.rooms["other"] = Room.TIGHT
        assertEquals(listOf("other"), phone.send(recipients = shared), "three copies would take more room than one")
        phone.rooms["other"] = Room.FULL
        assertEquals(setOf("ours", "ours2", "far"), phone.send(recipients = shared).toSet())
        assertEquals(2, phone.send(recipients = mapOf("a" to setOf("ours"), "b" to setOf("ours2"), "c" to setOf("ours", "far"))).size)
    }

    /** 2,000 phones, two servers of the same size, and files that stay for seven days. */
    @Test
    fun manyPhonesDoNotJumpWhenOneGetsFull() {
        class Server(val size: Double) {
            val days = ArrayDeque<Double>()
            var now = 0.0
            val used get() = days.sum() + now
            val room get() = if (used >= size) Room.FULL else if (used >= size * 0.7) Room.TIGHT else Room.FREE
        }
        for (load in listOf(0.5, 0.9, 1.3, 1.7)) {
            // What all phones send in seven days, as a part of the room of one server.
            val servers = mapOf("ours" to Server(1.0), "other" to Server(1.0))
            val phones = List(2_000) { PhoneThatUploads(it) }
            val perFile = load / 7 / phones.size / 4
            var most = 0.0
            var before = 0.0
            var jump = 0.0
            var failed = 0
            for (step in 0 until 40 * 24) {
                servers.values.forEach { server ->
                    server.days.addFirst(server.now)
                    server.now = 0.0
                    if (server.days.size > 7 * 24) server.days.removeLast()
                }
                val rooms = servers.mapValues { it.value.room }
                var toOurs = 0
                val sending = phones.filterIndexed { i, _ -> (i + step) % 6 == 0 }
                for (phone in sending) {
                    phone.nowMs = step * 3_600_000L
                    // What it heard within the last hour. A server that is full refuses anyway.
                    phone.rooms.putAll(rooms)
                    for ((name, server) in servers) phone.speeds[name] = if (server.used + perFile > server.size) null else 500
                    val at = phone.send()
                    val there = servers.getValue(at.last())
                    if (phone.speeds[at.last()] == null) failed++ else there.now += perFile
                    if (at.last() == "ours") toOurs++
                }
                val share = toOurs / sending.size.toDouble()
                if (step > 0) jump = maxOf(jump, kotlin.math.abs(share - before))
                before = share
                most = maxOf(most, servers.values.maxOf { it.used })
            }
            println("load $load: ours ${(servers.getValue("ours").used * 100).toInt()}%, other ${(servers.getValue("other").used * 100).toInt()}%, most ${(most * 100).toInt()}%, largest change within an hour ${(jump * 100).toInt()}%, failed $failed")
            assertEquals(0, failed)
            assertTrue(most < 1.0, "none gets full while the other has room")
        }
    }
}
