package chat.haydn.shared

import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.coppice.client.CoppiceFailure

class SdkRoomTest {
    /** Counts like `Slot::reserve` in worker.rs, and like there, a store can only be open once. */
    private class Sdk {
        val open = mutableSetOf<String>()
        val closedWrong = AtomicInteger()
        var most = 0
        /** As inside one of its callbacks. */
        @Volatile var isInCall = false

        fun open(store: String): Thing = synchronized(open) {
            if (open.size == 8) throw CoppiceFailure(3, "busy")
            if (!open.add(store)) throw CoppiceFailure(1, "conflict")
            most = maxOf(most, open.size)
            Thing(store)
        }

        inner class Thing(val store: String) : AutoCloseable {
            override fun close() {
                if (isInCall) throw CoppiceFailure(5, "reentrant")
                if (!synchronized(open) { open.remove(store) }) closedWrong.incrementAndGet()
            }
        }
    }

    /** What the app opens, taken from the places that call [SdkRoom]. A transaction does one thing at a time, other threads sign meanwhile. */
    private class Phone(val sdk: Sdk = Sdk(), private val atMost: Int = 3, waitMs: Long = 10_000) {
        val said = mutableListOf<String>()
        val room = SdkRoom(waitMs = waitMs, log = { synchronized(said) { said += it } })
        private val accountLock = Any()
        private var cached = emptyList<Sdk.Thing>()

        fun sign(account: String, work: () -> Unit = {}) = synchronized(accountLock) {
            room.useKept("account", account, account, atMost, make = { sdk.open(account) }, isBroken = { it is CoppiceFailure }) { assertEquals(account, it.store); work() }
        }

        fun closeChat() {
            cached.reversed().forEach { room.close(it) }
            cached = emptyList()
        }

        /** The chat that was used last stays open, with the owner's keys if this phone made it. */
        fun useChat(chat: String) {
            sign("$chat me")
            closeChat()
            cached = listOf(room.open("owner") { sdk.open("$chat owner") }, room.open("chat") { sdk.open("$chat chat") })
        }

        fun newAccount(name: String, work: () -> Unit = {}) {
            room.use("new account", free = 2, make = { sdk.open(name) }) { work() }
            sign(name)
        }

        fun newChat(chat: String) {
            newAccount("$chat me")
            room.use("owner", make = { sdk.open("$chat owner") }) {
                sign("$chat me")
                sign("real")
                room.use("chat", make = { sdk.open("$chat chat") }) { sign("$chat me") }
            }
        }

        fun joinChat(chat: String) {
            newAccount("$chat me")
            room.use("request", make = { sdk.open("$chat request") }) { }
            room.use("chat", make = { sdk.open("$chat chat") }) { }
            sign("$chat me")
        }

        fun restore() {
            synchronized(accountLock) { room.closeAllKept() }
            room.use("account", make = { sdk.open("restored") }) { }
            sign("restored")
        }
    }

    private fun Phone.usesManyChats() = repeat(20) { useChat("chat $it"); sign("chat $it calls") }

    @Test
    fun thereIsAlwaysRoomForWhatTheUserDoes() {
        for (atMost in listOf(3, 6, 8)) Phone(atMost = atMost).run {
            val steps = listOf<Pair<String, () -> Unit>>(
                "a new chat" to { newChat("new") },
                "joining a chat" to { joinChat("joined") },
                "a first call" to { newAccount("chat 19 first call") },
                "a voice channel" to { newAccount("space 1 calls") },
                "a Space" to { newAccount("space 2") },
                "a group" to { newAccount("group sends"); newAccount("group calls"); repeat(8) { sign("chat $it me") } },
                "a restore" to { restore() },
            )
            for ((name, step) in steps) {
                usesManyChats()
                try { step() } catch (e: CoppiceFailure) { throw AssertionError("$name, with $atMost: ${e.code}. $room", e) }
            }
            assertTrue(sdk.most <= 8)
            assertEquals(0, sdk.closedWrong.get())
            closeChat()
            room.closeAllKept()
            assertEquals(0 to emptySet(), room.taken to sdk.open.toSet())
            assertEquals(emptyList(), said.filterNot { it.startsWith("Opened") }, "nobody had to wait")
        }
    }

