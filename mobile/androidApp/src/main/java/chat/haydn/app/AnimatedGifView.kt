package chat.haydn.app

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.decodePhoto
import chat.haydn.shared.isGif
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun hasGifHeader(bytes: ByteArray): Boolean =
    bytes.size >= 6 && (bytes.decodeToString(0, 6) in setOf("GIF87a", "GIF89a"))

/** What the content itself says. The name, and the app that has the file, can be wrong. Null for anything but these four. */
internal fun imageTypeOf(bytes: ByteArray): String? {
    val start = String(bytes, 0, minOf(bytes.size, 12), Charsets.ISO_8859_1)
    return when {
        hasGifHeader(bytes) -> "image/gif"
        start.startsWith("\u00FF\u00D8\u00FF") -> "image/jpeg"
        start.startsWith("\u0089PNG\r\n\u001A\n") -> "image/png"
        start.startsWith("RIFF") && start.startsWith("WEBP", 8) -> "image/webp"
        else -> null
    }
}

/** A chat doesn't show a GIF with more, not even as a still picture. */
private const val MAX_GIF_PIXELS = 16_000_000L

/** What a GIF can be: a real one, or an animated WebP, which is much smaller. */
private val GIF_TYPES = setOf("image/gif", "image/webp")

/** The sheet only shows a still JPEG of some. */
private val GIF_TILE_TYPES = GIF_TYPES + "image/jpeg"

/** Why a chat couldn't show this GIF, or null if it can. */
internal fun gifProblem(bytes: ByteArray): String? {
    if (imageTypeOf(bytes) == "image/webp") return when (pixelsOf(bytes)) {
        0L -> "That file isn’t a GIF. Choose another GIF."
        in 1..MAX_GIF_PIXELS -> null
        else -> "That GIF is too large. Choose a smaller one."
    }
    if (bytes.size < 10 || !hasGifHeader(bytes)) return "That file isn’t a GIF. Choose another GIF."
    fun side(at: Int) = (bytes[at].toLong() and 0xff) or ((bytes[at + 1].toLong() and 0xff) shl 8)
    return if (side(6) * side(8) > MAX_GIF_PIXELS) "That GIF is too large. Choose a smaller one." else null
}

private val PHOTO_TYPES = setOf("image/jpeg", "image/jpg", "image/png", "image/webp", "image/heic", "image/heif")

/** Still images Android can draw in the chat. Anything else stays a file card. */
internal fun isInlinePhotoType(mime: String?): Boolean = mime?.trim()?.lowercase() in PHOTO_TYPES

/**
 * Android decodes an animation at full size, whatever sample size is set, and keeps several frames of it. So a small file can
 * take a lot of memory, and a larger one than this stands still.
 */
private const val MAX_ANIMATED_PIXELS = 1_000_000L

private fun pixelsOf(image: ByteArray): Long {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
    // Both are -1 for what isn't a picture.
    return maxOf(bounds.outWidth, 0).toLong() * bounds.outHeight
}

private const val MAX_CACHED_BYTES = 24 * 1024 * 1024

/** Main-thread only. Each caller gets an independent buffer, including the send path. */
internal class GifCache(private val maxEntries: Int = 8, private val maxBytes: Int = MAX_CACHED_BYTES) {
    private var closed = false
    private val entries = LinkedHashMap<String, ByteArray>(maxEntries, 0.75f, true)
    /** Photos as large as they are in the chat. */
    private val photos = LinkedHashMap<String, ImageBitmap>(MOST_PHOTOS, 0.75f, true)

    fun photo(key: String): ImageBitmap? = photos[key]

    fun keepPhoto(key: String, photo: ImageBitmap) {
        if (closed) return
        photos[key] = photo
        if (photos.size > MOST_PHOTOS) photos.remove(photos.keys.first())
    }

    fun copy(key: String) = entries[key]?.copyOf()

