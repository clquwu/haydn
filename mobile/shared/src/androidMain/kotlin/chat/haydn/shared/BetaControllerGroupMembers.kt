package chat.haydn.shared

import kotlinx.coroutines.launch

/**
 * What goes to one member of a group through the private chat with them: the group's key, or the question for it.
 * Everything else in a group goes through its boxes, see BetaControllerGroupBoxes.
 */

/** True for a member whose chat with this phone is not there yet. A paused or archived chat is never replaced. */
private fun AndroidHaydnBetaController.isStillConnecting(account: String): Boolean =
    bundle.appState.conversations.filter { !it.isGroup && it.peerAccountIdHex == account }.all { chat ->
        !chat.isReadOnlyArchive && !isConversationFenced(chat.id) &&
            bundle.conversationMeta[chat.id]?.enrollmentComplete == false
    }

/** Something for this member goes out now, or once the chat with them is there. */
internal fun AndroidHaydnBetaController.canBeTold(account: String): Boolean =
    findActiveDmMetaForAccount(account) != null || isStillConnecting(account)

/** Runs after each sync. */
internal suspend fun AndroidHaydnBetaController.tellGroupMembers() {
    val (me, waiting) = serializedTx {
        val next = bundle.withHeldGroupsThatFit()
        if (next != bundle) commitBundle(next)
        bundle.appState.meAccountIdHex to bundle.waitingGroupEvents.keys.toList()
    }
    if (waiting.isNotEmpty()) deliverWaitingEvents(me, waiting)
}

/** Everything here is saved, so nobody has to wait for it. The next sync finishes what is cut off. */
internal fun AndroidHaydnBetaController.deliverInBackground(accounts: List<String>) {
    val me = bundle.appState.meAccountIdHex
    controllerScope.launch { runCatching { deliverWaitingEvents(me, accounts) } }
}

private suspend fun AndroidHaydnBetaController.deliverWaitingEvents(me: String, accounts: List<String>) {
    sendInTurns(accounts) { account ->
        serializedTx { bundle.appState.meAccountIdHex == me && sendNextWaitingEvent(account) }
    }
    serializedTx {
        // A paused or archived chat gets nothing any more, so nothing waits for it.
        val next = bundle.withoutWaitingFor(bundle.waitingGroupEvents.keys.filterNot(::canBeTold))
        if (next != bundle) commitBundle(next)
        if (bundle.appState.meAccountIdHex == me) saveOutcomes()
    }
}

/** False when nothing more can go to [account] now. */
private suspend fun AndroidHaydnBetaController.sendNextWaitingEvent(account: String): Boolean {
    // Nobody gets a group's key whose account wasn't checked, see `RecordsLater.kt`. It goes out after that.
    val event = bundle.waitingGroupEvents[account]?.firstOrNull() ?: return false
    // A key only goes to the phone that the user let in. If that one is gone, their record will say so soon.
    val knownLetIn = if (event.action == GROUP_KEYS) bundle.smallGroups[event.groupIdHex]?.shared?.letIn?.get(account) else null
    val phone = knownLetIn?.device
    val needsLetIn = event.action == GROUP_KEYS && knownLetIn == null
    val chat = findActiveDmMetaForAccount(account, phone)?.takeIf { !it.isCheckOpen } ?: return false
    val wrapped = event.takeIf { it.groupIdHex !in bundle.archivedGroups() || it.action == GROUP_LEFT }?.wrapped(bundle.smallGroups[event.groupIdHex], account, ::vaultAdminProof)
    // One that can't be sent at all must not hold up the ones behind it.
    if (wrapped == null) {
        commitBundle(bundle.withoutWaiting(account, event))
        return true
    }
    // What is next for this member is saved before it is sent, and what came of this one with it.
    val delivery = enqueueAndTransmitControlEvent(ensureConversationAuthorizedForSend(chat.groupIdHex), wrapped, saveNow = false) {
        it.withoutWaiting(account, event).let { next ->
            if (!needsLetIn) next else next.withSecrets(event.groupIdHex) { secrets ->
                if (account in secrets.letIn) secrets else secrets.copy(letIn = secrets.letIn + (account to phoneIn(chat)))
            }
        }
    }
    return delivery != BetaDeliveryStatus.QUARANTINED_REVOKED
}

/** Null if there is nothing to send, or nothing that another phone would accept. */
internal fun WaitingGroupEvent.wrapped(group: SmallGroupMeta?, to: String, proof: (SmallGroupMeta) -> String? = { null }): HaydnEvent? = when (action) {
    GROUP_KEYS -> group?.keysFor(to)?.copy(vaultAdmin = proof(group))
    GROUP_ASK -> EventKind.GroupAsk(groupIdHex, has = payloadHex.ifEmpty { null })
    GROUP_LEFT -> EventKind.GroupAsk(groupIdHex, left = true)
    GROUP_LIST -> runCatching { HaydnEvent.EventJson.decodeFromString(EventKind.GroupAsk.OldList.serializer(), payloadHex.hexToBytes().decodeToString()) }.getOrNull()?.let { EventKind.GroupAsk(groupIdHex, list = it) }
    else -> null
}?.let { kind ->
    HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind)
        .takeIf { runCatching { it.encode() }.isSuccess }
}
