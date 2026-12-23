package chat.haydn.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import chat.haydn.shared.ParsedSpaceInvite

/**
 * What a link or a notification asked for, until the app is unlocked and set up. Turning the phone recreates the
 * activity but not this. Kept in memory only, because an invite is a secret.
 */
internal class WaitingActions : ViewModel() {
    /** Each invite has its own number, so finishing with one never drops the next. */
    var chatInvite by mutableStateOf<Pair<Long, String>?>(null)
        private set
    var spaceInvite by mutableStateOf<Pair<Long, ParsedSpaceInvite>?>(null)
        private set
    var answeredCall by mutableStateOf<String?>(null)
        private set
    private var lastId = 0L
    private var answeredAtMs = 0L

    fun open(link: String) {
        spaceInvite = null
        chatInvite = ++lastId to link
    }

    fun open(invite: ParsedSpaceInvite) {
        chatInvite = null
        spaceInvite = ++lastId to invite
    }

    fun consumeInvite(id: Long) {
        if (chatInvite?.first == id) chatInvite = null
        if (spaceInvite?.first == id) spaceInvite = null
    }

    fun answer(callIdHex: String, nowMs: Long) {
        answeredCall = callIdHex
        answeredAtMs = nowMs
    }

    /** False if it was already taken, or so long ago that only somebody else could be calling now. */
    fun consumeAnswer(nowMs: Long): Boolean {
        val valid = answeredCall != null && nowMs - answeredAtMs < 60_000L
        answeredCall = null
        return valid
    }
}
