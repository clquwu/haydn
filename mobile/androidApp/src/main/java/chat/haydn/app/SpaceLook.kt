package chat.haydn.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_CATEGORY_BYTES = 48

/** By the hash of each. They are small, so all of them stay in memory while the Spaces are open. */
@Composable
internal fun rememberSpaceIcons(spaces: List<BetaSpace>, controller: HaydnBetaController): Map<String, ImageBitmap> {
    var icons by remember { mutableStateOf(emptyMap<String, ImageBitmap>()) }
    val wanted = spaces.filter { it.manifest.icon.isNotEmpty() }.map { it.id to it.manifest.icon }
    LaunchedEffect(wanted) {
        icons = icons.filterKeys { id -> wanted.any { it.second == id } }
        for ((space, id) in wanted) if (id !in icons) {
            val picture = controller.spaceIcon(space) ?: continue
            val icon = withContext(Dispatchers.Default) { decodePhoto(picture, side = 256, mostPixels = MOST_ICON_PIXELS)?.asImageBitmap() } ?: continue
            icons = icons + (id to icon)
        }
    }
    return icons
}

@Composable
internal fun SpaceLook(space: BetaSpace, controller: HaydnBetaController, action: EditorAction) {
    val manifest = space.manifest
    val name = rememberTextDraft(manifest.name)
    val description = rememberTextDraft(manifest.description)
    /** Null while it stays as it is, and empty to take it away. */
    var chosen by remember(manifest.icon) { mutableStateOf<ByteArray?>(null) }
    val shown by produceState<ImageBitmap?>(null, manifest.icon, chosen) {
        val bytes = chosen ?: controller.spaceIcon(space.id)
        value = bytes?.takeIf { it.isNotEmpty() }?.let { withContext(Dispatchers.Default) { decodePhoto(it, side = 256, mostPixels = MOST_ICON_PIXELS)?.asImageBitmap() } }
    }
    val pick = rememberPicturePicker(action, ::squareIcon) { chosen = it }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        shown?.let { Image(it, "Icon of this Space", Modifier.size(64.dp).clip(CircleShape), contentScale = ContentScale.Crop) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(pick, Modifier.heightIn(min = 48.dp), enabled = !action.busy) { Text(if (shown == null) "Choose an icon" else "Change icon") }
            if (shown != null) TextButton({ chosen = ByteArray(0) }, Modifier.heightIn(min = 48.dp), enabled = !action.busy) { Text("Remove icon") }
        }
    }
    val title = name.text.toString().trim()
    val about = description.text.toString().trim()
    SheetTextField(name, "Space name", singleLine = true, enabled = !action.busy)
    LimitedField(description, "Description", MAX_DESCRIPTION, enabled = !action.busy)
    SheetHint("The Space’s servers and everybody with an invite can see its name, description and icon.")
    val changed = title != manifest.name || about != manifest.description || chosen != null
    Button({
        action.run("Saving…", "Could not change this Space.") {
            controller.updateSpace(space.id, title.takeIf { it != manifest.name }, about.takeIf { it != manifest.description }, chosen).getOrThrow()
            chosen = null
            "Space saved."
        }
    }, SheetControl, enabled = changed && !action.busy && title.encodeToByteArray().size in 1..64 && about.characters <= MAX_DESCRIPTION) { Text("Save Space") }
}

/** One step up or down. The first and the last stay where they are. */
internal fun <T> List<T>.moved(from: Int, by: Int): List<T> {
    val to = from + by
    if (from !in indices || to !in indices) return this
    return toMutableList().also { it.add(to, it.removeAt(from)) }
}

@Composable
internal fun SortChannels(space: BetaSpace, controller: HaydnBetaController, action: EditorAction) {
    val saved = remember(space.manifest.channels) { space.toSpace(null).sections().flatMap { it.second }.map { PlacedChannel(it.id, it.category) } }
    // Somebody else may sort them too, or make a new one. What is saved then counts.
    var order by remember(saved) { mutableStateOf(saved) }
    var open by remember { mutableStateOf<String?>(null) }
    val names = space.manifest.channels.associate { it.channelId to it.name }
    SheetHint("Channels with the same category are shown together. Tap a name to choose its category.")
    order.forEachIndexed { at, channel ->
        val name = names[channel.channelId] ?: return@forEachIndexed
        key(channel.channelId) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ open = channel.channelId.takeUnless { it == open } }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = !action.busy) {
                    Column(Modifier.fillMaxWidth()) {
                        Text("#$name", style = MaterialTheme.typography.titleSmall)
                        if (channel.category.isNotEmpty()) Text(channel.category, style = MaterialTheme.typography.labelMedium)
                    }
                }
                IconButton({ order = order.moved(at, -1) }, enabled = at > 0 && !action.busy) { Icon(Icons.Rounded.ArrowUpward, "Move #$name up") }
                IconButton({ order = order.moved(at, 1) }, enabled = at < order.lastIndex && !action.busy) { Icon(Icons.Rounded.ArrowDownward, "Move #$name down") }
            }
            if (open == channel.channelId) {
                fun put(category: String) {
                    order = order.map { if (it.channelId == channel.channelId) it.copy(category = category) else it }
                    open = null
                }
                val new = remember { TextFieldState(channel.category) }
                val typed = new.text.toString().trim()
                val others = order.map { it.category }.filter { it.isNotEmpty() && it != channel.category }.distinct()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    others.forEach { FilterChip(false, { put(it) }, { Text(it) }, Modifier.heightIn(min = 48.dp)) }
                    if (channel.category.isNotEmpty()) FilterChip(false, { put("") }, { Text("No category") }, Modifier.heightIn(min = 48.dp))
                }
                SheetTextField(new, "Category", singleLine = true, enabled = !action.busy)
                TextButton({ put(typed) }, Modifier.heightIn(min = 48.dp),
                    enabled = typed.isNotEmpty() && typed != channel.category && typed.encodeToByteArray().size <= MAX_CATEGORY_BYTES) { Text("Use this category") }
            }
        }
    }
    Button({
        action.run("Saving…", "Could not sort the channels.") {
            controller.sortSpaceChannels(space.id, order).getOrThrow()
            "Order saved."
        }
    }, SheetControl, enabled = order != saved && !action.busy) { Text("Save order") }
}
