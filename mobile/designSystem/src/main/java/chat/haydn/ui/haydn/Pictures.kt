package chat.haydn.ui.haydn

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap

/** The picture of an account, or null if it has none or it isn't loaded yet. */
val LocalPictures = staticCompositionLocalOf<@Composable (account: String) -> ImageBitmap?> { { null } }
