package chat.haydn.app

import chat.haydn.shared.SpaceDesk
import java.time.ZoneOffset
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class SpaceDeskTest {
    private val desk = SpaceDesk(names = mapOf("a" to "Alice", "b" to "Bob"))

    private fun said(what: String, whom: String = "", detail: String = "", channel: String = "") =
        desk.sentence(SpaceDesk.Entry(0, "a", what, whom, channel, detail), emptyList())

    @Test fun `the log says who did what`() {
        assertEquals("Alice banned Bob", said("ban", "b"))
        assertEquals("Alice removed Somebody who left", said("kick", "c"))
        assertEquals("Alice removed Carl", said("kick", "c", "Carl"))
        assertEquals("Alice put Bob in timeout for 1 week", said("timeout", "b", "604800"))
        assertEquals("Alice made an invite for 1 day", said("invite", detail = "24"))
        assertEquals("Alice created #desk", said("channel_new", detail = "desk", channel = "x"))
        assertEquals("Alice deleted a message of Bob in #a deleted channel", said("message_gone", "b", channel = "x"))
        assertEquals("Alice banned Bob and deleted their files", said("ban", "b", "files"))
        assertEquals(
            "Alice banned Bob. Their files are deleted after a day, unless the ban is removed",
            said("ban", "b", "files_later"),
        )
        assertEquals("Alice set how long files stay in #a deleted channel: 7 days", said("files_kept", detail = "7", channel = "x"))
        assertTrue("#a deleted channel, and there from Bob." in said("files_full", "b", channel = "x"))
        assertEquals(
            "Messages take up most of their room in this Space. When it is full, new ones push out the oldest photos and files.",
            said("text_full"),
        )
        assertTrue("Update Haydn" in said("something new"))
    }

    @Test fun `lengths are in words`() {
        assertEquals(listOf("5 minutes", "1 hour", "1 day", "1 week"), timeoutChoices.map { lengthOf(it.second) })
        assertEquals(timeoutChoices.map { it.first }, timeoutChoices.map { lengthOf(it.second) })
        assertEquals("1 minute", lengthOf(0))
        assertEquals("28 Dec, 01:00", momentOf(1_798_419_600_000, ZoneOffset.UTC))
    }

    @Test fun `only admins and the owner can remove moderators`() {
        val owner = SpaceAccess(EVERYTHING, owner = true)
        val admin = SpaceAccess(ADMIN)
        val mod = SpaceAccess(DEFAULT_MEMBER_PERMS or MANAGE_MESSAGES or BAN_MEMBERS)
        val member = SpaceAccess(DEFAULT_MEMBER_PERMS)
        assertTrue(mod.canRemove(member))
        assertFalse(mod.canRemove(mod))
        assertFalse(mod.canRemove(SpaceAccess(MANAGE_MESSAGES)))
        assertFalse(mod.canRemove(admin))
        assertFalse(mod.canRemove(owner))
        assertTrue(admin.canRemove(mod) && admin.canRemove(member))
        assertFalse(admin.canRemove(admin) || admin.canRemove(owner))
        assertTrue(owner.canRemove(mod) && owner.canRemove(admin) && owner.canRemove(member))
        assertFalse(owner.canRemove(owner))
        assertFalse(member.canRemove(member) || member.canRemove(mod))
    }
}
