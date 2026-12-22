package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PeerDevicePolicyTest {
    private val phone = "aa".repeat(32)
    private val browser = "bb".repeat(32)
    private val binding = """{"account":"${"cc".repeat(32)}","device":"${phone.uppercase()}"}"""

    @Test
    fun removingAnotherDeviceKeepsTheChatRunning() {
        assertFalse(peerDeviceRemoved(binding, setOf(phone)))
        assertFalse(peerDeviceRemoved(binding, setOf(phone, browser)))
    }

    @Test
    fun removingTheChatsOwnDeviceOrNotKnowingItPausesTheChat() {
        assertTrue(peerDeviceRemoved(binding, setOf(browser)))
        assertTrue(peerDeviceRemoved(binding, emptySet()))
        for (unknown in listOf(null, "", "{}", "not json", """{"device":""}""")) {
            assertTrue(peerDeviceRemoved(unknown, setOf(phone, "")))
        }
    }
}
