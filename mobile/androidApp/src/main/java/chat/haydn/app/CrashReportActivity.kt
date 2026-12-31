package chat.haydn.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.haydn.shared.CrashChoice
import chat.haydn.shared.CrashReport
import chat.haydn.ui.haydn.HaydnLogo
import chat.haydn.ui.haydn.HaydnTheme
import java.text.DateFormat
import java.util.Date

/**
 * Asks whether a report may be sent: right after Haydn failed, or when it is opened the next time. It runs in a process of its own and opens nothing of the
 * account, so it also works if Haydn closes at every start.
 */
class CrashReportActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val reports = HaydnCrashes.get(this)
        val report = reports?.toAsk()
        if (report == null) return goOn()
        setContent {
            HaydnTheme {
                CrashQuestion(report) { choice ->
                    runCatching {
                        if (choice == CrashChoice.NEVER) reports.decline() else {
                            if (choice == CrashChoice.ALWAYS) reports.choice = choice
                            reports.agree()
                            CrashReportJob.schedule(this)
                        }
                    }
                    // Not if it closes at every start. Whoever opened it themselves goes on in any case.
                    if (report.crash.openFor != CrashReport.duration(0) || intent.getBooleanExtra(OPENED, false)) goOn() else finish()
                }
            }
        }
    }

    private fun goOn() {
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).putExtra(ASKED, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    companion object {
        private const val ASKED = "chat.haydn.CRASH_ASKED"
        private const val OPENED = "chat.haydn.OPENED"

        fun intent(context: Context): Intent = Intent(context, CrashReportActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        /** True if the question comes first. Only when somebody opens the app themselves, not for an invite or a call. */
        fun asksFirst(context: Context, intent: Intent): Boolean {
            if (intent.action != Intent.ACTION_MAIN || intent.data != null || intent.getBooleanExtra(ASKED, false)) return false
            if (HaydnCrashes.get(context)?.toAsk() == null) return false
            return runCatching { context.startActivity(intent(context).putExtra(OPENED, true)) }.isSuccess
        }
    }
}

/** [onAnswer] gets [CrashChoice.ASK] for sending just this one, and [CrashChoice.NEVER] for not sending it. */
@Composable
internal fun CrashQuestion(report: CrashReport, onAnswer: (CrashChoice) -> Unit) {
    var shows by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val text = remember(report) { report.readable(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(report.crash.hour * 3_600_000)) + ", to the hour") }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(Modifier.widthIn(max = 400.dp), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally,
            ) {
                HaydnLogo(64.dp)
                Text(
                    "Haydn closed unexpectedly", Modifier.padding(top = 8.dp).semantics { heading() },
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.titleLarge,
                )
                Text("Send a report to help fix it?", textAlign = TextAlign.Center)
                Text(
                    "It says where in the app it happened and your last steps, like “opened a chat”. Never messages, names, contacts or keys, or who sent it.",
                    Modifier.padding(bottom = 8.dp), MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = { onAnswer(CrashChoice.ASK) }, modifier = SheetControl) { Text("Send") }
                FilledTonalButton(onClick = { onAnswer(CrashChoice.ALWAYS) }, modifier = SheetControl) { Text("Always send") }
                TextButton(onClick = { onAnswer(CrashChoice.NEVER) }, modifier = SheetControl) { Text("Don’t send") }
                TextButton(onClick = { shows = !shows }, modifier = SheetControl) { Text(if (shows) "Hide what’s in it" else "See what’s in it") }
                if (shows) {
                    SelectionContainer { Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall) }
                    FilledTonalButton(
                        onClick = { context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Haydn", text)) },
                        modifier = SheetControl,
                    ) { Text("Copy report") }
                }
            }
        }
    }
}

private val CrashChoice.label: String get() = when (this) {
    CrashChoice.ASK -> "Ask each time"
    CrashChoice.ALWAYS -> "Always send"
    CrashChoice.NEVER -> "Never"
}

/** Not there in a build that names no server for reports. */
@Composable
internal fun CrashReportsRow() {
    val context = LocalContext.current
    val reports = remember { HaydnCrashes.get(context) } ?: return
    var choice by remember { mutableStateOf(reports.choice) }
    ExpandableRow("Crash reports", Icons.Rounded.BugReport, choice.label) {
        SheetHint(
            "If Haydn closes unexpectedly, a report helps to fix it. It says where in the app it happened and your last steps. " +
                "It never holds messages, names, contacts, addresses or keys. It goes to Haydn’s own server through a second one, which hides your IP address. We run both.",
        )
        Column(Modifier.selectableGroup()) {
            for (one in CrashChoice.entries) Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(choice == one, role = Role.RadioButton) {
                    runCatching { reports.choice = one }.onSuccess { choice = one }
                }.padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(choice == one, onClick = null)
                Text(one.label)
            }
        }
    }
    SheetDivider()
}
