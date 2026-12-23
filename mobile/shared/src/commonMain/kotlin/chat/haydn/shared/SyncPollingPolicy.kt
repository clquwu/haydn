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
        enrollingPolls: Int = 0,
    ): Long = when {
        !relayConnected -> if (consecutiveOfflinePolls <= 1) 5_000L else 8_000L
        hasActiveEnrollment && enrollingPolls <= MAX_FAST_ENROLLING_POLLS -> 350L
        inActiveThread || hasActiveCall || invitesSheetOpen || hasPendingWork -> 1_500L
        else -> 3_000L
    }

    /** The other phone may never answer, so setting up a chat is only checked this often for a while. */
    const val MAX_FAST_ENROLLING_POLLS = 60

    /** The same while the app is closed. Slower, because every check costs battery. */
    fun backgroundDelayMs(hasActiveCall: Boolean, consecutiveOfflinePolls: Int, nothingToCheck: Boolean = false): Long = when {
        hasActiveCall -> 1_500L
        nothingToCheck -> 60_000L
        consecutiveOfflinePolls > 0 -> (consecutiveOfflinePolls * 10_000L).coerceAtMost(60_000L)
        else -> 5_000L
    }

    /**
     * Without it the phone sleeps between two checks. The open app keeps the phone awake, and offline or on a locked
     * phone without any chats there is [nothingToCheck].
     */
    fun keepsPhoneAwake(callOngoing: Boolean, appInFront: Boolean, online: Boolean, nothingToCheck: Boolean = false): Boolean =
        callOngoing || (!appInFront && online && !nothingToCheck)

    /**
     * How long to wait before asking again whether someone accepted a request by username. The server never says that
     * it was turned down, so the older a request is, the less often this asks.
     */
    fun answerPauseMs(requestAgeMs: Long): Long = when {
        requestAgeMs < 3_600_000L -> 0L
        requestAgeMs < 24 * 3_600_000L -> 5 * 60_000L
        requestAgeMs < 7 * 24 * 3_600_000L -> 30 * 60_000L
        else -> 3_600_000L
    }

    fun hasActiveEnrollment(state: HaydnAppState): Boolean =
        state.connectingMembers || state.conversations.any { !it.isReadOnlyArchive && !it.isLocalCoppiceBacked }

    fun hasPendingWork(state: HaydnAppState): Boolean =
        state.pendingHandlePublishOrigins.isNotEmpty() ||
            state.pendingHandleUnpublishOrigins.isNotEmpty() ||
            state.handleDiscoveryUnknown ||
            state.pendingRequests.isNotEmpty() ||
            state.pendingHandleRequests.isNotEmpty() ||
            !state.activeInviteCode.isNullOrBlank()
}
