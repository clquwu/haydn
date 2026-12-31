package chat.haydn.shared

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.coppice.client.CoppiceKeyProvider

/** Keys that Haydn makes itself and keeps in the SDK's protected storage. */
class StoredKeysTest {
    private class Store : CoppiceKeyProvider {
        val values = HashMap<String, ByteArray>()
        override fun read(name: String) = values[name]?.let { ByteArray(32) { 7 } + it }
        override fun compareExchange(name: String, expected: ByteArray?, value: ByteArray): Boolean {
            if (expected != null || name in values) return false
            values[name] = value.copyOf()
            return true
        }
        override fun delete(name: String, expected: ByteArray) = values.remove(name) != null
    }

    @Test
    fun a_key_is_made_once_and_only_when_something_is_written() {
        val store = Store()
        assertNull(store.keyIn("history", create = false))
        assertEquals(0, store.values.size, "reading makes none")
        val key = assertNotNull(store.keyIn("history", create = true))
        assertEquals(32, key.size)
        assertContentEquals(key, store.keyIn("history", create = true))
        assertContentEquals(key, store.keyIn("history", create = false))
        assertFalse(key.contentEquals(store.keyIn("media", create = true)), "each has its own")
    }

    @Test
    fun whoever_clears_a_key_doesnt_change_the_stored_one() {
        val store = Store()
        val key = store.keyIn("history", create = true)!!
        val copy = key.copyOf()
        key.fill(0)
        assertContentEquals(copy, store.keyIn("history", create = false))
    }

    @Test
    fun what_is_no_key_is_never_used_as_one() {
        val store = Store().apply { values["history"] = ByteArray(16) }
        assertNull(store.keyIn("history", create = false))
        assertNull(store.keyIn("history", create = true))
        assertEquals(16, store.values.getValue("history").size, "and never written over")
    }

    @Test
    fun the_key_of_the_state_doesnt_open_older_messages() {
        val dir = Files.createTempDirectory("history").toFile()
        try {
            val store = Store()
            val files = HistoryPageFiles(dir, "state")
            val messages = listOf(BetaMessage(eventIdHex = "a", fromMe = true, senderName = "Me", text = "Hello", createdAtMs = 1, timeLabel = ""))
            val page = files.write(store.keyIn("history", create = true)!!, "chat", messages)
            assertNull(files.read(store.keyIn("state", create = true)!!, "chat", page))
            assertEquals(messages, files.read(store.keyIn("history", create = false)!!, "chat", page))
        } finally {
            dir.deleteRecursively()
        }
    }
}
