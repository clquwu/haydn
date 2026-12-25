package chat.haydn.ui.haydn

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.haydn.ui.R

/** The H of the logo, for places that give an icon their own color. */
val haydnMark: ImageVector
    @Composable get() = ImageVector.vectorResource(R.drawable.haydn_mark)

/** The logo as a tile in the colors of the theme. The words beside it say what the screen is for. */
@Composable
fun HaydnLogo(size: Dp = 80.dp) {
    Surface(Modifier.size(size), shape = RoundedCornerShape(size * 0.3f), color = MaterialTheme.colorScheme.primaryContainer) {
        Icon(haydnMark, contentDescription = null, Modifier.padding(size * 0.15f))
    }
}
