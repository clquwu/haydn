package chat.haydn.ui.variants.codex

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal fun wordNumber(index: Int) = (index + 1).toString().padStart(2, '0')

@Composable
internal fun RecoveryNote() {
    val colors = MaterialTheme.colorScheme
    Text(
        "Keep these words secret. Anyone with them can restore your account. They won’t bring back old messages.",
        modifier = Modifier.fillMaxWidth()
            .background(colors.secondaryContainer, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = colors.onSecondaryContainer,
    )
}
