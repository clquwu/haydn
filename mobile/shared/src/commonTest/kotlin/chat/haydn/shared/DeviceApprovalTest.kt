package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceApprovalTest {
    /** The phone and three browsers. */
    private val four = List(4) { "key$it" }

    @Test
    fun anInterruptedApprovalOfTheLastBrowserCanBeFinished() {
        assertTrue(DevicePairingCrypto.mustAuthorize("new", four))
        assertFalse(DevicePairingCrypto.mustAuthorize("new", four + "new"))
        assertFails { DevicePairingCrypto.mustAuthorize("another", four + "new") }
        assertFails { DevicePairingCrypto.mustAuthorize("", four) }
    }

    @Test
    fun theAnswerIsSentUntilTheServerHasItOrForgotAboutIt() {
        assertEquals(listOf<Boolean?>(true, true), listOf(201, 409).map(DevicePairingCrypto::replyArrived))
        assertEquals(false, DevicePairingCrypto.replyArrived(404))
        assertEquals(listOf<Boolean?>(null, null, null), listOf(429, 500, 503).map(DevicePairingCrypto::replyArrived))
    }
}
