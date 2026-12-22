package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpaceHubsTest {
    private val first = "https://one.example"
    private val second = "https://two.example"
    private val message = SpaceMessageInfo(eventId = "a", spaceId = "s", channelId = "general", seq = 7, authorAccountHex = "me", authorName = "Alice", body = "Hi", createdAtMs = 1)
    private val space = BetaSpace(
        SpaceManifestInfo("s", "Club", founderAccountHex = "me", activeHubs = listOf(first, second)),
        activeHubUrl = first,
        messagesByChannel = mapOf("general" to listOf(message)),
        seenSeqByChannel = mapOf("general" to 7L),
    )

    @Test
    fun movingToAnotherHubLoadsItsMessagesAgain() {
        val moved = space.onHub(second)
        assertEquals(second, moved.activeHubUrl)
        assertTrue(moved.messagesByChannel.isEmpty())
        assertEquals(space.seenSeqByChannel, moved.seenSeqByChannel)
        assertEquals(space, space.onHub(first))
    }

    @Test
    fun onlyTheOwnerAndAdminsCopyBetweenHubs() {
        assertTrue(space.isAdmin("me"))
        assertFalse(space.isAdmin("someone else"))
    }

    @Test
    fun changesAreCopiedAfterAMinuteAndEverythingElseNowAndThen() {
        val copied = SpaceCopy(version = 1, atMs = 0, complete = true)
        assertFalse(copied.isDue(2, 59_000))
        assertTrue(copied.isDue(2, 60_000))
        assertFalse(copied.isDue(1, 60_000))
        assertTrue(copied.isDue(1, 600_000))
        // A hub that didn't answer is not asked every minute.
        assertFalse(copied.copy(complete = false).isDue(2, 60_000))
    }
}
