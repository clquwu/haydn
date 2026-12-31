package chat.haydn.app

import android.graphics.Bitmap
import androidx.compose.animation.core.animate
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.FileSearch
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.LargeFileState
import chat.haydn.shared.LostFile
import chat.haydn.shared.NetworkWatch
import chat.haydn.shared.PhotoNow
import chat.haydn.shared.SpaceChat
import chat.haydn.shared.decodePhoto
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One that is on the screen. */
internal class OpenedPhoto(val chat: String, val message: String)

internal fun BetaMessage.photoDescription(chat: BetaConversation): String = when {
    fromMe -> "Photo from you"
    // A channel only has its ID here.
    SpaceChat.of(chat.id) != null -> "Photo"
    else -> "Photo from ${senderName?.takeIf { it.isNotBlank() } ?: chat.title}"
}

/** The shape of a photo in a chat, also before it is there. Of one that is very wide or high, a little is cut off. */
internal fun photoShape(width: Int, height: Int): Float = if (width <= 0 || height <= 0) 1f else (width.toFloat() / height).coerceIn(0.6f, 1.6f)

private const val TILE_SIDE = 768

private enum class PhotoIs { COMING, WHOLE, IN_PART, FAILED, LOST, WAITS, GONE }

/** A photo in a chat, at first blurry and then sharper. */
@Composable
internal fun PhotoTile(cache: GifCache, id: String, modifier: Modifier, isOpen: Boolean, lost: LostFile?, comes: LargeFileState?, load: () -> Flow<PhotoNow>) = key(cache, id) {
    var attempt by remember { mutableIntStateOf(0) }
    var shown by remember { mutableStateOf(cache.photo(id)) }
    var photo by remember { mutableStateOf(if (shown == null) PhotoIs.COMING else PhotoIs.WHOLE) }
    val isMetered by NetworkWatch.metered.collectAsState()
    LaunchedEffect(isMetered) { if (!isMetered && photo == PhotoIs.IN_PART) attempt++ }
    // Again as soon as there is a new copy, or it arrived.
    LaunchedEffect(attempt, isOpen, lost?.foundAtMs, comes) {
        // On the whole screen it loads there. What came is on this phone, so this goes on with it afterwards.
        if (isOpen || photo == PhotoIs.WHOLE) return@LaunchedEffect
        photo = PhotoIs.COMING
        try {
            load().collect { now ->
                val made = now.bytes?.let { bytes ->
                    try {
                        withContext(Dispatchers.Default) { decodePhoto(bytes, side = TILE_SIDE) }
                    } finally {
                        bytes.fill(0)
                    }
                }?.asImageBitmap()
                if (made != null) shown = made
                if (now.isWhole) {
                    cache.keepPhoto(id, requireNotNull(made) { "Not a photo" })
                    photo = PhotoIs.WHOLE
                }
            }
            if (photo != PhotoIs.WHOLE) photo = PhotoIs.IN_PART
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            photo = when (HaydnErrorCopy.search(e)) {
                FileSearch.COMING -> PhotoIs.LOST
                FileSearch.WAITS -> PhotoIs.WAITS
                FileSearch.GONE -> PhotoIs.GONE
                null -> PhotoIs.FAILED
            }
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val picture = shown
        if (picture != null) Image(picture, "Photo", Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        when (photo) {
            // The line below the photo says when it comes.
            PhotoIs.WHOLE, PhotoIs.WAITS -> Unit
            PhotoIs.COMING -> if (picture == null) GifLoading("Loading photo") else CircularProgressIndicator(
                Modifier.align(Alignment.BottomEnd).padding(8.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(4.dp).size(14.dp)
                    .semantics { contentDescription = "Loading photo" },
                color = Color.White, strokeWidth = 2.dp,
            )
            PhotoIs.IN_PART -> Says(if (picture == null) "Tap to load photo" else "Tap to load in full", isOnPhoto = picture != null)
            PhotoIs.LOST -> Says("Getting this photo again…", isOnPhoto = picture != null)
            PhotoIs.GONE -> Says(if (picture == null) "This photo is no longer available" else "The rest is no longer available", isOnPhoto = picture != null)
            PhotoIs.FAILED -> FilledTonalButton({ attempt++ }, Modifier.heightIn(min = 48.dp)) { Text("Retry photo") }
        }
    }
}

@Composable
private fun BoxScope.Says(what: String, isOnPhoto: Boolean) =
    if (isOnPhoto) Text(
        what, Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
        color = Color.White, style = MaterialTheme.typography.labelMedium,
    ) else Text(what, Modifier.padding(12.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)

/** How a photo lies on the screen: how much larger than when all of it is seen, and how far its middle is from the middle of the screen. */
internal data class PhotoZoom(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f)

/** The screen and the photo that lies in it, in pixels. */
internal class PhotoFrame(private val width: Float, private val height: Float, photoWidth: Int, photoHeight: Int) {
    private val fit = min(width / photoWidth, height / photoHeight)
    private val shownWidth = photoWidth * fit
    private val shownHeight = photoHeight * fit

    /** So far that each point of the photo takes at least two on the screen. */
    val most = max(4f, 2 / fit)

    /** What a double tap does: a narrow photo fills the screen, others get large enough to see more. */
    val closer = min(most, max(2.5f, max(width / shownWidth, height / shownHeight)))

    /** The point between the fingers stays there, and the photo never leaves the screen. [atX] and [atY] count from the middle. */
    fun change(now: PhotoZoom, by: Float, atX: Float, atY: Float, moveX: Float = 0f, moveY: Float = 0f): PhotoZoom {
        val scale = (now.scale * by).coerceIn(1f, most)
        val real = scale / now.scale
        fun place(at: Float, before: Float, move: Float, shown: Float, room: Float): Float {
            val most = (shown * scale - room) / 2
            return if (most <= 0f) 0f else (at - (at - before) * real + move).coerceIn(-most, most)
        }
        return PhotoZoom(scale, place(atX, now.x, moveX, shownWidth, width), place(atY, now.y, moveY, shownHeight, height))
    }

    fun doubleTap(now: PhotoZoom, atX: Float, atY: Float): PhotoZoom =
        if (now.scale > 1.05f) PhotoZoom() else change(now, closer, atX, atY)
}

private const val LARGE_SIDE = 4096

/** While a photo still loads, it needn't be as sharp as this phone can show it. */
private const val EARLY_SIDE = 2048

/** Full screen, at first blurry. The whole photo is only in memory while it is open. */
@Composable
internal fun PhotoDialog(opened: OpenedPhoto, description: String, caption: String?, load: () -> Flow<PhotoNow>, onClose: () -> Unit) = Dialog(
    onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
) {
    var photo by remember(opened) { mutableStateOf<Bitmap?>(null) }
    var isWhole by remember(opened) { mutableStateOf(false) }
    var problem by remember(opened) { mutableStateOf<String?>(null) }
    LaunchedEffect(opened) {
        try {
            load().collect { now ->
                val made = now.bytes?.let { bytes ->
                    try {
                        withContext(Dispatchers.Default) {
                            // A phone with little memory may only have room for a smaller one.
                            if (now.isWhole) decodePhoto(bytes, side = LARGE_SIDE) ?: decodePhoto(bytes, side = LARGE_SIDE / 2) else decodePhoto(bytes, side = EARLY_SIDE)
                        }
                    } finally {
                        bytes.fill(0)
                    }
                }
                currentCoroutineContext().ensureActive()
                if (made != null) photo = made
                isWhole = now.isWhole
                if (made == null && now.isWhole) problem = "This phone can’t show this photo."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = HaydnErrorCopy.download(e)
        }
    }
    Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val ready = photo
            when {
                ready == null && problem != null -> Text(problem.orEmpty(), Modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)
                ready == null -> CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading photo" }, color = LocalContentColor.current)
                else -> {
                    DisposableEffect(ready) { onDispose { ready.recycle() } }
                    var whole by remember { mutableStateOf(true) }
                    ZoomablePhoto(ready, description, Modifier.fillMaxSize()) { whole = it }
                    if (caption != null && whole) Text(
                        caption,
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).systemBarsPadding()
                            .padding(16.dp).heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    val corner = Modifier.align(Alignment.TopEnd).systemBarsPadding().padding(12.dp).background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(12.dp)).padding(12.dp)
                    if (problem != null) Text(problem.orEmpty(), corner.widthIn(max = 240.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
                    else if (!isWhole) CircularProgressIndicator(corner.size(20.dp).semantics { contentDescription = "Loading photo" }, color = LocalContentColor.current, strokeWidth = 2.dp)
                }
            }
            IconButton(onClose, Modifier.align(Alignment.TopStart).systemBarsPadding().background(Color.Black.copy(alpha = 0.4f), CircleShape)) {
                Icon(Icons.Rounded.Close, "Close photo")
            }
        }
    }
}

/** Two fingers or a double tap make it larger, and then it can be moved. [onWhole] says whether all of it is seen. */
@Composable
internal fun ZoomablePhoto(photo: Bitmap, description: String, modifier: Modifier, onWhole: (Boolean) -> Unit = {}) = BoxWithConstraints(modifier.clipToBounds()) {
    val (width, height) = constraints.maxWidth.toFloat() to constraints.maxHeight.toFloat()
    val frame = remember(photo, width, height) { PhotoFrame(width, height, photo.width, photo.height) }
    // When the photo gets sharper, it stays where it is.
    var zoom by remember(width, height) { mutableStateOf(PhotoZoom()) }
    var moving by remember(width, height) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    fun show(next: PhotoZoom) {
        zoom = next
        onWhole(next.scale == 1f)
    }

    fun glideTo(next: PhotoZoom) {
        moving?.cancel()
        val from = zoom
        moving = scope.launch {
            animate(0f, 1f) { done, _ ->
                fun between(a: Float, b: Float) = a + (b - a) * done
                show(if (done == 1f) next else PhotoZoom(between(from.scale, next.scale), between(from.x, next.x), between(from.y, next.y)))
            }
            show(next)
        }
    }
    Image(
        remember(photo) { photo.asImageBitmap() }, description,
        Modifier.fillMaxSize()
            .pointerInput(frame) {
                detectTapGestures(onDoubleTap = { glideTo(frame.doubleTap(zoom, it.x - width / 2, it.y - height / 2)) })
            }
            .pointerInput(frame) {
                detectTransformGestures { middle, move, by, _ ->
                    moving?.cancel()
                    show(frame.change(zoom, by, middle.x - width / 2, middle.y - height / 2, move.x, move.y))
                }
            }
            .semantics {
                stateDescription = if (zoom.scale == 1f) "Whole photo" else "Zoomed in"
                customActions = listOf(
                    if (zoom.scale == 1f) CustomAccessibilityAction("Zoom in") { glideTo(frame.doubleTap(zoom, 0f, 0f)); true }
                    else CustomAccessibilityAction("Show the whole photo") { glideTo(PhotoZoom()); true },
                )
            }
            .graphicsLayer {
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.x
                translationY = zoom.y
            },
        contentScale = ContentScale.Fit,
    )
}
