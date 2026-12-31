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
        // The other phone's answer can still come over Quilibrium.
        !relayConnected && hasActiveCall -> 1_500L
        !relayConnected -> if (consecutiveOfflinePolls <= 1) 5_000L else 8_000L
        hasActiveEnrollment && enrollingPolls <= MAX_FAST_ENROLLING_POLLS -> 100L
        inActiveThread || hasActiveCall || invitesSheetOpen || hasPendingWork -> 1_500L
        else -> 3_000L
    }

    /**
     * Whether a sync only reads the chat of the call, after no server answered in the last one. Waiting for servers that are
     * down would hold up the call. Once people talk, only the end of it can come, so the servers are asked now and then.
     */
    fun onlyReadsCall(phase: CallPhase, relayConnected: Boolean, sinceServersAskedMs: Long): Boolean = !relayConnected && when (phase) {
        CallPhase.OUTGOING_RINGING, CallPhase.INCOMING_RINGING, CallPhase.CONNECTING -> true
        CallPhase.ACTIVE -> sinceServersAskedMs in 0 until 30_000L
        CallPhase.IDLE, CallPhase.ENDED -> false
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
     * Whether a locked phone looks on the Quilibrium nodes itself, after none of a chat's servers answered for
     * [silentForMs]. A server that restarts is back sooner. Later it looks less often, because that costs battery.
     */
    fun looksOnNodes(silentForMs: Long, sinceLastLookMs: Long): Boolean =
        silentForMs >= 30_000L && sinceLastLookMs >= if (silentForMs < 3_600_000L) 55_000L else 290_000L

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
        state.conversations.any { !it.isReadOnlyArchive && !it.isLocalCoppiceBacked }

    /** Whoever just got an invite often answers at once. It lasts for a week, and asking this often would cost battery all that time. */
    private const val FAST_AFTER_INVITE_MS = 15 * 60_000L

    fun hasPendingWork(state: HaydnAppState, nowMs: Long): Boolean =
        state.pendingHandlePublishOrigins.isNotEmpty() ||
            state.pendingHandleUnpublishOrigins.isNotEmpty() ||
            state.handleDiscoveryUnknown ||
            state.pendingRequests.isNotEmpty() ||
            state.pendingHandleRequests.isNotEmpty() ||
            state.openInvites.any { nowMs - it.madeAtMs in 0 until FAST_AFTER_INVITE_MS }
}
