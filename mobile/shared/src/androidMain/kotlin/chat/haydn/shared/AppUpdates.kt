package chat.haydn.shared

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class AppUpdateState(
    /** The newest release that is newer than this app. */
    val release: AppRelease? = null,
    val needed: Boolean = false,
    /** False until it is this phone's turn, and for a while after "Later". */
    val offered: Boolean = false,
    val checkedAtMs: Long = 0,
    val busy: Boolean = false,
    /** 0 to 1 while downloading. */
    val progress: Float? = null,
    val error: String? = null,
    /** None of the user's servers answered, so the user can choose to ask a spare one directly. */
    val canAskSpare: Boolean = false,
)

/**
 * Updates of this app from Haydn servers. They all go the same way as every other request, through the proxy or
 * another server. Only a release signed with [publicKey] counts, and Android asks before it installs anything.
 */
class AppUpdates(
    context: Context,
    private val controller: AndroidHaydnBetaController,
    private val publicKey: String,
    private val spareServers: List<String>,
    /** Asks for a new list of servers. */
    private val checkServers: suspend () -> Unit = {},
) {
    private val app = context.applicationContext
    private val installed = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    private val saved = app.getSharedPreferences("haydn_updates", Context.MODE_PRIVATE)
    private val working = Mutex()
    private val daily = DailyCheck()
    /** The user let a spare server see their address. That counts for the update it told about too, until the next day. */
    private var spareMayInstall = false
    private val _state = MutableStateFlow(AppUpdateState(checkedAtMs = saved.getLong(CHECKED, 0)))
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    init {
        controller.spareServers = spareServers
    }

    /** Shows the release found last, and checks once a day. Quiet when that fails. */
    suspend fun checkDaily() {
        // What the user started looks for news itself.
        if (!working.tryLock()) return
        try {
            withContext(Dispatchers.IO) {
                known().also { if (it == null) folder().deleteRecursively() }
            }?.let(::show)
            if (!daily.isDue(saved.getLong(CHECKED, 0))) return
            spareMayInstall = false
            runCatching { check() }.onFailure { if (it is CancellationException) throw it else daily.failed() }
        } finally {
            working.unlock()
        }
    }

    suspend fun checkNow() = run(NOT_CHECKED) { check() }

    /** Only when the user asks for it: a spare server then sees the IP address of this phone, or of its proxy. */
    suspend fun askSpareServer() = run(NOT_CHECKED) {
        spareMayInstall = true
        askingSpare {
            checkServers()
            check()
        }
    }

    private suspend fun askingSpare(work: suspend () -> Unit) {
        controller.asksSpareDirectly = true
        try {
            work()
        } finally {
            controller.asksSpareDirectly = false
        }
    }

    private suspend fun check() {
        var found = false
        // A server without releases is no error, but it can't tell us that there are none.
        val answered = fromEach(servers(_state.value.release), { controller.releasePiece(it, "latest.json", 0) }) { text ->
            val release = verified(text) ?: return@fromEach
            found = true
            // A server may show an old release that we signed. The newest one ever seen counts.
            if (release.versionCode >= (saved.getString(RELEASE, null)?.let(::verified)?.versionCode ?: 0)) {
                saved.edit().putString(RELEASE, text).apply()
            }
            known()?.let(::show)
        }
        if (answered == 0 && !controller.asksSpareDirectly && spareServers.isNotEmpty()) throw NobodyAnswered()
        if (!found) throw IOException("No server has a release of ours")
        val now = System.currentTimeMillis()
        saved.edit().putLong(CHECKED, now).apply()
        val newest = known()
        if (newest != null) show(newest) else _state.value = AppUpdateState(checkedAtMs = now, busy = _state.value.busy)
    }

    /** Asks again in three days, or tomorrow if the update is needed. */
    fun later() {
        saved.edit().putLong(LATER, System.currentTimeMillis() + if (_state.value.needed) DAY_MS else 3 * DAY_MS)
            .putLong(LATER_VERSION, _state.value.release?.versionCode ?: 0).apply()
        _state.value = _state.value.copy(offered = false, error = null)
    }

    /** Downloads the update, checks it, and opens Android's installer. */
    suspend fun install() {
        run("Couldn’t download the update. Try again later.") {
            if (spareMayInstall) askingSpare(::downloadAndOpen) else downloadAndOpen()
        }
    }

    private suspend fun downloadAndOpen() {
        // There may be a newer one by now, and servers don't keep the old ones forever.
        val (shown, offered) = _state.value.run { release to offered }
        val problem = runCatching { check() }.onFailure { if (it is CancellationException) throw it }.exceptionOrNull()
        val release = _state.value.release ?: return
        if (release.versionCode != shown?.versionCode) {
            // Its size and notes are on the screen from now on, also if it isn't this phone's turn yet.
            _state.value = _state.value.copy(offered = offered)
            throw UpdateProblem("Version ${release.version} is out now. Tap Update to get it.")
        }
        val apk = try { download(release) } catch (e: IOException) { throw if (problem is NobodyAnswered) problem else e }
        _state.value = _state.value.copy(progress = null)
        openInstaller(apk, release)
    }

    private suspend fun download(release: AppRelease): File = withContext(Dispatchers.IO) {
        val apk = File(folder().apply { mkdirs() }, "${release.sha256}.apk")
        folder().listFiles().orEmpty().filter { it != apk }.forEach { it.delete() }
        if (apk.length() == release.size && apk.sha256() == release.sha256) return@withContext apk
        if (apk.length() >= release.size) apk.delete()
        // For the rest of it, and for the copy that Android's installer makes.
        if (folder().usableSpace < release.size * 2 - apk.length()) throw UpdateProblem("There isn’t enough free space for the update.")
        val complete = fetchRelease(release, apk, servers(release)) { server, from ->
            _state.value = _state.value.copy(progress = from.toFloat() / release.size)
            controller.releasePiece(server, release.file, from)
        }
        if (complete) apk else throw IOException("No server has the whole update")
    }

    private suspend fun openInstaller(apk: File, release: AppRelease) = withContext(Dispatchers.IO) {
        val found = app.packageManager.getPackageArchiveInfo(apk.path, 0)
        // One with another number than announced would be offered again and again.
        if (found?.packageName != app.packageName || found.longVersionCode != release.versionCode || found.longVersionCode <= installed) {
            apk.delete()
            throw UpdateProblem("The update doesn’t fit this app.")
        }
        val installer = app.packageManager.packageInstaller
        // Left over from tries that were not finished.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val options = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        options.setAppPackageName(app.packageName)
        val id = installer.createSession(options)
        var receiver: BroadcastReceiver? = null
        try {
            installer.openSession(id).use { session ->
                session.openWrite("haydn", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                receiver = awaitResult(id)
                session.commit(resultIntent(id).intentSender)
            }
        } catch (e: Exception) {
            // Otherwise Android keeps the copy of the app until the next try.
            runCatching { installer.abandonSession(id) }
            receiver?.let { runCatching { app.unregisterReceiver(it) } }
            throw e
        }
    }

    private val resultAction = "${app.packageName}.UPDATE_RESULT"

    private fun resultIntent(session: Int): PendingIntent {
        // The installer adds the result, so it has to be able to change the intent.
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(app, session, Intent(resultAction).setPackage(app.packageName), PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    private fun awaitResult(session: Int): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != session) return
                when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        @Suppress("DEPRECATION")
                        val question = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                        if (question != null && runCatching { app.startActivity(question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
                        runCatching { app.packageManager.packageInstaller.abandonSession(session) }
                        _state.value = _state.value.copy(error = NOT_INSTALLED)
                    }
                    PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
                    PackageInstaller.STATUS_FAILURE_STORAGE ->
                        _state.value = _state.value.copy(error = "There isn’t enough free space for the update.")
                    else -> _state.value = _state.value.copy(error = NOT_INSTALLED)
                }
                app.unregisterReceiver(this)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, IntentFilter(resultAction), Context.RECEIVER_NOT_EXPORTED)
        } else {
            // Only this app has the permission, which comes with androidx.core. Its own PendingIntent counts as this app.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, IntentFilter(resultAction), "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", null)
        }
        return receiver
    }

    private suspend fun run(failed: String, work: suspend () -> Unit) {
        // Said before waiting for the daily check, so that a second tap does nothing.
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, error = null, canAskSpare = false)
        try {
            working.withLock { work() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NobodyAnswered) {
            _state.value = _state.value.copy(error = "None of your servers answers.", canAskSpare = true)
        } catch (e: UpdateProblem) {
            _state.value = _state.value.copy(error = e.message)
        } catch (_: Exception) {
            _state.value = _state.value.copy(error = failed)
        } finally {
            _state.value = _state.value.copy(busy = false, progress = null)
        }
    }

    private fun show(release: AppRelease) {
        _state.value = _state.value.copy(
            release = release,
            needed = release.isNeededFor(installed),
            offered = System.currentTimeMillis() >= release.offeredFromMs(seed(), installed, saved.getLong(LATER, 0), saved.getLong(LATER_VERSION, 0)),
            checkedAtMs = saved.getLong(CHECKED, 0),
        )
    }

    private fun seed(): Long = saved.getLong(SEED, 0).takeIf { it != 0L }
        ?: SecureRandom().nextLong().also { saved.edit().putLong(SEED, it).apply() }

    /** The newest release ever seen, if it is newer than this app. */
    private fun known(): AppRelease? = saved.getString(RELEASE, null)?.let(::verified)?.takeIf { it.versionCode > installed }

    private fun folder() = File(app.cacheDir, "update")

    /** The user's own servers in any order, then spare ones. */
    private fun servers(release: AppRelease?): List<String> =
        (controller.state.value.relayUrls.shuffled() + release?.servers.orEmpty() + spareServers).map { it.trim().trimEnd('/') }.distinct()

    /** Null unless this is a release file with our signature. */
    private fun verified(text: String): AppRelease? = runCatching { verifiedRelease(text, publicKey) }.getOrNull()

    private class UpdateProblem(message: String) : Exception(message)
    private class NobodyAnswered : IOException()

    private companion object {
        const val NOT_CHECKED = "Couldn’t check for updates. Try again later."
        const val NOT_INSTALLED = "Android couldn’t install the update."
        const val DAY_MS = 24 * 3_600_000L
        const val RELEASE = "release"
        const val CHECKED = "checked_at_ms"
        const val SEED = "seed"
        const val LATER = "later_until_ms"
        const val LATER_VERSION = "later_version"
    }
}

