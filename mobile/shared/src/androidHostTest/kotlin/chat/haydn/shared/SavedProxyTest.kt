package chat.haydn.shared

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SavedProxyTest {
    private fun withFolder(block: (File) -> Unit) {
        val folder = Files.createTempDirectory("haydn-saved-proxy-").toFile()
        try {
            block(folder)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun readsMissingEmptySavedAndUnreadableProxy() = withFolder { folder ->
        val saved = SavedProxy(folder) { 42 }
        assertNull(saved.read())
        assertTrue(saved.isMissing())

        saved.write("")
        assertEquals("", saved.read())

        saved.write("127.0.0.1:9050")
        assertEquals("127.0.0.1:9050", saved.read())

        File(folder, "proxy").delete()
        File(folder, "proxy").mkdir()
        assertNull(saved.read())
        assertFalse(saved.isMissing())
    }

    @Test
    fun nonEmptySavedProxyWinsOverState() {
        assertEquals("127.0.0.1:9050", proxyToUse("127.0.0.1:9050", ""))
        assertEquals("127.0.0.1:9051", proxyToUse("127.0.0.1:9051", "127.0.0.1:9050"))
        assertEquals("127.0.0.1:9050", proxyToUse("", "127.0.0.1:9050"))
        assertEquals("127.0.0.1:9050", proxyToUse(null, "127.0.0.1:9050"))
        assertEquals("", proxyToUse("", ""))
        assertEquals("", proxyToUse(null, "  "))
    }

    @Test
    fun aroundRestoresOldProxyWhenSaveFails() = withFolder { folder ->
        val saved = SavedProxy(folder) { 42 }
        saved.write("127.0.0.1:9050")
        assertFailsWith<IllegalStateException> {
            saved.around("127.0.0.1:9051", "127.0.0.1:9050") { throw IllegalStateException("disk full") }
        }
        assertEquals("127.0.0.1:9050", saved.read())

        val result = saved.around("127.0.0.1:9051", "127.0.0.1:9050") { "ok" }
        assertEquals("ok", result)
        assertEquals("127.0.0.1:9051", saved.read())
    }
}
