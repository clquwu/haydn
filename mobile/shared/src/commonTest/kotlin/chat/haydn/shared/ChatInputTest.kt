package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatInputTest {
    private val token = "0123456789abcdef0123456789ABCDEF"

    @Test
    fun preservesOriginAndPinsExactly() {
        val pins = "#a=" + "a".repeat(64) + "&o=" + "B".repeat(64)
        for (link in listOf(
            "haydn://invite/$token?r=https%3A%2F%2Fexample.org$pins",
            "https://example.org/i/$token$pins",
            "http://127.0.0.1:8787/i/$token$pins",
        )) {
            val invite = assertIs<ChatInput.Invite>(ChatInput.classify(" $link\n"))
            assertEquals(link, invite.prefill)
            assertFalse(invite.needsFullLink)
        }
    }

    @Test
    fun unpinnedLinksAndCodesNeverBecomeUsernameRequests() {
        for (input in listOf(
            token, token.chunked(4).joinToString(" "), "haydn://invite/$token", "https://example.org/i/$token",
            "haydn://invite/$token#a=1234", "https://example.org/i/$token#o=1234&a=",
        )) {
            assertTrue(assertIs<ChatInput.Invite>(ChatInput.classify(input)).needsFullLink)
        }
        assertIs<ChatInput.Username>(ChatInput.classify("@$token"))
    }

    @Test
    fun normalizesExactUsernames() {
        for (input in listOf("@alice", "alice", "  @ALIce  ")) {
            val username = assertIs<ChatInput.Username>(ChatInput.classify(input))
            assertEquals("alice", username.handle)
            assertEquals("@alice", username.prefill)
        }
    }

    @Test
    fun aUsernameCanNameItsServer() {
        for (input in listOf("@alice@relay.example.org", " Alice@Relay.Example.org ")) {
            assertEquals("alice@relay.example.org", assertIs<ChatInput.Username>(ChatInput.classify(input)).handle)
        }
        assertEquals(HandleAddress("alice", "10.0.2.2:8787"), HandlePolicy.parseAddress("@alice@10.0.2.2:8787"))
        assertEquals(HandleAddress("alice", null), HandlePolicy.parseAddress("@alice"))
    }

    @Test
    fun rejectsEmptyAmbiguousAndUnrelatedInputs() {
        for (input in listOf("@alice@", "@alice@relay", "@alice@relay.example.org/x", "@a@b.c@d.e", "@al@relay.example.org", "", "  ", "@", "ab", "a..b", "two words", "haydn://invite/",
            "haydn://other/$token", "https://example.org/?q=/i/$token", "https://example.org/i/")) {
            assertNull(ChatInput.classify(input))
        }
    }
}
