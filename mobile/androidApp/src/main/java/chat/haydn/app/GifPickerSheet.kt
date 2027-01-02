@file:OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.viewModelScope
import chat.haydn.shared.ANIMATED_WEBP
import chat.haydn.shared.GifSearchItem
import chat.haydn.shared.GifSearchResponse
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.MAX_GIF_QUERY_BYTES
import chat.haydn.shared.truncateUtf8Bytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class GifTab { Favorites, Trending }

// A null term uses saved items only. An empty term requests trending GIFs.
internal fun GifTab.requestTerm(query: String, favorites: List<GifSearchItem>): String? = when {
    query.isNotBlank() -> query
    this == GifTab.Trending || favorites.isEmpty() -> ""
    else -> null
}

internal fun GifSearchItem.isFavorite(favorites: List<GifSearchItem>) =
    favorites.any { it.id == id || it.mediaUrl == mediaUrl }

/** Adds the [next] page. A service can repeat GIFs, and then there is nothing more to ask for. */
internal fun GifSearchResponse.with(next: GifSearchResponse): GifSearchResponse {
    val all = (items + next.items).distinctBy { it.id to it.mediaUrl }
    return next.copy(items = all, nextPos = next.nextPos?.takeIf { it.isNotEmpty() && all.size > items.size })
}

/** The end of the list. Loads what follows as soon as it is on the screen. */
@Composable
private fun MoreGifs(enabled: Boolean, load: suspend () -> Boolean) {
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember(attempt) { mutableStateOf(false) }
    LaunchedEffect(attempt) { failed = !load() }
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (failed) TextButton({ attempt++ }, SheetControl, enabled = enabled) { Text("Retry") } else GifLoading()
    }
}

