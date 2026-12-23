package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserSessionTest {
    @Test
    fun aNewNameAloneIsNewsForTheBrowser() {
        val session = BrowserSession()
        assertFalse(session.has(emptyList(), "Ada"), "an account without chats has a name too")
        session.order = listOf("chat")
        session.me = "Ada"
        assertTrue(session.has(listOf("chat"), "Ada"))
        assertFalse(session.has(listOf("chat"), "Grace"))
        session.restart("epoch")
        assertFalse(session.has(emptyList(), "Ada"))
    }
}
