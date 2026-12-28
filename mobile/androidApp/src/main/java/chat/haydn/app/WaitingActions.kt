package chat.haydn.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import chat.haydn.shared.ChatInput
import chat.haydn.shared.ParsedSpaceInvite

/** Whom to start a chat with, and the hello for them. [hello] is one that was written before, and [usual] what stands there otherwise. */
internal class JoinForm(start: String = "", hello: String? = null, private val usual: String = "Hi, let's chat on Haydn!") {
    val input = TextFieldState(start)
    private val hellos = HashMap<String?, TextFieldState>()

    init {
        if (hello != null) hellos[ChatInput.classify(start)?.prefill] = TextFieldState(hello)
    }

    /** Each has their own, so what was written for one person never goes to another. */
    fun helloFor(target: ChatInput?) = hellos.getOrPut(target?.prefill) { TextFieldState(usual) }

    fun forgetHellos() = hellos.clear()
}

/**
 * What a link or a notification asked for, until the app is unlocked and set up, and then until the user is done with it.
 * Turning the phone recreates the activity but not this. Kept in memory only, because an invite is a secret.
 */
internal class WaitingActions : ViewModel() {
    /** Each invite has its own number, so finishing with one never drops the next. */
    var chatInvite by mutableStateOf<Pair<Long, String>?>(null)
        private set
    var spaceInvite by mutableStateOf<Pair<Long, ParsedSpaceInvite>?>(null)
        private set
    /** What is in the sheet for starting a chat. */
    var joinForm by mutableStateOf(JoinForm())
        private set
    var answeredCall by mutableStateOf<String?>(null)
        private set
    /** From an alert. */
    var chatToOpen by mutableStateOf<String?>(null)
    /** From another app, until the user has chosen a chat for it. */
    var shared by mutableStateOf<SharedIn?>(null)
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

    fun openForm(input: String, hello: String?) {
        joinForm = JoinForm(input, hello)
    }

    /** False if another one is open by now, which stays. */
    fun closeForm(form: JoinForm): Boolean {
        if (form !== joinForm) return false
        joinForm = JoinForm()
        return true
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
