package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.text.input.TextFieldState
import chat.haydn.ui.haydn.MessageBarActions
import chat.haydn.ui.model.DeliveryState

enum class ChannelKind { Public, Members, Vault, Stage, Newer }

enum class ChannelSection(val title: String) {
    Text("TEXT CHANNELS"), Vaults("PRIVATE VAULTS"), Voice("VOICE CHANNELS")
}

data class SpaceMessage(
    val author: String,
    val time: String,
    val body: String,
    val role: String? = null,
    val authorId: String = author,
    val timestamp: Long = 0,
    val id: String = "$author:$time",
    val replyPreview: String? = null,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val pinned: Boolean = false,
    val reactions: List<Pair<String, Int>> = emptyList(),
    /** Where a search of the whole Space found this. Null for messages of the open channel. */
    val foundIn: SpaceChannelRef? = null,
    /** Not on the hub yet. */
    val waiting: Boolean = false,
    /** Why it wasn't sent. */
    val problem: String? = null,
    /** Others sign what they write in this channel. The text or the name may not be the author's. */
    val unsigned: Boolean = false,
    /** For an own message in a vault. It goes out by itself, like in the vault's group. */
    val delivery: DeliveryState? = null,
    val fromMe: Boolean = false,
)

data class SpaceChannelRef(val id: String, val name: String)

data class Listener(val name: String, val muted: Boolean = false)

data class VoiceSession(
    val spaceId: String,
    val channelId: String,
    val name: String,
    val muted: Boolean = false,
    val localOnly: Boolean = true,
    val speakerOn: Boolean? = null,
    val statusLabel: String? = null,
    /** Connected, but this person hears nothing. */
    val silent: Boolean = false,
)

data class SpaceChannel(
    val name: String,
    val kind: ChannelKind,
    val unread: Int = 0,
    val listeners: List<Listener> = emptyList(),
    val id: String = name,
    val privacyClaims: Boolean = false,
    /** Describes the group that an admin made for this vault, until the user agrees to use it. */
    val offeredGroup: String? = null,
    val readOnly: Boolean = false,
    val canReadHosted: Boolean = kind == ChannelKind.Public || kind == ChannelKind.Members,
    val topic: String = "",
) {
    val section get() = when (kind) {
        ChannelKind.Stage -> ChannelSection.Voice
        ChannelKind.Vault -> ChannelSection.Vaults
        else -> ChannelSection.Text
    }
    val canBrowse get() = when (kind) {
        ChannelKind.Public, ChannelKind.Members -> canReadHosted
        // Only a vault with a chat is read-only, and what is in the chat stays readable.
        ChannelKind.Vault -> privacyClaims || readOnly
        ChannelKind.Stage, ChannelKind.Newer -> false
    }
    val canChat get() = canBrowse && !readOnly
    /** Whoever reads a channel of a hub can also react and delete their own messages, even if they can't write there. */
    val canReact get() = canBrowse && (canReadHosted || !readOnly)
    internal val notice get() = if (kind == ChannelKind.Vault && readOnly && !privacyClaims) {
        ChannelNotice("Private vault", "A member’s device changed. Sending is paused in this vault.")
    } else kind.notice(privacyClaims)
}

data class Space(
    val name: String,
    val shortName: String,
    val members: String,
    val hubs: String,
    val channels: List<SpaceChannel>,
    val id: String = name,
) {
    val unread get() = channels.sumOf { it.unread }

    fun channel(id: String?) = channels.firstOrNull { it.id == id && it.kind != ChannelKind.Stage }
        ?: channels.firstOrNull { it.kind != ChannelKind.Stage && it.kind != ChannelKind.Newer }
        ?: channels.firstOrNull { it.kind != ChannelKind.Stage }
}

internal data class ChannelNotice(val badge: String, val detail: String)

internal fun ChannelKind.notice(privacyClaims: Boolean) = when (this) {
    ChannelKind.Public -> ChannelNotice("Public", "Members and the hosting server can read public channels.")
    ChannelKind.Members -> ChannelNotice("Members only", "Hosting server enforces access and can read messages.")
    ChannelKind.Vault -> if (privacyClaims) ChannelNotice(
        "Private vault · Encrypted", "Private vault. End-to-end encrypted for approved devices.",
    ) else ChannelNotice("Private vault", "Choose who can take part before sending messages.")
    ChannelKind.Stage -> ChannelNotice("Audio only", "Join to talk.")
    ChannelKind.Newer -> ChannelNotice("Update needed", "This version can’t show this channel. Update Haydn to use it.")
}

enum class SpaceSheet { Add, Create, Join, Channel, Invite, Info, Vault, Pinned, Message }

class ChannelActions(
    val openMessage: (SpaceMessage) -> Unit,
    val react: (SpaceMessage, String) -> Unit,
    /** Null when there are none. False if it didn't work. */
    val loadOlder: (suspend () -> Boolean)?,
    val replyingTo: String?,
    val cancelReply: () -> Unit,
    val reply: ((SpaceMessage) -> Unit)? = null,
    /** The bar on the held message, once [openMessage] has chosen one. */
    val messageBar: MessageBarActions? = null,
    /** For a message that wasn't sent. */
    val sendAgain: (SpaceMessage) -> Unit = {},
    val discard: (SpaceMessage) -> Unit = {},
    /** Another number for each reply that is started, also to the same person. */
    val replyNumber: Int = 0,
    /** Right above it, messages are missing until they are loaded. Null if that is only above all of them. */
    val messageAfterGap: String? = null,
) {
    fun withBar(bar: MessageBarActions?) =
        ChannelActions(openMessage, react, loadOlder, replyingTo, cancelReply, reply, bar, sendAgain, discard, replyNumber, messageAfterGap)
}

class SpacesActions(
    val chats: () -> Unit,
    val you: () -> Unit,
    val sheet: (SpaceSheet) -> Unit,
    val selectSpace: (String) -> Unit,
    val selectChannel: (String) -> Unit,
    val chatVisible: (Boolean) -> Unit,
    val search: (String) -> Unit,
    val send: (String, () -> Unit) -> Unit,
    val joinVoice: (VoiceSession) -> Unit,
    val mute: () -> Unit = {},
    val speaker: () -> Unit = {},
    val leaveVoice: () -> Unit = {},
    val channel: ChannelActions? = null,
    val canManageChannels: Boolean = false,
    /** Other phones only take a vault's group from an admin. */
    val canActivateVaults: Boolean = false,
    val useOfferedGroup: () -> Unit = {},
    /** Whether search covers the whole Space. Null when there is only one channel to search. */
    val searchEverywhere: Boolean? = null,
    val setSearchEverywhere: (Boolean) -> Unit = {},
    /** Where a channel's draft is kept, by channel ID. Without it, a draft is gone with the screen. */
    val draft: ((String) -> TextFieldState)? = null,
    /** Ends the search, opens the channel of a found message and goes to it, which is [goTo] until the list shows it. */
    val openFound: (channelId: String, messageId: String) -> Unit = { _, _ -> },
    val goTo: String? = null,
    val wentTo: () -> Unit = {},
)
