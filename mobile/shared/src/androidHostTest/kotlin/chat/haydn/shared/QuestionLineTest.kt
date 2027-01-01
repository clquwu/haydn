package chat.haydn.shared

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class QuestionLineTest {
    /** What the server in between hears: a question with its number, or an empty one that takes it back. */
    private class Heard(val id: Int, val seconds: Int, val server: String, val sealed: String, private val socket: Socket) {
        fun answer(code: Int, sealed: String = "") = socket.frame(2, ByteBuffer.allocate(6 + sealed.length).putInt(id).putShort(code.toShort()).put(sealed.toByteArray()).array())
    }

    private class Between(status: String = "101 Switching Protocols", answersPings: Boolean = true) : AutoCloseable {
        val heard = LinkedBlockingQueue<Heard>()
        val connections = AtomicInteger()
        val pings = AtomicInteger()
        val pongs = LinkedBlockingQueue<ByteArray>()
        val ended = LinkedBlockingQueue<Unit>()
        @Volatile var socket: Socket? = null
        private val server: ServerSocket = localServer().onRequest { socket, head, _ ->
            check(head.startsWith("GET /v1/forward/questions "))
            val key = Regex("(?i)sec-websocket-key: (\\S+)").find(head)!!.groupValues[1]
            val digest = java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            socket.getOutputStream().write("HTTP/1.1 $status\r\nSec-WebSocket-Accept: ${java.util.Base64.getEncoder().encodeToString(digest)}\r\n\r\n".toByteArray())
            connections.incrementAndGet()
            this.socket = socket
            thread(isDaemon = true) {
                runCatching {
                    val input = java.io.DataInputStream(socket.getInputStream())
                    while (true) {
                        val opcode = input.readUnsignedByte() and 15
                        val length = (input.readUnsignedByte() and 127).let { if (it == 126) input.readUnsignedShort() else it }
                        val mask = input.readNBytes(4)
                        val bytes = input.readNBytes(length).also { for (i in it.indices) it[i] = (it[i].toInt() xor mask[i and 3].toInt()).toByte() }
                        if (opcode == 9) { pings.incrementAndGet(); if (answersPings) socket.frame(10, bytes) }
                        if (opcode == 10) pongs += bytes
                        if (opcode != 2) continue
                        val question = ByteBuffer.wrap(bytes)
                        val (id, seconds) = question.getInt() to question.get().toInt()
                        val server = if (question.hasRemaining()) ByteArray(question.get().toInt()).also { question.get(it) }.decodeToString() else ""
                        heard += Heard(id, seconds, server, ByteArray(question.remaining()).also { question.get(it) }.decodeToString(), socket)
                    }
                }
                ended += Unit
            }
        }
        val url get() = server.url
        fun next() = checkNotNull(heard.poll(10, TimeUnit.SECONDS)) { "Nothing was asked" }
        override fun close() { server.close(); socket?.close() }
    }

    private fun withLine(between: Between = Between(), unusedMs: Long = 30_000, times: HoldTimes = HoldTimes(Random(1)), test: suspend CoroutineScope.(Between, QuestionLine) -> Unit) = between.use {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking { test(it, QuestionLine(it.url, scope, times, unusedMs = unusedMs)) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun manyQuestionsShareOneConnection() = withLine { between, line ->
        val a = async(Dispatchers.IO) { line.ask("https://a.example", "one".toByteArray()) }
        val one = between.next()
        val b = async(Dispatchers.IO) { line.ask("https://b.example", "two".toByteArray()) }
        val two = between.next()
        assertEquals(listOf("https://a.example", "one", "https://b.example", "two"), listOf(one.server, one.sealed, two.server, two.sealed))
        assertEquals(listOf(120, 120), listOf(one.seconds, two.seconds))
        two.answer(200, "for two")
        assertEquals("for two", b.await().sealed.decodeToString())
        assertFalse(a.isCompleted)
        // An answer that nobody asked for is nothing special.
        two.answer(200, "again")
        one.answer(502)
        assertEquals(502, a.await().code)
        assertEquals(1, between.connections.get())
    }

    @Test fun whoeverStopsWaitingTakesTheQuestionBack() = withLine { between, line ->
        val asked = async(Dispatchers.IO) { line.ask("https://a.example", "one".toByteArray()) }
        val question = between.next()
        asked.cancelAndJoin()
        assertEquals(question.id to 0, between.next().let { it.id to it.seconds })
        // One that was answered isn't taken back.
        val next = async(Dispatchers.IO) { line.ask("https://a.example", "two".toByteArray()) }
        between.next().answer(200)
        next.await()
        assertNull(between.heard.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun theirNumberIsRounded() = withLine { between, line ->
        val real = List(9) { n ->
            async(Dispatchers.IO) {
                line.ask("https://a.example", "real $n".toByteArray()) { line.ask("https://a.example", "nothing".toByteArray(), isDecoy = true) }
            }.also { delay(30) }
        }
        val open = HashMap<Int, String>()
        while (true) between.heard.poll(700, TimeUnit.MILLISECONDS)?.let { if (it.server.isEmpty()) open -= it.id else open[it.id] = it.sealed } ?: break
        assertEquals(16, open.size)
        assertEquals(9, open.values.count { it.startsWith("real") })
        // It doesn't show either that there are fewer now.
        real.take(5).forEach { it.cancelAndJoin() }
        Thread.sleep(200)
        val more = async(Dispatchers.IO) { line.ask("https://a.example", "real too".toByteArray()) { line.ask("https://a.example", "nothing".toByteArray(), isDecoy = true) } }
        while (true) between.heard.poll(700, TimeUnit.MILLISECONDS)?.let { if (it.server.isEmpty()) open -= it.id else open[it.id] = it.sealed } ?: break
        assertEquals(16, open.size)
        (real + more).forEach { it.cancel() }
    }

    @Test fun realQuestionsAlwaysHaveAPlace() = withLine { between, line ->
        val nothing: suspend () -> Unit = { while (true) try { line.ask("https://a.example", "nothing".toByteArray(), isDecoy = true) } catch (_: IOException) { delay(50) } }
        val real = List(QuestionLine.MOST_OPEN) { async(Dispatchers.IO) { line.ask("https://a.example", "real".toByteArray(), decoy = nothing) } }
        // Never more than the server allows, in the order in which it hears them.
        val open = HashMap<Int, String>()
        while (true) {
            val heard = between.heard.poll(1, TimeUnit.SECONDS) ?: break
            if (heard.sealed.isEmpty()) open -= heard.id else open[heard.id] = heard.sealed
            assertTrue(open.size <= QuestionLine.MOST_OPEN)
        }
        assertEquals(QuestionLine.MOST_OPEN, open.values.count { it == "real" })
        assertTrue(real.none { it.isCompleted })
        real.forEach { it.cancel() }
    }

    @Test fun aQuestionAboutNothingOpensNoConnection() = withLine { between, line ->
        assertFailsWith<IOException> { line.ask("https://a.example", ByteArray(3), isDecoy = true) }
        assertEquals(0, between.connections.get())
    }

    @Test fun aSilentConnectionIsTriedAndThenGivenUp() = withLine(Between(answersPings = false), times = HoldTimes(Random(1)).also { times -> times.silence(0); repeat(6) { times.brokeOff(1) } }) { between, line ->
        val startedAt = System.nanoTime()
        val asked = runCatching { line.ask("https://a.example", ByteArray(3)) }
        assertTrue(asked.exceptionOrNull() is IOException, asked.toString())
        assertEquals(1, between.pings.get())
        assertTrue(System.nanoTime() - startedAt < 60_000_000_000L)
    }

    @Test fun everybodyHearsThatTheConnectionBroke() = withLine { between, line ->
        val asked = List(3) { async(Dispatchers.IO) { runCatching { line.ask("https://a.example", ByteArray(3)) } } }
        repeat(3) { between.next() }
        between.socket!!.close()
        assertTrue(asked.all { it.await().exceptionOrNull() is IOException })
        // The next question makes a new one.
        val again = async(Dispatchers.IO) { line.ask("https://a.example", ByteArray(3)) }
        between.next().answer(200)
        assertEquals(200, again.await().code)
        assertEquals(2, between.connections.get())
    }

    @Test fun aServerThatPassesNoQuestionsOnIsRecognized() = withLine(Between(status = "404 Not Found")) { between, line ->
        assertEquals(between.url, assertFailsWith<NoLineException> { line.ask("https://a.example", ByteArray(3)) }.server)
    }

    /** Otherwise a server could see which chats share a phone by saying that it is too old for anything else. */
    @Test fun nothingFallsBackToOneQuestionAboutAllChats() {
        val heard = java.util.concurrent.ConcurrentLinkedQueue<String>()
        fun server() = localServer().onRequest { socket, head, body -> heard += head + body; socket.reply("404 Not Found") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        server().use { target -> server().use { between ->
            val relay = HttpRelayClient(listOf(target.url), ohttpGatewayUrl = between.url, lines = QuestionLines(scope, HoldTimes()))
            val channels = listOf("a".repeat(64), "b".repeat(64))
            repeat(3) {
                assertTrue(relay.hasLineTo(target.url), "also after it refused")
                assertFailsWith<IOException> { runBlocking { relay.checkWake(channels, target.url) } }
            }
        } }
        scope.cancel()
        assertTrue(heard.isNotEmpty())
        assertTrue(heard.none { "/v1/wake/check" in it || "a".repeat(64) in it })
    }

    @Test fun anUnusedConnectionEnds() = withLine(unusedMs = 300) { between, line ->
        val asked = async(Dispatchers.IO) { line.ask("https://a.example", ByteArray(3)) { awaitCancellation() } }
        val question = between.next()
        Thread.sleep(600)
        assertTrue(between.ended.isEmpty())
        question.answer(200)
        asked.await()
        assertEquals(Unit, between.ended.poll(5, TimeUnit.SECONDS))
    }

    @Test fun allQuestionsWaitForTheSameKeys() = runBlocking {
        val lines = QuestionLines(CoroutineScope(SupervisorJob() + Dispatchers.Default), HoldTimes())
        val asked = AtomicInteger()
        val keys = SealedServerKeys(ByteArray(32), ByteArray(32))
        val all = List(20) { async(Dispatchers.Default) { lines.keysOf("a") { asked.incrementAndGet(); Thread.sleep(300); keys } } }
        assertTrue(all.all { it.await() === keys })
        assertEquals(1, asked.get())
        // Nobody keeps a failure for the next one.
        assertFailsWith<IOException> { lines.keysOf("a") { throw IOException("down") } }
        assertTrue(lines.keysOf("a") { keys } === keys)
    }

    private fun mark(number: Long, since: String = "s", server: String = "a") = ChangeMark(server, since, number)

    /** Questions that a test answers itself, by the names in them. */
    private class Asked { val open = HashMap<List<String>, Pair<ChangeQuestion, CompletableDeferred<ChangeReply>>>(); var count = 0 }

    private fun TestScope.standing(asked: Asked, unusedMs: Long = 60_000) = StandingQuestions(backgroundScope, unusedMs, { 30_000 }) { _, question ->
        val answer = CompletableDeferred<ChangeReply>()
        asked.count++
        asked.open[question.names] = question to answer
        answer.await()
    }

    @Test fun onlyTheChatWithNewsIsAskedAgain() = runTest {
        val asked = Asked()
        val standing = standing(asked)
        val units = listOf(listOf("me"), listOf("chat", "its channel"), listOf("other"))
        val first = async { standing.marksOf("a", units) }
        runCurrent()
        assertTrue(units.all { asked.open.getValue(it).first.since == null })
        for ((names, open) in asked.open.toMap()) open.second.complete(ChangeReply("s", names.map { 1 }, waits = true))
        assertEquals(units.flatten().associateWith { mark(1) }, first.await())
        runCurrent()
        assertEquals(6, asked.count)
        assertEquals(ChangeQuestion(units[1], "s", listOf(1, 1), 120), asked.open.getValue(units[1]).first)
        val news = async { standing.awaitOther("a", first.getCompleted()) }
        runCurrent()
        assertFalse(news.isCompleted)
        asked.open.getValue(units[1]).second.complete(ChangeReply("s", listOf(2, 1), waits = true))
        assertTrue(news.await())
        // Known by now, so nothing is asked.
        assertEquals(mark(2), standing.marksOf("a", units).getValue("chat"))
        runCurrent()
        assertEquals(7, asked.count)
        // A new chat is one question more, and one that is gone isn't asked about any more.
        val changed = async { standing.marksOf("a", units.drop(1) + listOf(listOf("new"))) }
        runCurrent()
        assertEquals(8, asked.count)
        asked.open.getValue(listOf("new")).second.complete(ChangeReply("s", listOf(0), waits = true))
        assertEquals(setOf("chat", "its channel", "other", "new"), changed.await().keys)
    }

    @Test fun afterAnOutageOneAnswerShowsThatTheServerIsBack() = runTest {
        val asked = Asked()
        val standing = standing(asked)
        val units = List(4) { listOf("chat $it") }
        val first = async { standing.marksOf("a", units) }
        runCurrent()
        for ((names, open) in asked.open.toMap()) open.second.complete(ChangeReply("s", names.map { 1 }, waits = true))
        val known = first.await()
        runCurrent()
        val waiting = async { standing.awaitOther("a", known) }
        runCurrent()
        asked.open.getValue(units[2]).second.completeExceptionally(IOException("down"))
        assertFalse(waiting.await())
        // Whoever asks next tries again, and the others go on waiting with what they knew.
        val again = async { standing.marksOf("a", units) }
        runCurrent()
        assertEquals(1, units.count { asked.open.getValue(it).first.since == null })
        assertFalse(again.isCompleted)
        asked.open.getValue(units[0]).second.complete(ChangeReply("s", listOf(1), waits = true))
        assertEquals(known, again.await())
        // And if it doesn't come back, it says so.
        runCurrent()
        asked.open.getValue(units[0]).second.completeExceptionally(NoLineException("a"))
        runCurrent()
        val failed = async { runCatching { standing.marksOf("a", units) } }
        runCurrent()
        asked.open.getValue(units[0]).second.completeExceptionally(NoLineException("a"))
        runCurrent()
        assertTrue(failed.await().exceptionOrNull() is NoLineException)
    }

    @Test fun aServerWithoutRoomIsLeftAloneForAWhile() = runTest {
        val asked = Asked()
        val standing = standing(asked)
        val first = async { standing.marksOf("a", listOf(listOf("chat"))) }
        runCurrent()
        asked.open.getValue(listOf("chat")).second.complete(ChangeReply("s", listOf(1), waits = false))
        first.await()
        val waiting = async { standing.awaitOther("a", mapOf("chat" to mark(1))) }
        runCurrent()
        assertEquals(1, asked.count)
        testScheduler.advanceTimeBy(30_001)
        assertEquals(2, asked.count)
        waiting.cancel()
    }

    @Test fun nobodyAsksWhenNobodyWantsToKnow() = runTest {
        var open = 0
        val standing = StandingQuestions(backgroundScope, 60_000, { 0 }) { _, _ -> open++; try { awaitCancellation() } finally { open-- } }
        val waiting = async { standing.marksOf("a", listOf(listOf("chat"), listOf("other"))) }
        runCurrent()
        assertEquals(2, open)
        waiting.cancelAndJoin()
        testScheduler.advanceTimeBy(59_000)
        assertEquals(2, open)
        testScheduler.advanceTimeBy(2_000)
        assertEquals(0, open)
    }

    @Test fun eachChatIsAQuestionUntilThereAreTooMany() {
        val few = List(20) { "chat $it" }
        assertEquals(few.map { listOf(it, "$it channel") }, (few + few.map { "$it channel" }).oneByOne { it.removeSuffix(" channel") })
        val many = List(400) { "chat $it" }
        val questions = many.oneByOne { it }
        assertTrue(questions.size <= QUESTIONS_AT_ONCE)
        assertEquals(many.toSet(), questions.flatten().toSet())
        // One chat more doesn't mix up the others.
        val before = questions.map { it.toSet() }
        assertEquals(1, (many + "new").oneByOne { it }.count { it.toSet() !in before })
    }

    @Test fun askingAboutNothingLooksLikeAQuestion() = runTest {
        val questions = mutableListOf<ChangeQuestion>()
        val job = async { askAboutNothing({ "random" }) { questions += it; if (questions.size == 2) awaitCancellation() else ChangeReply("s", listOf(0), waits = true) } }
        runCurrent()
        assertEquals(listOf(ChangeQuestion(listOf("random"), waitSeconds = 120), ChangeQuestion(listOf("random"), "s", listOf(0), 120)), questions)
        job.cancel()
    }

    @Test fun unreadableAnswersCountAsNoAnswer() {
        localServer().onRequest { socket, _, _ -> socket.reply("200 OK", "{}".toByteArray()) }.use { server ->
            val client = HttpRelayClient(listOf(server.url))
            assertFailsWith<IOException> { runBlocking { client.askWhatChanged(listOf("a"), server.url) } }
        }
        localServer().onRequest { socket, _, _ -> socket.reply("200 OK", "{}".toByteArray()) }.use { server ->
            val client = HttpRelayClient(listOf(server.url))
            assertFailsWith<IOException> { runBlocking { client.checkWake(listOf("a"), server.url) } }
        }
    }

    @Test fun askingAboutNothingTriesAgainAfterBadJson() = runTest {
        var calls = 0
        val job = async {
            askAboutNothing({ "random" }) {
                calls++
                if (calls == 1) throw kotlinx.serialization.SerializationException("bad json")
                awaitCancellation()
            }
        }
        runCurrent()
        assertEquals(1, calls)
        testScheduler.advanceTimeBy(40_001)
        runCurrent()
        assertEquals(2, calls)
        job.cancel()
    }

    @Test fun aTooLargePingOnlyEndsTheConnection() = Between().use { between ->
        val uncaught = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t -> uncaught += t })
        try {
            runBlocking {
                val line = QuestionLine(between.url, scope, HoldTimes(Random(1)))
                val asked = async(Dispatchers.IO) { runCatching { line.ask("https://a.example", ByteArray(3)) } }
                between.next()
                between.socket!!.frame(9, ByteArray(300 * 1024))
                assertTrue(asked.await().exceptionOrNull() is IOException)
                assertTrue(uncaught.isEmpty(), "unexpected uncaught: $uncaught")
                val again = async(Dispatchers.IO) { line.ask("https://a.example", ByteArray(3)) }
                between.next().answer(200)
                assertEquals(200, again.await().code)
                assertEquals(2, between.connections.get())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun pingLimitIs125Bytes() {
        localServer().onRequest { socket, head, _ ->
            val key = Regex("(?i)sec-websocket-key: (\\S+)").find(head)!!.groupValues[1]
            val digest = java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            socket.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: ${java.util.Base64.getEncoder().encodeToString(digest)}\r\n\r\n".toByteArray())
            socket.frame(9, ByteArray(126))
        }.use { server ->
            val conn = WebSocketConnection()
            try {
                conn.connect(server.url, "/v1/forward/questions", 5_000)
                assertFailsWith<IOException> { conn.read() }
            } finally {
                conn.cut()
            }
        }

        withLine { between, line ->
            val asked = async(Dispatchers.IO) { line.ask("https://a.example", ByteArray(3)) }
            val q = between.next()
            val payload = ByteArray(125) { it.toByte() }
            between.socket!!.frame(9, payload)
            val pong = checkNotNull(between.pongs.poll(5, TimeUnit.SECONDS)) { "125-byte ping was not answered" }
            assertTrue(payload.contentEquals(pong))
            q.answer(200)
            assertEquals(200, asked.await().code)
        }
    }
}

private fun Socket.frame(opcode: Int, bytes: ByteArray) = synchronized(this) {
    val head = when {
        bytes.size < 126 -> byteArrayOf((0x80 or opcode).toByte(), bytes.size.toByte())
        bytes.size <= 0xFFFF -> byteArrayOf((0x80 or opcode).toByte(), 126, (bytes.size ushr 8).toByte(), bytes.size.toByte())
        else -> ByteBuffer.allocate(10).put((0x80 or opcode).toByte()).put(127).putLong(bytes.size.toLong()).array()
    }
    getOutputStream().run { write(head + bytes); flush() }
}
