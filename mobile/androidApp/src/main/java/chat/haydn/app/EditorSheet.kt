@file:OptIn(ExperimentalMaterial3Api::class)

package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import chat.haydn.shared.NotDoneException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A modal sheet has a separate window. Secure it before composing any sensitive fields. */
@Composable
internal fun EditorSheet(
    title: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    page: String? = null,
    /** Stays in view below the scrolling part, for the result of an action further up. */
    footer: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(page) { scroll.scrollTo(0) }
    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = ModalBottomSheetProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            shouldDismissOnBackPress = !busy,
            shouldDismissOnClickOutside = !busy,
        ),
        sheetGesturesEnabled = !busy,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) { Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                )
                IconButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.Close, "Close $title")
                }
            }
            content()
        }
        footer() }
    }
}

@Composable
internal fun rememberEditorAction(): EditorAction {
    val scope = rememberCoroutineScope()
    return remember(scope) { EditorAction(scope) }
}

/** One operation at a time per editor. Only display local copy, even on a failed Result. */
internal class EditorAction(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    private var message by mutableStateOf<String?>(null)
    private var failed by mutableStateOf(false)

    fun clear() {
        message = null
        failed = false
    }

    fun run(progress: String, failure: String, work: suspend () -> String?) {
        if (busy) return
        busy = true
        failed = false
        message = progress
        scope.launch {
            try {
                message = work()
            } catch (e: CancellationException) {
                clear()
                throw e
            } catch (e: Exception) {
                failed = true
                message = when (e) {
                    is AuthError -> e.userMessage
                    is BackupFileError -> e.userMessage
                    is NotDoneException -> e.userMessage
                    else -> failure
                }
            } finally {
                busy = false
            }
        }
    }

    @Composable
    fun Feedback(centered: Boolean = false) {
        InlineFeedback(message, isError = failed, loading = busy, centered = centered)
    }
}