    fun put(key: String, owned: ByteArray) {
        // A request can finish after ON_STOP and before Compose disposes its tile.
        if (closed) {
            owned.fill(0)
            return
        }
        entries.put(key, owned)?.fill(0)
        while (entries.size > maxEntries || (entries.size > 1 && entries.values.sumOf { it.size } > maxBytes)) {
            entries.remove(entries.keys.first())?.fill(0)
        }
    }

    /** Drops images whose message is gone, for example because it disappeared. */
    fun retain(keys: Set<String>) { (entries.keys + photos.keys - keys).forEach(::remove) }

    fun remove(key: String) {
        entries.remove(key)?.fill(0)
        photos.remove(key)
    }

    fun close() {
        closed = true
        entries.values.forEach { it.fill(0) }
        entries.clear()
        photos.clear()
    }

    private companion object {
        const val MOST_PHOTOS = 12
    }
}

@Composable
internal fun rememberGifCache(owner: String?): GifCache? {
    if (owner == null) return null
    var cache by remember(owner) { mutableStateOf<GifCache?>(null) }
    LifecycleStartEffect(owner) {
        val active = GifCache()
        cache = active
        onStopOrDispose {
            active.close()
            cache = null
        }
    }
    return cache
}

/** A GIF or photo sent in a chat. */
@Composable
internal fun InlineImageView(
    controller: HaydnBetaController,
    conversation: BetaConversation,
    message: BetaMessage,
    cache: GifCache?,
    /** The photo is on the whole screen now. */
    isOpen: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val file = message.file
    val isPhoto = !message.isGif()
    var visible by remember(message.eventIdHex) { mutableStateOf(false) }
    val comes by remember(controller, message.eventIdHex) { controller.state.map { it.largeFiles[message.eventIdHex]?.state }.distinctUntilChanged() }.collectAsState(null)
    val lost by remember(controller, file?.id) { controller.state.map { it.lostFiles[file?.id] }.distinctUntilChanged() }.collectAsState(null)
    Box(
        Modifier.sizeIn(minWidth = 120.dp, minHeight = 120.dp, maxWidth = 240.dp, maxHeight = 240.dp)
            .aspectRatio(if (isPhoto && file != null) photoShape(file.width, file.height) else 1f).clip(RoundedCornerShape(18.dp))
            .background(colors.surfaceContainerHigh)
            .onVisibilityChanged(minFractionVisible = 0.01f) { visible = it },
    ) {
        if (visible && cache != null && file != null) {
            val chat = conversation.coppiceGroupIdHex
            if (isPhoto) PhotoTile(cache, file.id, Modifier.matchParentSize(), isOpen, lost, comes) { controller.loadPhoto(chat, file) }
            else key(comes) { GifTile(cache, file.id, "Animated GIF", Modifier.matchParentSize()) { controller.loadFile(chat, file).getOrThrow() } }
        }
    }
}

// The tile owns the download until AndroidView takes it. Cancellation before the first
// frame and cancellation during decode must never race to erase the same buffer.
private class GifSource(val bytes: ByteArray) {
    var claimed = false
}

