package chat.haydn.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.ViewModel
import chat.haydn.shared.HaydnAppState

/**
 * What was typed and not sent, for each chat and each channel of a Space. Outlives the screen and turning the phone, but
 * is in memory only: a draft can hold an invite or something private. Gone when the app locks.
 */
internal class Drafts : ViewModel() {
    private data class Place(val account: String, val space: String?, val chat: String)

    private val texts = HashMap<Place, TextFieldState>()

    fun inChat(account: String, chat: String) = texts.getOrPut(Place(account, null, chat)) { TextFieldState() }

    fun inSpace(account: String, space: String, channel: String) = texts.getOrPut(Place(account, space, channel)) { TextFieldState() }

    /** Drops those of chats, channels and accounts that are gone. */
    fun keepOnly(state: HaydnAppState) {
        val account = state.meAccountIdHex
        val chats = state.conversations.map { Place(account, null, it.id) }
        val channels = state.spaces.flatMap { space -> space.manifest.channels.map { Place(account, space.id, it.channelId) } }
        texts.keys.retainAll((chats + channels).toSet())
    }

    fun clear() = texts.clear()
}
