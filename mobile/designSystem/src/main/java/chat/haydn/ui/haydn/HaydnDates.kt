package chat.haydn.ui.haydn

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

// The app's own text is English, so its dates are too.
private val thisYear = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
private val otherYear = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH)

fun dayOf(timestampMs: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalDate()

/** Also right when a chat stays open past midnight or the phone gets another time zone. */
@Composable
internal fun rememberToday(): LocalDate = lookEveryMinute { LocalDate.now() }

/** The phone's time zone, also after it changes. */
@Composable
fun rememberZone(): ZoneId = lookEveryMinute { ZoneId.systemDefault() }

/** The time in milliseconds, for what changes within minutes. */
@Composable
fun rememberNow(): Long = lookEveryMinute { System.currentTimeMillis() }

@Composable
private fun <T> lookEveryMinute(look: () -> T): T {
    var value by remember { mutableStateOf(look()) }
    LaunchedEffect(Unit) {
        while (true) {
            value = look()
            delay(60_000)
        }
    }
    return value
}

internal fun dayLabel(day: LocalDate, today: LocalDate): String = when {
    day == today -> "Today"
    day == today.minusDays(1) -> "Yesterday"
    day.year == today.year -> day.format(thisYear)
    else -> day.format(otherYear)
}

/** The line between two days of messages. */
@Composable
internal fun DayHeader(label: String, modifier: Modifier = Modifier) {
    Text(
        label, modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
    )
}
