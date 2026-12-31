package chat.haydn.shared

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpaceDeskTest {
    @Test fun `somebody in timeout hears for how long`() {
        fun after(ms: Long) = timeoutText(ms).substringAfter("again in ")
        assertEquals("1 minute.", after(1))
        assertEquals("5 minutes.", after(300_000))
        assertEquals("119 minutes.", after(119 * 60_000L))
        assertEquals("2 hours.", after(120 * 60_000L))
        assertEquals("24 hours.", after(24 * 3_600_000L))
        assertEquals("7 days.", after(7 * 24 * 3_600_000L))
        for ((ms, text) in listOf(3_600_000L to "60 minutes.", 86_400_000L to "24 hours.", 604_800_000L to "7 days.")) assertEquals(text, after(ms + 4_000), "the hub's clock is ahead")
        assertEquals("1 minute.", after(3_000))
        assertEquals(HaydnErrorCopy.TIMEOUT, timeoutText(0), "it ended meanwhile, or nobody knows")
    }

    @Test fun `a refused change says why`() = runTest {
        val refused = assertFailsWith<NotDoneException> { sayingTimeout { throw SpaceHttpStatusException(423, "") } }
        assertEquals(HaydnErrorCopy.TIMEOUT, refused.userMessage)
        assertEquals(403, assertFailsWith<SpaceHttpStatusException> { sayingTimeout { throw SpaceHttpStatusException(403, "") } }.statusCode)
    }

    @Test fun `what a hub sends is read`() {
        val desk = Json { ignoreUnknownKeys = true }.decodeFromString<SpaceDesk>(
            """{"timeouts":{"b":5},"log":[{"at_ms":1,"by":"a","what":"new","more":1}],"reports":[{"id":"r","at_ms":1,"channel_id":"c","event_id":"e",
            "from":"a","author":"b","reason":"x","body":"y","deleted":false}],"invites":[{"code":"ab","by":"a","ends_ms":9}],"names":{}}""",
        )
        assertEquals(5, desk.timeouts["b"])
        assertTrue(desk.invites.single().left == null && desk.reports.single().body == "y")
    }
}
