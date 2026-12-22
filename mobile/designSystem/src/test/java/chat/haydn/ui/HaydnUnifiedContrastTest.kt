package chat.haydn.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import chat.haydn.ui.haydn.DarkHaydnSemantics
import chat.haydn.ui.haydn.HaydnFallbackDarkColorScheme
import chat.haydn.ui.haydn.HaydnFallbackLightColorScheme
import chat.haydn.ui.haydn.HaydnWallpaperWarmPreviewScheme
import chat.haydn.ui.haydn.LightHaydnSemantics
import chat.haydn.ui.haydn.outgoingQuoteColor
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class HaydnUnifiedContrastTest {
    @Test
    fun fallbackDarkMeetsWcagAa() = assertScheme("FallbackDark", HaydnFallbackDarkColorScheme, DarkHaydnSemantics)

    @Test
    fun fallbackLightMeetsWcagAa() = assertScheme("FallbackLight", HaydnFallbackLightColorScheme, LightHaydnSemantics)

    @Test
    fun warmWallpaperDynamicMeetsWcagAa() =
        assertScheme("WarmWallpaper", HaydnWallpaperWarmPreviewScheme, DarkHaydnSemantics)

    private fun assertScheme(
        name: String,
        scheme: ColorScheme,
        semantics: chat.haydn.ui.haydn.HaydnSemanticColors,
    ) {
        val textPairs = listOf(
            "onSurface / surface" to (scheme.onSurface to scheme.surface),
            "onSurface / surfaceContainerLow" to (scheme.onSurface to scheme.surfaceContainerLow),
            "onSurface / surfaceContainer" to (scheme.onSurface to scheme.surfaceContainer),
            "onSurface / surfaceContainerHigh" to (scheme.onSurface to scheme.surfaceContainerHigh),
            "onSurfaceVariant / surface" to (scheme.onSurfaceVariant to scheme.surface),
            "onSurfaceVariant / surfaceContainerLow" to (scheme.onSurfaceVariant to scheme.surfaceContainerLow),
            "onSurfaceVariant / surfaceContainer" to (scheme.onSurfaceVariant to scheme.surfaceContainer),
            "onSurfaceVariant / surfaceContainerHigh" to (scheme.onSurfaceVariant to scheme.surfaceContainerHigh),
            "onSurfaceVariant / surfaceContainerHighest" to (scheme.onSurfaceVariant to scheme.surfaceContainerHighest),
            "error / surfaceContainer" to (scheme.error to scheme.surfaceContainer),
            "onErrorContainer / errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
            "primary / surfaceContainer" to (scheme.primary to scheme.surfaceContainer),
            "onPrimary / primary" to (scheme.onPrimary to scheme.primary),
            "onPrimaryContainer / primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
            "outgoing quote text" to (scheme.onPrimaryContainer to scheme.outgoingQuoteColor),
            "onSecondaryContainer / secondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
            "onTertiaryContainer / tertiaryContainer" to (scheme.onTertiaryContainer to scheme.tertiaryContainer),
            "onWarningContainer / warningContainer" to (semantics.onWarningContainer to semantics.warningContainer),
            "warning / surface" to (semantics.warning to scheme.surface),
            "warning / warningContainer" to (semantics.warning to semantics.warningContainer),
            "onVerified / verifiedBadge" to (semantics.onVerifiedBadge to semantics.verifiedBadge),
        )
        textPairs.forEach { (label, pair) ->
            val r = contrast(pair.first, pair.second)
            assertTrue("$name $label contrast ${"%.2f".format(r)} < 4.5", r >= 4.5)
        }
        val uiPairs = listOf(
            "readReceipt / surface" to (semantics.readReceipt to scheme.surface),
            "readReceipt / primaryContainer" to (semantics.readReceipt to scheme.primaryContainer),
            "readReceipt / surfaceContainer" to (semantics.readReceipt to scheme.surfaceContainer),
            "readReceipt / surfaceContainerLow" to (semantics.readReceipt to scheme.surfaceContainerLow),
            "primary / surface" to (scheme.primary to scheme.surface),
            "primary / surfaceContainerHigh" to (scheme.primary to scheme.surfaceContainerHigh),
            "primary / primaryContainer" to (scheme.primary to scheme.primaryContainer),
            "outgoing quote icon and stripe" to (scheme.primary to scheme.outgoingQuoteColor),
            "outline / surfaceContainer" to (scheme.outline to scheme.surfaceContainer),
        )
        uiPairs.forEach { (label, pair) ->
            val r = contrast(pair.first, pair.second)
            assertTrue("$name $label contrast ${"%.2f".format(r)} < 3.0", r >= 3.0)
        }
    }

    private fun contrast(fg: Color, bg: Color): Double {
        val l1 = fg.luminance().toDouble()
        val l2 = bg.luminance().toDouble()
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}