/** Opening the app again and again must not ask all servers each time while none of them can answer. */
internal class DailyCheck(private val nowMs: () -> Long = System::currentTimeMillis) {
    private var failedAtMs = 0L

    fun isDue(checkedAtMs: Long): Boolean = nowMs() - checkedAtMs !in 0..24 * 3_600_000L && nowMs() - failedAtMs !in 0..15 * 60_000L

    fun failed() {
        failedAtMs = nowMs()
    }
}

/** Made by `release/sign.sh` in haydn-nodes. */
internal fun verifiedRelease(text: String, publicKey: String): AppRelease? {
    val file = signedFiles.decodeFromString<SignedRelease>(text)
    val release = Base64.getDecoder().decode(file.release)
    if (!signedByUs("app", release, Base64.getDecoder().decode(file.signature), publicKey)) return null
    return AppRelease.parse(release.toString(Charsets.UTF_8))
}

internal val signedFiles = Json { ignoreUnknownKeys = true }

@Serializable
private class SignedRelease(val release: String, val signature: String)

/** P-256 over a first line with the [kind], so one can't be passed off as another, and the content. */
internal fun signedByUs(kind: String, content: ByteArray, signature: ByteArray, publicKey: String): Boolean = runCatching {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))
    Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update("haydn-$kind-release-v1\n".toByteArray())
        update(content)
        verify(signature)
    }
}.getOrDefault(false)

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHexLower()
}

