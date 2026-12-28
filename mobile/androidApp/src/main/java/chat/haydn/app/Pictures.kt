package chat.haydn.app

import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.decodePhoto
import chat.haydn.ui.haydn.LocalPictures
import chat.haydn.shared.BetaSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val MOST_PICTURE_BYTES = 40 * 1024 * 1024

/** Lets the user choose a picture. [prepare] makes it small and takes everything out that isn't the picture itself. */
@Composable
internal fun rememberPicturePicker(action: EditorAction, prepare: (ByteArray) -> ByteArray, chosen: (ByteArray) -> Unit): () -> Unit {
    val context = LocalContext.current
    val current by rememberUpdatedState(chosen)
    var small by remember { mutableStateOf<ByteArray?>(null) }
    // What follows may need the action itself, so it waits until that is free again.
    LaunchedEffect(small, action.busy) {
        val picture = small ?: return@LaunchedEffect
        if (action.busy) return@LaunchedEffect
        small = null
        current(picture)
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) action.run("Preparing the picture…", "Haydn couldn’t read this picture. Choose another one.") {
            small = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val size = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
                require(size <= MOST_PICTURE_BYTES)
                prepare(requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
            }
            null
        }
    }
    return { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}

/** Those that were shown last stay in memory, about 15 MB at most. */
@Composable
internal fun ProvidePictures(controller: HaydnBetaController, content: @Composable () -> Unit) {
    val pictures by remember(controller) { controller.state.map { it.pictures }.distinctUntilChanged() }.collectAsState(emptyMap())
    val loaded = remember(controller) { LruCache<String, ImageBitmap>(100) }
    val of: @Composable (String) -> ImageBitmap? = remember(controller) {
        @Composable { account: String ->
            pictures[account]?.let { id ->
                var shown by remember(id) { mutableStateOf(loaded[id]) }
                LaunchedEffect(id) {
                    if (shown == null) shown = controller.profilePicture(id)?.let { bytes ->
                        withContext(Dispatchers.Default) { decodePhoto(bytes, side = 192)?.asImageBitmap() }
                    }?.also { loaded.put(id, it) }
                }
                shown
            }
        }
    }
    CompositionLocalProvider(LocalPictures provides of, content)
}

private val ACCOUNT = Regex("[0-9a-f]{64}")

/** Inside a Space, only the pictures that its members show there. Never those that contacts sent in a chat. */
@Composable
internal fun ProvideSpacePictures(space: BetaSpace?, mine: String?, controller: HaydnBetaController, content: @Composable () -> Unit) {
    val id = space?.id
    val shown = remember(id, space?.showsMyPicture, mine) { mutableStateMapOf<String, ImageBitmap>() }
    val wanted = remember(shown) { Channel<String>(Channel.UNLIMITED) }
    val asked = remember(shown) { HashSet<String>() }
    LaunchedEffect(shown) {
        if (id == null) return@LaunchedEffect
        while (true) {
            val some = hashSetOf(wanted.receive())
            // A screen shows many people at once, and one question is enough for all of them.
            delay(200)
            while (true) some += wanted.tryReceive().getOrNull() ?: break
            for ((account, picture) in controller.spacePictures(id, some)) {
                withContext(Dispatchers.Default) { decodePhoto(picture, side = 192)?.asImageBitmap() }?.let { shown[account] = it }
            }
        }
    }
    val of: @Composable (String) -> ImageBitmap? = remember(shown) {
        @Composable { account: String ->
            LaunchedEffect(account, shown) { if (ACCOUNT.matches(account) && asked.add(account)) wanted.trySend(account) }
            shown[account]
        }
    }
    CompositionLocalProvider(LocalPictures provides of, content)
}
