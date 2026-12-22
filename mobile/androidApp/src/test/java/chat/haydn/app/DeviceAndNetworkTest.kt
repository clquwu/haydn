package chat.haydn.app

import chat.haydn.shared.CompanionLinkRequest
import chat.haydn.shared.DeviceLinkSession
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.LinkedDeviceInfo
import chat.haydn.shared.RelayAttestationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAndNetworkTest {
    @Test
    fun countAndProfileReflectTheSameDevices() {
        val phone = LinkedDeviceInfo("a", "This phone", isCurrentDevice = true)
        val browser = LinkedDeviceInfo("b", "Laptop")
        assertEquals("1 of 15", HaydnAppState().deviceCountLabel)
        val state = HaydnAppState(linkedDevices = listOf(phone, browser))
        assertEquals("2 of 15", state.deviceCountLabel)
        val devices = HaydnFixtureMapper.toFixture(state).devices
        assertTrue(devices.first().isCurrent)
        assertFalse(devices.last().isCurrent)
        assertEquals("Laptop", devices.last().name)
    }

    @Test
    fun approvalRequiresSameUnexpiredRequestAndSession() {
        val request = CompanionLinkRequest(deviceLabel = "Laptop", deviceIdHex = "other", authorizedDeviceJson = "{}")
        val session = DeviceLinkSession("id", "key", "link", "origin", 100, request)
        assertTrue(session.canApprove(session, 99))
        assertFalse(session.canApprove(session, 100))
        assertFalse(session.canApprove(null, 99))
        assertFalse(session.canApprove(session.copy(sessionIdHex = "new"), 99))
        assertFalse(session.canApprove(session.copy(pendingRequest = request.copy(deviceIdHex = "changed")), 99))
        assertFalse(session.copy(pendingRequest = null).canApprove(session, 99))
    }

    @Test
    fun recoveryRequiresExactly24Words() {
        val input = List(24) { "Word$it" }
        assertNull(recoveryInput(input.drop(1).joinToString(" ")))
        assertNull(recoveryInput((input + "extra").joinToString(" ")))
        assertEquals(input.map { it.lowercase() }, recoveryInput(input.joinToString("  \n ")))
    }

    @Test
    fun networkEditorNormalizesPinsAndAllowsExplicitClearing() {
        val pin = "A".repeat(96)
        val input = NetworkPrivacyInput(" 127.0.0.1:9050 ", " https://gateway.example ", "$pin\n\n${pin.lowercase()}", false)
        assertTrue(input.valid)
        assertEquals("127.0.0.1:9050", input.socks)
        assertEquals("https://gateway.example", input.url)
        assertEquals(listOf(pin.lowercase()), input.pins)
        val cleared = NetworkPrivacyInput("", " ", "\n", false)
        assertTrue(cleared.valid)
        assertTrue(cleared.pins.isEmpty() && cleared.socks.isEmpty() && cleared.url.isEmpty())
    }

    @Test
    fun badNetworkFieldsAreIdentifiedIndividually() {
        for (proxy in listOf("localhost", "localhost:0", "host:65536", "user@host:80", "host/path:80")) {
            assertTrue(proxy, NetworkPrivacyInput(proxy, "", "", false).invalidProxy)
        }
        assertTrue(NetworkPrivacyInput("", "https://gateway.example/path", "", false).invalidUrl)
        assertTrue(NetworkPrivacyInput("", "http://gateway.example", "", false).invalidUrl)
        for (pin in listOf("a".repeat(63), "b".repeat(129), "z".repeat(96))) {
            assertTrue(NetworkPrivacyInput("", "", pin, false).invalidPin)
        }
    }

    @Test
    fun offlineAttestationIsShownAsHistorical() {
        val state = HaydnAppState(relayConnected = true)
        fun status(value: RelayAttestationStatus) = state.copy(relayAttestationStatus = value)
        assertEquals("Server verification pending", state.relayStatusLabel)
        assertEquals("Standard server (unattested)", status(RelayAttestationStatus.UNATTESTED_SOFTWARE).relayStatusLabel)
        assertEquals("Server verification mismatch", status(RelayAttestationStatus.PIN_MISMATCH).relayStatusLabel)
        val verified = status(RelayAttestationStatus.VERIFIED_TEE_ENCLAVE)
        assertEquals("Verified no-log enclave", verified.relayStatusLabel)
        assertTrue(verified.copy(relayConnected = false).relayStatusLabel.startsWith("Last check"))
    }
}
