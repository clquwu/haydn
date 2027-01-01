package chat.haydn.ui

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import chat.haydn.ui.variants.codex.messengerTypography
import org.junit.Assert.assertEquals
import org.junit.Test

class TypographyTest {
    @Test
    fun allMessengerStylesUseContentTextDirection() {
        val type = messengerTypography(FontFamily.Default)
        val styles = listOf(
            type.displayLarge, type.displayMedium, type.displaySmall,
            type.headlineLarge, type.headlineMedium, type.headlineSmall,
            type.titleLarge, type.titleMedium, type.titleSmall,
            type.bodyLarge, type.bodyMedium, type.bodySmall,
            type.labelLarge, type.labelMedium, type.labelSmall,
        )
        assertEquals(15, styles.size)
        styles.forEach { assertEquals(TextDirection.Content, it.textDirection) }
    }
}
