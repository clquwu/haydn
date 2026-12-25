package chat.haydn.ui.haydn

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal class OlderMessages {
    /** Then it is only tried again when somebody asks for it. */
    var failed by mutableStateOf(false)
}

/** Rows before the end of what is loaded. Whoever scrolls normally never sees the end. */
private const val AHEAD = 8

/** Whether the list shows nearly its oldest row, or the row with the key [gap], above which messages are missing. */
internal fun LazyListState.wantsOlder(gap: Any?): Boolean = layoutInfo.run {
    val last = visibleItemsInfo.lastOrNull() ?: return false
    last.index >= totalItemsCount - AHEAD || (gap != null && visibleItemsInfo.any { it.key == gap })
}

/** Calls [load] for as long as the reader of [chat] [wants] older messages. It is null when there are none. */
@Composable
internal fun rememberOlderMessages(chat: Any?, load: (suspend () -> Boolean)?, wants: () -> Boolean): OlderMessages {
    val state = remember(chat) { OlderMessages() }
    val currentLoad by rememberUpdatedState(load)
    val wanted by rememberUpdatedState(wants)
    if (load != null && !state.failed) LaunchedEffect(state) {
        snapshotFlow { wanted() }.collect {
            while (wanted()) {
                if (currentLoad?.invoke() == false) {
                    state.failed = true
                    break
                }
                // The new rows count once they are laid out.
                withFrameNanos { }
                withFrameNanos { }
            }
        }
    }
    return state
}

@Composable
internal fun OlderMessagesRow(state: OlderMessages, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (state.failed) TextButton({ state.failed = false }, Modifier.heightIn(min = 48.dp)) { Text("Couldn’t load older messages. Try again") }
        else CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = "Loading older messages" }, strokeWidth = 2.dp)
    }
}
