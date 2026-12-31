package chat.haydn.app

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.view.Surface as AndroidSurface
import android.view.TextureView
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleStartEffect
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.VideoFile
import chat.haydn.shared.VideoRoom
import chat.haydn.shared.VideoInPieces
import chat.haydn.shared.VideoLook
import chat.haydn.shared.chosenVideo
import chat.haydn.shared.spokenVideoTime
import chat.haydn.shared.videoFrom
import chat.haydn.shared.videoTime
import chat.haydn.shared.videoToSend
import chat.haydn.ui.model.FileNote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

// --- Sending ---

/** While a video is made smaller. */
internal class VideoWork(val original: Boolean, private val stop: () -> Unit) {
    var percent by mutableIntStateOf(0)
    fun cancel() = stop()
}

/** Null for anything but a video that this phone can read. That goes as a file. */
internal fun chosenVideoAt(context: Context, uri: Uri): ChosenPhoto? {
    val mime = context.contentResolver.getType(uri)?.trim()?.lowercase()?.takeIf { it.startsWith("video/") } ?: return null
    val name = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Video.${mime.substringAfter('/').takeIf { it in setOf("mp4", "webm") } ?: "mp4"}"
    val video = chosenVideo(context, uri) ?: return null
    return ChosenPhoto(uri, video.still, video.hadPlace, video.seconds, name, mime)
}

/**
 * Null once it is sent, "" if the user stopped it, and otherwise what went wrong. [large] sends one that is too large for
 * the usual way, and must not keep the file.
 */
internal suspend fun HaydnBetaController.sendChosenVideo(
    context: Context, drafts: Drafts, chat: String, video: ChosenPhoto, chosen: ChosenPhotos, caption: String, mostBytes: Int, room: VideoRoom,
    large: suspend (video: VideoFile, caption: String) -> String?,
): String? {
    val file = coroutineScope {
        val made = async {
            videoToSend(context, video.uri, video.name, video.mimeType, chosen.original, room) { chosen.work?.percent = (it * 100).toInt() }
        }
        chosen.work = VideoWork(chosen.original) { made.cancel() }
        try {
            made.await()
        } catch (stopped: CancellationException) {
            // Only this video, or everything.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            chosen.work = null
        }
    } ?: return ""
    return file.use {
        if (it.size > mostBytes) return@use large(it, caption)
        val bytes = it.bytes()
        try {
            sendFileAndCheck(drafts, chat, it.name, it.mimeType, bytes, caption)
        } finally {
            bytes.fill(0)
        }
    }
}