/** Sending goes on when the phone is turned, which closes this sheet. */
@Composable
internal fun GifPickerSheet(
    controller: HaydnBetaController,
    conversationId: String,
    favoriteGifs: List<GifSearchItem>,
    drafts: Drafts,
    onPickLocal: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cache = rememberGifCache(conversationId)
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(GifTab.Favorites) }
    val term = tab.requestTerm(query, favoriteGifs)
    val grid = rememberLazyGridState()
    var results by remember(cache) { mutableStateOf(GifSearchResponse()) }
    var attempt by remember(term) { mutableIntStateOf(0) }
    var loading by remember(term, attempt, cache) { mutableStateOf(term != null) }
    var failed by remember(term, attempt, cache) { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun searchNow() { attempt++ }
    fun changeQuery(value: String) {
        val next = value.truncateUtf8Bytes(MAX_GIF_QUERY_BYTES)
        if (next.isBlank() && query.isNotBlank()) {
            results = GifSearchResponse()
            grid.requestScrollToItem(0)
        } else if (term == null && next.isNotBlank()) {
            results = GifSearchResponse(favoriteGifs)
        }
        query = next
        error = null
    }

    LaunchedEffect(error) {
        if (error != null) grid.requestScrollToItem(0)
    }

    LaunchedEffect(term, attempt, cache) {
        if (term == null || cache == null) return@LaunchedEffect
        if (term.isNotEmpty() && attempt == 0) delay(250)
        val response = controller.searchGifsPage(term)
        ensureActive()
        results = GifSearchResponse().with(response.getOrNull() ?: GifSearchResponse())
        grid.requestScrollToItem(0)
        failed = response.isFailure
        loading = false
    }

    fun toggleFavorite(item: GifSearchItem) {
        error = null
        scope.launch {
            val result = controller.toggleFavoriteGif(item)
            ensureActive()
            if (result.isFailure) error = "Couldn’t update favorites"
        }
    }

    val appContext = LocalContext.current.applicationContext
    var open by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { open = false } }

    fun send(item: GifSearchItem) {
        if (sending || cache == null) return
        val again = error != null
        sending = true
        error = null
        drafts.viewModelScope.launch {
            try {
                val problem = try {
                    val bytes = cache.copy(item.mediaUrl) ?: controller.downloadRelayGif(item.mediaUrl, again).getOrThrow()
                    try {
                        val webp = imageTypeOf(bytes) == "image/webp"
                        val (name, mime) = if (webp) item.id + ANIMATED_WEBP to "image/webp" else "${item.id}.gif" to "image/gif"
                        controller.sendFileAndCheck(drafts, conversationId, name, mime, bytes)
                    } finally {
                        bytes.fill(0)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    "Couldn’t load GIF"
                }
                when {
                    open && problem == null -> onDismiss()
                    open -> error = problem
                    problem != null -> Toast.makeText(appContext, problem, Toast.LENGTH_LONG).show()
                }
            } finally {
                sending = false
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    val matches = if (term == null) favoriteGifs else results.items
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.PartiallyExpanded,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.PartiallyExpanded, SheetValue.Expanded),
    )
    ModalBottomSheet(
        onDismissRequest = { if (!sending) onDismiss() },
        sheetState = sheet,
        sheetGesturesEnabled = !sending,
        dragHandle = { BottomSheetDefaults.DragHandle() },
        properties = ModalBottomSheetProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            shouldDismissOnBackPress = !sending,
            shouldDismissOnClickOutside = !sending,
        ),
        containerColor = colors.surfaceContainerLow,
    ) {
        // Half open, all the GIFs would be behind the keyboard.
        val typing = WindowInsets.isImeVisible
        LaunchedEffect(typing) {
            // It comes to the half by itself while it opens, however long that takes on a busy phone.
            while (typing) {
                snapshotFlow { sheet.currentValue }.first { it == SheetValue.PartiallyExpanded }
                try {
                    sheet.expand()
                } catch (_: CancellationException) {
                    // The opening or a finger was faster.
                    ensureActive()
                }
                delay(100)
            }
        }
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.95f).navigationBarsPadding().imePadding().padding(horizontal = 16.dp)) {
            val focus = LocalFocusManager.current
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    query, ::changeQuery, Modifier.weight(1f).semantics { contentDescription = "Search GIFs" },
                    placeholder = { Text("Search GIFs") },
                    singleLine = true,
                    enabled = !sending,
                    shape = RoundedCornerShape(28.dp),
                    trailingIcon = if (query.isEmpty()) null else {
                        {
                            IconButton({ changeQuery("") }, Modifier.size(48.dp), enabled = !sending) {
                                Icon(Icons.Rounded.Close, "Clear search")
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        focus.clearFocus()
                        if (query.isNotBlank()) searchNow()
                    }),
                )
                IconButton(onClick = onPickLocal, modifier = Modifier.size(48.dp), enabled = !sending) {
                    Icon(Icons.Rounded.FolderOpen, "Pick GIF from phone")
                }
            }
            Box(Modifier.fillMaxWidth().height(4.dp)) {
                // Its own area for screen readers is 24 dp high, and would cover the lower part of the search field.
                if (loading || sending) LinearProgressIndicator(Modifier.fillMaxSize().clearAndSetSemantics {
                    contentDescription = if (sending) "Sending GIF" else "Loading GIFs"
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                })
            }
            if (query.isBlank()) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GifTab.entries.forEach { option ->
                        FilterChip(
                            selected = tab == option,
                            onClick = {
                                tab = option
                                error = null
                                grid.requestScrollToItem(0)
                            },
                            label = { Text(option.name) },
                            enabled = !sending,
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
            LazyVerticalGrid(
                state = grid, columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
            ) {
                error?.let { message ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.error, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (query.isBlank() && tab == GifTab.Favorites && favoriteGifs.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("No favorites yet", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            Text("Trending", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
                if (failed) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            Text("Couldn’t load GIFs", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = colors.error, style = MaterialTheme.typography.bodyMedium)
                            TextButton(::searchNow, SheetControl, enabled = !sending) { Text("Retry") }
                        }
                    }
                } else if (!loading && matches.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text("No GIFs found", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.onSurfaceVariant)
                    }
                }
                val prefix = when (term) {
                    null -> "fav"
                    "" -> "trend"
                    else -> "search"
                }
                if (cache != null) items(matches, key = { "$prefix:${it.id.length}:${it.id}:${it.mediaUrl}" }) { item ->
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(18.dp))) {
                        GifTile(
                            cache, item.previewUrl, item.title.ifBlank { "GIF" }, Modifier.matchParentSize(),
                            // While a search runs, these are still the results of the one before.
                            onPick = if (sending || loading) null else { { send(item) } },
                            blur = item.blur,
                        ) { again -> controller.downloadRelayGif(item.previewUrl, again).getOrThrow() }

                        val favorite = item.isFavorite(favoriteGifs)
                        IconButton(
                            onClick = { toggleFavorite(item) },
                            enabled = !sending,
                            modifier = Modifier.align(Alignment.TopEnd).size(48.dp),
                        ) {
                            Icon(
                                if (favorite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                                if (favorite) "Remove favorite" else "Favorite GIF",
                                modifier = Modifier.background(colors.surface.copy(alpha = 0.88f), CircleShape).padding(6.dp),
                                tint = colors.onSurface,
                            )
                        }
                    }
                }
                val next = results.nextPos
                if (cache != null && term != null && !loading && next != null) {
                    item(key = "next:$next", span = { GridItemSpan(maxLineSpan) }) {
                        MoreGifs(enabled = !sending) {
                            val page = controller.searchGifsPage(term, pos = next)
                            currentCoroutineContext().ensureActive()
                            page.onSuccess { results = results.with(it) }.isSuccess
                        }
                    }
                }
            }
        }
    }
}
