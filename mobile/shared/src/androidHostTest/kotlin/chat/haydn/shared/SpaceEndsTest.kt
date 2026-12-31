package chat.haydn.shared

import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** One server of a Space can lose it, or lie. So its word alone ends no Space that is on others too. */
class SpaceEndsTest {
    private enum class Says { MEMBER, NOT_IN_IT, UNKNOWN, DELETED, NOT_NOW, NO }

    private val servers = mutableListOf<ServerSocket>()

    @AfterTest
    fun stop() = servers.forEach { it.close() }

    private val club = SpaceManifestInfo("s", "Club", founderAccountHex = "olga", inviteCode = "code", adminAccounts = listOf("olga"))

    private fun hub(says: Says): String = localServer().onRequest { socket, head, _ ->
        when (says) {
            Says.MEMBER -> socket.reply("200 OK", Json.encodeToString(club).let { if ("/manifest" in head) it else if (head.startsWith("GET")) "[$it]" else """{"manifest":$it,"proof":$PROOF}""" }.toByteArray())
            Says.NOT_IN_IT -> socket.reply("200 OK", (if ("/manifest" in head) Json.encodeToString(club.copy(inviteCode = "", adminAccounts = emptyList())) else "[]").toByteArray())
            Says.UNKNOWN, Says.DELETED -> if (head.startsWith("GET") && "/manifest" !in head) socket.reply("200 OK", "[]".toByteArray()) else socket.reply(if (says == Says.DELETED) "410 Gone" else "404 Not Found")
            Says.NOT_NOW -> socket.reply("503 Service Unavailable")
            Says.NO -> socket.reply("403 Forbidden")
        }
    }.also { servers += it }.url

    private fun client(hubs: List<String>) = HttpSpaceClient(me = "me", tokensByHub = ConcurrentHashMap(hubs.associate { "$it|me" to ("token" to Long.MAX_VALUE) }))

    private suspend fun isOver(vararg others: Says) = others.map(::hub).let { client(it).isOverOn(it, "s") }

    private suspend fun findAgain(hubs: List<String>, tries: MutableList<String> = mutableListOf(), open: suspend (String, Boolean) -> Unit = { _, _ -> }) =
        client(hubs).findAgain("s", hubs) { hub, _, evenIfMoved -> tries += hub; open(hub, evenIfMoved) }

    @Test
    fun theOthersHaveToAgreeThatASpaceIsOver() = runBlocking {
        assertTrue(isOver(), "with one server, its word counts")
        assertTrue(isOver(Says.DELETED, Says.NOT_IN_IT, Says.UNKNOWN))
        for (still in listOf(Says.MEMBER, Says.NOT_NOW, Says.NO)) assertFalse(isOver(Says.DELETED, still), "$still")
    }

    @Test
    fun oneServerCannotEndARestoredSpace() = runBlocking {
        suspend fun found(vararg says: Says) = findAgain(says.map(::hub))
        val (lost, good) = hub(Says.UNKNOWN) to hub(Says.MEMBER)
        val tries = mutableListOf<String>()
        assertEquals(FoundAgain.OPEN, findAgain(listOf(lost, hub(Says.DELETED), hub(Says.NOT_IN_IT), good), tries))
        assertEquals(listOf(good), tries)
        assertEquals(FoundAgain.DELETED, found(Says.DELETED), "with one server, its word counts")
        assertEquals(FoundAgain.DELETED, found(Says.DELETED, Says.DELETED))
        // One that doesn't know it says nothing about its owner, so it is only seldom asked for.
        for (other in listOf(Says.UNKNOWN, Says.NOT_IN_IT)) assertEquals(listOf(FoundAgain.NOWHERE, FoundAgain.NOWHERE), listOf(found(Says.DELETED, other), found(other)))
        assertEquals(FoundAgain.UNCLEAR, found(Says.DELETED, Says.NOT_NOW))
        // It moved from the first one, and the second one is on the list.
        val moved: suspend (String, Boolean) -> Unit = { hub, evenIfMoved -> if (hub == good && !evenIfMoved) throw NotDoneException(HaydnErrorCopy.SPACE_MOVED) }
        val other = hub(Says.MEMBER)
        assertEquals(FoundAgain.OPEN, findAgain(listOf(good, other), tries.also { it.clear() }, moved))
        assertEquals(listOf(good, other), tries)
        assertEquals(FoundAgain.OPEN, findAgain(listOf(good, lost), tries.also { it.clear() }, moved))
        assertEquals(listOf(good, good), tries)
    }

    @Test
    fun anInviteWorksAlthoughItsFirstServerLostTheSpace() = runBlocking {
        suspend fun join(vararg says: Says) = says.map(::hub).let { hubs -> hubs.indexOf(client(hubs).joinSpace(hubs, "s", "code", "Max") {}.first) }
        assertEquals(listOf(1, 1), listOf(join(Says.UNKNOWN, Says.MEMBER), join(Says.DELETED, Says.MEMBER)))
        assertEquals(404, assertFailsWith<SpaceHttpStatusException> { join(Says.UNKNOWN, Says.UNKNOWN) }.statusCode)
        // One that knows the Space and doesn't let anybody in has the last word.
        assertEquals(403, assertFailsWith<SpaceHttpStatusException> { join(Says.NO, Says.MEMBER) }.statusCode)
    }

    private companion object {
        const val PROOF = """{"space_id":"s","membership_root_hex":"","leaf_index":0,"total_leaves":1,"siblings_hex":[],"member":{"account_id_hex":"me","display_name":"Max"}}"""
    }
}
