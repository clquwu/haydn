package chat.haydn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkGateTest {
    @Test
    fun opensImmediatelyWhenNotAsking() {
        val opened = mutableListOf<String>()
        val gate = LinkGate({ false }, opened::add)
        gate.openUri("https://example.com")
        assertNull(gate.waiting)
        assertEquals(listOf("https://example.com"), opened)
    }

    @Test
    fun waitsForYesAndOpensOnlyOnce() {
        val opened = mutableListOf<String>()
        val gate = LinkGate({ true }, opened::add)
        gate.openUri("https://example.com")
        assertEquals("https://example.com", gate.waiting)
        assertTrue(opened.isEmpty())

        assertTrue(gate.answer(true))
        assertNull(gate.waiting)
        assertEquals(listOf("https://example.com"), opened)

        assertTrue(gate.answer(true))
        assertEquals(listOf("https://example.com"), opened)
    }

    @Test
    fun cancelOpensNothing() {
        val opened = mutableListOf<String>()
        val gate = LinkGate({ true }, opened::add)
        gate.openUri("https://example.com")
        assertTrue(gate.answer(false))
        assertNull(gate.waiting)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun failingBrowserReturnsFalse() {
        val gate = LinkGate({ true }) { error("no browser") }
        gate.openUri("https://example.com")
        assertFalse(gate.answer(true))
        assertNull(gate.waiting)
    }
}
