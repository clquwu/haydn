package chat.haydn.app

import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.LooksOne
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import chat.haydn.shared.spokenVideoTime
import androidx.compose.ui.unit.dp

/** One that waits above the text field. The photo itself is read again when it is sent, because ten of them are a lot of memory. */
internal class ChosenPhoto(
    val uri: Uri, /** Null for a video whose picture took too long. */ val preview: Bitmap?, val hadPlace: Boolean,
    /** Only of a video. */
    val seconds: Int? = null,
    val name: String = "", val mimeType: String = "",
) {
    val isVideo get() = seconds != null
}

internal class ChosenPhotos {
    val list = mutableStateListOf<ChosenPhoto>()
    var viewOnce by mutableStateOf(false)

    /** Otherwise photos and videos are made smaller before they are sent. */
    var original by mutableStateOf(false)

    /** The video that is being made smaller. */
    var work by mutableStateOf<VideoWork?>(null)
}

internal class OpenedOnce(val photo: Bitmap, val text: String?)

internal const val MOST_PHOTOS = 10

@Composable
internal fun ChosenPhotosRow(chosen: ChosenPhotos, enabled: Boolean, canBeOnce: Boolean) = Column {
    val photos = chosen.list
    LazyRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(photos, key = { _, photo -> System.identityHashCode(photo) }) { index, photo ->
            val kind = if (photo.isVideo) "Video" else "Photo"
            Box(Modifier.size(88.dp).animateItem()) {
                val label = "$kind ${index + 1} of ${photos.size}" + photo.seconds?.let { ", ${spokenVideoTime(it)}" }.orEmpty()
                val shape = Modifier.matchParentSize().clip(RoundedCornerShape(16.dp))
                if (photo.preview != null) Image(photo.preview.asImageBitmap(), label, shape, contentScale = ContentScale.Crop)
                else Box(shape.background(Color.Black).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Videocam, null, tint = Color.White)
                }
                photo.seconds?.let { LengthBadge(it, Modifier.align(Alignment.BottomStart)) }
                IconButton({ photos.remove(photo) }, Modifier.align(Alignment.TopEnd).size(48.dp), enabled = enabled) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface) {
                        Icon(Icons.Rounded.Close, "Remove ${kind.lowercase()} ${index + 1}", Modifier.padding(4.dp).size(16.dp))
                    }
                }
            }
        }
    }
    FlowRow(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        // Only photos can be opened once.
        if (canBeOnce && photos.any { !it.isVideo }) FilterChip(
            chosen.viewOnce, { chosen.viewOnce = !chosen.viewOnce }, { Text("View once") }, enabled = enabled,
            leadingIcon = { Icon(Icons.Rounded.LooksOne, null, Modifier.size(18.dp)) },
        )
        FilterChip(
            chosen.original, { chosen.original = !chosen.original }, { Text("Original quality") },
            Modifier.semantics { stateDescription = if (chosen.original) "On, sent in full size" else "Off, sent smaller" }, enabled = enabled,
            leadingIcon = { Icon(Icons.Rounded.HighQuality, null, Modifier.size(18.dp)) },
        )
    }
    if (canBeOnce && chosen.viewOnce && photos.any { it.isVideo } && photos.any { !it.isVideo }) {
        Text(
            "Only photos are sent as view once. Videos are sent normally.",
            Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Full screen, and no other app can take a picture of it. */
@Composable
internal fun OpenedOnceDialog(opened: OpenedOnce, onClose: () -> Unit) = Dialog(
    onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
) {
    Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
        Column(Modifier.systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClose) { Icon(Icons.Rounded.Close, "Close photo") }
                Text("You can see this once", style = MaterialTheme.typography.titleMedium)
            }
            ZoomablePhoto(opened.photo, "Photo to view once", Modifier.weight(1f).fillMaxWidth())
            opened.text?.let { Text(it, Modifier.padding(16.dp).heightIn(max = 160.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

/** Before the first ones that say where they were taken. */
@Composable
internal fun PhotoPlacesDialog(count: Int, isVideo: Boolean, onDismiss: () -> Unit, onSend: (tellAgain: Boolean) -> Unit) {
    var notAgain by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (count == 1) "Send without its location?" else "Send without their location?") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (count == 1) "This ${if (isVideo) "video" else "photo"} says where it was taken. Haydn removes that before sending it."
                    else "Some of these say where they were taken. Haydn removes that before sending them.",
                )
                Row(
                    SheetControl.toggleable(notAgain, true, Role.Checkbox) { notAgain = it },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(notAgain, onCheckedChange = null)
                    Text("Don’t show this again")
                }
            }
        },
        confirmButton = { Button({ onSend(!notAgain) }) { Text("Send") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}
