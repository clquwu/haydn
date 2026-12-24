@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.haydn

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.variants.codex.LocalShowcase
import chat.haydn.ui.variants.codex.Mono
import chat.haydn.ui.variants.codex.PixelFrame
import chat.haydn.ui.variants.codex.wordNumber

/**
 * Locked Haydn Recovery Screen:
 * - Lumen's 3x8 tap-to-reveal grid + Phone Dynamic Color
 * - Codex plan progressive wording: separates account recovery from opt-in message history archive
 */
@Composable
fun HaydnRecoveryScreen(
    fixture: HaydnFixture = FixtureState.sample(privacyClaims = true),
    modifier: Modifier = Modifier,
    darkTheme: Boolean = isSystemInDarkTheme(),
    colorSchemeOverride: ColorScheme? = null,
    initialRevealedCount: Int = 9,
    /** With a message backup. */
    opensMessages: Boolean = false,
    onLater: (() -> Unit)? = null,
    onConfirmed: (() -> Unit)? = null,
    onExportEncryptedBackup: (() -> Unit)? = null,
) {
    HaydnTheme(darkTheme = darkTheme, colorSchemeOverride = colorSchemeOverride) {
        PixelFrame(modifier.fillMaxSize()) {
            val colors = MaterialTheme.colorScheme
            val type = MaterialTheme.typography
            val actions = LocalShowcase.current
            val words = fixture.recoveryWords
            val hasValidWords = words.size == 24 && words.all { it.isNotBlank() && it != "Saved" }
            var visible by remember(words, initialRevealedCount) {
                mutableStateOf(words.indices.take(initialRevealedCount).toSet())
            }
            var confirmed by remember(words) { mutableStateOf(false) }
            val allVisible = words.isNotEmpty() && visible.size == words.size

            // Audit R4-L03: clear revealed recovery word positions immediately when app backgrounds!
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, words) {
                val obs = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) {
                        visible = emptySet()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(obs)
                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
            }

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Keep your account", style = type.headlineLarge)
                Text(
                    "Tap each word to show or hide it. Write all 24 words on paper in order.",
                    style = type.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${visible.size} of ${words.size} visible",
                        Modifier.weight(1f),
                        color = colors.primary,
                        style = type.labelLarge,
                    )
                    TextButton(onClick = { visible = if (allVisible) emptySet() else words.indices.toSet() }) {
                        Icon(
                            if (allVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            null,
                            Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (allVisible) "Hide all" else "Reveal all")
                    }
                }
                words.chunked(3).forEachIndexed { row, group ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        group.forEachIndexed { column, word ->
                            val index = row * 3 + column
                            val shown = index in visible
                            RecoveryTile(index, word, shown, Modifier.weight(1f)) {
                                visible = if (shown) visible - index else visible + index
                            }
                        }
                    }
                }
                Text(
                    if (opensMessages) "Keep these words secret. Whoever has them can open your account and read your backed-up messages."
                    else "Keep these words secret. They restore your account, not old messages.",
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.secondaryContainer, RoundedCornerShape(16.dp))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    style = type.bodyMedium,
                    color = colors.onSecondaryContainer,
                )
                if (onExportEncryptedBackup != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = colors.surfaceContainerHigh,
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.FileUpload, null, tint = colors.primary)
                                Text(
                                    if (fixture.privacyClaims) "Or save an encrypted backup file" else "Or save a backup file",
                                    Modifier.weight(1f).semantics { heading() },
                                    style = type.titleMedium,
                                )
                            }
                            Text(
                                if (fixture.privacyClaims) {
                                    "Save a password-protected .haydn-backup file encrypted on this phone. Your password never leaves this device."
                                } else "Save your account as a .haydn-backup file.",
                                style = type.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                            FilledTonalButton(
                                onClick = onExportEncryptedBackup,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text(if (fixture.privacyClaims) "Export encrypted backup" else "Export backup")
                            }
                        }
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = confirmed,
                            enabled = hasValidWords,
                            role = Role.Checkbox,
                            onValueChange = { confirmed = it },
                        )
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = confirmed, onCheckedChange = null, enabled = hasValidWords)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        when {
                            hasValidWords -> "I wrote down all 24 words"
                            fixture.wordsSaved -> "You saved your recovery words. This phone no longer shows them."
                            else -> "Can’t show your recovery words. Unlock your phone and open this screen again."
                        },
                        style = type.bodyMedium,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(
                        onClick = { (onLater ?: actions?.inbox)?.invoke() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Later")
                    }
                    Button(
                        onClick = { (onConfirmed ?: actions?.inbox)?.invoke() },
                        enabled = confirmed && hasValidWords,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            disabledContainerColor = colors.surfaceContainerHigh,
                            disabledContentColor = colors.onSurfaceVariant,
                        ),
                    ) {
                        Text("Continue")
                    }
                }
            }
        }
    }
}

@Composable
private fun RecoveryTile(index: Int, word: String, shown: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val fill by animateColorAsState(
        if (shown) colors.primaryContainer else colors.surfaceContainer,
        motion.fastEffectsSpec(),
    )
    val ink = if (shown) colors.onPrimaryContainer else colors.onSurfaceVariant
    val largeText = LocalDensity.current.fontScale > 1.25f
    Surface(
        onClick = onToggle,
        modifier = modifier.heightIn(min = 56.dp),
        shape = RoundedCornerShape(16.dp),
        color = fill,
    ) {
        FlowRow(
            Modifier.padding(horizontal = if (largeText) 4.dp else 8.dp, vertical = 6.dp).clearAndSetSemantics {
                contentDescription = if (shown) "Word ${index + 1}, $word. Tap to hide"
                else "Word ${index + 1}, hidden. Tap to reveal"
            },
            maxItemsInEachRow = if (largeText) 1 else 2,
            verticalArrangement = Arrangement.Center,
            itemVerticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(wordNumber(index), style = MaterialTheme.typography.labelMedium, fontFamily = Mono, color = ink)
            // Only animate the reveal flag. Never retain a word in the transition state.
            AnimatedContent(
                targetState = shown,
                transitionSpec = { motion.haydnFadeScale() },
                label = "Reveal recovery word",
            ) { revealed ->
                if (revealed) {
                    Text(
                        word,
                        style = if (largeText) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleSmall,
                        color = colors.onPrimaryContainer,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("•••", style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant)
                        if (!largeText) Icon(Icons.Rounded.VisibilityOff, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
