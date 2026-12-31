package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AccountNewsTest {
    private val me = "a".repeat(64)
    private val old = "1".repeat(64)
    private val met = "2".repeat(64)
    private val told = "3".repeat(64)

    private fun chat(contact: String, archived: Boolean = false, isGroup: Boolean = false) =
        BetaConversation(id = "c$contact", coppiceGroupIdHex = "c$contact", title = "", peerAccountIdHex = contact, isReadOnlyArchive = archived, isGroup = isGroup)

    private fun meta(contact: String) =
        "c$contact" to ConversationCryptoMeta(groupIdHex = "c$contact", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = contact, me = testMe, peerSide = "side", peerDeviceIdHex = "phone")

    @Test
    fun aNewPhoneTellsOldContactsAndNobodyWhoOnlyKnowsItAsItIs() {
        val restored = PersistedBetaBundle(
            appState = HaydnAppState(meAccountIdHex = me, conversations = listOf(chat(old, archived = true), chat(met), chat(me), chat("", isGroup = true))),
            conversationMeta = mapOf(meta(met)),
        )
        assertEquals(listOf(old) to listOf(met), restored.contactsToTell(2))
        val noted = restored.copy(accountNews = mapOf(old to ToldNews(2, 5, "box"), met to ToldNews(2)))
        assertEquals(emptyList<String>() to emptyList(), noted.contactsToTell(2))
        // The next change is for both.
        assertEquals(listOf(old, met) to emptyList(), noted.contactsToTell(3))
    }

    @Test
    fun onlyWhatFollowsWithoutAGapIsTaken() {
        val all = listOf(3L to "c", 2L to "b", 4L to "d", 3L to "c")
        assertEquals(listOf("c", "d"), newerStatements(all, 2))
        assertEquals(listOf("b", "c", "d"), newerStatements(all, 1))
        assertEquals(emptyList(), newerStatements(all, 4))
        assertEquals(emptyList(), newerStatements(all, 0), "the first one is missing")
        assertEquals(emptyList(), newerStatements(listOf(3L to "c", 5L to "e"), 2))
    }

    @Test
    fun eachContactHasALetterboxThatANewPhoneFindsAgain() {
        val key = ByteArray(32) { 7 }
        assertEquals(newsSecret(key, told), newsSecret(ByteArray(32) { 7 }, told.uppercase()))
        assertNotEquals(newsSecret(key, told), newsSecret(key, old))
        assertNotEquals(newsSecret(key, told), newsSecret(ByteArray(32) { 8 }, told))
        assertTrue(isNewsSecret(newsSecret(key, told)))
        assertFalse(isNewsSecret(""))
        assertNotEquals(newsSecret(key, told), newsBox(newsSecret(key, told)))
    }

    /** The delivery store keeps letters in files that aren't encrypted. */
    @Test
    fun aLetterSaysNothingToWhoeverReadsTheStore() {
        val secret = newsSecret(ByteArray(32) { 7 }, told)
        val letter = """{"account":"$me","statements":["the signed list"]}""".encodeToByteArray()
        val stored = sealNews(secret, letter)
        val asText = stored.decodeToString() + stored.toHexLower()
        for (word in listOf(me, "account", "signed", me.take(16))) assertFalse(word in asText, word)
        assertFalse(sealNews(secret, letter).contentEquals(stored), "two of them can't be compared")
        assertEquals(letter.decodeToString(), openNews(secret, stored).decodeToString())
        assertFailsWith<Exception> { openNews(newsSecret(ByteArray(32) { 7 }, old), stored) }
        assertFailsWith<Exception> { openNews(secret, letter) }
    }

    /** The list of one phone is older and lacks a node. They still have to meet. */
    @Test
    fun twoPhonesWithDifferentListsUseANodeTogether() {
        val nodes = (0..9).map { KnownNode(QuilibriumNode("$it.example:8340", "Qm" + "$it".repeat(44)), "operator $it") }
        for (n in 0..50) {
            val secret = newsSecret(ByteArray(32) { n.toByte() }, told)
            val written = newsNodes(nodes, secret)
            assertEquals(4, written.size)
            assertTrue(newsNodes(nodes.drop(1), secret).take(2).any { it in written })
        }
    }

    /** A phone that looks at the nodes every few hours, from the last answer of a server until it has to stop. */
    @Test
    fun aChatGoesOnForWeeksOnlyWhileNodesShowNoChange() {
        val hour = 3_600_000L
        val day = 24 * hour
        assertFalse(WithoutServers.goesOn(null, 1, 2))
        assertTrue(WithoutServers.goesOn(0, null, day - 1))
        assertFalse(WithoutServers.goesOn(0, null, day), "nobody said anything for a day")
        var seen: Long? = null
        for (now in 0L until 40 * day step 4 * hour) {
            if (WithoutServers.showsAll(0, seen, now)) seen = now
            assertEquals(now < 30 * day, WithoutServers.goesOn(0, seen, now), "after ${now / day} days")
        }
        // Six hours without an answer from the nodes.
        assertFalse(WithoutServers.goesOn(0, 10 * day, 10 * day + 6 * hour))
        // What nodes said before the servers did is older than what the servers said.
        assertFalse(WithoutServers.goesOn(10 * day, 9 * day, 11 * day + 1))
        // A clock that was turned back.
        assertFalse(WithoutServers.goesOn(10 * day, 10 * day, 9 * day))
    }

    @Test
    fun aPhoneThatWasOffForLongAsksAServerFirst() {
        val day = 24 * 3_600_000L
        // Switched on again after four days: one look at the nodes is enough.
        assertFalse(WithoutServers.goesOn(0, day, 5 * day))
        assertTrue(WithoutServers.showsAll(0, day, 5 * day))
        // After six, a letter could have come and gone.
        assertFalse(WithoutServers.showsAll(0, day, 7 * day))
        assertFalse(WithoutServers.showsAll(0, null, 6 * day))
        assertFalse(WithoutServers.showsAll(null, day, day + 1))
    }
}
