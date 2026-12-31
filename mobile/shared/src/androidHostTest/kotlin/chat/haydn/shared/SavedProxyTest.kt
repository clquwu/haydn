package chat.haydn.shared

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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

        saved.write("")
        assertEquals("", saved.read())

        saved.write("127.0.0.1:9050")
        assertEquals("127.0.0.1:9050", saved.read())

        File(folder, "proxy").delete()
        File(folder, "proxy").mkdir()
        assertNull(saved.read())
    }
}
