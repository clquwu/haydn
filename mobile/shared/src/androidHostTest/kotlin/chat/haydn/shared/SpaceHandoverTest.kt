package chat.haydn.shared

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SpaceHandoverTest {
    private val me = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val space = BetaSpace(
        SpaceManifestInfo("s", "Club", founderAccountHex = bob, manifestRevision = 10_002),
        me = me,
    )

    private fun client(url: String, signInToken: Boolean = true) = HttpSpaceClient(
        me = me,
        statementJsonProvider = { "{}" },
        proofSigner = { _, _, _, _ -> "proof" },
        tokensByHub = ConcurrentHashMap(
            if (signInToken) mapOf("$url|$me" to ("token" to Long.MAX_VALUE)) else emptyMap(),
        ),
    )

    private fun listed(founder: String, revision: Long) = listOf(
        SpaceManifestInfo("s", "Club", founderAccountHex = founder, manifestRevision = revision),
    )

    @Test
    fun tellsOldHubWithLowerRevision() = runBlocking {
        val told = AtomicInteger()
        var sentBody = ""
        localServer().onRequest { socket, head, body ->
            if (head.startsWith("POST") && "/transfer-owner" in head) {
                told.incrementAndGet()
                sentBody = body
                socket.reply("200 OK", Json.encodeToString(space.manifest).toByteArray())
            } else {
                socket.reply("404 Not Found")
            }
        }.use { hub ->
            assertTrue(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob))
            assertEquals(1, told.get())
            assertTrue(bob in sentBody)
        }
    }

    @Test
    fun skipsWhenAlreadyNewOrOtherOwnerOrNotListed() = runBlocking {
        val told = AtomicInteger()
        localServer().onRequest { socket, _, _ ->
            told.incrementAndGet()
            socket.reply("500 Internal Server Error")
        }.use { hub ->
            val client = client(hub.url)
            assertTrue(client.tellOfHandover(hub.url, listed(me, 10_002), space, bob))
            assertTrue(client.tellOfHandover(hub.url, listed(me, 10_003), space, bob))
            assertTrue(client.tellOfHandover(hub.url, listed(bob, 2), space, bob))
            assertTrue(client.tellOfHandover(hub.url, emptyList(), space, bob))
            assertEquals(0, told.get())
        }
    }

    @Test
    fun treats403AsDoneAndTransientFailuresAsNotDone() = runBlocking {
        // 403 while manifest still names old owner: done, the new owner's phone brings it.
        localServer().onRequest { socket, head, _ ->
            when {
                head.startsWith("POST") && "/transfer-owner" in head -> socket.reply("403 Forbidden")
                "/manifest" in head -> socket.reply("200 OK", Json.encodeToString(space.manifest.copy(founderAccountHex = me, manifestRevision = 2)).toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.use { hub ->
            assertTrue(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob))
        }

        // 401, 429, 500: not done.
        for ((status, reason) in listOf(401 to "Unauthorized", 429 to "Too Many Requests", 500 to "Internal Server Error")) {
            localServer().onRequest { socket, head, _ ->
                if ("/v1/session" in head) {
                    socket.reply("200 OK", """{"token":"t","expires_at_ms":${Long.MAX_VALUE}}""".toByteArray())
                } else {
                    socket.reply("$status $reason")
                }
            }.use { hub ->
                assertFalse(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob), "HTTP $status should not be done")
            }
        }

        // No answer (IOException): not done.
        localServer().onRequest { socket, _, _ -> socket.close() }.use { hub ->
            assertFalse(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob))
        }
    }
}
