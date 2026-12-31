package chat.haydn.shared

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.annotation.TargetApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random

enum class CrashChoice { ASK, ALWAYS, NEVER }

/**
 * Writes down that Haydn closed unexpectedly, and sends it if the person agrees.
 *
 * This works while nothing else does. So it never opens the encrypted state, and its files are small and plain, in a folder that
 * backups leave out. The question and the sending run in a process of their own.
 */
class CrashReports(context: Context, private val version: String, private val build: Int) {
    private val app = context.applicationContext
    private val folder = File(app.noBackupFilesDir, "haydn-crash")
    private val waiting = File(folder, "waiting")
    private val agreed = File(folder, "agreed")
    private val frozen = File(folder, "frozen")
    // Two processes work here. Each of these is only written by one: the app itself, and the one that asks and sends.
    private val noted = File(folder, "noted")
    private val answered = File(folder, "answered")
    private val proxy = File(folder, "proxy")
    private val choices = File(folder, "choice")
    /** Room to write a report when there is none left. */
    @Volatile private var spare: ByteArray? = ByteArray(256 * 1024)

    /** What has to outlast the report itself. */
    @Serializable
    private data class Noted(
        val version: String = "",
        /** Until when Android's own notes were read. */
        val readUntilMs: Long = 0,
        val title: String = "", val times: Int = 0, val lastMs: Long = 0,
        /** The start of the run that it ended. */
        val runMs: Long = 0,
    )

    @Serializable
    private data class Answered(
        /** Not asked about again, because the answer was no. */
        val declined: String = "",
        val sentOnDay: Long = 0, val sent: Int = 0,
    )

    private fun notes(): Noted = runCatching { json.decodeFromString<Noted>(noted.readText()) }.getOrDefault(Noted())
    private fun note(notes: Noted) = write(noted, json.encodeToString(notes))
    private fun answers(): Answered = runCatching { json.decodeFromString<Answered>(answered.readText()) }.getOrDefault(Answered())

    private fun write(file: File, text: String) {
        folder.mkdirs()
        val new = File(folder, "${file.name}.${android.os.Process.myPid()}")
        new.outputStream().use { it.write(text.encodeToByteArray()); it.fd.sync() }
        if (!new.renameTo(file)) throw IOException("Can't replace ${file.name}")
    }

    var choice: CrashChoice
        get() = runCatching { CrashChoice.valueOf(choices.readText()) }.getOrDefault(CrashChoice.ASK)
        set(value) {
            val before = choice
            write(choices, value.name)
            if (value == CrashChoice.NEVER) forget()
            // Nothing was noted until now, so it begins here and not only when the app is opened the next time.
            else if (before == CrashChoice.NEVER) whenItFails?.let { start(it); CrashTrail.step(CrashStep.FRONT) }
        }

    /** Only in the app's own process. */
    @Volatile private var whenItFails: (() -> Boolean)? = null
    private var watches = false

    /** Reports go the same way as everything else. */
    fun useProxy(address: String) {
        if (address == runCatching { proxy.readText() }.getOrDefault("")) return
        write(proxy, address)
    }