@Composable
internal fun PreparingVideo(work: VideoWork) = Row(
    Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    val text = if (work.original) "Preparing the video…" else "Making the video smaller…"
    CircularProgressIndicator(Modifier.size(18.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
    Text(text, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelLarge)
    if (!work.original) Text("${work.percent}%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton(work::cancel) { Text("Cancel") }
}

// --- In a chat ---

private const val MOST_STILL_PIXELS = 512 * 512L

/** The picture comes from the other person, so its size is looked at first. */
private fun stillOf(look: VideoLook?) = look?.still?.let { base64 ->
    runCatching {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= MOST_STILL_PIXELS)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

/**
 * A still picture with the length and a play button. Everything around the button opens the options of the message, or
 * gets a large video that isn't here yet. [note] says where that is. Your own has no button once the other phone has it,
 * because this phone doesn't keep a second copy.
 */
@Composable
internal fun VideoTile(message: BetaMessage, note: FileNote?, canPlay: Boolean, onPlay: () -> Unit) {
    val still = remember(message.video) { stillOf(message.video) }
    val seconds = message.video?.seconds ?: 0
    Column {
        Box(
            Modifier.sizeIn(minWidth = 120.dp, minHeight = 120.dp, maxWidth = 240.dp, maxHeight = 240.dp).aspectRatio(1f)
                .clip(RoundedCornerShape(18.dp)).background(Color.Black)
                .semantics { contentDescription = "Video, ${spokenVideoTime(seconds)}" },
            contentAlignment = Alignment.Center,
        ) {
            if (still != null) Image(still, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
            val progress = note?.progress
            val button = Modifier.size(56.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f))
            when {
                progress != null -> Box(button, contentAlignment = Alignment.Center) {
                    CircularProgressIndicator({ progress }, Modifier.size(40.dp), color = Color.White, trackColor = Color.White.copy(alpha = 0.3f))
                }
                canPlay -> Box(button.clickable(role = Role.Button, onClick = onPlay), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.PlayArrow, "Play video", Modifier.size(32.dp), tint = Color.White)
                }
                // The whole message takes the tap.
                note?.tapLabel != null -> Box(button, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Download, null, Modifier.size(28.dp), tint = Color.White)
                }
            }
            LengthBadge(seconds, Modifier.align(Alignment.BottomEnd))
        }
        note?.text?.let {
            Text(
                listOfNotNull(message.fileSizeLabel, it).joinToString(" · "), Modifier.widthIn(max = 240.dp).padding(horizontal = 8.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** On the picture of a video. Whoever hears the screen gets it in words. */
@Composable
internal fun LengthBadge(seconds: Int, modifier: Modifier = Modifier) = Text(
    videoTime(seconds),
    modifier.padding(6.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 6.dp, vertical = 2.dp)
        .clearAndSetSemantics {},
    color = Color.White, style = MaterialTheme.typography.labelMedium,
)

/** One that is on the screen. Turning the phone goes on at the same place. */
internal class OpenedVideo(val chat: String, val message: String) {
    var positionMs = 0
    var playing = true
}

/** From a chat, whatever way it came. */
internal suspend fun HaydnBetaController.loadVideo(chatFiles: String, message: BetaMessage): MediaDataSource = if (message.largeFileIdHex != null) VideoInPieces(openLargeFile(message.eventIdHex).getOrThrow()) else videoFrom(
    loadFile(chatFiles, requireNotNull(message.file)).getOrThrow(),
)

private const val CANT_PLAY = "This phone can’t play this video. Save it and open it in another app."

/** Full screen. The video is only ever in memory. [load] gives it, and it is wiped when this closes. */
@Composable
internal fun VideoDialog(opened: OpenedVideo, load: suspend () -> MediaDataSource, onClose: () -> Unit) {
    val activity = LocalActivity.current
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) { VideoScreen(opened, load, onClose) { activity?.isChangingConfigurations == true } }
}

@Composable
private fun VideoScreen(opened: OpenedVideo, load: suspend () -> MediaDataSource, onClose: () -> Unit, isTurning: () -> Boolean) {
    val context = LocalContext.current
    var player by remember(opened) { mutableStateOf<MediaPlayer?>(null) }
    var problem by remember(opened) { mutableStateOf<String?>(null) }
    var playing by remember(opened) { mutableStateOf(false) }
    var shape by remember(opened) { mutableFloatStateOf(16f / 9) }
    var lengthMs by remember(opened) { mutableIntStateOf(0) }
    var atMs by remember(opened) { mutableIntStateOf(opened.positionMs) }
    var seeking by remember(opened) { mutableStateOf<Float?>(null) }
    val sound = remember(opened) { SoundFocus(context) { player?.let { runCatching { it.pause() } }; playing = false; opened.playing = false } }

    fun play(on: Boolean) {
        val now = player ?: return
        runCatching {
            if (on) {
                sound.take()
                now.start()
            } else now.pause()
            playing = on
            opened.playing = on
        }.onFailure { problem = CANT_PLAY }
    }

    LaunchedEffect(opened) {
        val made = MediaPlayer()
        var source: MediaDataSource? = null
        try {
            val video = load().also { source = it }
            currentCoroutineContext().ensureActive()
            made.setAudioAttributes(MOVIE)
            made.setOnVideoSizeChangedListener { _, width, height -> if (width > 0 && height > 0) shape = width.toFloat() / height }
            made.setOnErrorListener { _, _, _ ->
                problem = CANT_PLAY
                playing = false
                true
            }
            made.setOnCompletionListener {
                playing = false
                opened.playing = false
                opened.positionMs = 0
                atMs = 0
            }
            made.setOnPreparedListener {
                lengthMs = it.duration.coerceAtLeast(0)
                if (opened.positionMs > 0) it.seekTo(opened.positionMs.toLong(), MediaPlayer.SEEK_CLOSEST)
                player = it
                if (opened.playing) play(true)
            }
            made.setDataSource(video)
            made.prepareAsync()
            while (true) {
                delay(200)
                if (player != null && playing && seeking == null) atMs = made.currentPosition.also { opened.positionMs = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The file is there and Android can't read it, or it couldn't be loaded.
            problem = if (source != null) CANT_PLAY else HaydnErrorCopy.download(e)
        } finally {
            player = null
            sound.give()
            made.release()
            runCatching { source?.close() }
        }
    }
    // Nobody watches it in the background. It waits where it was.
    LifecycleStartEffect(opened) {
        onStopOrDispose {
            if (playing) {
                play(false)
                opened.playing = isTurning()
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
        Column(Modifier.systemBarsPadding().then(if (playing) Modifier.keepScreenOn() else Modifier)) {
            IconButton(onClose) { Icon(Icons.Rounded.Close, "Close video") }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val ready = player
                when {
                    problem != null -> Text(problem.orEmpty(), Modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)
                    ready == null -> CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading video" }, color = LocalContentColor.current)
                    else -> VideoPicture(
                        ready,
                        Modifier.aspectRatio(shape.coerceIn(0.1f, 10f)).clickable(onClickLabel = if (playing) "Pause" else "Play") { play(!playing) },
                    )
                }
            }
            if (player != null && problem == null) Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                IconButton({ play(!playing) }) { Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause video" else "Play video") }
                val shownMs = seeking?.toInt() ?: atMs
                Slider(
                    value = shownMs.toFloat().coerceIn(0f, maxOf(1, lengthMs).toFloat()),
                    onValueChange = { seeking = it },
                    onValueChangeFinished = {
                        seeking?.toInt()?.let { to ->
                            runCatching { player?.seekTo(to.toLong(), MediaPlayer.SEEK_CLOSEST) }
                            opened.positionMs = to
                            atMs = to
                        }
                        seeking = null
                    },
                    valueRange = 0f..maxOf(1, lengthMs).toFloat(),
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f)),
                    modifier = Modifier.weight(1f).semantics {
                        contentDescription = "Position in the video"
                        stateDescription = "${spokenVideoTime(shownMs / 1000)} of ${spokenVideoTime(lengthMs / 1000)}"
                    },
                )
                Text("${videoTime(shownMs / 1000)} / ${videoTime(lengthMs / 1000)}", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun VideoPicture(player: MediaPlayer, modifier: Modifier) = AndroidView(
    factory = { context ->
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                private var surface: AndroidSurface? = null
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    surface = AndroidSurface(texture).also { runCatching { player.setSurface(it) } }
                }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    // The player may be gone already.
                    runCatching { player.setSurface(null) }
                    surface?.release()
                    return true
                }
            }
        }
    },
    modifier = modifier,
)

private val MOVIE = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()

/** Other apps stop their music meanwhile. [lost] when one of them starts something. */
private class SoundFocus(context: Context, private val lost: () -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(MOVIE)
        .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS || it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) lost() }.build()

    fun take() { manager?.requestAudioFocus(request) }
    fun give() { manager?.abandonAudioFocusRequest(request) }
}
