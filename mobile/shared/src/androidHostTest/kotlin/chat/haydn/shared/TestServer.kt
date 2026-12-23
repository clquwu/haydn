package chat.haydn.shared

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal fun localServer() = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))

internal val ServerSocket.url: String get() = "http://127.0.0.1:$localPort"

/** The first lines of a request. Fails when the connection ends before that. */
internal fun InputStream.readHead(): String {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) {
        val next = read()
        if (next < 0) throw EOFException()
        if (head.length > 64 * 1024) throw IOException("Too long")
        head.append(next.toChar())
    }
    return head.toString()
}

/** Calls [answer] with one request after the other, until the server is closed. It has to close the connection. */
internal fun ServerSocket.onRequest(answer: (socket: Socket, head: String, body: String) -> Unit): ServerSocket {
    thread(isDaemon = true) {
        while (true) {
            val socket = try { accept() } catch (_: IOException) { break }
            runCatching {
                val head = socket.getInputStream().readHead()
                val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                answer(socket, head, socket.getInputStream().readNBytes(length).decodeToString())
            }.onFailure { runCatching { socket.close() } }
        }
    }
    return this
}

internal fun Socket.reply(status: String, body: ByteArray = ByteArray(0)) = use {
    getOutputStream().run {
        write("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
        flush()
    }
}

class TestServerTest {
    @Test
    fun aConnectionThatBreaksOffDoesNotKeepTheServerBusy() {
        localServer().onRequest { socket, _, body -> socket.reply("200 OK", body.toByteArray()) }.use { server ->
            for (start in listOf("", "GET / HTTP/1.1\r\nhost: a")) {
                Socket(server.inetAddress, server.localPort).use { it.getOutputStream().write(start.toByteArray()) }
            }
            Socket(server.inetAddress, server.localPort).use {
                it.soTimeout = 10_000
                it.getOutputStream().write("POST / HTTP/1.1\r\nContent-Length: 2\r\n\r\nhi".toByteArray())
                assertEquals("hi", it.getInputStream().readAllBytes().decodeToString().takeLast(2))
            }
        }
        assertFailsWith<IOException> { "a".repeat(100_000).byteInputStream().readHead() }
    }
}
