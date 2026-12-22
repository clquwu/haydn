package chat.haydn.ui

import chat.haydn.ui.haydn.claimsReplyDrag
import chat.haydn.ui.haydn.reactionSummary
import chat.haydn.ui.haydn.replyDistance
import org.junit.Assert.*
import org.junit.Test

class MessageGesturesTest {
    @Test fun spacesLeavesRightSwipesToPagerAndBothLeaveVerticalScrollingAlone() {
        assertFalse(claimsReplyDrag(70f, 1f, left = true))
        assertTrue(claimsReplyDrag(-70f, 1f, left = true))
        assertFalse(claimsReplyDrag(-70f, 1f, left = false))
        assertTrue(claimsReplyDrag(70f, 1f, left = false))
        for (left in listOf(true, false)) {
            for (dx in listOf(10f, -10f)) {
                assertFalse(claimsReplyDrag(dx, 10f, left))
                assertFalse(claimsReplyDrag(dx, -40f, left))
            }
        }
    }

    @Test fun distanceHasResistanceOnlyBeyondThresholdAndStopsAtLimit() {
        fun offset(dx: Float) = replyDistance(dx, 56f, 72f)
        assertEquals(0f, offset(-1f))
        assertEquals(55f, offset(55f))
        assertEquals(56f, offset(56f))
        assertEquals(58f, offset(62f))
        assertEquals(72f, offset(500f))
    }

    @Test fun pillCountsAllReactionsEvenWhenOnlyThreeDistinctEmojiFit() {
        assertEquals("👍", reactionSummary(listOf("👍" to 1)))
        assertEquals("❤️ 2", reactionSummary(listOf("❤️" to 2)))
        assertEquals("👍😂 3", reactionSummary(listOf("👍" to 2, "😂" to 1)))
        assertEquals("👍😂😢 6", reactionSummary(listOf("👍" to 2, "😂" to 1, "😢" to 2, "🙏" to 1)))
    }
}
