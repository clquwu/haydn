package chat.haydn.app

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.ChannelFiles
import chat.haydn.ui.haydn.spaces.SpaceMessage
import chat.haydn.ui.haydn.spaces.VoicePlayback

/** What the app does with files and voice notes. A chat and a channel share it, and only one of them is on the screen. */
internal class ChatFiles(
    /** Says which channel is on the screen, as the ID of a chat, and its name. */
    val show: (Pair<String, String>?) -> Unit,
    val attach: () -> Unit,
    val gifs: () -> Unit,
    val record: (chatId: String) -> Unit,
    val receiveGif: ((chatId: String) -> (suspend (Uri) -> Unit)?),
    val playback: VoicePlayback,
    val play: (chatId: String, messageId: String) -> Unit,
    val save: (chatId: String, messageId: String, name: String) -> Unit,
    val openPhoto: (chatId: String, messageId: String) -> Unit,
    /** Of this message, on the whole screen. */
    val openedPhoto: String?,
    val footer: @Composable () -> Unit,
    val photosWait: (chatId: String) -> Boolean,
    /** Then the text that was written with them. */
    val sendPhotos: (chatId: String, then: () -> Unit) -> Unit,
)

/** A message with a file. */
internal class Attached(val group: String, val message: BetaMessage)

internal val SpaceMessage.place: String get() = listOfNotNull(foundIn?.id, id).joinToString(":")

internal fun SpaceMessageInfo.attached(): Attached? =
    if (deleted) null else files.attached(eventId, createdAtMs)?.let { Attached(SpaceChat(spaceId, channelId).id, it) }

/** For a line about the message. */
internal val SpaceMessageInfo.summary: String get() = body.ifBlank { attached()?.message?.attachmentLabel().orEmpty() }

/** A channel is only a place for files here, so it has no more than its ID. */
internal fun HaydnAppState.chatWithFiles(id: String): BetaConversation? =
    if (SpaceChat.of(id) != null) BetaConversation(id, id, "", "") else conversations.firstOrNull { it.id == id }

/** In a chat, or the file of a post in a channel. */
internal fun HaydnAppState.messageIn(chatId: String?, messageId: String): BetaMessage? {
    val place = SpaceChat.of(chatId.orEmpty())
        ?: return conversations.firstOrNull { it.id == chatId }?.messages?.firstOrNull { it.eventIdHex == messageId }
    val space = spaces.firstOrNull { it.id == place.spaceId } ?: return null
    val post = space.messagesByChannel[place.channelId]?.firstOrNull { it.eventId == messageId }
    return if (post != null) post.attached()?.message
    else space.waitingPosts.firstOrNull { it.eventId == messageId }?.run { files.attached(eventId, atMs, fromMe = true) }
}

@Composable
internal fun rememberChannelFiles(
    files: ChatFiles, chatId: String?, name: String, feed: SpacesFeed, controller: HaydnBetaController, goTo: (String) -> Unit,
): ChannelFiles? {
    SideEffect { files.show(chatId?.let { it to name }) }
    val cache = rememberGifCache(chatId)
    LaunchedEffect(feed.attached, cache) {
        cache?.retain(feed.attached.values.mapNotNull { it.message.file?.id }.toSet())
    }
    if (chatId == null) return null
    return ChannelFiles(
        image = { message ->
            feed.attached[message.place]?.let { InlineImageView(controller, BetaConversation(it.group, it.group, "", ""), it.message, cache, isOpen = files.openedPhoto == message.id) }
        },
        playback = files.playback,
        // One that a search found is loaded first.
        play = { if (controller.state.value.messageIn(chatId, it.id) != null) files.play(chatId, it.id) else goTo(it.id) },
        attach = files.attach, gifs = files.gifs, record = { files.record(chatId) }, receiveGif = files.receiveGif(chatId),
        footer = files.footer, waiting = files.photosWait(chatId),
        openPhoto = { if (controller.state.value.messageIn(chatId, it.id) != null) files.openPhoto(chatId, it.id) else goTo(it.id) },
    )
}
