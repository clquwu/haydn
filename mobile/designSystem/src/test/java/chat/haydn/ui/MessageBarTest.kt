package chat.haydn.ui

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import chat.haydn.ui.haydn.messageBarPosition
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageBarTest {
    private val window = IntSize(400, 800)
    private val bar = IntSize(300, 50)
    private fun at(anchor: IntRect, right: Boolean) = messageBarPosition(anchor, window, bar, right, top = 90, gap = 6)

    @Test
    fun barSitsOnTheMessageAndStaysOnScreen() {
        assertEquals(IntOffset(50, 344), at(IntRect(50, 400, 200, 450), right = false))
        assertEquals(IntOffset(94, 344), at(IntRect(300, 400, 394, 450), right = true))
        // Too close to the title: below the bubble instead.
        assertEquals(IntOffset(50, 156), at(IntRect(50, 100, 200, 150), right = false))
        // A picture taller than the screen: still visible.
        assertEquals(IntOffset(50, 744), at(IntRect(50, 0, 200, 900), right = false))
        // Never past either edge.
        assertEquals(94, at(IntRect(250, 400, 390, 450), right = false).x)
    }
}
