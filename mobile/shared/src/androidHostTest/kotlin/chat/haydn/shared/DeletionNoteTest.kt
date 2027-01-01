package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

class DeletionNoteTest {
    @Test
    fun theDocumentIsTheSameAsOnTheServer() {
        val account = "ab".repeat(32)
        val doc = deletionNoteDocument(account, "/origin/relay.example.org/v1/accounts/$account/delete")
        assertEquals(account, doc.getValue("group").jsonPrimitive.content)
        assertEquals("dff1155cb21e075a9ea709cb40dbd0b71598f87eb3ce8a4fe89f7b106610834c", doc.getValue("scope").jsonPrimitive.content)
        assertEquals(1, doc.getValue("revision").jsonPrimitive.int)
        assertEquals("8858f8cf45bc717ee2ef06ed4291da157077bd2a9c7e708a1faaa49903861958", doc.getValue("digest").jsonPrimitive.content)
    }
}
