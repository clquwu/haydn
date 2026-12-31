package chat.haydn.shared

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlowStillTest {
    private fun ask(longestMs: Long = 5_000, work: ((Int) -> Unit) -> String?): String? =
        withoutWaitingLong(longestMs, work) { seconds, picture, isLate -> "$seconds $picture $isLate" }

    @Test fun aQuickPictureIsUsed() = assertEquals("7 picture false", ask { know -> know(7); "picture" })

    @Test fun aSlowPictureIsLeftOutAndCleansUpLater() {
        val goOn = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val from = System.nanoTime()
        assertEquals("7 null true", ask(100) { know -> know(7); try { goOn.await(); "picture" } finally { cleaned.countDown() } })
        assertTrue(System.nanoTime() - from < 4_000_000_000)
        assertEquals(1, cleaned.count)
        goOn.countDown()
        assertTrue(cleaned.await(5, TimeUnit.SECONDS))
    }

    @Test fun aVideoWithoutAPictureIsNotCalledSlow() = assertEquals("7 null false", ask { know -> know(7); null })

    @Test fun whatCannotBeReadIsNull() = assertNull(ask { error("no video") })

    @Test fun aFailureAfterTheLengthKeepsTheLength() = assertEquals("7 null false", ask { know -> know(7); error("no picture") })

    @Test fun aProblemWithWhatWasFoundIsNull() = assertNull(withoutWaitingLong(5_000, { know: (Int) -> Unit -> know(7); "picture" }) { _, _, _ -> error("too large") })
}
