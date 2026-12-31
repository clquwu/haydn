package chat.haydn.ui.haydn

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
internal fun Modifier.messageActions(
    label: String,
    open: (() -> Unit)?,
    reply: (() -> Unit)?,
    /** What a short tap does, and how a screen reader says it. */
    tapLabel: String? = null,
    tap: () -> Unit = {},
    links: List<CustomAccessibilityAction> = emptyList(),
): Modifier {
    val haptics = LocalHapticFeedback.current
    val clickable = if (open == null) this else combinedClickable(
        onClickLabel = tapLabel,
        onClick = tap,
        onLongClickLabel = label,
        hapticFeedbackEnabled = false,
        onLongClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            open()
        },
    )
    return clickable.semantics {
        customActions = buildList {
            if (open != null) add(CustomAccessibilityAction(label) { open(); true })
            if (reply != null) add(CustomAccessibilityAction("Reply to message") { reply(); true })
            addAll(links)
        }
    }
}

/** A tap on one part of a message, which still can be held or swiped as a whole. Not if a button in it took the tap. */
@Composable
internal fun Modifier.shortTap(tap: (() -> Unit)?): Modifier {
    val now by rememberUpdatedState(tap)
    return if (tap == null) this else pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            if (up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) now?.invoke()
        }
    }
}

/** What a double tap of a screen reader on the whole message does. */
internal fun Modifier.spokenTap(label: String, tap: (() -> Unit)?): Modifier =
    if (tap == null) this else semantics { onClick(label) { tap(); true } }

internal fun claimsReplyDrag(dx: Float, dy: Float, left: Boolean): Boolean =
    (if (left) -dx else dx) > abs(dy)

internal fun replyDistance(distance: Float, threshold: Float, limit: Float): Float =
    if (distance <= threshold) distance.coerceAtLeast(0f)
    else (threshold + (distance - threshold) / 3f).coerceAtMost(limit)

/** Directions are physical. A rightward drag in Spaces always belongs to the channel pager. */
@Composable
internal fun SwipeReplyRow(
    messageId: String,
    onReply: (() -> Unit)?,
    left: Boolean = false,
    alignment: Alignment.Horizontal = Alignment.Start,
    rowModifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val reply by rememberUpdatedState(onReply)
    val haptics = LocalHapticFeedback.current
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val direction = if (left) -1f else 1f
    var drag by remember(messageId) { mutableFloatStateOf(0f) }
    val offset by animateFloatAsState(
        drag, if (drag == 0f) spring(dampingRatio = 1f) else snap(), label = "Swipe to reply",
    )
    val gesture = if (onReply == null) Modifier else Modifier.pointerInput(messageId, left, threshold) {
        val limit = 72.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var claimed = false
            var ticked = false
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (!change.pressed) {
                        if (claimed && ticked && direction * delta.x >= threshold) reply?.invoke()
                        break
                    }
                    if (!claimed) {
                        if (delta.getDistance() < viewConfiguration.touchSlop) continue
                        if (!claimsReplyDrag(delta.x, delta.y, left)) break
                        claimed = true
                    }
                    drag = replyDistance(direction * delta.x, threshold, limit)
                    // Track reversals to disarm the reply without consuming the other direction.
                    val step = change.position - change.previousPosition
                    if (claimsReplyDrag(step.x, step.y, left)) {
                        change.consume()
                    } else {
                        // A parent that starts scrolling or paging cancels this reply.
                        awaitPointerEvent(PointerEventPass.Final)
                        if (change.isConsumed) break
                    }
                    if (!ticked && drag >= threshold) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        ticked = true
                    }
                }
            } finally {
                drag = 0f
            }
        }
    }
    Column(Modifier.fillMaxWidth().then(gesture), horizontalAlignment = alignment) {
        Row(
            rowModifier, horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            val motion = Modifier.graphicsLayer { translationX = direction * offset }
            if (leading != null) {
                // Keep the avatar clear of the reveal gap in either layout direction.
                val movesWithBubble = (LocalLayoutDirection.current == LayoutDirection.Rtl) != left
                Box(if (movesWithBubble) motion else Modifier) { leading() }
            }
            if (onReply == null) {
                content()
            } else {
                Box {
                    Box(motion) { content() }
                    // Measure only the bubble. Center the badge in the space opened by the drag.
                    Box(Modifier.matchParentSize()) {
                        val colors = MaterialTheme.colorScheme
                        Box(
                            Modifier.align(if (left) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft)
                                .size(40.dp).graphicsLayer {
                                    val progress = (offset / threshold).coerceIn(0f, 1f)
                                    translationX = direction * (offset - size.width) / 2f
                                    alpha = progress
                                    scaleX = progress
                                    scaleY = progress
                                }.background(colors.surfaceContainerHigh, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Reply, null, tint = colors.primary)
                        }
                    }
                }
            }
        }
    }
}
