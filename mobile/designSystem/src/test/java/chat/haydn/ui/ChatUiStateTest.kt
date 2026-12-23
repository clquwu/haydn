package chat.haydn.ui

import chat.haydn.ui.haydn.MessageSearchHit
import chat.haydn.ui.haydn.MessageSearchPage
import chat.haydn.ui.haydn.VoiceNoteState
import chat.haydn.ui.haydn.voiceTime
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.TrustState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import chat.haydn.ui.haydn.MessageSearchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUiStateTest {
    @Test
    fun playbackOnlyChangesTheActiveNoteAndLoadingTakesPrecedence() {
        assertEquals("Play voice note", VoiceNoteState.forMessage(false, true, true).actionLabel)
        assertEquals(VoiceNoteState.Loading, VoiceNoteState.forMessage(true, true, true))
        assertEquals("Pause voice note", VoiceNoteState.forMessage(true, false, false).actionLabel)
        assertEquals("Resume voice note", VoiceNoteState.forMessage(true, false, true).actionLabel)
    }

    @Test
    fun voiceTimerPadsSecondsAcrossMinuteBoundaries() {
        assertEquals("0:00", voiceTime(0))
        assertEquals("0:07", voiceTime(7))
        assertEquals("1:00", voiceTime(60))
        assertEquals("10:03", voiceTime(603))
    }

    @Test
    fun historyPagesDeduplicateWithinEachChatAndReplaceCursors() {
        val first = MessageSearchHit("a", "Amara", "1", "Dinner?", "09:41")
        val otherChat = first.copy(conversationId = "b", conversationTitle = "Jonas")
        val older = first.copy(messageId = "2")
        val page = MessageSearchPage(listOf(first), mapOf("a" to 32L, "b" to 32L))
            .append(MessageSearchPage(listOf(first, otherChat, older), mapOf("a" to 64L)))
        assertEquals(listOf(first, otherChat, older), page.hits)
        assertEquals(mapOf("a" to 64L), page.nextResumeCursors)
        assertTrue(page.append(MessageSearchPage()).nextResumeCursors.isEmpty())
    }

    @Test
    fun aSearchThatCouldNotReadEverythingSaysSo() = runBlocking {
        val search = MessageSearchState()
        suspend fun load(page: MessageSearchPage) = search.load("dinner") { _, _ -> page }.let { search.status(nothingElse = true) }
        assertEquals("No matching messages yet.", load(MessageSearchPage(nextResumeCursors = mapOf("a" to 32L), incomplete = true)))
        assertEquals("Nothing found, but some older messages couldn’t be read.", load(MessageSearchPage()))
        assertEquals("Some older messages couldn’t be read.", load(MessageSearchPage(listOf(MessageSearchHit("a", "Amara", "1", "Dinner?", "09:41")))))
        search.result = MessageSearchPage()
        assertEquals("No matching chats or messages on this phone.", load(MessageSearchPage()))
    }

    @Test
    fun searchResultsDisappearWithTheirMessage() {
        val stays = MessageSearchHit("a", "Amara", "1", "Dinner?", "09:41")
        val page = MessageSearchPage(listOf(stays, stays.copy(messageId = "2", expiresAtMs = 10)), mapOf("a" to 32L))
        assertEquals(page, page.withoutExpired(9))
        assertEquals(page.copy(hits = listOf(stays)), page.withoutExpired(10))
    }

    @Test
    fun cancelledAndFailedPagesDoNotLoseEarlierHitsOrCursors() = runBlocking {
        val search = MessageSearchState()
        val hit = MessageSearchHit("a", "Amara", "1", "Dinner?", "09:41")
        val first = MessageSearchPage(listOf(hit), mapOf("a" to 32L))
        search.load("dinner") { _, resume ->
            assertTrue(resume.isEmpty())
            first
        }
        search.loading = true
        val older = launch(start = CoroutineStart.UNDISPATCHED) {
            search.load("dinner") { _, _ -> awaitCancellation() }
        }
        older.cancelAndJoin()
        assertFalse(search.failed)
        assertEquals(first, search.result)

        search.load("dinner") { _, _ -> error("Read failed") }
        assertTrue(search.failed)
        assertEquals(first, search.result)
        search.load("dinner") { _, resume ->
            assertEquals(first.nextResumeCursors, resume)
            MessageSearchPage(listOf(hit.copy(messageId = "2")))
        }
        assertFalse(search.failed)
        assertEquals(2, search.result.hits.size)
        assertTrue(search.result.nextResumeCursors.isEmpty())
    }

    @Test
    fun normalTrustNeverOverridesThePrivacyFlag() {
        val preview = FixtureState.sample(privacyClaims = false)
        for (trust in listOf(TrustState.Unverified, TrustState.Verified("12 Nov"))) {
            val chat = preview.copy(activeConversationTrust = trust)
            assertEquals("Chat preview", chat.chatStatus)
            assertEquals("Setting up private chat…", chat.copy(isEnrolling = true).chatStatus)
            assertEquals("Private chat", chat.copy(privacyClaims = true).chatStatus)
        }
    }

    @Test
    fun pausedAndArchivedChatsTakePrecedenceOverPrivateStatus() {
        val chat = FixtureState.sample().copy(activeConversationTrust = TrustState.KeyChanged("Device changed"))
        assertEquals("Device changed. Sending paused", chat.chatStatus)
        assertEquals("Archived · Read only", chat.copy(isReadOnlyArchive = true).chatStatus)
    }

    @Test
    fun anEmojiIsOneLetter() {
        assertEquals(listOf("🌻", "É", ""), listOf("🌻 Mia", " éa", " ").map { chat.haydn.ui.model.firstLetter(it) })
    }
}
