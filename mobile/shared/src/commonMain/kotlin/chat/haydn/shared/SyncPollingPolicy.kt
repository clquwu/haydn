package chat.haydn.shared

/** Delay after a completed foreground sync, including that poll in the offline count. */
object SyncPollingPolicy {
    fun nextDelayMs(
        inActiveThread: Boolean,
        hasActiveCall: Boolean,
        invitesSheetOpen: Boolean,
        hasPendingWork: Boolean,
        relayConnected: Boolean,
        consecutiveOfflinePolls: Int,
        hasActiveEnrollment: Boolean = false,
    ): Long = when {
        !relayConnected -> if (consecutiveOfflinePolls <= 1) 5_000L else 8_000L
        hasActiveEnrollment -> 350L
        inActiveThread || hasActiveCall || invitesSheetOpen || hasPendingWork -> 1_500L
        else -> 3_000L
    }

    fun hasActiveEnrollment(state: HaydnAppState): Boolean =
        state.conversations.any { !it.isReadOnlyArchive && !it.isLocalCoppiceBacked }

    fun hasPendingWork(state: HaydnAppState): Boolean =
        state.pendingHandlePublishOrigins.isNotEmpty() ||
            state.pendingHandleUnpublishOrigins.isNotEmpty() ||
            state.handleDiscoveryUnknown ||
            state.pendingRequests.isNotEmpty() ||
            state.pendingHandleRequests.isNotEmpty() ||
            !state.activeInviteCode.isNullOrBlank()
}