/** Completes [apk] from the first of [servers] that can. Goes on where another server, or an earlier try, stopped. */
internal suspend fun fetchRelease(release: AppRelease, apk: File, servers: List<String>, piece: suspend (server: String, from: Long) -> ByteArray?): Boolean {
    for (server in servers) {
        do {
            val resumed = apk.length() > 0
            val complete = runCatching {
                while (apk.length() < release.size) {
                    val next = piece(server, apk.length())
                    if (next == null || next.isEmpty() || apk.length() + next.size > release.size) error("Not the file we need")
                    apk.appendBytes(next)
                }
            }.onFailure { if (it is CancellationException) throw it }.isSuccess
            if (complete) {
                if (apk.sha256() == release.sha256) return true
                // Fails when the file can't be changed. A failed delete() would go unnoticed, and this would never end.
                apk.writeBytes(ByteArray(0))
            }
            // The damaged part may have been there before, so this server may send all of it once.
        } while (complete && resumed)
    }
    return false
}

/** Asks all at once. [arrived] gets each answer right away, one after the other. Returns how many answered. */
internal suspend fun fromEach(servers: List<String>, ask: suspend (String) -> ByteArray?, arrived: suspend (String) -> Unit): Int = coroutineScope {
    val turn = Mutex()
    servers.map { server ->
        async {
            val text = runCatching { ask(server) }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.toString(Charsets.UTF_8)
                ?: return@async false
            turn.withLock { arrived(text) }
            true
        }
    }.awaitAll().count { it }
}

/** Null when [server] doesn't have it. */
internal suspend fun AndroidHaydnBetaController.releasePiece(server: String, name: String, from: Long): ByteArray? {
    val own = bundle.appState.relayUrls
    val client = when {
        own.any { it.trim().trimEnd('/') == server } -> relayClient()
        asksSpareDirectly && server in spareServers -> relayClientFor(listOf(server))
        onlyServer(own).let { it.isNotEmpty() && !mayUseTogether(it, server) } -> null
        else -> relayClientFor(listOf(server), through = own, gateway = onlyServer(own))
    }
    return client?.fetchReleasePiece(server, name, from)
}

/** Whoever has only one server still doesn't show the IP address to others: that one passes the request on. */
internal fun onlyServer(own: List<String>): String =
    own.map(OhttpRoutingPolicy::normalizeOrigin).distinct().singleOrNull()?.takeIf(OhttpRoutingPolicy::isProductionHttpsOrigin).orEmpty()
