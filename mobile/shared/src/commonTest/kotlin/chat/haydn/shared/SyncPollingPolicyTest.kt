package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncPollingPolicyTest {
    @Test
    fun thePhoneMaySleepWhenThereIsNothingToCheck() {
        fun awake(call: Boolean = false, front: Boolean = false, online: Boolean = true, nothing: Boolean = false) =
            SyncPollingPolicy.keepsPhoneAwake(call, front, online, nothing)
        assertEquals(true, awake())
        assertEquals(false, awake(front = true))
        assertEquals(false, awake(online = false))
        assertEquals(true, awake(call = true, front = true, online = false))
        assertEquals(false, awake(nothing = true), "locked, and no chat could wake it")
        assertEquals(true, awake(call = true, nothing = true))
        assertEquals(60_000L, SyncPollingPolicy.backgroundDelayMs(hasActiveCall = false, consecutiveOfflinePolls = 0, nothingToCheck = true))
        assertEquals(1_500L, SyncPollingPolicy.backgroundDelayMs(hasActiveCall = true, consecutiveOfflinePolls = 0, nothingToCheck = true))
    }

    private fun delayMs(
        inActiveThread: Boolean = false,
        hasActiveCall: Boolean = false,
        invitesSheetOpen: Boolean = false,
        state: HaydnAppState = HaydnAppState(),
        relayConnected: Boolean = true,
        consecutiveOfflinePolls: Int = 0,
    ) = SyncPollingPolicy.nextDelayMs(
        inActiveThread = inActiveThread,
        hasActiveCall = hasActiveCall,
        invitesSheetOpen = invitesSheetOpen,
        hasPendingWork = SyncPollingPolicy.hasPendingWork(state, nowMs = 1_000_000L),
        relayConnected = relayConnected,
        consecutiveOfflinePolls = consecutiveOfflinePolls,
        hasActiveEnrollment = SyncPollingPolicy.hasActiveEnrollment(state),
    )

    @Test
    fun anInviteThatWaitsForLongDoesNotCostBattery() {
        assertEquals(3_000L, delayMs())
        assertEquals(3_000L, delayMs(state = HaydnAppState(activeInviteCode = "token", openInvites = listOf(OpenInvite("token", madeAtMs = 1_000_000L - 900_000L, endsAtMs = 9_000_000L)))))
    }

    @Test
    fun activeThreadPollsQuickly() {
        assertEquals(1_500L, delayMs(inActiveThread = true))
    }

    @Test
    fun activeCallPollsQuickly() {
        assertEquals(1_500L, delayMs(hasActiveCall = true))
    }

    @Test
    fun openInvitesSheetPollsQuickly() {
        assertEquals(1_500L, delayMs(invitesSheetOpen = true))
    }

    @Test
    fun pendingUsernameChangesAndDiscoveryPollQuickly() {
        val origins = listOf("https://relay.example")
        assertEquals(1_500L, delayMs(state = HaydnAppState(pendingHandlePublishOrigins = origins)))
        assertEquals(1_500L, delayMs(state = HaydnAppState(pendingHandleUnpublishOrigins = origins)))
        assertEquals(1_500L, delayMs(state = HaydnAppState(handleDiscoveryUnknown = true)))
    }

    @Test
    fun invitesAndContactRequestsPollQuicklyEvenWithTheSheetClosed() {
        val invite = PendingInviteRequest("token", "account", "Jo", status = "pending", updatedAtMs = 0L)
        val handle = PendingHandleRequest(1L, "jo", "account", "Jo", "Hello", createdAtMs = 0L)
        assertEquals(1_500L, delayMs(state = HaydnAppState(openInvites = listOf(OpenInvite("token", madeAtMs = 990_000L, endsAtMs = 9_000_000L)))))
        assertEquals(1_500L, delayMs(state = HaydnAppState(pendingRequests = listOf(invite))))
        assertEquals(1_500L, delayMs(state = HaydnAppState(pendingHandleRequests = listOf(handle))))
    }

    @Test
    fun offlineBackoffTakesPriorityOverActivity() {
        assertEquals(5_000L, delayMs(relayConnected = false, consecutiveOfflinePolls = 0))
        assertEquals(5_000L, delayMs(relayConnected = false, consecutiveOfflinePolls = 1, inActiveThread = true))
        assertEquals(8_000L, delayMs(relayConnected = false, consecutiveOfflinePolls = 2, inActiveThread = true))
        assertEquals(1_500L, delayMs(relayConnected = false, consecutiveOfflinePolls = 2, hasActiveCall = true), "the other phone may answer over Quilibrium")
        assertEquals(8_000L, delayMs(relayConnected = false, consecutiveOfflinePolls = 10))
    }

    @Test
    fun reconnectImmediatelyIgnoresOfflineCount() {
        assertEquals(1_500L, delayMs(consecutiveOfflinePolls = 4, inActiveThread = true))
        assertEquals(3_000L, delayMs(consecutiveOfflinePolls = 4))
    }

    @Test
    fun activeEnrollmentUsesFastBurstCadenceWhileOnline() {
        val enrolling = BetaConversation(
            id = "g1",
            title = "Alex",
            coppiceGroupIdHex = "g1",
            peerAccountIdHex = "a1",
            isLocalCoppiceBacked = false,
            isReadOnlyArchive = false,
        )
        val archived = BetaConversation(
            id = "g2",
            title = "Old",
            coppiceGroupIdHex = "g2",
            peerAccountIdHex = "a2",
            isLocalCoppiceBacked = false,
            isReadOnlyArchive = true,
        )
        assertEquals(100L, delayMs(state = HaydnAppState(conversations = listOf(enrolling))))
        assertEquals(3_000L, delayMs(state = HaydnAppState(conversations = listOf(archived))))
        assertEquals(5_000L, delayMs(state = HaydnAppState(conversations = listOf(enrolling)), relayConnected = false))
    }

    @Test
    fun aChatThatNeverFinishesSettingUpStopsTheFastChecks() {
        fun delay(polls: Int) = SyncPollingPolicy.nextDelayMs(
            inActiveThread = false, hasActiveCall = false, invitesSheetOpen = false, hasPendingWork = false,
            relayConnected = true, consecutiveOfflinePolls = 0, hasActiveEnrollment = true, enrollingPolls = polls,
        )
        assertEquals(100L, delay(SyncPollingPolicy.MAX_FAST_ENROLLING_POLLS))
        assertEquals(3_000L, delay(SyncPollingPolicy.MAX_FAST_ENROLLING_POLLS + 1))
    }

    @Test
    fun aLockedPhoneLooksOnTheNodesWhenItsServersStaySilent() {
        val never = 1_000_000_000L
        assertFalse(SyncPollingPolicy.looksOnNodes(silentForMs = 5_000, sinceLastLookMs = never), "it may only restart")
        assertTrue(SyncPollingPolicy.looksOnNodes(30_000, never))
        assertFalse(SyncPollingPolicy.looksOnNodes(60_000, 30_000))
        assertTrue(SyncPollingPolicy.looksOnNodes(90_000, 60_000))
        assertFalse(SyncPollingPolicy.looksOnNodes(2 * 3_600_000, 60_000), "after an hour, less often")
        assertTrue(SyncPollingPolicy.looksOnNodes(2 * 3_600_000, 300_000))
    }

    @Test
    fun aCallDoesNotWaitForServersThatAreDown() {
        fun only(phase: CallPhase, connected: Boolean = false, sinceAsked: Long = 5_000) = SyncPollingPolicy.onlyReadsCall(phase, connected, sinceAsked)
        for (phase in listOf(CallPhase.OUTGOING_RINGING, CallPhase.INCOMING_RINGING, CallPhase.CONNECTING)) {
            assertTrue(only(phase, sinceAsked = 3_600_000), "$phase")
            assertFalse(only(phase, connected = true), "$phase")
        }
        assertTrue(only(CallPhase.ACTIVE))
        assertFalse(only(CallPhase.ACTIVE, sinceAsked = 30_000), "they may be back")
        for (phase in listOf(CallPhase.IDLE, CallPhase.ENDED)) assertFalse(only(phase), "$phase")
    }
}
