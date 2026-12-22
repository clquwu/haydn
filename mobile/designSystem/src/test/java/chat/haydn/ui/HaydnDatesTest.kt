package chat.haydn.ui

import chat.haydn.ui.haydn.dayLabel
import chat.haydn.ui.haydn.dayOf
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class HaydnDatesTest {
    @Test
    fun daysAreNamedFromThePhonesOwnClock() {
        val today = LocalDate.of(2026, 1, 1)
        assertEquals("Today", dayLabel(today, today))
        assertEquals("Yesterday", dayLabel(LocalDate.of(2025, 12, 31), today))
        assertEquals("Tue 30 Dec 2025", dayLabel(LocalDate.of(2025, 12, 30), today))
        assertEquals("Sun 1 Mar", dayLabel(LocalDate.of(2026, 3, 1), LocalDate.of(2026, 4, 1)))
        // 23:30 UTC on 31 December is already the next day in Paris.
        val late = 1_767_223_800_000L
        assertEquals(LocalDate.of(2025, 12, 31), dayOf(late, ZoneId.of("UTC")))
        assertEquals(today, dayOf(late, ZoneId.of("Europe/Paris")))
    }
}
