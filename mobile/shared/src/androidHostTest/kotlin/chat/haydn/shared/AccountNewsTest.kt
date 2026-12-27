package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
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
        "c$contact" to ConversationCryptoMeta(groupIdHex = "c$contact", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = contact)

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
}