    /** A chat is set up while accounts for Spaces are made again and something else signs. */
    @Test
    fun manyAtTheSameTimeWaitForEachOtherAndNeverForEver() = repeat(20) {
        Phone(atMost = 6).run {
            usesManyChats()
            val problems = mutableListOf<Throwable>()
            val begin = CyclicBarrier(12)
            val all = List(8) { i -> { newAccount("space $i") { Thread.sleep(5) } } } + List(3) { i -> { repeat(20) { sign("space ${i * 10 + it} signs") } } } + { newChat("new"); useChat("new") }
            all.map { work -> thread { begin.await(); runCatching(work).onFailure { synchronized(problems) { problems += it } } } }.forEach { it.join(20_000); assertTrue(!it.isAlive, "it hangs. $this") }
            assertEquals(emptyList(), problems.map { it.toString() })
            assertEquals(0, sdk.closedWrong.get())
            closeChat()
            room.closeAllKept()
            assertEquals(0 to emptySet(), room.taken to sdk.open.toSet())
        }
    }

    @Test
    fun anErrorLeavesNothingOpen() = Phone().run {
        assertFailsWith<IllegalStateException> { room.use("owner", make = { sdk.open("a") }) { room.use("chat", make = { sdk.open("b") }) { error("no") } } }
        assertFailsWith<CoppiceFailure> { room.use("owner", make = { sdk.open("a") }) { room.open("again") { sdk.open("a") } } }
        assertFailsWith<CoppiceFailure> { sign("me") { throw CoppiceFailure(1, "storage") } }
        assertEquals(0 to emptySet(), room.taken to sdk.open.toSet())

        // Inside a call of the SDK, nothing can be closed. That happens later.
        sign("one")
        sdk.isInCall = true
        room.closeKept("one")
        sdk.isInCall = false
        assertEquals(setOf("one"), sdk.open)
        repeat(3) { sign("$it") }
        assertEquals(setOf("0", "1", "2"), sdk.open)
        assertEquals(3, room.taken)
    }

    @Test
    fun aRefusalIsWrittenDownAndEndsAtSomeTime() {
        val sdk = Sdk()
        Phone(sdk, waitMs = 300).run {
            // Things that were opened past this place.
            val forgotten = List(6) { sdk.open("forgotten $it") }
            sign("a")
            sign("b")
            sign("c")
            sign("d")
            assertEquals(setOf("c", "d"), sdk.open.filter { it.length == 1 }.toSet())
            assertTrue(said.any { "refused" in it && "account" in it }, "$said")
            val both = List(2) { i -> room.open("chat") { room.closeAllKept(); sdk.open("chat $i") } }
            assertEquals("busy", assertFailsWith<CoppiceFailure> { sign("e") }.code)
            thread { Thread.sleep(100); forgotten.first().close() }
            sign("f")
            both.forEach { room.close(it) }
        }
        Phone(waitMs = 300).run {
            val all = List(8) { i -> room.open("chat") { this.sdk.open("$i") } }
            assertEquals("busy", assertFailsWith<CoppiceFailure> { sign("e") }.code)
            assertTrue(said.last().run { startsWith("Gave up waiting") && "8 chat" in this }, "$said")
            thread { Thread.sleep(100); room.close(all.first()) }
            sign("e")
        }
    }

    /** Whoever opens something past [SdkRoom] could take the last place without anybody knowing. */
    @Test
    fun everythingIsOpenedInOnePlace() {
        val opens = Regex("""Coppice(Account|Owner|Endpoint|Bootstrap|Records)\.open\(|\.openEndpoint\(""")
        val lines = File("src/androidMain/kotlin").walk().filter { it.extension == "kt" }.flatMap { file -> file.readLines().map { file.name to it } }.filter { opens.containsMatchIn(it.second) }.toList()
        assertTrue(lines.size > 20)
        assertEquals(emptyList(), lines.filterNot { "sdkRoom.use(" in it.second || "sdkRoom.open(" in it.second || "sdkRoom.useKept(" in it.second || "make = {" in it.second })
    }
}
