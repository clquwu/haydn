package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NotesTest {
    private fun note(id: String, atMs: Long = 1_000, text: String? = "Note $id") =
        BetaMessage(id, fromMe = true, senderName = null, text = text, createdAtMs = atMs, timeLabel = "")
    private val empty = PersistedBetaBundle(appState = HaydnAppState(meAccountIdHex = "me"))

    @Test
    fun aNoteIsAddedToTheOneChat() {
        val b = empty.withNote(note("a")).withNote(note("b"))
        assertEquals(listOf("a", "b"), b.appState.conversations.single().messages.map { it.eventIdHex })
        assertEquals(b, b.withNotes())
    }

    @Test
    fun aNoteIsBackedUpButIsNoContact() {
        val b = empty.withNote(note("a"))
        assertEquals("Note a", note("a").toArchive(NOTES_CHAT, emptySet())?.text)
        assertTrue(b.directorySnapshot().first.contacts.isEmpty())
    }

    @Test
    fun notesGoOnAfterARestore() {
        val here = empty.withNote(note("c", 3_000)).appState.conversations
        val all = here.withArchived(listOf(note("a", 1_000), note("c", 3_000)), NOTES_CHAT).single()
        assertEquals(listOf("a", "c"), all.messages.map { it.eventIdHex })
        val fresh = emptyList<BetaConversation>().withArchived(listOf(note("a")), NOTES_CHAT).single()
        assertTrue(!fresh.isReadOnlyArchive && fresh.isLocalCoppiceBacked && fresh.title == "Note to self")
    }

    @Test
    fun aNoteCanBeChangedAndDeleted() {
        val b = empty.withNote(note("a"))
        fun change(c: MessageChange) = b.withWaitingChange(NOTES_CHAT, c).withChangesMade(NOTES_CHAT).appState.conversations.single().messages.single()
        assertEquals("New", change(MessageChange("a", mine = true, atMs = 2_000, text = "New")).text)
        assertTrue(change(MessageChange("a", mine = true, atMs = 2_000)).isDeleted)
    }

    @Test
    fun noteFileDecisionAfterFailure() {
        assertEquals(NoteFile.FORGET, afterFailedNote(wasCutOff = false, isThere = true))
        assertEquals(NoteFile.KEEP, afterFailedNote(wasCutOff = true, isThere = null))
        assertEquals(NoteFile.SAVED, afterFailedNote(wasCutOff = true, isThere = true))
        assertEquals(NoteFile.FORGET, afterFailedNote(wasCutOff = true, isThere = false))
    }
}
