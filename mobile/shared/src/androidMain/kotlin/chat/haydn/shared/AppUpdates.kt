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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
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
) {
    private val app = context.applicationContext
    private val installed = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    private val saved = app.getSharedPreferences("haydn_updates", Context.MODE_PRIVATE)
    private val working = Mutex()
    private val _state = MutableStateFlow(AppUpdateState(checkedAtMs = saved.getLong(CHECKED, 0)))
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    init {
        val release = saved.getString(RELEASE, null)?.let(::verified)
        if (release != null && release.versionCode > installed) show(release) else folder().deleteRecursively()
    }

    /** Checks once a day. Quiet when that fails. */
    suspend fun checkDaily() {
        _state.value.release?.let(::show)
        val age = System.currentTimeMillis() - saved.getLong(CHECKED, 0)
        if (age in 0..DAY_MS) return
        runCatching { check() }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun checkNow() = run("Couldn’t check for updates. Try again later.") { check() }

    private suspend fun check() {
        val answers = servers(_state.value.release).mapNotNull { server ->
            runCatching { controller.releasePiece(server, "latest.json", 0) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
                // A server without releases is no error, but it can't tell us that there are none.
                ?.toString(Charsets.UTF_8)
        }
        val found = answers.mapNotNull { text -> verified(text)?.let { it to text } }.maxByOrNull { it.first.versionCode }
            ?: throw IOException("No server has a release of ours")
        // A server may show an old release that we signed. The newest one ever seen counts.
        if (found.first.versionCode >= (saved.getString(RELEASE, null)?.let(::verified)?.versionCode ?: 0)) {
            saved.edit().putString(RELEASE, found.second).apply()
        }
        val now = System.currentTimeMillis()
        saved.edit().putLong(CHECKED, now).apply()
        val newest = saved.getString(RELEASE, null)?.let(::verified)?.takeIf { it.versionCode > installed }
        if (newest != null) show(newest) else _state.value = AppUpdateState(checkedAtMs = now)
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
            // There may be a newer one by now, and servers don't keep the old ones forever.
            runCatching { check() }.onFailure { if (it is CancellationException) throw it }
            val release = _state.value.release ?: return@run
            _state.value = _state.value.copy(busy = true)
            val apk = download(release)
            _state.value = _state.value.copy(progress = null)
            openInstaller(apk)
        }
    }

    private suspend fun download(release: AppRelease): File = withContext(Dispatchers.IO) {
        val apk = File(folder().apply { mkdirs() }, "${release.sha256}.apk")
        folder().listFiles().orEmpty().filter { it != apk }.forEach { it.delete() }
        if (apk.length() == release.size && apk.sha256() == release.sha256) return@withContext apk
        if (apk.length() >= release.size) apk.delete()
        if (folder().usableSpace < release.size * 2) throw UpdateProblem("There isn’t enough free space for the update.")
        for (server in servers(release)) {
            // Goes on where another server, or an earlier try, stopped.
            val complete = runCatching {
                while (apk.length() < release.size) {
                    _state.value = _state.value.copy(progress = apk.length().toFloat() / release.size)
                    val piece = controller.releasePiece(server, release.file, apk.length())
                    if (piece == null || piece.isEmpty() || apk.length() + piece.size > release.size) error("Not the file we need")
                    apk.appendBytes(piece)
                }
            }.onFailure { if (it is CancellationException) throw it }.isSuccess
            if (complete) {
                if (apk.sha256() == release.sha256) return@withContext apk
                apk.delete()
            }
        }
        throw IOException("No server has the whole update")
    }

    private suspend fun openInstaller(apk: File) = withContext(Dispatchers.IO) {
        val found = app.packageManager.getPackageArchiveInfo(apk.path, 0)
        if (found?.packageName != app.packageName || found.longVersionCode <= installed) {
            apk.delete()
            throw UpdateProblem("The update doesn’t fit this app.")
        }
        val installer = app.packageManager.packageInstaller
        // Left over from tries that were not finished.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val options = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        options.setAppPackageName(app.packageName)
        val id = installer.createSession(options)
        installer.openSession(id).use { session ->
            session.openWrite("haydn", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            session.commit(resultIntent(id).intentSender)
        }
    }

    private fun resultIntent(session: Int): PendingIntent {
        val action = "${app.packageName}.UPDATE_RESULT"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != session) return
                when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        @Suppress("DEPRECATION")
                        val question = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                        app.startActivity(question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        return
                    }
                    PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
                    PackageInstaller.STATUS_FAILURE_STORAGE ->
                        _state.value = _state.value.copy(error = "There isn’t enough free space for the update.")
                    else -> _state.value = _state.value.copy(error = "Android couldn’t install the update.")
                }
                app.unregisterReceiver(this)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        } else {
            // Only this app has the permission, which comes with androidx.core. Its own PendingIntent counts as this app.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, IntentFilter(action), "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", null)
        }
        // The installer adds the result, so it has to be able to change the intent.
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(app, session, Intent(action).setPackage(app.packageName), PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    private suspend fun run(failed: String, work: suspend () -> Unit) {
        if (!working.tryLock()) return
        _state.value = _state.value.copy(busy = true, error = null)
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateProblem) {
            _state.value = _state.value.copy(error = e.message)
        } catch (_: Exception) {
            _state.value = _state.value.copy(error = failed)
        } finally {
            _state.value = _state.value.copy(busy = false, progress = null)
            working.unlock()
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

    private fun folder() = File(app.cacheDir, "update")

    /** The user's own servers in any order, then spare ones. */
    private fun servers(release: AppRelease?): List<String> =
        (controller.state.value.relayUrls.shuffled() + release?.servers.orEmpty() + spareServers).map { it.trim().trimEnd('/') }.distinct()

    /** Null unless this is a release file with our signature. */
    private fun verified(text: String): AppRelease? = runCatching { verifiedRelease(text, publicKey) }.getOrNull()

    private class UpdateProblem(message: String) : Exception(message)

    private companion object {
        const val DAY_MS = 24 * 3_600_000L
        const val RELEASE = "release"
        const val CHECKED = "checked_at_ms"
        const val SEED = "seed"
        const val LATER = "later_until_ms"
        const val LATER_VERSION = "later_version"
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

/** Null when [server] doesn't have it. */
internal suspend fun AndroidHaydnBetaController.releasePiece(server: String, name: String, from: Long): ByteArray? {
    val own = bundle.appState.relayUrls
    val client = if (own.any { it.trim().trimEnd('/') == server }) relayClient() else relayClientFor(listOf(server), through = own)
    return client.fetchReleasePiece(server, name, from)
}
