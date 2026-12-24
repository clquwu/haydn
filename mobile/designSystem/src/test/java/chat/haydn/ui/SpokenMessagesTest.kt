package chat.haydn.ui

import chat.haydn.ui.haydn.sender
import chat.haydn.ui.haydn.spaces.SpaceMessage
import chat.haydn.ui.haydn.spaces.postsAfter
import chat.haydn.ui.haydn.spoken
import chat.haydn.ui.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenMessagesTest {
    private val hello = ChatMessage(
        id = "1", senderName = null, fromMe = false, text = "Hello", file = null, timeLabel = "18:07",
        delivery = null, isFirstInRun = true, isLastInRun = true,
    )

    @Test
    fun aScreenReaderSaysWhoWroteIt() {
        assertEquals("You", hello.copy(fromMe = true).sender("Bob"))
        assertEquals("Bob", hello.sender("Bob"))
        assertEquals("Carol", hello.copy(senderName = " Carol ").sender("Friends"))
        assertEquals("Bob: Hello", hello.spoken("Bob"))
        assertEquals("Bob: Voice note, 5 seconds", hello.copy(text = null, voiceDurationSecs = 5).spoken("Bob"))
        assertEquals("Hello", hello.copy(isNotice = true).spoken("Bob"))
    }

    @Test
    fun onlyNewPostsOfOthersAreSaid() {
        val posts = listOf("1", "2", "3", "4").map { SpaceMessage("Bob", "18:07", "Post $it", id = it) }
        assertEquals(listOf("3", "4"), postsAfter(posts, "2").map { it.id })
        assertEquals(listOf("4"), postsAfter(posts.map { if (it.id == "3") it.copy(fromMe = true) else it }, "2").map { it.id })
        assertEquals(emptyList<SpaceMessage>(), postsAfter(posts, "gone"))
    }
}
