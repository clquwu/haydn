package chat.haydn.ui.haydn

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.haydn.ui.R
import chat.haydn.ui.variants.codex.messengerTypography

/**
 * Neutral fallback dark scheme (Android < 12, previews, Paparazzi).
 * Uses cool graphite neutrals + neutral-slate accent, never a hardcoded green.
 * On Android 12+, [HaydnTheme] automatically resolves the user's phone wallpaper colors via
 * [dynamicDarkColorScheme] / [dynamicLightColorScheme].
 */
val HaydnFallbackDarkColorScheme = darkColorScheme(
    background = Color(0xFF121316),
    onBackground = Color(0xFFE4E5EC),
    surface = Color(0xFF121316),
    surfaceContainerLowest = Color(0xFF0C0D10),
    surfaceContainerLow = Color(0xFF1A1B1F),
    surfaceContainer = Color(0xFF1E2025),
    surfaceContainerHigh = Color(0xFF282A30),
    surfaceContainerHighest = Color(0xFF33353C),
    onSurface = Color(0xFFE4E5EC),
    onSurfaceVariant = Color(0xFFC4C6D0),
    outline = Color(0xFF8E909B),
    outlineVariant = Color(0xFF44464F),
    primary = Color(0xFFB8C7E8),
    onPrimary = Color(0xFF22304B),
    primaryContainer = Color(0xFF384663),
    onPrimaryContainer = Color(0xFFD9E3FA),
    secondary = Color(0xFFC2C6D6),
    onSecondary = Color(0xFF2B303C),
    secondaryContainer = Color(0xFF424654),
    onSecondaryContainer = Color(0xFFDFE2F2),
    tertiary = Color(0xFFDEC1D4),
    onTertiary = Color(0xFF402B3A),
    tertiaryContainer = Color(0xFF584151),
    onTertiaryContainer = Color(0xFFFBDDF0),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF732D28),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFE4E5EC),
    inverseOnSurface = Color(0xFF2F3035),
    inversePrimary = Color(0xFF505E7C),
    surfaceDim = Color(0xFF121316),
    surfaceBright = Color(0xFF38393F),
    surfaceTint = Color(0xFFB8C7E8),
)

val HaydnFallbackLightColorScheme = lightColorScheme(
    background = Color(0xFFF9F9FC),
    onBackground = Color(0xFF1A1B1F),
    surface = Color(0xFFF9F9FC),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF3F3F7),
    surfaceContainer = Color(0xFFEDEDF2),
    surfaceContainerHigh = Color(0xFFE7E8ED),
    surfaceContainerHighest = Color(0xFFE2E2E8),
    onSurface = Color(0xFF1A1B1F),
    onSurfaceVariant = Color(0xFF45464F),
    outline = Color(0xFF757780),
    outlineVariant = Color(0xFFC5C6D0),
    primary = Color(0xFF4A5D82),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD9E3FA),
    onPrimaryContainer = Color(0xFF091A36),
    secondary = Color(0xFF585E70),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCE2F7),
    onSecondaryContainer = Color(0xFF151B2A),
    tertiary = Color(0xFF725568),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFCD8EE),
    onTertiaryContainer = Color(0xFF291323),
    inverseSurface = Color(0xFF2F3035),
    inverseOnSurface = Color(0xFFF1F0F5),
    inversePrimary = Color(0xFFB8C7E8),
    surfaceDim = Color(0xFFD9DADF),
    surfaceBright = Color(0xFFF9F9FC),
    surfaceTint = Color(0xFF4A5D82),
)

/** Sample warm phone-wallpaper dynamic palette used only in previews/tests to prove adaptability. */
val HaydnWallpaperWarmPreviewScheme = darkColorScheme(
    surface = Color(0xFF151310),
    surfaceContainerLowest = Color(0xFF0F0D0B),
    surfaceContainerLow = Color(0xFF1E1B17),
    surfaceContainer = Color(0xFF231F1B),
    surfaceContainerHigh = Color(0xFF2E2924),
    surfaceContainerHighest = Color(0xFF39342E),
    onSurface = Color(0xFFEBE2D8),
    onSurfaceVariant = Color(0xFFD1C4B8),
    outline = Color(0xFF9A8E82),
    outlineVariant = Color(0xFF4F463D),
    primary = Color(0xFFEBC190),
    onPrimary = Color(0xFF452B08),
    primaryContainer = Color(0xFF5F411C),
    onPrimaryContainer = Color(0xFFFFDDB7),
    secondary = Color(0xFFD7C4B0),
    onSecondary = Color(0xFF3A2F22),
    secondaryContainer = Color(0xFF524537),
    onSecondaryContainer = Color(0xFFF4E0CB),
    tertiary = Color(0xFFB7CEA2),
    onTertiary = Color(0xFF243517),
    tertiaryContainer = Color(0xFF3A4C2B),
    onTertiaryContainer = Color(0xFFD3EABD),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF732D28),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFEBE2D8),
    inverseOnSurface = Color(0xFF332F2B),
    inversePrimary = Color(0xFF795830),
    surfaceDim = Color(0xFF151310),
    surfaceBright = Color(0xFF3C3732),
    surfaceTint = Color(0xFFEBC190),
)

@Immutable
data class HaydnSemanticColors(
    val readReceipt: Color,
    val verifiedBadge: Color,
    val onVerifiedBadge: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
)

val DarkHaydnSemantics = HaydnSemanticColors(
    readReceipt = Color(0xFF53BDEB),
    verifiedBadge = Color(0xFF9CD6B5),
    onVerifiedBadge = Color(0xFF0C301E),
    warning = Color(0xFFFFCF88),
    warningContainer = Color(0xFF392B1D),
    onWarningContainer = Color(0xFFFFE0B2),
)

val LightHaydnSemantics = HaydnSemanticColors(
    readReceipt = Color(0xFF1565C0),
    verifiedBadge = Color(0xFF1E6E47),
    onVerifiedBadge = Color(0xFFFFFFFF),
    warning = Color(0xFF7A4B00),
    warningContainer = Color(0xFFFFECCE),
    onWarningContainer = Color(0xFF3E2400),
)

val LocalHaydnSemantics = staticCompositionLocalOf { DarkHaydnSemantics }

private val haydnTypography = messengerTypography(
    FontFamily(
        Font(R.font.dm_sans_regular, FontWeight.Normal),
        Font(R.font.dm_sans_medium, FontWeight.Medium),
        Font(R.font.dm_sans_semibold, FontWeight.SemiBold),
        Font(R.font.dm_sans_bold, FontWeight.Bold),
    ),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HaydnTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    colorSchemeOverride: ColorScheme? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = colorSchemeOverride ?: when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> HaydnFallbackDarkColorScheme
        else -> HaydnFallbackLightColorScheme
    }
    val semantics = if (darkTheme) DarkHaydnSemantics else LightHaydnSemantics

    CompositionLocalProvider(LocalHaydnSemantics provides semantics) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            typography = haydnTypography,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(4.dp),
                small = RoundedCornerShape(12.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(24.dp),
                extraLarge = RoundedCornerShape(28.dp),
            ),
            motionScheme = MotionScheme.expressive(),
            content = { InterceptPlatformTextInput(NoLearning, content) },
        )
    }
}