    /** Call this first in the app's own process, before anything that can fail. [failed] is called when it did, and returns true if the person was told. */
    @Synchronized
    fun start(failed: () -> Boolean) {
        whenItFails = failed
        try {
            if (choice == CrashChoice.NEVER) return
            folder.mkdirs()
            val nowMs = System.currentTimeMillis()
            val notes = notes()
            val from = notes.version.takeIf { it.isNotEmpty() && it != version }
            val before = CrashTrail.start(File(folder, "trail"), build, version, from, nowMs, nowMs - SystemClock.elapsedRealtime())
            note(notes.copy(version = version, readUntilMs = nowMs))
            waiting.takeIf { it.lastModified() < nowMs - KEPT_MS }?.delete()
            if (before != null) lookBack(before, notes.readUntilMs)
            frozen.delete()
            if (watches) return
            watches = true
            watchForErrors(failed)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) watchForFreezes()
        } catch (_: Exception) {
            // Without crash reports then.
        }
    }

    private fun watchForErrors(failed: () -> Boolean) {
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            spare = null
            var asked = false
            try {
                val (what, places) = CrashReport.placesOf(error)
                val kind = if (generateSequence(error) { it.cause }.take(20).any { it is OutOfMemoryError }) CrashKind.MEMORY else CrashKind.CODE
                CrashTrail.now()?.let { keep(it, kind, what, places, if (thread === Looper.getMainLooper().thread) "main" else "background") }
                asked = failed()
            } catch (_: Throwable) {
                // Then the next start only knows that it closed.
            }
            if (!asked) usual?.uncaughtException(thread, error)
            // Android would show a message of its own as well. It wrote the error into its log before this began, so nothing
            // is written here: the text of an error can have a name or an address in it.
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    /** Android tells since version 11 why an app closed. Before, an app only knows that it was open and then gone. */
    private fun lookBack(run: PastRun, readUntilMs: Long) {
        // Also if nobody wanted to send it, or if it is on its way already.
        val written = notes().runMs == run.startedAtMs
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val manager = app.getSystemService(ActivityManager::class.java) ?: return
            val ends = manager.getHistoricalProcessExitReasons(app.packageName, 0, 20)
                .filter { it.processName == app.packageName && it.timestamp > maxOf(readUntilMs, run.startedAtMs) }
            ends.firstOrNull { it.reason in FAILURES || it.reason == ApplicationExitInfo.REASON_SIGNALED && it.status in CRASH_SIGNALS }?.let { found(run, it, written) }
        } else {
            val sameBoot = kotlin.math.abs(run.bootedAtMs - (System.currentTimeMillis() - SystemClock.elapsedRealtime())) < 60_000
            if (written || run.build != build) return
            if (frozen.exists()) decoded(frozen)?.let { keep(it, run) }
            else if (run.inFront && sameBoot) keep(run, CrashKind.CLOSED, "unknown", emptyList(), "unknown")
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun found(run: PastRun, end: ApplicationExitInfo, written: Boolean) {
        when (end.reason) {
            ApplicationExitInfo.REASON_CRASH -> if (!written) keep(run, CrashKind.CLOSED, "an error that could not be written down", emptyList(), "unknown", end.timestamp)
            // On a slow phone Android can still be looking for the reason, and only know the signal.
            ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_SIGNALED -> {
                val details = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { end.traceInputStream?.use(Tombstone::read) }.getOrNull() else null
                keep(run, CrashKind.NATIVE, details?.signal ?: "unknown", details?.places.orEmpty(), "unknown", end.timestamp)
            }
            ApplicationExitInfo.REASON_ANR -> {
                val trace = runCatching { end.traceInputStream?.use { it.bufferedReader().readText() } }.getOrNull().orEmpty()
                keep(run, CrashKind.FREEZE, "no reaction", CrashReport.placesInFreeze(trace), "main", end.timestamp)
            }
            // Android closes apps in the background all the time.
            ApplicationExitInfo.REASON_LOW_MEMORY -> if (run.inFront) keep(run, CrashKind.MEMORY, "closed by Android", emptyList(), "unknown", end.timestamp)
        }
    }

    /** Older phones don't say it, so the app asks its own main thread now and then while somebody looks at it. */
    private fun watchForFreezes() {
        val main = Handler(Looper.getMainLooper())
        Thread({
            while (true) {
                var answered = false
                main.post { answered = true; if (frozen.exists()) frozen.delete() }
                SystemClock.sleep(FREEZE_MS)
                val run = CrashTrail.now()
                // Asleep phones also stand still, but their main thread then has nothing older to do.
                if (!answered && run?.inFront == true && !frozen.exists() && !android.os.Debug.isDebuggerConnected()) runCatching {
                    val calls = Looper.getMainLooper().thread.stackTrace.asList()
                    write(frozen, report(run, CrashKind.FREEZE, "no reaction", CrashReport.places(calls), "main", System.currentTimeMillis()).encoded())
                }
            }
        }, "crash-reports").apply { isDaemon = true }.start()
    }

    private fun keep(run: PastRun, kind: CrashKind, what: String, places: List<String>, thread: String, atMs: Long = System.currentTimeMillis()) =
        keep(report(run, kind, what, places, thread, atMs), run)

    private fun keep(report: CrashReport, run: PastRun) {
        if (choice == CrashChoice.NEVER) return
        val nowMs = System.currentTimeMillis()
        val notes = notes()
        val title = report.title
        val times = if (title == notes.title && nowMs - notes.lastMs < KEPT_MS) notes.times + 1 else 1
        note(notes.copy(title = title, times = times, lastMs = nowMs, runMs = run.startedAtMs))
        val answers = answers()
        if (title == answers.declined || answers.sentOnDay == nowMs / DAY_MS && answers.sent >= MOST_A_DAY) return
        write(waiting, report.copy(crash = report.crash.copy(times = CrashReport.nth(times))).encoded())
    }

    private fun report(run: PastRun, kind: CrashKind, what: String, places: List<String>, thread: String, atMs: Long): CrashReport {
        val memory = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it) }
        val free = runCatching { StatFs(folder.path).availableBytes }.getOrDefault(0)
        return CrashReport(
            CrashReport.App(run.version, run.build, run.from),
            CrashReport.phone(Build.VERSION.RELEASE, Build.MANUFACTURER, Build.MODEL, Build.SUPPORTED_ABIS.firstOrNull().orEmpty(), memory.totalMem, free),
            CrashReport.Crash(atMs / 3_600_000, kind, what, places, thread, CrashReport.duration(atMs - run.startedAtMs), run.inFront),
            CrashReport.Before(run.screen, run.steps, run.network), Random.nextLong(Long.MAX_VALUE).toString(36),
        )
    }

    private fun decoded(file: File): CrashReport? = runCatching { CrashReport.decode(file.readText()) }.getOrNull()

    fun isInFront() = CrashTrail.now()?.inFront == true

    /** The report to ask about, if there is one. */
    fun toAsk(): CrashReport? = if (choice != CrashChoice.ASK) null else decoded(waiting)

    /** True if there is something to send. */
    fun hasAgreed(): Boolean {
        if (choice == CrashChoice.ALWAYS && waiting.exists()) agree()
        return agreed.exists()
    }

    fun agree() { waiting.renameTo(agreed) }

    fun decline() {
        toAsk()?.let { write(answered, json.encodeToString(answers().copy(declined = it.title))) }
        waiting.delete()
    }

    private fun forget() { for (file in listOf(waiting, agreed, frozen, noted, answered, File(folder, "trail"))) file.delete() }

    /** Sends what the person agreed to, through one of the [others]. False if it should be tried again later. */
    suspend fun send(server: String, others: List<String>, builtInList: String, listKeys: List<String>): Boolean {
        val report = decoded(agreed) ?: return true.also { agreed.delete() }
        val nowMs = System.currentTimeMillis()
        if (agreed.lastModified() < nowMs - KEPT_MS) return true.also { agreed.delete() }
        val body = report.encoded().encodeToByteArray()
        val digest = MessageDigest.getInstance("SHA-256").run { update("haydn-crash-report-v1".encodeToByteArray()); digest(body) }
        val number = AccountWork.compute(digest.toHexString(), WORK_BITS) ?: return true
        val way = runCatching { proxy.readText() }.getOrDefault("")
        val list = KnownServers.newest(app, builtInList, listKeys)
        val choice = ServerChoice(list)
        for (other in choice.forwarders(server, others) { false }) {
            val status = try {
                // As a gateway, so that nothing ever goes directly to the server that gets the report.
                HttpRelayClient(listOf(server), socks5ProxyAddress = way, ohttpGatewayUrl = other, routingUrls = listOf(server, other), keyring = ServerKeyring({ list }))
                    .sendCrashReport(server, body, number)
            } catch (_: IOException) {
                continue
            }
            // A full one answers 429 until tomorrow.
            if (status != 204 && status != 400 && status != 413) return false
            agreed.delete()
            val answers = answers()
            val day = nowMs / DAY_MS
            write(answered, json.encodeToString(answers.copy(sentOnDay = day, sent = if (answers.sentOnDay == day) answers.sent + 1 else 1)))
            return true
        }
        return false
    }

    companion object {
        private const val DAY_MS = 24 * 3_600_000L
        private const val KEPT_MS = 7 * DAY_MS
        private const val MOST_A_DAY = 5
        private const val FREEZE_MS = 8_000L
        private const val WORK_BITS = 5
        private val FAILURES = setOf(
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_LOW_MEMORY,
        )
        /** ILL, TRAP, ABRT, BUS, FPE and SEGV. Android itself ends apps with KILL. */
        private val CRASH_SIGNALS = setOf(4, 5, 6, 7, 8, 11)
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/** The type of [error] and of what caused it first, and the calls that led there. */
internal fun CrashReport.Companion.placesOf(error: Throwable): Pair<String, List<String>> {
    val first = generateSequence(error) { it.cause }.take(20).last()
    val what = if (first === error) error.javaClass.name else "${error.javaClass.name} caused by ${first.javaClass.name}"
    return plain(what, 200) to places(first.stackTrace.asList())
}

internal fun CrashReport.Companion.places(calls: List<StackTraceElement>): List<String> =
    calls.take(MOST_PLACES).map { plain("${it.className}.${it.methodName}:${it.lineNumber}", 150) }

/** Calls also go on while the app is closed. */
fun AndroidHaydnBetaController.noteFor(reports: CrashReports) {
    controllerScope.launch {
        // Before it is read, the state only has what a new account would have.
        state.filter { it.storageInitState == StorageInitState.READY }.map { it.socks5ProxyAddress }.distinctUntilChanged()
            .collect { withContext(Dispatchers.IO) { runCatching { reports.useProxy(it) } } }
    }
    controllerScope.launch {
        activeCall.map { it.phase }.distinctUntilChanged().collect { phase ->
            CrashTrail.inCall(phase != CallPhase.IDLE && phase != CallPhase.ENDED)
            when (phase) {
                CallPhase.IDLE -> null
                CallPhase.OUTGOING_RINGING -> CrashStep.CALLS
                CallPhase.INCOMING_RINGING -> CrashStep.RINGS
                CallPhase.CONNECTING -> CrashStep.CONNECTS
                CallPhase.ACTIVE -> CrashStep.TALKS
                CallPhase.ENDED -> CrashStep.CALL_ENDS
            }?.let(CrashTrail::step)
        }
    }
    controllerScope.launch {
        activeSpaceVoice.map { it != null }.distinctUntilChanged().drop(1).collect { CrashTrail.step(if (it) CrashStep.VOICE else CrashStep.VOICE_ENDS) }
    }
}
