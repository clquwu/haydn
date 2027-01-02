package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
        val steps = ConcurrentLinkedQueue<Int>()
        var sentBody = ""
        localServer().onRequest { socket, head, body ->
            if (head.startsWith("POST") && "/transfer-owner" in head) {
                sentBody = body
                steps += Json.parseToJsonElement(body).jsonObject.getValue("step").jsonPrimitive.int
                socket.reply("200 OK", Json.encodeToString(space.manifest).toByteArray())
            } else {
                socket.reply("404 Not Found")
            }
        }.use { hub ->
            assertTrue(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob, step = 3))
            assertEquals(listOf(3), steps.toList())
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
            assertTrue(client.tellOfHandover(hub.url, listed(me, 10_002), space, bob, step = 0))
            assertTrue(client.tellOfHandover(hub.url, listed(me, 10_003), space, bob, step = 0))
            assertTrue(client.tellOfHandover(hub.url, listed(bob, 2), space, bob, step = 0))
            assertTrue(client.tellOfHandover(hub.url, emptyList(), space, bob, step = 0))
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
            assertTrue(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob, step = 0))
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
                assertFalse(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob, step = 0), "HTTP $status should not be done")
            }
        }

        // No answer (IOException): not done.
        localServer().onRequest { socket, _, _ -> socket.close() }.use { hub ->
            assertFalse(client(hub.url).tellOfHandover(hub.url, listed(me, 2), space, bob, step = 0))
        }
    }

    @Test
    fun handoverStepChecksFirstOwningHubAndHandlesOutages() = runBlocking<Unit> {
        fun exportBody(owner: String, changes: Int? = null): ByteArray {
            val manifest = Json.encodeToString(space.manifest.copy(founderAccountHex = owner))
            val origin = changes?.let { count ->
                ""","origin":{"changes":[${List(count) { "{}" }.joinToString(",")}]}"""
            }.orEmpty()
            return """{"manifest":$manifest$origin}""".toByteArray()
        }

        fun clientFor(vararg urls: String) = HttpSpaceClient(
            me = me,
            statementJsonProvider = { "{}" },
            proofSigner = { _, _, _, _ -> "proof" },
            tokensByHub = ConcurrentHashMap(urls.associate { "$it|$me" to ("token" to Long.MAX_VALUE) }),
        )

        val down = localServer().onRequest { socket, _, _ -> socket.reply("503 Service Unavailable") }
        val otherOwner = localServer().onRequest { socket, _, _ -> socket.reply("200 OK", exportBody(bob, changes = 5)) }
        val forbidden = localServer().onRequest { socket, _, _ -> socket.reply("403 Forbidden") }
        val unreadable = localServer().onRequest { socket, _, _ -> socket.reply("200 OK", "{not json".toByteArray()) }
        val restored = localServer().onRequest { socket, head, _ ->
            if ("since_ms=0" in head) socket.reply("200 OK", exportBody(me, changes = 3))
            else socket.reply("404 Not Found")
        }
        val ownsAt2 = localServer().onRequest { socket, _, _ -> socket.reply("200 OK", exportBody(me, changes = 2)) }
        val ownsNoOrigin = localServer().onRequest { socket, _, _ -> socket.reply("200 OK", exportBody(me)) }
        down.use { otherOwner.use { forbidden.use { unreadable.use { restored.use { ownsAt2.use { ownsNoOrigin.use {
            val client = clientFor(down.url, otherOwner.url, forbidden.url, unreadable.url, restored.url, ownsAt2.url, ownsNoOrigin.url)
            assertEquals(2, client.handoverStep(listOf(down.url, ownsAt2.url), "s"))
            assertEquals(2, client.handoverStep(listOf(unreadable.url, ownsAt2.url), "s"))
            assertEquals(3, client.handoverStep(listOf(restored.url), "s"))
            assertEquals(2, client.handoverStep(listOf(otherOwner.url, ownsAt2.url), "s"))
            assertEquals(0, client.handoverStep(listOf(ownsNoOrigin.url), "s"))
            assertNull(client.handoverStep(listOf(otherOwner.url, forbidden.url), "s"))
            assertNull(client.handoverStep(listOf(otherOwner.url, down.url), "s"))
            assertFailsWith<IOException> { client.handoverStep(listOf(down.url), "s") }
            assertFailsWith<IOException> { client.handoverStep(listOf(unreadable.url), "s") }
        } } } } } } }
    }

    @Test
    fun transferOwnerSendsSameStepToEveryHub() = runBlocking {
        val seen = ConcurrentLinkedQueue<Pair<String, Int>>()
        val first = localServer().onRequest { socket, head, body ->
            if (head.startsWith("POST") && "/transfer-owner" in head) {
                seen += "first" to Json.parseToJsonElement(body).jsonObject.getValue("step").jsonPrimitive.int
                socket.reply("503 Service Unavailable")
            } else {
                socket.reply("404 Not Found")
            }
        }
        val second = localServer().onRequest { socket, head, body ->
            if (head.startsWith("POST") && "/transfer-owner" in head) {
                seen += "second" to Json.parseToJsonElement(body).jsonObject.getValue("step").jsonPrimitive.int
                socket.reply("200 OK", Json.encodeToString(space.manifest).toByteArray())
            } else {
                socket.reply("404 Not Found")
            }
        }
        val client = HttpSpaceClient(
            me = me,
            statementJsonProvider = { "{}" },
            proofSigner = { _, _, _, _ -> "proof" },
            tokensByHub = ConcurrentHashMap(listOf(first, second).associate { "${it.url}|$me" to ("token" to Long.MAX_VALUE) }),
        )
        first.use { second.use {
            assertEquals(second.url, client.transferOwner(listOf(first.url, second.url), "s", bob, step = 2).first)
            assertEquals(listOf("first" to 2, "second" to 2), seen.toList())
        } }
    }

    @Test
    fun oldSavedHandoverLoadsWithStepZero() {
        val loaded = Json.decodeFromString<SpaceHandover>("""{"to":"$bob","waitingFor":["https://a.example"]}""")
        assertEquals(SpaceHandover(bob, listOf("https://a.example"), 0), loaded)
    }

    @Test
    fun refusesSettingsOfAnotherSpace() = runBlocking {
        val other = SpaceManifestInfo("b", "Other", founderAccountHex = bob, manifestRevision = 99)
        localServer().onRequest { socket, _, _ ->
            socket.reply("200 OK", Json.encodeToString(other).toByteArray())
        }.use { hub ->
            val client = client(hub.url)
            assertFailsWith<IOException> { client.manifest(hub.url, "s") }
            assertFailsWith<IOException> { client.updateSpace(listOf(hub.url), "s", "New", null, null, null) }
            assertFailsWith<IOException> { client.deleteChannel(listOf(hub.url), "s", "c") }
            assertFalse(client.hasSpace(hub.url, "s"))
        }
    }

    @Test
    fun forwardNewOwnerBringsProofWhenBackupClaimsMeAndHandlesRefusal() = runBlocking {
        var mainStatus = "200 OK"
        var mainOwner = bob
        var proofs = 0
        val main = localServer().onRequest { socket, head, _ ->
            when {
                head.startsWith("POST") && "/replicate" in head -> {
                    proofs++
                    if (mainStatus == "200 OK") {
                        mainOwner = me
                        socket.reply("200 OK", """{"space_id":"s","name":"Club","founder_account_hex":"$me","admin_accounts":["$me"],"manifest_revision":11}""".toByteArray())
                    } else {
                        socket.reply(mainStatus)
                    }
                }
                head.startsWith("GET") && "/manifest" in head -> {
                    val owner = if (mainOwner == me) me else bob
                    val rev = if (mainOwner == me) 11 else 10
                    socket.reply("200 OK", """{"space_id":"s","name":"Club","founder_account_hex":"$owner","admin_accounts":["$owner"],"manifest_revision":$rev}""".toByteArray())
                }
                else -> socket.reply("404 Not Found")
            }
        }
        val backup = localServer()
        val bobSpace = SpaceManifestInfo("s", "Club", founderAccountHex = bob, adminAccounts = listOf(bob), manifestRevision = 10, activeHubs = listOf(main.url, backup.url))
        val mySpace = SpaceManifestInfo("s", "Club", founderAccountHex = me, adminAccounts = listOf(me), manifestRevision = 11, activeHubs = listOf(main.url, backup.url))
        val proofCopy = """{"manifest":${Json.encodeToString(mySpace)},"members":{"$me":{"account_id_hex":"$me","display_name":"Me","role_ids":["member","owner"],"joined_at_ms":1,"banned":false}},"channel_events":{},"changes":{},"origin":{"creator":"$bob","salt":"s","changes":[{"proof":"sig"}]},"statements":[]}"""
        backup.onRequest { socket, head, _ ->
            if (head.startsWith("GET") && "/replicate" in head) socket.reply("200 OK", proofCopy.toByteArray())
            else socket.reply("404 Not Found")
        }
        main.use { backup.use {
            val c = HttpSpaceClient(
                me = me,
                statementJsonProvider = { "{}" },
                proofSigner = { _, _, _, _ -> "proof" },
                tokensByHub = ConcurrentHashMap(listOf(main, backup).associate { "${it.url}|$me" to ("token" to Long.MAX_VALUE) }),
            )
            // Main refuses (403): no owner change, no retry pause.
            mainStatus = "403 Forbidden"
            val refused = forwardNewOwner(c, backup.url, main.url, "s", me)
            assertNull(refused.onMain)
            assertFalse(refused.canRetry)
            assertEquals(1, proofs)
            assertEquals(bob, mainOwner)

            // Main temporarily down (503): retries later.
            mainStatus = "503 Service Unavailable"
            val temp = forwardNewOwner(c, backup.url, main.url, "s", me)
            assertNull(temp.onMain)
            assertTrue(temp.canRetry)

            // Main returns 200 but still names Bob: no owner change.
            mainStatus = "200 OK"
            val staleMain = localServer().onRequest { socket, head, _ ->
                if (head.startsWith("POST") && "/replicate" in head) socket.reply("200 OK", Json.encodeToString(bobSpace).toByteArray())
                else if (head.startsWith("GET") && "/manifest" in head) socket.reply("200 OK", Json.encodeToString(bobSpace).toByteArray())
                else socket.reply("404 Not Found")
            }
            staleMain.use {
                val sc = HttpSpaceClient(
                    me = me,
                    statementJsonProvider = { "{}" },
                    proofSigner = { _, _, _, _ -> "proof" },
                    tokensByHub = ConcurrentHashMap(listOf(staleMain, backup).associate { "${it.url}|$me" to ("token" to Long.MAX_VALUE) }),
                )
                val unchanged = forwardNewOwner(sc, backup.url, staleMain.url, "s", me)
                assertNull(unchanged.onMain)
                assertFalse(unchanged.canRetry)
            }

            // Main accepts: returns manifest with me as founder; takingSettings from main flips isMine, while backup does not.
            val accepted = forwardNewOwner(c, backup.url, main.url, "s", me)
            assertEquals(me, accepted.onMain?.founderAccountHex)
            assertFalse(accepted.canRetry)
            val saved = BetaSpace(bobSpace, activeHubUrl = backup.url, me = me, manifestHub = backup.url)
            assertFalse(saved.isMine)
            assertTrue(shouldForwardNewOwner(saved, main.url, backupSaysMe = true))
            assertFalse(shouldForwardNewOwner(saved.copy(handover = SpaceHandover(bob, listOf(main.url), 1)), main.url, backupSaysMe = true))
            assertFalse(shouldForwardNewOwner(saved, main.url, backupSaysMe = false))
            assertFalse(saved.takingSettings(backup.url, mySpace).isMine)
            assertTrue(saved.takingSettings(main.url, accepted.onMain!!.copy(activeHubs = listOf(main.url, backup.url))).isMine)
        } }
    }
}
