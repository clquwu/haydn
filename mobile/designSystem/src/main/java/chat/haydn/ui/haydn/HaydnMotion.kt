@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.haydn

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment

/** Keep inline controls anchored to the content above them as they open and close. */
@Composable
fun HaydnReveal(visible: Boolean, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(motion.fastSpatialSpec(), expandFrom = Alignment.Top) +
            fadeIn(motion.defaultEffectsSpec()),
        exit = shrinkVertically(motion.fastSpatialSpec(), shrinkTowards = Alignment.Top) +
            fadeOut(motion.fastEffectsSpec()),
    ) { content() }
}

fun MotionScheme.haydnHorizontalSlide(direction: Int): ContentTransform =
    (slideInHorizontally(fastSpatialSpec()) { direction * it / 6 } + fadeIn(defaultEffectsSpec())) togetherWith
        (slideOutHorizontally(fastSpatialSpec()) { -direction * it / 6 } + fadeOut(fastEffectsSpec()))

fun MotionScheme.haydnFadeScale(): ContentTransform =
    (fadeIn(defaultEffectsSpec()) + scaleIn(fastSpatialSpec(), initialScale = 0.96f)) togetherWith
        (fadeOut(fastEffectsSpec()) + scaleOut(fastSpatialSpec(), targetScale = 0.96f))
