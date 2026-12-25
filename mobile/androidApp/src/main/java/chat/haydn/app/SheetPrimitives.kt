@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.input.KeyboardActionHandler
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import chat.haydn.shared.DisplayNamePolicy
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.haydnFadeScale

internal val SheetShape = RoundedCornerShape(20.dp)
// Minimums keep actions aligned while allowing wrapped labels and supporting text to grow.
internal val SheetControl = Modifier.fillMaxWidth().heightIn(min = 48.dp)

@Composable
internal fun SheetIcon(icon: ImageVector) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(40.dp).background(colors.secondaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = colors.onSecondaryContainer)
    }
}

@Composable
internal fun SheetGroup(label: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            label, Modifier.padding(horizontal = 16.dp).semantics { heading() },
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        )
        Surface(shape = SheetShape, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth()) { content() }
        }
    }
}

@Composable
internal fun SheetDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
}

@Composable
internal fun SheetRow(
    title: String,
    icon: ImageVector,
    subtitle: String? = null,
    expanded: Boolean? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .semantics {
                if (expanded != null) stateDescription = if (expanded) "Expanded" else "Collapsed"
            }
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SheetIcon(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) SheetHint(subtitle)
        }
        if (expanded != null) ExpandChevron(expanded)
        else Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(22.dp))
    }
}

@Composable
internal fun ExpandableRow(
    title: String,
    icon: ImageVector,
    subtitle: String? = null,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    SheetRow(title, icon, subtitle, expanded) {
        focus.clearFocus()
        expanded = !expanded
    }
    HaydnReveal(expanded) {
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }
}

@Composable
internal fun SheetHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ExpandChevron(expanded: Boolean) {
    val rotation by animateFloatAsState(
        if (expanded) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "Expand settings",
    )
    Icon(
        Icons.Rounded.ExpandMore, null,
        modifier = Modifier.size(22.dp).graphicsLayer { rotationZ = rotation },
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 56.dp).then(modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

/** Keep the label outside the outline so it can wrap without colliding with input or icons. */
@Composable
internal fun SheetTextField(
    state: TextFieldState,
    label: String,
    inputTransformation: InputTransformation? = null,
    enabled: Boolean = true,
    singleLine: Boolean = false,
    minLines: Int = 1,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    /** What the last key of the keyboard does. */
    onNext: (() -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
) {
    val lines = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(minHeightInLines = minLines)
    val interactions = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // The editable node announces the label, so TalkBack needs only one stop.
        Text(label, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge)
        BasicTextField(
            state = state,
            inputTransformation = inputTransformation,
            modifier = SheetControl.semantics { contentDescription = label },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(if (isError) colors.error else colors.primary),
            interactionSource = interactions,
            keyboardOptions = if (onNext == null) keyboardOptions else keyboardOptions.copy(imeAction = ImeAction.Next),
            onKeyboardAction = onNext?.let { next -> KeyboardActionHandler { next() } },
            enabled = enabled,
            lineLimits = lines,
            decorator = OutlinedTextFieldDefaults.decorator(
                state = state,
                enabled = enabled,
                lineLimits = lines,
                outputTransformation = null,
                isError = isError,
                interactionSource = interactions,
                trailingIcon = trailingIcon,
                placeholder = placeholder,
                supportingText = supportingText,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ),
        )
    }
}

internal val IntroLimit = InputTransformation {
    if (asCharSequence().toString().encodeToByteArray().size > 512) revertAllChanges()
}

@Composable
internal fun DisplayNameField(state: TextFieldState, enabled: Boolean, onNext: (() -> Unit)? = null) {
    var overLimit by remember(state, enabled) { mutableStateOf(false) }
    SheetTextField(
        state = state,
        inputTransformation = InputTransformation {
            val input = asCharSequence().toString()
            val candidate = input.takeIf(DisplayNamePolicy::fits) ?: input.trim().takeIf(DisplayNamePolicy::fits)
            overLimit = candidate == null
            if (candidate == null) revertAllChanges()
            else if (candidate != input) replace(0, length, candidate)
        },
        label = "Display name",
        supportingText = {
            Text(if (overLimit) "Name limit reached. Try a shorter name." else "Shown to people you invite or message")
        },
        enabled = enabled,
        singleLine = true,
        onNext = onNext,
    )
}

/** Call inside AnimatedVisibility so the last visible frame is released on disposal. */
@Composable
internal fun <T> rememberExitFrame(visible: Boolean, value: T): T {
    var last by remember { mutableStateOf(value) }
    if (visible) SideEffect { last = value }
    return if (visible) value else last
}

@Composable
internal fun InlineFeedback(message: String?, isError: Boolean = false, loading: Boolean = false, centered: Boolean = false) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    HaydnReveal(message != null) {
        val current = rememberExitFrame(message != null, Triple(message.orEmpty(), isError, loading))
        // The result often opens below the visible part of a sheet.
        val view = remember { BringIntoViewRequester() }
        LaunchedEffect(message) {
            if (message == null) return@LaunchedEffect
            delay(300) // Once it has its full height.
            view.bringIntoView()
        }
        AnimatedContent(
            targetState = current,
            transitionSpec = { motion.haydnFadeScale() },
            modifier = Modifier.bringIntoViewRequester(view).semantics { liveRegion = LiveRegionMode.Polite },
            label = "Inline feedback",
        ) { (text, error, progress) ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (progress) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(
                    text, style = MaterialTheme.typography.bodyMedium,
                    color = if (error) colors.error else colors.onSurfaceVariant,
                    textAlign = if (centered) TextAlign.Center else null,
                )
            }
        }
    }
}
