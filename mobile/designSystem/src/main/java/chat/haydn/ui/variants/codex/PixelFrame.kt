package chat.haydn.ui.variants.codex

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.SignalCellular4Bar
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

/** Present only inside the live app, where Android already draws both system bars. */
class ShowcaseActions(
    val inbox: () -> Unit,
    val thread: () -> Unit,
    val devices: () -> Unit,
)

val LocalShowcase = staticCompositionLocalOf<ShowcaseActions?> { null }

/** Paparazzi supplies its own device chrome. Live hosts opt into Android system insets. */
val LocalSimulatedDeviceFrame = staticCompositionLocalOf { true }

internal val Emerald = Color(0xFF88DDB6)
internal val Sage = Color(0xFFB8D5AD)
internal val Warning = Color(0xFFFFCF88)
internal val WarningSurface = Color(0xFF392B1D)

@Composable
internal fun PixelFrame(
    modifier: Modifier,
    includeIme: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val simulated = LocalSimulatedDeviceFrame.current
    val insets = if (includeIme) WindowInsets.safeDrawing else WindowInsets.systemBars.union(WindowInsets.displayCutout)
    Surface(modifier, color = MaterialTheme.colorScheme.surface) {
        Column(
            if (simulated) Modifier.fillMaxSize()
            else Modifier.fillMaxSize().windowInsetsPadding(insets),
        ) {
            if (simulated) {
                Row(
                    Modifier.fillMaxWidth().height(36.dp).padding(horizontal = 24.dp)
                        .clearAndSetSemantics {},
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("14:32", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.weight(1f))
                    Icon(Icons.Rounded.Wifi, null, Modifier.size(16.dp))
                    Icon(Icons.Rounded.SignalCellular4Bar, null, Modifier.size(16.dp))
                    Icon(Icons.Rounded.BatteryFull, null, Modifier.size(20.dp))
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f), content = content)
            if (simulated) {
                Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
                    Spacer(
                        Modifier.size(108.dp, 4.dp)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
                    )
                }
            }
        }
    }
}
