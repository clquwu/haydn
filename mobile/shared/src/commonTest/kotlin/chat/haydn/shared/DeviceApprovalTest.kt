package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceApprovalTest {
    private val fourteen = List(14) { "key$it" }

    @Test
    fun anInterruptedApprovalOfTheFifteenthDeviceCanBeFinished() {
        assertTrue(DevicePairingCrypto.mustAuthorize("new", fourteen))
        assertFalse(DevicePairingCrypto.mustAuthorize("new", fourteen + "new"))
        assertFails { DevicePairingCrypto.mustAuthorize("another", fourteen + "new") }
        assertFails { DevicePairingCrypto.mustAuthorize("", fourteen) }
    }

    @Test
    fun theAnswerIsSentUntilTheServerHasItOrForgotAboutIt() {
        assertEquals(listOf<Boolean?>(true, true), listOf(201, 409).map(DevicePairingCrypto::replyArrived))
        assertEquals(false, DevicePairingCrypto.replyArrived(404))
        assertEquals(listOf<Boolean?>(null, null, null), listOf(429, 500, 503).map(DevicePairingCrypto::replyArrived))
    }

    @Test
    fun linksFromOlderVersionsCountAsConnected() {
        val old = """{"channelKeyHex":"a","tokenHex":"b","relayUrl":"c"}"""
        assertTrue(kotlinx.serialization.json.Json.decodeFromString<BrowserLink>(old).used)
    }
}
