package chat.haydn.ui

import chat.haydn.ui.haydn.Mark
import chat.haydn.ui.haydn.readMarks
import kotlin.system.measureTimeMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageTextTest {
    private fun links(text: String) = readMarks(text).links.map { it.address }
    private fun parts(text: String) = readMarks(text).let { m -> m.text to m.parts.map { it.mark to m.text.substring(it.start, it.end) } }

    @Test
    fun linksEndWhereTheSentenceGoesOn() {
        assertEquals(listOf("https://haydn.chat/a_b_c?x=1*2"), links("See https://haydn.chat/a_b_c?x=1*2."))
        assertEquals(listOf("https://en.wikipedia.org/wiki/Haydn_(crater)"), links("(https://en.wikipedia.org/wiki/Haydn_(crater))"))
        assertEquals(listOf("https://www.haydn.chat"), links("www.haydn.chat, please"))
        assertEquals(listOf("haydn://space/abc#k=1"), links("Join haydn://space/abc#k=1"))
        assertEquals(listOf("https://a.org", "HTTP://b.org"), links("https://a.org HTTP://b.org"))
        assertEquals("**https://a.org** is bold", listOf("https://a.org"), links("**https://a.org**"))
    }

    @Test
    fun onlyAddressesOfTheWebAndOfHaydnAreLinks() {
        for (text in listOf("javascript:alert(1)", "file:///sdcard/a", "intent://x#Intent;end", "haydn://link/abc", "me@www.a.org", "https://", "https://..."))
            assertEquals(text, emptyList<String>(), links(text))
        // A hidden character that turns the text around ends the address.
        assertEquals(listOf("https://good.org/"), links("https://good.org/\u202Egro.live"))
    }

    @Test
    fun marksAreTakenOutOfTheText() {
        assertEquals("a bold b" to listOf(Mark.Bold to "bold"), parts("a **bold** b"))
        assertEquals("very much so" to listOf(Mark.Italic to "much", Mark.Bold to "very much so"), parts("**very *much* so**"))
        assertEquals("x and y" to listOf(Mark.Italic to "x", Mark.Italic to "y"), parts("*x* and _y_"))
        assertEquals("gone" to listOf(Mark.Strike to "gone"), parts("~~gone~~"))
        assertEquals("**no** marks" to listOf(Mark.Code to "**no** marks"), parts("`**no** marks`"))
        assertEquals("a\nb" to listOf(Mark.Code to "a\nb"), parts("```\na\nb\n```"))
    }

    @Test
    fun ordinaryTextStaysAsItIs() {
        for (text in listOf("2 * 3 * 4", "5*3*2", "snake_case_name", "** not bold **", "¯\\_(ツ)_/¯", "****", "a: b", "`", "~~", "* one\n* two"))
            assertEquals(text to emptyList<Pair<Mark, String>>(), parts(text))
    }

    @Test
    fun hostileTextIsReadQuickly() {
        val nasty = listOf("**a ", "*a ", "_a ", "~~a ", "`", "```", "https://(", "www.", "**_~~").map { it.repeat(32_000 / it.length) }
        for (text in nasty) assertTrue(text.take(8), measureTimeMillis { readMarks(text) } < 1_500)
    }
}