@Composable
internal fun GifTile(
    cache: GifCache,
    id: String,
    description: String,
    modifier: Modifier,
    onPick: (() -> Unit)? = null,
    /** A tiny JPEG to show until then. */
    blur: String = "",
    /** True after a failure, when a kept copy may be broken. */
    load: suspend (again: Boolean) -> ByteArray,
) = key(cache, id) {
    var attempt by remember { mutableIntStateOf(0) }
    var source by remember { mutableStateOf<GifSource?>(null) }
    var ready by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        var pending: GifSource? = null
        try {
            require(id.isNotBlank())
            val cached = cache.copy(id)
            val data = cached ?: load(attempt > 0)
            pending = GifSource(data)
            ensureActive()
            require(imageTypeOf(data) in GIF_TILE_TYPES)
            if (cached == null) cache.put(id, data.copyOf())
            source = pending
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            if (pending != null && !pending.claimed) pending.bytes.fill(0)
        }
    }
    val early = remember(blur) { blurredPicture(blur) }
    // What can be seen can be chosen, also while the rest still loads.
    val canPick = onPick != null && !failed && (ready || early != null)
    // Said here and not by the Android view inside, which a screen reader leaves out when it reads the whole message.
    val said = if (ready || canPick) Modifier.semantics { contentDescription = description } else Modifier
    val pick = if (canPick) said.clickable(role = Role.Button, onClickLabel = "Send GIF", onClick = onPick) else said
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).then(pick), contentAlignment = Alignment.Center) {
        val frame = source
        if (early != null && !ready && !failed) Image(early, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        when {
            failed -> TextButton(
                onClick = {
                    cache.remove(id)
                    source = null
                    failed = false
                    attempt++
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Retry GIF") }
            frame == null -> if (early == null) GifLoading()
            else -> AnimatedGifBytesView(
                frame.bytes, Modifier.matchParentSize(),
                onClaim = { frame.claimed = true },
                onReady = { ready = true },
                onFailure = { failed = true },
                showsLoading = early == null,
            )
        }
    }
}

private fun blurredPicture(base64: String): ImageBitmap? = if (base64.isEmpty()) null else runCatching {
    val jpeg = Base64.decode(base64, Base64.DEFAULT)
    require(pixelsOf(jpeg) in 1..10_000)
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap()
}.getOrNull()

@Composable
internal fun GifLoading(what: String = "Loading GIF") {
    CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = what }, strokeWidth = 2.dp)
}

/** Takes ownership of [bytes] at [onClaim] and wipes them after the decoder stops. */
@Composable
internal fun AnimatedGifBytesView(
    bytes: ByteArray,
    modifier: Modifier = Modifier,
    onClaim: () -> Unit = {},
    onReady: () -> Unit = {},
    onFailure: () -> Unit = {},
    showsLoading: Boolean = true,
) = key(bytes) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var job by remember { mutableStateOf<Job?>(null) }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (loading && showsLoading) GifLoading()
        AndroidView(
            modifier = Modifier.matchParentSize(),
            factory = { context ->
                val view = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    // Android may read the source again for every frame. Keep it until detached,
                    // including cancellation while the worker is still decoding.
                    onClaim()
                    var direct: ByteBuffer? = null
                    try {
                        val drawable = withContext(Dispatchers.Default) {
                            val pixels = pixelsOf(bytes)
                            require(pixels <= MAX_GIF_PIXELS)
                            if (pixels > MAX_ANIMATED_PIXELS) {
                                return@withContext BitmapDrawable(context.resources, requireNotNull(decodePhoto(bytes, side = 768)))
                            }
                            // Android 9 and 10 read the next frames on a thread that may not touch Java memory, and the app dies.
                            val data = if (Build.VERSION.SDK_INT >= 31) ByteBuffer.wrap(bytes)
                                else ByteBuffer.allocateDirect(bytes.size).also { it.put(bytes); it.flip(); direct = it }
                            val source = ImageDecoder.createSource(data)
                            ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                                require(info.mimeType in GIF_TILE_TYPES)
                                val size = info.size
                                require(size.width.toLong() * size.height <= MAX_ANIMATED_PIXELS)
                                val longest = maxOf(size.width, size.height)
                                if (longest > 768) decoder.setTargetSampleSize((longest + 767) / 768)
                            }
                        }
                        view.setImageDrawable(drawable)
                        (drawable as? AnimatedImageDrawable)?.start()
                        loading = false
                        onReady()
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        onFailure()
                    } finally {
                        (view.drawable as? AnimatedImageDrawable)?.stop()
                        view.setImageDrawable(null)
                        direct?.let { copy ->
                            copy.clear()
                            // In small steps: this is the main thread, and a GIF can have several megabytes.
                            val zeros = ByteArray(8192)
                            while (copy.hasRemaining()) copy.put(zeros, 0, minOf(zeros.size, copy.remaining()))
                            // Android doesn't hold on to it, and may still be reading the frame it had begun.
                            Handler(Looper.getMainLooper()).postDelayed({ copy.clear() }, 10_000)
                        }
                        bytes.fill(0)
                    }
                }
                view
            },
            onRelease = { job?.cancel() },
        )
    }
}
