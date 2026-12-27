package chat.haydn.ui.haydn.spaces

import chat.haydn.ui.haydn.readMarks
import chat.haydn.ui.haydn.withMentions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MentionsTest {
    private fun found(text: String, vararg names: String) = Mentions.find(text, names.toList()).map { it.second }

    @Test
    fun `the longest name after an @ counts`() {
        assertEquals(listOf("Bob Builder", "Bob"), found("@Bob Builder and @bob, hi", "Bob", "Bob Builder"))
        assertEquals(emptyList<String>(), found("@Bobby bob@Bob.example Bob @ Bob", "Bob"))
        assertEquals(listOf("Bob", "Bob", "Zoë"), found("(@Bob) @Bob's @Zoë!", "Bob", "Zoë"))
        assertEquals(listOf("C++", "🦊"), found("@C++x @🦊", "C++", "🦊"))
        // Names are what people choose, and can look like a pattern.
        assertEquals(listOf(".*"), found("@.* @anything", ".*", ""))
    }

    @Test
    fun `a name that several people have only counts when it was picked`() {
        val people = listOf(Mentionable("1", "Bob"), Mentionable("2", "bob"), Mentionable("3", "Carol"))
        assertEquals(listOf("3"), Mentions.of("@Bob @carol", emptyList(), people).map { it.id })
        assertEquals(listOf("2", "3"), Mentions.of("@Bob @carol @Bob", listOf(Mentionable("1", "Bob"), Mentionable("2", "Bob")), people).map { it.id })
        // Picked, but then deleted from the text.
        assertEquals(emptyList<Mentionable>(), Mentions.of("hello", listOf(Mentionable("1", "Bob")), people))
        val many = (1..50).map { Mentionable("$it", "n$it") }
        assertEquals(Mentions.MOST, Mentions.of(many.joinToString(" ") { "@${it.name}" }, emptyList(), many).size)
    }

    @Test
    fun `a name is being typed until it can't be one any more`() {
        assertEquals("", Mentions.typing("Hi @"))
        assertEquals("Bo", Mentions.typing("Hi @Bo"))
        assertEquals("Bob Bu", Mentions.typing("Hi @Bob Bu"))
        for (text in listOf("Hi", "bob@ex", "Hi @ bob", "Hi @Bob is here", "@Bob\n", "@" + "a".repeat(33))) assertNull(text, Mentions.typing(text))
        assertTrue(Mentions.fits("Bob Builder", "bui") && Mentions.fits("Bob Builder", "BOB B"))
        assertFalse(Mentions.fits("Bob Builder", "uilder"))
    }

    @Test
    fun `names stand out in the text but not in code`() {
        val marked = readMarks("**hey @Bob** `@Bob` @Bob").withMentions(listOf("Bob"))
        assertEquals("hey @Bob @Bob @Bob", marked.text)
        assertEquals(listOf("@Bob" to 4, "@Bob" to 14), marked.parts.filter { it.mark.name == "Mention" }.map { marked.text.substring(it.start, it.end) to it.start })
    }
}
