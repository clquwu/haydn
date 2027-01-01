package chat.haydn.shared

import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClockCheckTest {
    private val min = 60_000L

    @Test
    fun checks_clock_difference_ahead_and_behind() {
        val check = ClockCheck()
        // 3:59 off is fine (behind and ahead)
        assertFalse(check.heard("a", saysMs = 10 * min + 3 * min + 59_000L, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertFalse(check.heard("a", saysMs = 10 * min - (3 * min + 59_000L), sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        // 4:10 off is wrong (ahead and behind)
        assertTrue(check.heard("a", saysMs = 10 * min + 4 * min + 10_000L, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertTrue(check.heard("a", saysMs = 10 * min - (4 * min + 10_000L), sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
    }

    @Test
    fun slow_answer_and_missing_header_do_not_flag_clock() {
        val check = ClockCheck()
        // Sent at 0, arrived at 6 min, Date at 3 min -> fine.
        assertFalse(check.heard("a", saysMs = 3 * min, sentAtMs = 0, arrivedAtMs = 6 * min, steadyMs = 0))
        // No header changes nothing.
        assertFalse(check.heard("a", saysMs = 0, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertTrue(check.heard("a", saysMs = 20 * min, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertTrue(check.heard("a", saysMs = 0, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
    }

    @Test
    fun requires_all_servers_to_agree_and_expires_old_entries() {
        val check = ClockCheck()
        assertTrue(check.heard("a", saysMs = 20 * min, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertFalse(check.heard("b", saysMs = 10 * min, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertTrue(check.heard("b", saysMs = 20 * min, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = min))
        // One good answer clears it.
        assertFalse(check.heard("a", saysMs = 10 * min, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 2 * min))

        // An entry older than 10 minutes no longer counts.
        val aging = ClockCheck()
        assertTrue(aging.heard("a", saysMs = 20 * min, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 0))
        assertFalse(aging.heard("b", saysMs = 0, sentAtMs = 10 * min, arrivedAtMs = 10 * min, steadyMs = 10 * min + 1))
    }

    @Test
    fun certificate_validity_errors() {
        val notYet = ClockCheck()
        assertTrue(notYet.failed("a", RuntimeException(CertificateNotYetValidException()), steadyMs = 0))

        val expired = ClockCheck()
        assertFalse(expired.failed("a", CertificateExpiredException(), steadyMs = 0))
        assertTrue(expired.failed("b", CertificateExpiredException(), steadyMs = 0))
    }
}
