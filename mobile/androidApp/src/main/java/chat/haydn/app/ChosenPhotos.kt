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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.LooksOne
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
import androidx.compose.ui.unit.dp

/** One that waits above the text field. The photo itself is read again when it is sent, because ten of them are a lot of memory. */
internal class ChosenPhoto(val uri: Uri, val preview: Bitmap, val hadPlace: Boolean)

internal class ChosenPhotos {
    val list = mutableStateListOf<ChosenPhoto>()
    var viewOnce by mutableStateOf(false)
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
            Box(Modifier.size(88.dp).animateItem()) {
                Image(
                    photo.preview.asImageBitmap(), "Photo ${index + 1} of ${photos.size}",
                    Modifier.matchParentSize().clip(RoundedCornerShape(16.dp)), contentScale = ContentScale.Crop,
                )
                IconButton({ photos.remove(photo) }, Modifier.align(Alignment.TopEnd).size(48.dp), enabled = enabled) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface) {
                        Icon(Icons.Rounded.Close, "Remove photo ${index + 1}", Modifier.padding(4.dp).size(16.dp))
                    }
                }
            }
        }
    }
    if (canBeOnce) FilterChip(
        chosen.viewOnce, { chosen.viewOnce = !chosen.viewOnce }, { Text("View once") }, Modifier.padding(horizontal = 16.dp), enabled = enabled,
        leadingIcon = { Icon(Icons.Rounded.LooksOne, null, Modifier.size(18.dp)) },
    )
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
            Image(opened.photo.asImageBitmap(), "Photo to view once", Modifier.weight(1f).fillMaxWidth(), contentScale = ContentScale.Fit)
            opened.text?.let { Text(it, Modifier.padding(16.dp).heightIn(max = 160.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

/** Before the first ones that say where they were taken. */
@Composable
internal fun PhotoPlacesDialog(count: Int, onDismiss: () -> Unit, onSend: (tellAgain: Boolean) -> Unit) {
    var notAgain by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (count == 1) "Send without its location?" else "Send without their location?") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (count == 1) "This photo says where it was taken. Haydn removes that before sending it."
                    else "Some of these photos say where they were taken. Haydn removes that before sending them.",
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
