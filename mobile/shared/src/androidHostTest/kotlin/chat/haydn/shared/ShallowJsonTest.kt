package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ShallowJsonTest {
    @Test
    fun limits_nesting_depth_without_crashing() {
        val ok = "[".repeat(32) + "]".repeat(32)
        assertEquals(ok, requireShallowJson(ok))
        assertFailsWith<IllegalArgumentException> { requireShallowJson("[".repeat(33) + "]".repeat(33)) }
        assertFailsWith<IllegalArgumentException> { requireShallowJson("{".repeat(100_000) + "}".repeat(100_000)) }
        assertFailsWith<IllegalArgumentException> { requireShallowJson("]".repeat(1)) }
    }

    @Test
    fun refuses_non_json_tricks_and_unterminated_strings() {
        for (bad in listOf("'\"'", "a\"[", "/*\"*/", "#", "{\"a\":\"open", "{\"a\":\"\\")) {
            assertFailsWith<IllegalArgumentException>(bad) { requireShallowJson(bad) }
        }
    }

    @Test
    fun ignores_brackets_and_escaped_quotes_inside_strings() {
        val nestedText = """{"note":"\"${"[".repeat(60)}${"{".repeat(60)}\""}"""
        assertEquals(nestedText, requireShallowJson(nestedText))
        val statement = """{"version":1,"account":"${"ab".repeat(32)}","revision":2,"devices":[{"id":"${"cd".repeat(16)}","public_key":"${"ef".repeat(32)}"}],"expires_at":1800000000,"signature":"sig"}"""
        assertEquals(statement, requireShallowJson(statement))
    }
}
