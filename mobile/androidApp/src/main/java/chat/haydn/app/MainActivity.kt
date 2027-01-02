@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import chat.haydn.shared.NOTES_CHAT
import chat.haydn.shared.isNotes
import androidx.compose.foundation.layout.size
import android.media.ExifInterface
import chat.haydn.shared.smallerPhoto
import chat.haydn.shared.ExifStripper
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.selection.toggleable
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import chat.haydn.shared.AndroidHaydnBetaController
import chat.haydn.shared.AppUpdates
import chat.haydn.shared.NetworkWatch
import chat.haydn.shared.PhoneClock
import chat.haydn.shared.whyUnreachable
import chat.haydn.shared.CrashStep
import chat.haydn.shared.CrashTrail
import chat.haydn.shared.awaitNews
import chat.haydn.shared.noteFor
import chat.haydn.shared.KnownServers
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.canBeDeletedForEveryone
import chat.haydn.shared.hasEditableText
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.GROUP_CALL_NEEDS_SERVER
import chat.haydn.shared.PlatformCrypto
import chat.haydn.shared.screenLockMissing
import chat.haydn.shared.screenWentOff
import chat.haydn.shared.tellTyping
import chat.haydn.shared.fileSizeLabel
import chat.haydn.shared.typingChats
import chat.haydn.shared.CallPhase
import chat.haydn.shared.ChatInput
import chat.haydn.shared.HandlePolicy
import chat.haydn.shared.HaydnEvent
import chat.haydn.shared.decodePhoto
import chat.haydn.shared.heifToJpeg
import chat.haydn.shared.hideExpiredMessages
import chat.haydn.shared.isHeif
import chat.haydn.shared.isIn
import chat.haydn.shared.photoThatFits
import chat.haydn.shared.FileSearch
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.isVideoFile
import chat.haydn.shared.LargeFileState
import chat.haydn.shared.InvitePreview
import chat.haydn.shared.NotDoneException
import chat.haydn.shared.OtherServerException
import chat.haydn.shared.SpaceChat
import chat.haydn.shared.SpaceInviteLink
import chat.haydn.shared.StorageInitState
import chat.haydn.shared.SyncPollingPolicy
import chat.haydn.shared.VoiceDraftState
import chat.haydn.shared.attachmentDisplayName
import chat.haydn.shared.UsernameTakenException
import chat.haydn.shared.securityCode
import chat.haydn.shared.useBegins
import chat.haydn.shared.useEnds
import chat.haydn.shared.videoLook
import chat.haydn.ui.haydn.ChatOptions
import chat.haydn.ui.haydn.HaydnContactDevicesScreen
import chat.haydn.ui.haydn.HaydnInboxScreen
import chat.haydn.ui.haydn.HaydnRecoveryScreen
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.HaydnTheme
import chat.haydn.ui.haydn.HaydnThreadScreen
import chat.haydn.ui.haydn.MessageSearchHit
import chat.haydn.ui.haydn.MessageSearchPage
import chat.haydn.ui.haydn.MessageBarActions
import chat.haydn.ui.haydn.nextVoiceSpeed
import chat.haydn.ui.haydn.spaces.VoicePlayback
import chat.haydn.ui.haydn.rememberZone
import chat.haydn.ui.haydn.haydnHorizontalSlide
import chat.haydn.ui.variants.codex.LocalSimulatedDeviceFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** An invite is of no use without the app. */
internal const val GET_HAYDN = "Get the app: https://haydn.chat"

/**
 * Haydn Android Beta Activity.
 * - Hosts the locked Material 3 Expressive UI with Android 12+ Dynamic Phone Color.
 * - Enforces `FLAG_SECURE` automatically on Recovery, Devices, locked chats, and Onboarding Restore screens. Sheets are
 *   windows of their own, and each one with something private in it sets `SecureOn` itself.
 * - Handles contact and Space invites, leaving the decision to join to the user.
 * - Schedules `HaydnSyncWorker` for background catch-up & generic lock-screen notifications.
 */
class MainActivity : FragmentActivity() {
    internal val authSession by viewModels<AuthSession>()
    internal val drafts by viewModels<Drafts>()
    internal val voiceNotes by viewModels<VoiceNotes>()
    internal val keyBackupExport by viewModels<KeyBackupExport>()
    private var sensitiveScreen = false
    /** No longer in front. Android can take its picture for the list of recent apps from here on. */
    private var stopped = false

    override fun onPause() {
        // Later than this is too late on older versions. Newer ones are told once, in onCreate.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            stopped = true
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        super.onPause()
    }

    override fun onStop() {
        stopped = true
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!isChangingConfigurations) HaydnAppControllerHolder.get(this).useEnds()
        authSession.stop(SystemClock.elapsedRealtime())
        super.onStop()
    }

    override fun onStart() {
        authSession.start(SystemClock.elapsedRealtime())
        super.onStart()
        HaydnAppControllerHolder.get(this).useBegins()
    }

    override fun onResume() {
        super.onResume()
        stopped = false
        val state = HaydnAppControllerHolder.get(this).state.value
        if (authSession.requiresSecureWindow(state, sensitiveScreen)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    internal val waiting by viewModels<WaitingActions>()

    /** The phone went from light to dark or back. Only the bars of the system don't notice by themselves. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Before anything that may have made it fail the last time.
        if (savedInstanceState == null && CrashReportActivity.asksFirst(this, intent)) return finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        // Android may restore the original launch URI from task history after process death.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            extractInviteFromIntent(intent)
            HaydnConnectionService.answeredCall(intent)?.let { waiting.answer(it, SystemClock.elapsedRealtime()) }
            waiting.chatToOpen = HaydnConnectionService.chatToOpen(intent)
        } else {
            intent.data = null
            intent.replaceExtras(null as Bundle?)
        }
        setContent {
            CompositionLocalProvider(LocalSimulatedDeviceFrame provides false) {
                val currentDeepLink = waiting.chatInvite
                ProvidePictures(remember { HaydnAppControllerHolder.get(applicationContext) }) { HaydnBetaApp(
                    activity = this@MainActivity,
                    deepLinkIntentId = currentDeepLink?.first ?: 0L,
                    deepLinkToken = currentDeepLink?.second,
                    onConsumeDeepLink = waiting::consumeInvite,
                    answeredCall = waiting.answeredCall,
                    onConsumeAnsweredCall = { waiting.consumeAnswer(SystemClock.elapsedRealtime()) },
                    onSetSecureScreen = { secure ->
                        sensitiveScreen = secure
                        if (secure || stopped) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    },
                    onShareText = { text ->
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        startActivity(Intent.createChooser(shareIntent, "Share Haydn invite"))
                    },
                ) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractInviteFromIntent(intent)
        HaydnConnectionService.answeredCall(intent)?.let { waiting.answer(it, SystemClock.elapsedRealtime()) }
        HaydnConnectionService.chatToOpen(intent)?.let { waiting.chatToOpen = it }
    }

    private fun extractInviteFromIntent(intent: Intent?) {
        sharedIn(intent)?.let {
            waiting.shared = it
            // Otherwise turning the phone would offer it again.
            intent?.action = Intent.ACTION_MAIN
            intent?.replaceExtras(null as Bundle?)
            return
        }
        val data = intent?.data ?: return
        if (!data.scheme.equals("haydn", ignoreCase = true)) return
        intent.data = null
        if (data.host.equals("space", ignoreCase = true)) {
            val invite = SpaceInviteLink.parse(data.toString()) ?: return brokenLink()
            waiting.open(invite)
        } else if (data.host.equals("invite", ignoreCase = true)) {
            val token = data.lastPathSegment?.trim()?.lowercase()
            // Audit M-04 & R2-C01 / R8-M19: validate 32-char lowercase hex token strictly, preserve ?r= origin
            // and #a=&o= pins verbatim, AND clear intent.data so activity recreation never replays an invite!
            if (token != null && Regex("^[0-9a-f]{32}$").matches(token)) {
                waiting.open(data.toString())
            } else brokenLink()
        } else brokenLink()
    }

    private fun brokenLink() = Toast.makeText(this, "This link isn’t complete. Ask for it again.", Toast.LENGTH_LONG).show()
}

/**
 * RAM-only [MediaDataSource] for decrypted voice-note playback (Audit Neon M-05 / R2-M08):
 * never writes plaintext decrypted audio to disk and zeroizes the buffer on [close].
 */
private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
    @Volatile
    private var closed = false

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position < 0L || position >= data.size.toLong()) return -1
        val pos = position.toInt()
        val toRead = minOf(size, data.size - pos)
        System.arraycopy(data, pos, buffer, offset, toRead)
        return toRead
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() {
        if (!closed) {
            closed = true
            data.fill(0)
        }
    }
}

/** Android shows only two lines, so what may be left in the folder is a note of its own after the reason. */
private fun sayNotSaved(context: Context, why: String, cleaned: Boolean) {
    Toast.makeText(context, why, Toast.LENGTH_LONG).show()
    if (!cleaned) Toast.makeText(context, "An unfinished file may still be in the folder.", Toast.LENGTH_LONG).show()
}

/** For a short note, where these don't fit. In a sheet there is room for all of it. */
private fun shortNote(problem: String) = when {
    problem == HandlePolicy.FORMAT_ERROR -> "This username isn’t valid. Check the spelling."
    problem == HandlePolicy.CANNOT_SEAL -> "This person can’t get requests yet. Ask them to update, or send an invite link."
    problem == HaydnErrorCopy.GROUP_UNKNOWN -> "The group may already exist. Restart Haydn and look for it before trying again."
    problem.startsWith("One of your servers doesn’t answer") -> "Not sent. A server that may know this username didn’t answer. Try again later."
    problem.startsWith("Your servers know different people") -> "Not sent. Servers know different people by this name. Ask which one is right."
    else -> problem
}

internal suspend fun saveOrSay(context: Context, change: suspend () -> Unit) =
    saveOrSay({ Toast.makeText(context, it, Toast.LENGTH_LONG).show() }, change)

/** Makes a change that is saved on this phone. That fails when the phone is full or was just locked. */
internal suspend fun saveOrSay(say: (String) -> Unit, change: suspend () -> Unit): Boolean = try {
    change()
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    say("Couldn’t save that. Check the free space on your phone and try again.")
    false
}

private fun openAppSettings(context: Context) {
    val settings = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    try {
        context.startActivity(settings)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Couldn’t open the settings.", Toast.LENGTH_SHORT).show()
    }
}

internal enum class BetaScreen {
    Inbox,
    Spaces,
    Thread,
    Recovery,
    Devices,
}

// Restoring a destination must never restore permission to see recovery words.
private fun screenSaver(openChat: () -> String?) = Saver<BetaScreen, String>(save = { it.saved(openChat()) }, restore = { savedScreen(it, openChat()) })

internal fun BetaScreen.saved(openChat: String?): String? = when (this) {
    BetaScreen.Recovery -> null
    BetaScreen.Thread -> "$name $openChat"
    else -> name
}

/** Null for the inbox. A chat only comes back if it is still the open one, or the user would write to somebody else. */
internal fun savedScreen(saved: String, openChat: String?): BetaScreen? =
    BetaScreen.entries.firstOrNull { it.saved(openChat) == saved && (it != BetaScreen.Thread || openChat != null) }

/**
 * Process-scoped controller holder (Audit H-08): guarantees a single serialized
 * [AndroidHaydnBetaController] instance across Activity recreations and WorkManager syncs.
 */
object HaydnAppControllerHolder {
    @Volatile
    private var instance: AndroidHaydnBetaController? = null

    fun get(context: android.content.Context): AndroidHaydnBetaController =
        instance ?: synchronized(this) {
            instance ?: AndroidHaydnBetaController(context.applicationContext).also {
                instance = it
                HaydnCrashes.get(context)?.let(it::noteFor)
                // Also while the service doesn't run. Only Android itself can send this.
                val off = object : BroadcastReceiver() {
                    override fun onReceive(context: android.content.Context, intent: Intent) = it.screenWentOff()
                }
                ContextCompat.registerReceiver(context.applicationContext, off, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
                servers(context.applicationContext)
            }
        }

    private val spareServers = BuildConfig.RELEASE_SERVERS.split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
    private var updates: AppUpdates? = null

    /** Null in a build without the updater. Only used on the main thread. */
    fun updates(context: android.content.Context): AppUpdates? {
        if (BuildConfig.RELEASE_KEY.isEmpty()) return null
        return updates ?: AppUpdates(context, get(context), BuildConfig.RELEASE_KEY, spareServers) { servers(context)?.checkNow() }.also { updates = it }
    }

    private var servers: KnownServers? = null

    /** The signed list of servers. Null in a build that has none. */
    fun servers(context: android.content.Context): KnownServers? = synchronized(this) {
        if (BuildConfig.LIST_KEYS.isEmpty()) return null
        servers ?: run {
            val builtIn = { runCatching { context.assets.open("servers.json").use { it.readBytes().decodeToString() } }.getOrDefault("") }
            KnownServers(context, get(context), BuildConfig.LIST_KEYS.split(','), builtIn, spareServers).also { servers = it }
        }
    }
}

private data class PendingAttachmentConfirm(
    val conversationId: String,
    val conversationTitle: String,
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
    val preview: Bitmap?,
    /** The photo said where it was taken. Sending takes that out. */
    val hadPlace: Boolean = false,
    /** Instead of [bytes], for a file that is read while it is sent. */
    val large: LargeChoice? = null,
)

private class AttachmentReadError(val userMessage: String) : IOException()

// Both pickers return provider-controlled URIs. Check before querying even the display name.
private suspend fun loadAttachment(
    context: Context,
    uri: Uri,
    conversationId: String,
    conversationTitle: String,
    keyboardGif: Boolean = false,
): PendingAttachmentConfirm {
    require(uri.scheme == "content")
    require(uri.authority?.startsWith(context.packageName, ignoreCase = true) != true)
    val resolver = context.contentResolver
    val announced = if (keyboardGif) "image/gif" else resolver.getType(uri)?.trim()?.lowercase() ?: "application/octet-stream"
    val displayName = if (keyboardGif) "Keyboard.gif" else runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    val most = mostAtOnce(conversationId)
    val bytes = (resolver.openInputStream(uri) ?: throw IOException()).use { it.readAtMost(most) }
    // Also for a large one, because its type can be missing or wrong.
    val start = bytes ?: startOf(resolver, uri)
    val mime = if (keyboardGif) announced else imageTypeOf(start) ?: announced
    val name = attachmentDisplayName(displayName ?: uri.lastPathSegment?.substringAfterLast('/'), mime)
    if (bytes == null || isHeif(bytes, mime)) {
        if (bytes == null && (keyboardGif || !isInlinePhotoType(mime) && !isHeif(start, mime))) {
            if (mime == "image/gif") throw AttachmentReadError("That GIF is larger than ${most / (1024 * 1024)} MB.")
            if (ExifStripper.isImage(start, mime, name)) throw AttachmentReadError(HaydnErrorCopy.UNREADABLE_PHOTO)
            // It would go as it is, and videos often say where they were made. The ones that this phone can read went the other way.
            if (isVideoFile(start, mime, name)) throw AttachmentReadError(HaydnErrorCopy.UNREADABLE_VIDEO)
            return PendingAttachmentConfirm(conversationId, conversationTitle, name, mime, ByteArray(0), null, large = LargeChoice(uri, sizeOf(context, uri)))
        }
        // Converted before the user confirms the name and the size.
        val smaller = runCatching { if (bytes == null) photoThatFits(resolver, uri, most) else heifToJpeg(bytes, most) }
            .getOrNull() ?: throw AttachmentReadError("Couldn’t read that photo.")
        val preview = decodePhoto(smaller, side = 512, isOwn = true) ?: throw AttachmentReadError("Couldn’t read that photo.")
        val hadPlace = if (bytes != null) ExifStripper.hasPlace(bytes) else runCatching {
            resolver.openInputStream(uri)?.use { ExifInterface(it).getLatLong(FloatArray(2)) }
        }.getOrNull() == true
        return PendingAttachmentConfirm(conversationId, conversationTitle, "${name.substringBeforeLast('.')}.jpg", "image/jpeg", smaller, preview, hadPlace)
    }
    if (bytes.isEmpty()) throw AttachmentReadError("That file is empty. Choose another file.")
    val preview = if (!keyboardGif && mime.startsWith("image/")) {
        decodePhoto(bytes, side = 512, isOwn = true) ?: run {
            bytes.fill(0)
            // Sending would refuse it too, because Haydn can't remove what may be hidden in it.
            throw AttachmentReadError(if (isInlinePhotoType(mime)) "Couldn’t read that photo." else HaydnErrorCopy.UNREADABLE_PHOTO)
        }
    } else null
    return PendingAttachmentConfirm(conversationId, conversationTitle, name, mime, bytes, preview, preview != null && ExifStripper.hasPlace(bytes))
}

/** Takes over the bytes. */
private suspend fun PendingAttachmentConfirm.smaller(): PendingAttachmentConfirm {
    val small = smallerPhoto(bytes, mimeType) ?: return this
    bytes.fill(0)
    return copy(fileName = "${fileName.substringBeforeLast('.')}.${small.extension}", mimeType = small.mimeType, bytes = small.bytes)
}

@Composable
private fun HaydnBetaApp(
    activity: MainActivity,
    deepLinkIntentId: Long,
    deepLinkToken: String?,
    onConsumeDeepLink: (Long) -> Unit,
    answeredCall: String?,
    onConsumeAnsweredCall: () -> Boolean,
    onSetSecureScreen: (Boolean) -> Unit,
    onShareText: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember(context) { HaydnAppControllerHolder.get(context) }
    val updates = remember(context) { HaydnAppControllerHolder.updates(context) }
    val servers = remember(context) { HaydnAppControllerHolder.servers(context) }
    val serverList = servers?.list?.collectAsState()?.value
    val state by controller.state.collectAsState()
    LaunchedEffect(controller) {
        // Still open when the screen is only rebuilt, or when the service kept it running.
        if (controller.state.value.storageInitState != StorageInitState.READY) controller.initialize()
    }
    // Android opens the keys a moment after it shows the app again, and doesn't tell anybody.
    if (state.storageInitState == StorageInitState.WAITS_FOR_UNLOCK) LaunchedEffect(controller) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                controller.initialize()
                delay(2_000L)
            }
        }
    }
    // Audit H-04: never flash onboarding/reset screen while protected storage is still initializing!
    if (state.storageInitState == StorageInitState.INITIALIZING) {
        HaydnTheme {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator()
                    Text(
                        "Opening Haydn…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }
        }
        return
    }

    var onboardingBusy by remember { mutableStateOf(false) }
    val session = activity.authSession
    // Keep launchers, deep links, dialogs and foreground work outside the locked composition.
    if (session.requiresUnlock(state) && !onboardingBusy) {
        DisposableEffect(Unit) {
            activity.drafts.clear()
            ChatAlerts.clearUnsent()
            activity.waiting.joinForm.forgetHellos()
            activity.voiceNotes.pause()
            onSetSecureScreen(true)
            onDispose { onSetSecureScreen(false) }
        }
        key(session.generation, state.meAccountIdHex, state.passkeyEnabled, state.passkeyPublicKeyHex) {
            HaydnAuthLockScreen(activity, state, controller) { session.unlock(state.meAccountIdHex) }
        }
        return
    }
    LaunchedEffect(state.meAccountIdHex, state.conversations, state.spaces) {
        activity.drafts.keepOnly(state)
        activity.voiceNotes.keepOnly(state)
    }
    state.accountDeletion?.let {
        AccountDeletionScreen(it, controller)
        return
    }

    val scope = rememberCoroutineScope()
    val voiceNotes = activity.voiceNotes
    val activeCall by controller.activeCall.collectAsState()
    LaunchedEffect(controller) {
        controller.noCallServer.collect { Toast.makeText(activity, NO_CALL_SERVER_TEXT, Toast.LENGTH_LONG).show() }
    }

    val saver = remember(controller) { screenSaver { controller.state.value.activeConversationId } }
    var screen by rememberSaveable(state.meAccountIdHex, stateSaver = saver) { mutableStateOf(BetaScreen.Inbox) }
    var deleteError by remember { mutableStateOf<Pair<String, String>?>(null) }
    /** The channel that is open in Spaces, as the ID of a chat, and its name. */
    var spaceChat by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    val openChatId: () -> String? = {
        when (screen) {
            BetaScreen.Thread -> state.activeConversationId
            BetaScreen.Spaces -> spaceChat?.first
            else -> null
        }
    }
    val voiceNote = voiceNotes.inChat(state.meAccountIdHex, (if (screen == BetaScreen.Spaces) spaceChat?.first else state.activeConversationId).orEmpty())
    val voiceRecorder = voiceNote.recorder
    // Otherwise the note of the chat before would still be there for a moment.
    val voiceDraft by key(voiceRecorder) { voiceRecorder.state.collectAsState() }
    val waiting = activity.waiting
    val spaceInvite = waiting.spaceInvite
    // The lock screen closes everything. What was in this sheet is still there.
    var inviteSheet by rememberSaveable { mutableStateOf(InviteTab.Join.takeIf { waiting.joinForm.input.text.isNotEmpty() }) }
    var searchTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    /** A chat that opens with its members. */
    var membersOf by remember { mutableStateOf<String?>(null) }
    var openingChat by remember { mutableStateOf(false) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var recoveryAuthDialog by remember { mutableStateOf<AuthError?>(null) }
    var showRecoveryKeyBackupSheet by rememberSaveable { mutableStateOf(false) }
    var actionTargetMessageId by rememberSaveable { mutableStateOf<String?>(null) }
    /** The chat and message to forward. From a Space there is only text. */
    var forwarding by remember { mutableStateOf<Pair<BetaConversation?, BetaMessage>?>(null) }
    // The chat and the message in it.
    var editing by remember { mutableStateOf<Pair<String, String>?>(null) }
    var deleting by remember { mutableStateOf<Pair<String, String>?>(null) }
    /** What another app shared, and the chat that was chosen for it. */
    var sharingTo by remember { mutableStateOf<Pair<String, SharedIn>?>(null) }
    val replyTargetMessageId = activity.drafts.replyIn(state.meAccountIdHex, state.activeConversationId)
    var onboardingError by remember { mutableStateOf<String?>(null) }
    val protectedScreens = remember { mutableSetOf<BetaScreen>() }
    // Audit Codex R10-M17: bind invitePreview strictly to (deepLinkIntentId, deepLinkToken)!
    var invitePreviewEntry by remember { mutableStateOf<Triple<Long, String, InvitePreview>?>(null) }
    var pendingRecoveryWords by remember(screen, state.meAccountIdHex) { mutableStateOf<List<String>>(emptyList()) }
    var activeAudioPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var activeAudioSource by remember { mutableStateOf<ByteArrayMediaDataSource?>(null) }
    var activeAudioJob by remember { mutableStateOf<Job?>(null) }
    var audioPlaybackGen by remember { mutableStateOf(0) }
    var activeVoiceMessageId by remember { mutableStateOf<String?>(null) }
    var voicePlaybackLoading by remember { mutableStateOf(false) }
    var voicePlaybackPaused by remember { mutableStateOf(false) }
    var voicePlaybackProgress by remember { mutableStateOf(0f) }
    var voicePlaybackElapsedSecs by remember { mutableStateOf(0) }
    var startingCall by remember { mutableStateOf(false) }
    /** Then nothing is recorded or played, also if it was asked for before. */
    fun callHasMicrophone() = startingCall || controller.activeCall.value.phase.ongoing

    fun canRecord(): Boolean {
        if (callHasMicrophone()) return false
        if (!controller.activeSpaceVoice.value.isIn) return true
        Toast.makeText(context, "Leave the voice channel to record a voice note.", Toast.LENGTH_LONG).show()
        return false
    }
    // Kept for the next voice note too, until the app closes.
    var voicePlaybackSpeed by remember { mutableStateOf(1f) }
    // Audit H-09 / M-14 / R7-M21 / R7-M22 / R7-M23 / R8-M15 / R8-M18: pin destination conversation ID,
    // send-busy guards, rememberSaveable non-secret SAF save identifiers, and prefilled deep-link invite!
    var pendingAttachmentConvoId by remember { mutableStateOf<String?>(null) }
    /** The chat that the system's picker is open for. Turning the phone meanwhile starts this screen again. */
    var pickingFor by rememberSaveable { mutableStateOf<String?>(null) }
    var showGifPicker by remember { mutableStateOf(false) }
    var showAttachmentSheet by remember { mutableStateOf(false) }
    var pendingAttachmentConfirm by remember { mutableStateOf<PendingAttachmentConfirm?>(null) }
    var attachmentSendBusy by remember { mutableStateOf(false) }
    /** Asks before sending photos that say where they were taken. */
    var openingOnce by remember { mutableStateOf(false) }
    var askAboutPlaces by remember { mutableStateOf<(() -> Unit)?>(null) }
    /** The chat that a voice note is for, while the phone asks for the microphone. */
    var pendingVoiceConvoId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingFileSaveConvoId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingFileSaveMsgId by rememberSaveable { mutableStateOf<String?>(null) }
    var inviteProgress by remember { mutableStateOf<String?>(null) }
    var inviteError by remember { mutableStateOf<String?>(null) }
    // The server, and the request to send if the user agrees to contact it.
    var otherServer by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var usernameProgress by remember { mutableStateOf<String?>(null) }
    var usernameError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(usernameError) {
        if (usernameError != null) {
            delay(6_000)
            usernameError = null
        }
    }

    // Keep an explicit publish/remove running even if the user dismisses Settings.
    fun changeUsername(username: String?) {
        if (usernameProgress != null) return
        usernameProgress = if (username == null) "Removing username…" else "Publishing username…"
        usernameError = null
        scope.launch {
            try {
                if (username == null) controller.unpublishExactHandle().getOrThrow()
                else controller.publishExactHandle(username).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: UsernameTakenException) {
                usernameError = "@$username is taken. Try another username."
            } catch (_: Exception) {
                usernameError = if (username == null) {
                    "Couldn’t confirm removal. People may still find you. Try again when online."
                } else {
                    "Couldn’t confirm your username. It may already be public. Check your connection and try again."
                }
            } finally {
                usernameProgress = null
            }
        }
    }

    fun saving(change: suspend () -> Unit) {
        scope.launch { saveOrSay(context, change) }
    }

    fun openChat(id: String, messageId: String? = null) {
        if (openingChat || screen != BetaScreen.Inbox) return
        openingChat = true
        scope.launch {
            try {
                controller.selectConversation(id)
                val loaded = messageId != null && controller.ensureMessageLoadedInThread(id, messageId).getOrNull() == true
                val chat = controller.state.value.activeConversation
                if (screen != BetaScreen.Inbox || chat?.id != id) return@launch
                ChatAlerts.takeUnsent(id)?.let { unsent ->
                    activity.drafts.inChat(controller.state.value.meAccountIdHex, id).edit {
                        if (length > 0) append("\n")
                        append(unsent)
                    }
                }
                searchTarget = if (loaded && chat.messages.any { it.eventIdHex == messageId && !it.hiddenLocally }) {
                    id to messageId
                } else {
                    if (messageId != null) Toast.makeText(context, "Couldn’t load that message.", Toast.LENGTH_SHORT).show()
                    null
                }
                screen = BetaScreen.Thread
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "Couldn’t open this chat.", Toast.LENGTH_SHORT).show()
            } finally {
                openingChat = false
            }
        }
    }

    // From an alert. Behind the app lock, this waits until it is open.
    LaunchedEffect(waiting.chatToOpen, screen, state.isOnboarded, openingChat) {
        val id = waiting.chatToOpen ?: return@LaunchedEffect
        if (!state.isOnboarded || openingChat) return@LaunchedEffect
        if (screen == BetaScreen.Thread && state.activeConversationId == id || state.conversations.none { it.id == id }) {
            if (screen == BetaScreen.Thread && state.activeConversationId == id) {
                ChatAlerts.takeUnsent(id)?.let { unsent ->
                    activity.drafts.inChat(controller.state.value.meAccountIdHex, id).edit {
                        if (length > 0) append("\n")
                        append(unsent)
                    }
                }
            }
            waiting.chatToOpen = null
        }
        else if (screen != BetaScreen.Inbox) screen = BetaScreen.Inbox
        else {
            waiting.chatToOpen = null
            openChat(id)
        }
    }

    fun openJoin(input: String, hello: String? = null) {
        inviteError = null
        waiting.openForm(input, hello)
        inviteSheet = InviteTab.Join
    }

    fun dismissInvites(form: JoinForm = waiting.joinForm) {
        if (!waiting.closeForm(form)) return
        inviteSheet = null
        inviteError = null
    }

    // The controller returns failures directly, and background sync can replace lastError.
    // Keep this action's feedback until retry/dismissal without storing any submitted text.
    /** By the time [action] ends, the sheet can be closed or show another invite. `done` closes only the one it began in. */
    fun runInviteAction(
        progress: String, fallback: String, form: JoinForm = waiting.joinForm, action: suspend (done: () -> Unit) -> Unit,
    ) {
        if (inviteProgress != null) return
        inviteProgress = progress
        inviteError = null
        scope.launch {
            try {
                action { dismissInvites(form) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val problem = when (error) {
                    is java.io.IOException -> whyUnreachable(controller.state.value, error) ?: "Couldn’t reach the server. Check your connection and try again."
                    is IllegalArgumentException -> when {
                        error.message == "Invalid username format" -> HandlePolicy.FORMAT_ERROR
                        error.message == "Invite not found or expired." -> "This invite has expired or is no longer available."
                        error.message?.startsWith("No account found") == true -> "No one uses that username. Check the spelling."
                        else -> fallback
                    }
                    is NotDoneException -> error.userMessage
                    else -> if (error.message == HandlePolicy.CANNOT_SEAL) HandlePolicy.CANNOT_SEAL else fallback
                }
                if (form === waiting.joinForm) inviteError = problem
                else Toast.makeText(context, shortNote(problem), Toast.LENGTH_LONG).show()
            } finally {
                inviteProgress = null
            }
        }
    }

    fun sendInviteRequest(code: String, intro: String, allowServer: String? = null, form: JoinForm = waiting.joinForm) {
        runInviteAction("Sending request…", "Couldn’t verify this invite. Ask your friend for the full link.", form) { done ->
            try {
                if (!controller.reserveInvite(code, intro, allowServer).getOrThrow()) {
                    throw NotDoneException("This link is no longer available. Ask your friend for a new one.")
                }
                done()
            } catch (other: OtherServerException) {
                otherServer = other.server to { sendInviteRequest(code, intro, other.server, form) }
            }
        }
    }

    fun sendUsernameRequest(username: String, intro: String, allowServer: String? = null, form: JoinForm = waiting.joinForm) {
        runInviteAction("Sending request…", "Couldn’t send your request. Check the username and try again.", form) { done ->
            try {
                if (!controller.sendHandleContactRequest(username, intro, allowServer).getOrThrow()) {
                    throw NotDoneException(
                        controller.state.value.lastError?.takeIf { it.contains("’s inbox is full") }
                            ?: "This username is no longer available. Check with your friend.",
                    )
                }
                done()
                if (controller.state.value.lastSyncLabel == HaydnErrorCopy.ALREADY_ASKED) {
                    Toast.makeText(context, HaydnErrorCopy.ALREADY_ASKED, Toast.LENGTH_LONG).show()
                }
            } catch (other: OtherServerException) {
                otherServer = other.server to { sendUsernameRequest(username, intro, other.server, form) }
            }
        }
    }

    fun releaseActiveAudio() {
        audioPlaybackGen += 1
        activeAudioJob?.cancel()
        activeAudioJob = null
        runCatching { activeAudioPlayer?.release() }
        activeAudioPlayer = null
        runCatching { activeAudioSource?.close() }
        activeAudioSource = null
        activeVoiceMessageId = null
        voicePlaybackLoading = false
        voicePlaybackPaused = false
        voicePlaybackProgress = 0f
        voicePlaybackElapsedSecs = 0
    }

    fun playbackFailed(why: Throwable? = null) {
        releaseActiveAudio()
        val waits = why?.takeIf { HaydnErrorCopy.search(it) == FileSearch.WAITS }?.let(HaydnErrorCopy::download)
        Toast.makeText(context, waits ?: "Couldn’t play this voice note. Please try again.", Toast.LENGTH_SHORT).show()
    }

    /** Only while playing: giving a paused player a speed starts it again. */
    fun MediaPlayer.applySpeed() {
        playbackParams = playbackParams.setSpeed(voicePlaybackSpeed)
    }

    fun cycleVoiceSpeed() {
        voicePlaybackSpeed = nextVoiceSpeed(voicePlaybackSpeed)
        if (!voicePlaybackPaused && !voicePlaybackLoading) runCatching { activeAudioPlayer?.applySpeed() }
    }

    fun toggleVoicePlayback(chatId: String, msgId: String) {
        val convo = state.chatWithFiles(chatId) ?: return
        fun canPlay() = !callHasMicrophone() && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            openChatId() == chatId && listOfNotNull(controller.state.value.messageIn(chatId, msgId)).playableForMs(msgId, PlatformCrypto.nowEpochMillis()) > 0

        if (!canPlay()) return
        if (activeVoiceMessageId == msgId) {
            if (voicePlaybackLoading) return
            val player = activeAudioPlayer ?: return playbackFailed()
            runCatching {
                if (voicePlaybackPaused) {
                    player.start()
                    player.applySpeed()
                } else player.pause()
                voicePlaybackPaused = !voicePlaybackPaused
            }.onFailure { playbackFailed() }
            return
        }

        // Invalidate the previous download and reset timing before starting another note.
        releaseActiveAudio()
        val message = state.messageIn(chatId, msgId) ?: return playbackFailed()
        val file = message.file ?: return playbackFailed()
        val myGen = audioPlaybackGen
        activeVoiceMessageId = msgId
        voicePlaybackLoading = true
        activeAudioJob = scope.launch {
            try {
                val decryptedAudio = controller.loadFile(convo.coppiceGroupIdHex, file).getOrThrow()
                if (myGen != audioPlaybackGen || !isActive || !canPlay()) {
                    decryptedAudio.fill(0)
                    if (myGen == audioPlaybackGen) releaseActiveAudio()
                    return@launch
                }

                // Take ownership before constructing the player so even setup failures wipe the bytes.
                val source = ByteArrayMediaDataSource(decryptedAudio)
                activeAudioSource = source
                val player = MediaPlayer()
                activeAudioPlayer = player
                fun isCurrent() = myGen == audioPlaybackGen && activeAudioPlayer === player
                player.setDataSource(source)
                player.setOnPreparedListener {
                    if (!isCurrent()) return@setOnPreparedListener
                    if (!canPlay()) {
                        releaseActiveAudio()
                        return@setOnPreparedListener
                    }
                    runCatching {
                        player.start()
                        player.applySpeed()
                        voicePlaybackLoading = false
                    }.onFailure { playbackFailed() }
                }
                player.setOnCompletionListener {
                    if (isCurrent()) releaseActiveAudio()
                }
                player.setOnErrorListener { _, _, _ ->
                    if (isCurrent()) playbackFailed()
                    true
                }
                player.prepareAsync()
            } catch (e: Exception) {
                if (myGen == audioPlaybackGen) {
                    if (isActive && canPlay()) playbackFailed(e) else releaseActiveAudio()
                }
                if (e is CancellationException) throw e
            }
        }
    }

    // Stops with its message, also when that expires or is hidden meanwhile.
    val playingMessage = activeVoiceMessageId?.let { state.messageIn(openChatId(), it) }
    LaunchedEffect(activeVoiceMessageId, playingMessage) {
        val playing = activeVoiceMessageId ?: return@LaunchedEffect
        delay(listOfNotNull(playingMessage).playableForMs(playing, PlatformCrypto.nowEpochMillis()))
        releaseActiveAudio()
    }

    LaunchedEffect(activeVoiceMessageId, voicePlaybackPaused, voicePlaybackLoading) {
        if (activeVoiceMessageId == null || voicePlaybackPaused || voicePlaybackLoading) return@LaunchedEffect
        val player = activeAudioPlayer ?: return@LaunchedEffect
        while (isActive && activeAudioPlayer === player && !voicePlaybackPaused) {
            runCatching {
                val position = player.currentPosition.coerceAtLeast(0)
                val duration = player.duration
                // The waveform has 20 bars, so only a new bar needs a redraw.
                voicePlaybackProgress = if (duration > 0) ((position * 20L / duration + 0.5f) / 20f).coerceIn(0f, 1f) else 0f
                voicePlaybackElapsedSecs = position / 1000
            }.onFailure {
                playbackFailed()
                return@LaunchedEffect
            }
            delay(100)
        }
    }

    var microphoneRefused by rememberSaveable { mutableStateOf(false) }
    if (microphoneRefused) AlertDialog(
        onDismissRequest = { microphoneRefused = false },
        title = { Text("Allow the microphone?") },
        text = { Text("Haydn needs it to record voice notes. In the phone’s settings for Haydn, open Permissions and allow Microphone.") },
        confirmButton = {
            TextButton({
                microphoneRefused = false
                openAppSettings(context)
            }, Modifier.heightIn(min = 48.dp)) { Text("Open settings") }
        },
        dismissButton = { TextButton({ microphoneRefused = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        // Audit H-08: only start recording if user is still on the exact pinned Thread screen!
        if (granted && pendingVoiceConvoId != null && pendingVoiceConvoId == openChatId() && canRecord()) {
            voiceNote.start()
        }
        // Android doesn't ask again after the second refusal, and then only the settings help.
        if (!granted) {
            if (activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                Toast.makeText(context, "Allow microphone access to record voice notes.", Toast.LENGTH_LONG).show()
            } else microphoneRefused = true
        }
        pendingVoiceConvoId = null
    }

    var pendingCall by rememberSaveable { mutableStateOf<CallAction?>(null) }
    fun performCall(action: CallAction) {
        if (startingCall ||
            !action.available(controller.state.value, controller.activeCall.value, screen == BetaScreen.Thread)
        ) return
        if (action.permissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
            val message = if (action.video) "Allow microphone and camera access for video calls."
            else "Allow microphone access for audio calls."
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            return
        }
        startingCall = true
        scope.launch {
            try {
                releaseActiveAudio()
                voiceNotes.letGo()
                action.perform(controller)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = if (error.message?.contains("No server is available to hide") == true) {
                    NO_CALL_SERVER_TEXT
                } else if (error.message == GROUP_CALL_NEEDS_SERVER) GROUP_CALL_NEEDS_SERVER
                else "Couldn’t connect the call. Check your connection and try again."
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            } finally {
                startingCall = false
            }
        }
    }

    val callPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val action = pendingCall
        pendingCall = null
        if (action != null) performCall(action)
    }

    fun requestCall(action: CallAction) {
        if (pendingCall != null || startingCall ||
            !action.available(controller.state.value, controller.activeCall.value, screen == BetaScreen.Thread)
        ) return
        val missing = action.permissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) performCall(action)
        else {
            pendingCall = action
            callPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> /* Generic lock-screen alerts activate automatically once granted */ }

    // Audit R7-M22 / R8-M18 / Codex R9-L04 / Codex R10-L03: survive Activity recreation via non-secret (convoId, msgId),
    // await controller initialization before resolving protected metadata, and guarantee NonCancellable IO cleanup on error/cancel!
    val saveFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val convoId = pendingFileSaveConvoId
        val msgId = pendingFileSaveMsgId
        pendingFileSaveConvoId = null
        pendingFileSaveMsgId = null
        if (uri == null) return@rememberLauncherForActivityResult
        val locked = session.requiresUnlock(controller.state.value)
        if (convoId == null || msgId == null || locked) {
            // The lock screen ends `scope`.
            activity.lifecycleScope.launch {
                val cleaned = removeUnfinishedDocument(context, uri, began = false)
                val why = if (locked) "Haydn was locked meanwhile, so the file wasn’t saved." else "Couldn’t finish saving."
                sayNotSaved(context, "$why Tap “Save file” again.", cleaned)
            }
            return@rememberLauncherForActivityResult
        }
        // Goes on when the phone is turned. The activity is another one then.
        val app = context.applicationContext
        activity.keyBackupExport.viewModelScope.launch {
            val document = DocumentWrite()
            var cleanedAlready = false
            try {
                if (controller.state.value.storageInitState == StorageInitState.INITIALIZING) {
                    runCatching {
                        controller.state.first { it.storageInitState != StorageInitState.INITIALIZING }
                    }
                }
                // Android may have closed the app while the user chose a place, and an old message isn't loaded any more.
                if (SpaceChat.of(convoId) == null) controller.ensureMessageLoadedInThread(convoId, msgId)
                val convo = controller.state.value.chatWithFiles(convoId)
                val targetMsg = controller.state.value.messageIn(convoId, msgId)
                if (convo != null && targetMsg?.largeFileIdHex != null) {
                    var began = false
                    val saved = controller.saveLarge(msgId, { app.contentResolver.openOutputStream(uri, "wt") }) { began = true }
                    if (saved.isFailure) {
                        cleanedAlready = true
                        sayNotSaved(app, "Couldn’t save the file. Check your free space or choose another folder.", removeUnfinishedDocument(app, uri, began))
                    } else {
                        cleanedAlready = true
                        Toast.makeText(app, "File saved", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val file = targetMsg?.file
                val fileName = targetMsg?.fileName
                if (convo == null || file == null || fileName.isNullOrBlank()) {
                    Toast.makeText(app, "Couldn’t find the file details. Open the chat and try again.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                val res = controller.loadFile(convo.coppiceGroupIdHex, file)
                res.onSuccess { decrypted ->
                    runCatching { document.write(decrypted) { app.contentResolver.openOutputStream(uri, "wt") } }
                    decrypted.fill(0)
                    if (document.whole) {
                        // Without its name: this also shows over other apps.
                        Toast.makeText(app, "File saved", Toast.LENGTH_SHORT).show()
                    } else {
                        val cleaned = removeUnfinishedDocument(app, uri, document.began)
                        cleanedAlready = true
                        sayNotSaved(app, "Couldn’t save the file. Check your free space or choose another folder.", cleaned)
                    }
                }.onFailure { err ->
                    val cleaned = removeUnfinishedDocument(app, uri, document.began)
                    cleanedAlready = true
                    sayNotSaved(app, HaydnErrorCopy.download(err), cleaned)
                }
            } finally {
                if (!document.whole && !cleanedAlready) removeUnfinishedDocument(app, uri, document.began)
            }
        }
    }

    fun saveFile(chatId: String, messageId: String, name: String) {
        pendingFileSaveConvoId = chatId
        pendingFileSaveMsgId = messageId
        try {
            saveFileLauncher.launch(name)
        } catch (_: ActivityNotFoundException) {
            pendingFileSaveConvoId = null
            pendingFileSaveMsgId = null
            Toast.makeText(context, "Couldn’t open the picker.", Toast.LENGTH_SHORT).show()
        }
    }

    fun tapLargeFile(chat: BetaConversation?, messageId: String) {
        if (controller.state.value.largeFiles[messageId]?.state == LargeFileState.HERE) {
            val name = chat?.messages?.firstOrNull { it.eventIdHex == messageId }?.fileName ?: return
            return saveFile(chat.id, messageId, name)
        }
        scope.launch {
            controller.getLargeFile(messageId).onFailure { Toast.makeText(context, sendError(it, "Couldn’t get that file. Try again."), Toast.LENGTH_LONG).show() }
        }
    }

    // A system picker pauses the Activity. Only leaving this chat or channel invalidates its destination.
    val readOnly = state.activeConversation?.let { it.isReadOnlyArchive || it.trustStatus == BetaTrustStatus.KEY_CHANGED } == true
    val attachmentThreadId = when (screen) {
        BetaScreen.Thread -> state.activeConversation?.id.takeIf { !readOnly }
        BetaScreen.Spaces -> spaceChat?.first
        else -> null
    }.takeIf { state.isOnboarded }
    val pickerScope = key(attachmentThreadId) { rememberCoroutineScope() }

    fun openAttachmentSheet(gifs: Boolean) {
        // While the last photo is still on its way, the next one can be chosen. It waits above the text field.
        if (pendingAttachmentConvoId != null || pendingAttachmentConfirm != null || gifs && attachmentSendBusy) return
        pendingAttachmentConvoId = attachmentThreadId ?: return
        showGifPicker = gifs
        showAttachmentSheet = !gifs
    }

    fun dismissAttachmentSheet() {
        showGifPicker = false
        showAttachmentSheet = false
        pendingAttachmentConvoId = null
    }

    fun clearAttachment() {
        pendingAttachmentConfirm?.bytes?.fill(0)
        pendingAttachmentConfirm = null
    }

    DisposableEffect(attachmentThreadId) {
        onDispose {
            dismissAttachmentSheet()
            // Once sent, the controller owns the same buffer until sendAttachment's finally block.
            if (!attachmentSendBusy) clearAttachment()
        }
    }

    /** Goes on when the phone is turned. Takes over the bytes of [file]. */
    fun sendInBackground(file: PendingAttachmentConfirm) {
        attachmentSendBusy = true
        // Enter the cleanup block before leaving the app can cancel it.
        activity.drafts.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val problem = file.large?.let { large ->
                    controller.sendLarge(context.applicationContext, file.conversationId, file.fileName, file.mimeType, large)
                        .exceptionOrNull()?.let { sendError(it, "Couldn’t send that file. Choose it again.") }
                } ?: if (file.large != null) null else controller.sendFileAndCheck(activity.drafts, file.conversationId, file.fileName, file.mimeType, file.bytes)
                problem?.let { Toast.makeText(context.applicationContext, it, Toast.LENGTH_LONG).show() }
            } finally {
                file.bytes.fill(0)
                // Another one may be waiting for an answer by now.
                if (pendingAttachmentConfirm === file) clearAttachment()
                attachmentSendBusy = false
            }
        }
    }

    fun photosIn(chatId: String) = activity.drafts.photosIn(state.meAccountIdHex, chatId)

    /** One after the other, with [words] below the last one. Those that didn't go stay where they are, and so does the text. */
    fun sendPhotos(chatId: String, words: String, asked: Boolean = false, done: () -> Unit) {
        val chosen = photosIn(chatId)
        val photos = chosen.list
        val once = chosen.viewOnce
        if (attachmentSendBusy || photos.isEmpty()) return
        if (!asked && state.tellAboutPhotoPlaces && photos.any { it.hadPlace }) {
            askAboutPlaces = { sendPhotos(chatId, words, asked = true, done) }
            return
        }
        attachmentSendBusy = true
        val app = context.applicationContext
        val fits = words.encodeToByteArray().size <= HaydnEvent.MAX_CAPTION_BYTES
        activity.drafts.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            fun say(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            try {
                val all = photos.toList()
                for (photo in all) {
                    // Taken back meanwhile.
                    if (photo !in photos) continue
                    val caption = if (photo === all.last() && fits) words else ""
                    if (photo.isVideo) {
                        val problem = controller.sendChosenVideo(app, activity.drafts, chatId, photo, chosen, caption, mostAtOnce(chatId), controller.state.value.videoRoomIn(chatId)) { video, text ->
                            controller.state.value.tooLargeFor(chatId, video.size) ?: controller.sendLargeFile(chatId, video.name, video.mimeType, video.size, text, withContext(Dispatchers.IO) { videoLook(video) }) { part, at, length ->
                                withContext(Dispatchers.IO) { video.read(part, at, length) }
                            }.exceptionOrNull()?.let { HaydnErrorCopy.send(it, "Couldn’t send your video. Check the chat before trying again.") }
                        }
                        // The user stopped it, so there is nothing to say.
                        if (problem != null) return@launch if (problem.isEmpty()) Unit else say(problem)
                        photos.remove(photo)
                        continue
                    }
                    val file = withContext(Dispatchers.IO) { loadAttachment(app, photo.uri, chatId, "") }.let { if (chosen.original) it else it.smaller() }
                    val problem = try {
                        controller.sendFileAndCheck(activity.drafts, chatId, file.fileName, file.mimeType, file.bytes, caption, once)
                    } finally {
                        file.bytes.fill(0)
                    }
                    if (problem != null) return@launch say(problem)
                    photos.remove(photo)
                }
                chosen.viewOnce = false
                chosen.original = false
                if (!fits) controller.sendTextAndCheck(chatId, words)?.let { return@launch say(it) }
                done()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                say((error as? AttachmentReadError)?.userMessage ?: HaydnErrorCopy.send(error, "Couldn’t read that. Choose it again."))
            } finally {
                attachmentSendBusy = false
            }
        }
    }

    fun onAttachmentPicked(uris: List<Uri>, threadId: String?, scope: CoroutineScope) {
        val targetId = pickingFor
        pickingFor = null
        if (uris.isNotEmpty() && session.requiresUnlock(controller.state.value)) {
            // The lock screen takes over in a moment, and nothing of an open chat outlives it.
            dismissAttachmentSheet()
            Toast.makeText(context, "Haydn was locked meanwhile. Unlock it, then choose the file again.", Toast.LENGTH_LONG).show()
            return
        }
        val title = if (screen == BetaScreen.Spaces) spaceChat?.second else state.activeConversation?.title
        if (uris.isEmpty() || targetId == null || targetId != threadId || openChatId() != targetId || title == null) {
            dismissAttachmentSheet()
            if (uris.isNotEmpty()) Toast.makeText(context, "That didn’t work. Choose the file again.", Toast.LENGTH_LONG).show()
            return
        }
        pendingAttachmentConvoId = targetId
        scope.launch {
            // Keep ownership across the cancellable IO-to-main handoff until the dialog takes over.
            var loaded: PendingAttachmentConfirm? = null
            try {
                for (uri in uris) {
                    val video = withContext(Dispatchers.IO) { chosenVideoAt(context, uri) }
                    if (openChatId() != targetId) return@launch
                    if (video != null) {
                        val photos = photosIn(targetId).list
                        if (photos.size >= MOST_PHOTOS) {
                            Toast.makeText(context, "You can send $MOST_PHOTOS photos at once.", Toast.LENGTH_LONG).show()
                            break
                        }
                        photos.add(video)
                        continue
                    }
                    withContext(Dispatchers.IO) { loaded = loadAttachment(context, uri, targetId, title) }
                    if (openChatId() != targetId) return@launch
                    val file = requireNotNull(loaded)
                    if (file.preview != null) {
                        // Waits above the text field, for more of them and for a few words.
                        val photos = photosIn(targetId).list
                        if (photos.size >= MOST_PHOTOS) {
                            Toast.makeText(context, "You can send $MOST_PHOTOS photos at once.", Toast.LENGTH_LONG).show()
                            break
                        }
                        photos.add(ChosenPhoto(uri, file.preview, file.hadPlace))
                        file.bytes.fill(0)
                        loaded = null
                        continue
                    }
                    file.large?.let { large -> controller.state.value.tooLargeFor(targetId, large.sizeBytes)?.let { throw AttachmentReadError(it) } }
                    clearAttachment()
                    loaded = null
                    if (state.askBeforeFiles || attachmentSendBusy) pendingAttachmentConfirm = file else sendInBackground(file)
                    break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = (error as? AttachmentReadError)?.userMessage ?: "Couldn’t read that file."
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            } finally {
                loaded?.bytes?.fill(0)
                if (pendingAttachmentConvoId == targetId) pendingAttachmentConvoId = null
            }
        }
    }

    // Capture the thread and scope in the lambda. Compose keeps the first `::onAttachmentPicked` it sees,
    // which still holds the values from before a chat was open.
    val photoPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MOST_PHOTOS)) {
        onAttachmentPicked(it, attachmentThreadId, pickerScope)
    }
    val filePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {
        onAttachmentPicked(listOfNotNull(it), attachmentThreadId, pickerScope)
    }

    fun launchPicker(launch: () -> Unit) {
        if (!showAttachmentSheet && !showGifPicker) return
        showGifPicker = false
        showAttachmentSheet = false
        pickingFor = pendingAttachmentConvoId
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            pickingFor = null
            pendingAttachmentConvoId = null
            Toast.makeText(context, "Couldn’t open the picker.", Toast.LENGTH_SHORT).show()
        }
    }

    // Once the chosen chat is open, it goes the same way as something picked there.
    LaunchedEffect(sharingTo, attachmentThreadId) {
        val (chat, shared) = sharingTo ?: return@LaunchedEffect
        if (chat != attachmentThreadId) return@LaunchedEffect
        sharingTo = null
        if (shared.files.isNotEmpty()) {
            pickingFor = chat
            onAttachmentPicked(shared.files, chat, pickerScope)
        }
    }

    suspend fun receiveKeyboardGif(targetId: String, uri: Uri) {
        if (attachmentSendBusy || pendingAttachmentConfirm != null || pendingAttachmentConvoId != null ||
            openChatId() != targetId
        ) return
        attachmentSendBusy = true
        var loaded: PendingAttachmentConfirm? = null
        var sending = false
        try {
            withContext(Dispatchers.IO) {
                loaded = loadAttachment(context, uri, targetId, "", keyboardGif = true)
            }
            if (openChatId() != targetId) return
            sending = true
            sendInBackground(requireNotNull(loaded))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = (error as? AttachmentReadError)?.userMessage ?: "Couldn’t read that GIF."
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        } finally {
            if (!sending) {
                loaded?.bytes?.fill(0)
                attachmentSendBusy = false
            }
        }
    }

    fun sendAttachment(pending: PendingAttachmentConfirm) {
        if (attachmentSendBusy || pendingAttachmentConfirm !== pending ||
            openChatId() != pending.conversationId
        ) return
        sendInBackground(pending)
    }

    fun startVoiceNote(chatId: String?) {
        // The chat may be gone while its screen is still open.
        if (chatId == null || openChatId() != chatId || !canRecord()) return
        if (voiceNote.sending) {
            Toast.makeText(context.applicationContext, "Your last voice note is still being sent.", Toast.LENGTH_SHORT).show()
            return
        }
        if (voiceNote.exists) {
            Toast.makeText(context.applicationContext, "Send or delete this voice note first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            voiceNote.start()
        } else {
            pendingVoiceConvoId = chatId
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    @Composable
    fun SendingFile() {
        val work = attachmentThreadId?.let { photosIn(it).work }
        if (work != null) return PreparingVideo(work)
        HaydnReveal(attachmentSendBusy && pendingAttachmentConfirm == null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("Sending…", style = MaterialTheme.typography.labelLarge)
            }
        }
    }

    @Composable
    fun ChosenPhotos() {
        val chat = attachmentThreadId ?: return
        val chosen = photosIn(chat)
        HaydnReveal(chosen.list.isNotEmpty()) { ChosenPhotosRow(chosen, enabled = !attachmentSendBusy, canBeOnce = SpaceChat.of(chat) == null && chat != NOTES_CHAT) }
    }

    @Composable
    fun VoiceNoteBar() {
        key(voiceRecorder) { VoiceRecorderBar(
            draft = voiceDraft,
            sendBusy = voiceNote.sending,
            onPause = { voiceRecorder.pauseRecording() },
            onResume = { voiceRecorder.resumeRecording() },
            onStopForReview = { voiceRecorder.stopForReview() },
            onToggleReviewPlay = { if (!callHasMicrophone()) voiceRecorder.toggleReviewPlayback() },
            onSend = {
                // Audit R2-M09, H-08, R4-M15, R7-M21: read finalized bytes on Dispatchers.IO,
                // and discard ONLY matching recordingId!
                if (voiceNote.sending) return@VoiceRecorderBar
                val targetId = openChatId() ?: return@VoiceRecorderBar
                val recId = voiceDraft.recordingId
                val reply = activity.drafts.replyIn(state.meAccountIdHex, targetId)
                fun sent() {
                    activity.drafts.endReply(reply)
                    if (voiceRecorder.state.value.recordingId == recId) voiceRecorder.discard()
                }
                fun say(text: String) = Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
                voiceNote.send(voiceNotes.viewModelScope) {
                    var ownedAudioBytes: ByteArray? = null
                    try {
                        val finalized = voiceRecorder.readFinalizedBytesAsync(recId) ?: return@send
                        ownedAudioBytes = finalized.first
                        val problem = controller.sendVoiceAndCheck(targetId, finalized.first, finalized.second, finalized.third)
                        if (problem == null) sent() else say(problem)
                    } finally {
                        // Audit Codex R9-L03: guarantee unconsumed audio buffer zeroization on cancellation!
                        ownedAudioBytes?.fill(0)
                    }
                }
            },
            onDiscard = voiceNote::discard,
        ) }
    }

    // Schedule periodic WorkManager background catch-up once onboarded, request POST_NOTIFICATIONS on Android 13+,
    // but not on top of the last step of the setup.
    val settingUp = onboardingBusy || session.offersLock
    LaunchedEffect(state.isOnboarded, settingUp) {
        if (state.isOnboarded) {
            HaydnSyncWorker.schedule(context)
            if (!settingUp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val hasNotif = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasNotif) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    suspend fun confirmRecoveryAction(title: String, subtitle: String): Boolean {
        val result = authenticateForLoginOrLinking(activity, state, AuthAction.RECOVERY_WORDS, title, subtitle)
        result.onFailure {
            val authError = it as? AuthError
            if (authError?.offerSettings == true) {
                recoveryAuthDialog = authError
            } else {
                val problem = if (authError?.passkeyLost == true) "Fingerprints changed, so your passkey stopped. Your 24 words turn it off."
                else authError?.userMessage ?: "Couldn’t confirm your identity."
                Toast.makeText(context, problem, Toast.LENGTH_LONG).show()
            }
        }
        return result.isSuccess
    }

    fun openRecovery() {
        scope.launch {
            if (!confirmRecoveryAction("Recovery words", "Confirm your identity to open your recovery words.")) return@launch
            showSettingsSheet = false
            screen = BetaScreen.Recovery
        }
    }

    LaunchedEffect(screen, showSettingsSheet) {
        CrashTrail.step(
            when {
                showSettingsSheet || screen == BetaScreen.Devices -> CrashStep.SETTINGS
                screen == BetaScreen.Recovery -> CrashStep.WORDS
                screen == BetaScreen.Thread -> CrashStep.CHAT
                screen == BetaScreen.Spaces -> CrashStep.SPACES
                else -> CrashStep.CHATS
            },
        )
    }

    LaunchedEffect(screen) {
        if (screen == BetaScreen.Recovery) {
            // The phone can lock at any moment, and then nothing can be read. The screen says so.
            val words = try {
                controller.readPendingRecoveryWords()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            if (screen == BetaScreen.Recovery && state.sameAuthAs(controller.state.value)) pendingRecoveryWords = words
        } else {
            showRecoveryKeyBackupSheet = false
        }
    }

    // Audit R7-M23 / Codex R9-L05 / Codex R10-M17: clear stale preview IMMEDIATELY whenever deepLinkIntentId or token
    // changes, store preview paired with its exact (intentId, token), and never race onboarding completion!
    LaunchedEffect(deepLinkIntentId, deepLinkToken, state.isOnboarded, onboardingBusy) {
        if (deepLinkToken.isNullOrBlank() || deepLinkIntentId <= 0L) {
            invitePreviewEntry = null
            return@LaunchedEffect
        }
        if (invitePreviewEntry?.first != deepLinkIntentId || invitePreviewEntry?.second != deepLinkToken) {
            invitePreviewEntry = null
        }
        if (!state.isOnboarded) {
            val loadedPreview = controller.previewInvite(deepLinkToken).getOrNull()
            invitePreviewEntry = loadedPreview?.let { Triple(deepLinkIntentId, deepLinkToken, it) }
        } else if (!onboardingBusy) {
            openJoin(deepLinkToken)
            onConsumeDeepLink(deepLinkIntentId)
        }
    }

    val inCall = activeCall.phase.ongoing
    val inVoiceChannel by remember(controller) {
        controller.activeSpaceVoice.map { it.isIn }.distinctUntilChanged()
    }.collectAsState(false)
    LaunchedEffect(state.isOnboarded, state.stayConnected, inCall, inVoiceChannel) {
        if (state.isOnboarded && (state.stayConnected || inCall || inVoiceChannel)) HaydnConnectionService.start(context)
    }

    // Answered from the notification: the same checks as the button on the call screen.
    LaunchedEffect(answeredCall) {
        val callId = answeredCall ?: return@LaunchedEffect
        // Answered on the lock screen: the call itself only arrives now that the phone is unlocked.
        val call = withTimeoutOrNull(15_000L) {
            controller.activeCall.first { it.phase == CallPhase.INCOMING_RINGING && (callId.isEmpty() || it.callIdHex == callId) }
        }
        if (onConsumeAnsweredCall() && call != null) requestCall(CallAction.Answer(call.callIdHex, call.videoEnabled))
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { controller.hideExpiredMessages() }
    }

    // Audit R8-M14: run foreground polling STRICTLY inside Lifecycle.State.RESUMED so stopped/backgrounded
    // Activities never silently poll or suppress WorkManager lock-screen notifications!
    LaunchedEffect(lifecycleOwner, state.isOnboarded, state.relayUrls) {
        if (!state.isOnboarded) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var consecutiveOfflinePolls = 0
            var enrollingPolls = 0
            val hurried = QuickAnswers()
            HaydnConnectionService.screens.whileInFront { HaydnAlerts.clearUnread(context); while (isActive) {
                val returns = NetworkWatch.returns.value
                val online = NetworkWatch.online.value
                controller.syncNow()
                val latest = controller.state.value
                val phase = controller.activeCall.value.phase
                val inActiveThread = screen == BetaScreen.Thread
                val invitesSheetOpen = inviteSheet != null
                val enrolling = SyncPollingPolicy.hasActiveEnrollment(latest)
                enrollingPolls = if (enrolling) enrollingPolls + 1 else 0
                consecutiveOfflinePolls = if (latest.relayConnected) 0 else consecutiveOfflinePolls + 1
                val delayMs = SyncPollingPolicy.nextDelayMs(
                    inActiveThread = inActiveThread,
                    hasActiveCall = phase != CallPhase.IDLE && phase != CallPhase.ENDED,
                    invitesSheetOpen = invitesSheetOpen,
                    hasPendingWork = SyncPollingPolicy.hasPendingWork(latest, System.currentTimeMillis()),
                    hasActiveEnrollment = enrolling,
                    enrollingPolls = enrollingPolls,
                    relayConnected = latest.relayConnected,
                    consecutiveOfflinePolls = consecutiveOfflinePolls,
                )
                // Then a server answers as soon as there is something new.
                val mayHold = latest.relayConnected && (phase == CallPhase.IDLE || phase == CallPhase.ENDED)
                // Only interrupt the wait, never an in-flight sync. Compare with the values
                // above so a change just before collection starts still wakes the loop.
                merge(
                    flow {
                        val askedAtMs = SystemClock.elapsedRealtime()
                        delay(if (mayHold && controller.awaitNews(lookEveryMs = delayMs)) hurried.pauseMs(askedAtMs, delayMs) else delayMs)
                        emit(true)
                    },
                    // Setting up a chat takes many steps on two phones, so it doesn't rely on that alone.
                    flow { delay(if (enrolling) maxOf(delayMs, 3_000L) else Long.MAX_VALUE); emit(true) },
                    controller.activeCall.map { it.phase }.dropWhile { it == phase }.map { true },
                    NetworkWatch.online.dropWhile { it == online }.map { true },
                    snapshotFlow { screen == BetaScreen.Thread }.dropWhile { it == inActiveThread },
                    snapshotFlow { inviteSheet != null }.dropWhile { it == invitesSheetOpen },
                    NetworkWatch.returns.dropWhile { it == returns }.map { true },
                    controller.state.map { it.relayConnected }.dropWhile { it == latest.relayConnected },
                    controller.state.map { SyncPollingPolicy.hasActiveEnrollment(it) }.dropWhile { it == enrolling },
                ).first { it }
            } }
        }
    }

    LaunchedEffect(voiceRecorder, voiceDraft.phase) {
        while (voiceDraft.phase == VoiceDraftState.Phase.RECORDING) {
            voiceRecorder.sampleAmplitudeTick()
            delay(200)
        }
    }

    // Audit H-08, M-14, R7-M19, R8-M14: track foreground visible Thread ONLY while lifecycle is RESUMED!
    LaunchedEffect(screen, state.activeConversationId, spaceChat?.first) {
        if (screen != BetaScreen.Thread) searchTarget = null
        val isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        controller.setForegroundThread(if (isResumed && screen == BetaScreen.Thread) state.activeConversationId else null)
        releaseActiveAudio()
        voiceNotes.pause()
        if (screen != BetaScreen.Thread) activity.drafts.forgetReply()
    }

    // The recorder must not keep running when the composer becomes read-only.
    LaunchedEffect(readOnly) {
        if (readOnly) {
            voiceNotes.pause()
            activity.drafts.forgetReply()
        }
    }

    // Audit H-08, M-14, L-03, R7-M19: clear foreground thread on ON_PAUSE, restore on ON_RESUME,
    // stop recording, cancel/zeroize audio, and clear transient recovery words on ON_STOP!
    DisposableEffect(lifecycleOwner, screen, state.activeConversationId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    // After a while away, the lock screen is about to replace the chat. Nobody has read anything until it is gone.
                    val shown = screen == BetaScreen.Thread && !activity.authSession.requiresUnlock(controller.state.value)
                    controller.setForegroundThread(if (shown) state.activeConversationId else null)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    controller.setForegroundThread(null)
                }
                Lifecycle.Event.ON_STOP -> {
                    controller.setForegroundThread(null)
                    controller.saveOpenChat()
                    // The microphone stops, but what was said stays as a draft.
                    voiceNotes.pause()
                    pendingRecoveryWords = emptyList()
                    if (screen == BetaScreen.Recovery) screen = BetaScreen.Inbox
                    releaseActiveAudio()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            controller.setForegroundThread(null)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            voiceNotes.pause()
            releaseActiveAudio()
        }
    }

    // The controller commits the account before the first username publication attempt finishes. A call doesn't wait for the last step.
    if (!state.isOnboarded || onboardingBusy || session.offersLock && !inCall) {
        val matchedInvitePreview = invitePreviewEntry?.takeIf {
            it.first == deepLinkIntentId && it.second == deepLinkToken
        }?.third
        var lockMissing by remember { mutableStateOf(screenLockMissing(context)) }
        LifecycleResumeEffect(Unit) {
            lockMissing = screenLockMissing(context)
            onPauseOrDispose {}
        }
        HaydnOnboardingScreen(
            initialInviteToken = deepLinkToken,
            invitePreview = matchedInvitePreview,
            // Audit Codex R10-H03: preserve FULL multi-operator relayUrls list (NEVER truncate via firstOrNull()!)
            defaultRelayUrl = state.relayUrls.joinToString(", ").ifBlank { "http://127.0.0.1:8787" },
            proxy = state.socks5ProxyAddress,
            onProxy = { controller.updateNetworkPrivacyConfig(it).getOrThrow() },
            haydnSpace = remember { haydnSpaceLink(context) },
            storageLockedOrCorrupted = state.storageInitState == StorageInitState.LOCKED_OR_CORRUPTED,
            waitsForUnlock = state.storageInitState == StorageInitState.WAITS_FOR_UNLOCK,
            accountLost = state.accountLost,
            hasPendingRestore = state.hasPendingRestore,
            busy = onboardingBusy,
            errorText = onboardingError ?: state.lastError,
            screenLockMissing = lockMissing,
            onSetUpScreenLock = {
                if (!openSecuritySettings(activity)) {
                    Toast.makeText(context, "Open your phone’s Security settings to set up a lock.", Toast.LENGTH_SHORT).show()
                }
            },
            onRetryUnlockStorage = {
                scope.launch {
                    onboardingError = null
                    val wasSettingUp = controller.state.value.hasPendingRestore
                    controller.initialize()
                    if (wasSettingUp) session.setupDone(controller.state.value, screenLockError(activity) == null)
                }
            },
            onStartOver = {
                scope.launch {
                    if (onboardingBusy) return@launch
                    onboardingBusy = true
                    onboardingError = null
                    try {
                        controller.startOver().onFailure { onboardingError = "Couldn’t erase everything. Close Haydn, open it and try again." }
                    } finally {
                        onboardingBusy = false
                    }
                }
            },
            onRestoreVisibleChanged = onSetSecureScreen,
            onPrepare = controller::prepareAccount,
            onStopPreparing = controller::forgetPreparedAccount,
            offersLock = session.offersLock && !onboardingBusy,
            onUseLock = { changeAppLock(activity, state, controller, enable = true) },
            onDeclineLock = session::declineLock,
            onImportBackup = { uri, passphrase ->
                val generation = session.generation
                fun checkImportSession() {
                    if (generation != session.generation || !state.sameAuthAs(controller.state.value) ||
                        !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    ) throw AuthError("Backup interrupted. Try again.")
                }
                val json = readBackupDocument(context, uri)
                checkImportSession()
                controller.importEncryptedKeyBackup(json, passphrase).also { checkImportSession() }
            },
            onComplete = { name, words, editedRelayUrlOrNull, token, intro, revokeOthers, publicUsername, spaceToJoin, chosenPicture ->
                val capturedIntentId = deepLinkIntentId
                val capturedDeepLinkToken = deepLinkToken
                scope.launch {
                    if (onboardingBusy) return@launch
                    onboardingBusy = true
                    onboardingError = null
                    val generation = session.generation
                    // Audit Codex R9-L05 / Codex R10-M17: consume ONLY when the submitted token matches the captured intent!
                    val consumesCapturedIntent = capturedIntentId > 0L &&
                        !token.isNullOrBlank() &&
                        token.trim() == capturedDeepLinkToken?.trim()
                    // Audit Codex R10-H03: pass null when user did not explicitly edit relay URLs so pending
                    // multi-operator restores keep their complete original relay set verbatim!
                    val parsedRelays = editedRelayUrlOrNull
                        ?.split(',')
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        ?.takeIf { it.isNotEmpty() }
                    val res = controller.completeOnboarding(
                        displayName = name,
                        restoreWords = words,
                        inviteToken = token,
                        introText = intro,
                        revokeOtherDevicesOnRestore = revokeOthers,
                        relayUrls = parsedRelays,
                        publicUsername = publicUsername,
                        spaceToJoin = spaceToJoin,
                    )
                    res.onSuccess {
                        // Whoever just set it up or restored it is at the phone.
                        val account = controller.state.value
                        if (generation == session.generation && account.isOnboarded && !account.passkeyEnabled) {
                            session.unlock(account.meAccountIdHex)
                        }
                        session.setupDone(account, screenLockError(activity) == null)
                        if (consumesCapturedIntent) {
                            onConsumeDeepLink(capturedIntentId)
                        }
                        // The account is there but the request is not. The next sync would wipe this message.
                        account.lastError?.takeIf { !token.isNullOrBlank() && it.startsWith("Your account is ready.") }?.let {
                            openJoin(token.orEmpty().trim(), intro)
                            inviteError = it
                        }
                        if (words == null && chosenPicture != null) {
                            runCatching { controller.setProfilePicture(chosenPicture) }
                        }
                    }
                    res.onFailure { onboardingError = HaydnErrorCopy.account(it, restoring = words != null, reason = whyUnreachable(controller.state.value, it)) }
                    onboardingBusy = false
                }
            },
        )
        return
    }

    // Only reach this point after unlock and onboarding have both finished.
    LaunchedEffect(spaceInvite?.first) {
        if (spaceInvite == null) return@LaunchedEffect
        dismissInvites()
        showSettingsSheet = false
        actionTargetMessageId = null
        screen = BetaScreen.Spaces
    }

    BackHandler(enabled = screen != BetaScreen.Inbox) {
        activity.drafts.forgetReply()
        screen = BetaScreen.Inbox
    }

    val zone = rememberZone()
    val typingChats by controller.typingChats.collectAsState()
    val largeFileProgress by controller.largeFileProgress.collectAsState()
    val clockWrong by PhoneClock.isWrong.collectAsState()
    val online by NetworkWatch.online.collectAsState()
    val chats = remember(state.conversations, zone, typingChats) {
        HaydnFixtureMapper.chats(state.conversations).map { if (it.id in typingChats) it.copy(previewText = "Writing…", previewSender = null) else it }
    }
    // What happens in Spaces changes nothing in it.
    val chatState = state.copy(spaces = emptyList())
    // Without the messages of the open chat, which only its own screen needs.
    val noThread = remember { HaydnFixtureMapper.thread(null) }
    val mainFixture = remember(chatState, pendingRecoveryWords, chats, clockWrong, online) {
        HaydnFixtureMapper.toFixture(chatState, pendingRecoveryWords, chats, noThread, clockWrong = clockWrong, online = online)
    }

    HaydnTheme { AskBeforeLinks(state.callsHideIp) {
        val motion = MaterialTheme.motionScheme
        val end = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .windowInsetsPadding(WindowInsets.statusBars),
            ) {
                AnimatedContent(
                    targetState = screen,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    transitionSpec = {
                        if (initialState == BetaScreen.Thread || targetState == BetaScreen.Thread) {
                            motion.haydnHorizontalSlide(if (targetState == BetaScreen.Thread) end else -end)
                        } else {
                            val direction = if (targetState == BetaScreen.Inbox) -1 else 1
                            (slideInVertically(motion.fastSpatialSpec()) { direction * it / 16 } +
                                fadeIn(motion.defaultEffectsSpec())) togetherWith
                                (slideOutVertically(motion.fastSpatialSpec()) { -direction * it / 16 } +
                                    fadeOut(motion.fastEffectsSpec()))
                        }
                    },
                    label = "Haydn screen",
                ) { destination ->
                    // Outgoing content can still be visible after navigation, even on a quick reversal.
                    if (destination == BetaScreen.Recovery || destination == BetaScreen.Devices ||
                        (destination == BetaScreen.Thread && state.activeConversation?.isLocked == true)
                    ) {
                        DisposableEffect(destination) {
                            protectedScreens.add(destination)
                            onSetSecureScreen(true)
                            onDispose {
                                protectedScreens.remove(destination)
                                if (protectedScreens.isEmpty()) onSetSecureScreen(false)
                            }
                        }
                    }
                    when (destination) {
                        BetaScreen.Inbox -> HaydnInboxScreen(
                            fixture = mainFixture,
                            modifier = Modifier.fillMaxSize(),
                            onOpenConversation = { id -> openChat(id) },
                            onSearchMessages = { query, resume ->
                                if (resume.isEmpty()) delay(150)
                                val page = controller.searchLocalHistoryPaged(query, resume)
                                MessageSearchPage(
                                    hits = page.hits.map { hit ->
                                        MessageSearchHit(
                                            hit.conversationId, hit.conversationTitle, hit.messageId, hit.snippet, hit.timeLabel, hit.expiresAtMs,
                                        )
                                    },
                                    nextResumeCursors = if (page.truncated) page.nextResumeCursors else emptyMap(),
                                    incomplete = page.incomplete,
                                )
                            },
                            onOpenMessageHit = ::openChat,
                            onOpenRequests = { inviteSheet = InviteTab.Requests },
                            wordsToSave = state.showProgressiveRecoveryNudge && !state.wordsSaved,
                            onNewChat = { inviteSheet = InviteTab.Invite },
                            onOpenSpaces = { screen = BetaScreen.Spaces },
                            spacesUnreadCount = state.unreadInSpaces(),
                            chatOptions = remember(controller, scope, context) {
                                fun save(change: suspend () -> Result<Unit>) {
                                    scope.launch { saveOrSay(context) { change().getOrThrow() } }
                                }
                                ChatOptions(
                                    onPin = { id, pinned -> save { controller.pinChat(id, pinned) } },
                                    onMute = { id, muted -> save { controller.muteChat(id, muted) } },
                                    onMarkRead = { id -> save { runCatching { controller.markRead(id) } } },
                                    onMarkUnread = { id -> save { controller.markUnread(id) } },
                                )
                            },
                            onSelectContacts = {
                                inviteSheet = if (mainFixture.contactRequestsCount > 0) InviteTab.Requests else InviteTab.Invite
                            },
                            normalizeStartChatInput = { ChatInput.classify(it)?.prefill },
                            onStartChatWithInput = ::openJoin,
                            onSelectYou = { showSettingsSheet = true },
                            onProfileClick = { screen = BetaScreen.Devices },
                        )

                        BetaScreen.Spaces -> SpacesScreenHost(
                            appState = state,
                            controller = controller,
                            drafts = activity.drafts,
                            onChats = { screen = BetaScreen.Inbox },
                            onYou = { showSettingsSheet = true },
                            onShare = onShareText,
                            freeMicrophone = voiceNotes::letGo,
                            spaceInvite = spaceInvite.takeIf { screen == BetaScreen.Spaces },
                            onConsumeSpaceInvite = waiting::consumeInvite,
                            onForward = { from, message -> forwarding = from to message },
                            onShowMembers = { id ->
                                membersOf = id
                                waiting.chatToOpen = id
                            },
                            files = ChatFiles(
                                show = { spaceChat = it },
                                attach = { openAttachmentSheet(gifs = false) },
                                gifs = { openAttachmentSheet(gifs = true) },
                                record = ::startVoiceNote,
                                receiveGif = { chat -> if (attachmentThreadId != chat || attachmentSendBusy) null else { uri -> receiveKeyboardGif(chat, uri) } },
                                playback = VoicePlayback(
                                    activeVoiceMessageId, voicePlaybackLoading, voicePlaybackPaused, voicePlaybackProgress, voicePlaybackElapsedSecs,
                                    voicePlaybackSpeed, ::cycleVoiceSpeed,
                                ),
                                play = ::toggleVoicePlayback,
                                save = ::saveFile,
                                openPhoto = { chat, message -> activity.drafts.openedPhoto = OpenedPhoto(chat, message) },
                                openedPhoto = activity.drafts.openedPhoto?.message,
                                footer = {
                                    SendingFile()
                                    ChosenPhotos()
                                    VoiceNoteBar()
                                },
                                photosWait = { photosIn(it).list.isNotEmpty() },
                                sendPhotos = { chat, then -> sendPhotos(chat, "", done = then) },
                            ),
                        )

                        BetaScreen.Thread -> {
                            val activeThreadConvo = state.activeConversation
                            val thread = remember(
                                activeThreadConvo?.id, activeThreadConvo?.messages, activeThreadConvo?.olderUpToMs, activeThreadConvo?.readByPeerUpToMs,
                                activeThreadConvo?.readByPeerAtMs, zone,
                            ) {
                                HaydnFixtureMapper.thread(activeThreadConvo)
                            }
                            val isMetered by NetworkWatch.metered.collectAsState()
                            val fileNotes = remember(activeThreadConvo?.messages, state.largeFiles, largeFileProgress, isMetered) {
                                activeThreadConvo.fileNotes(state.largeFiles, largeFileProgress, isMetered)
                            }
                            val isTyping = activeThreadConvo?.id in typingChats
                            val fixture = remember(chatState, pendingRecoveryWords, chats, thread, isTyping, clockWrong, online) {
                                HaydnFixtureMapper.toFixture(chatState, pendingRecoveryWords, chats, thread, clockWrong = clockWrong, online = online).copy(isTyping = isTyping)
                            }
                            val chatId = activeThreadConvo?.id
                            var showChatInfo by remember(chatId) { mutableStateOf(chatId != null && chatId == membersOf) }
                            LaunchedEffect(chatId) { membersOf = null }
                            var groupSheet by remember(chatId) { mutableStateOf<GroupSheet?>(null) }
                            fun startAction(video: Boolean): (() -> Unit)? {
                                val action = CallAction.Start(chatId ?: return null, video)
                                if (!action.available(state, activeCall, screen == BetaScreen.Thread)) return null
                                return {
                                    showChatInfo = false
                                    requestCall(action)
                                }
                            }
                            val audioCall = startAction(video = false)
                            val videoCall = startAction(video = true)

                            if (screen == BetaScreen.Thread && activeThreadConvo != null && showChatInfo) {
                                ChatInfoSheet(
                                    fixture = fixture,
                                    onDismiss = { showChatInfo = false },
                                    onStartVoiceCall = audioCall,
                                    onStartVideoCall = videoCall,
                                    onNewChat = {
                                        showChatInfo = false
                                        inviteSheet = InviteTab.Invite
                                    },
                                    securityCode = activeThreadConvo.securityCode(state.meAccountIdHex),
                                    onCodeChecked = {
                                        scope.launch { saveOrSay(context) { controller.markContactVerified(activeThreadConvo.id) } }
                                    },
                                    disappearingSeconds = activeThreadConvo.disappearingSeconds,
                                    onSetDisappearing = if (readOnly || activeThreadConvo.isNotes) null else { seconds ->
                                        scope.launch {
                                            controller.setDisappearingTimer(activeThreadConvo.id, seconds).onFailure {
                                                Toast.makeText(context, "Couldn’t change the timer. Try again.", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    muted = activeThreadConvo.muted,
                                    onMute = if (readOnly || activeThreadConvo.isNotes) null else { muted ->
                                        scope.launch { saveOrSay(context) { controller.muteChat(activeThreadConvo.id, muted).getOrThrow() } }
                                    },
                                    blocked = activeThreadConvo.blocked,
                                    onBlock = if (activeThreadConvo.isGroup || activeThreadConvo.peerAccountIdHex.isBlank()) null else { blocked ->
                                        showChatInfo = false
                                        scope.launch { saveOrSay(context) { controller.blockContact(activeThreadConvo.id, blocked).getOrThrow() } }
                                    },
                                    group = if (activeThreadConvo.groupMembers.isEmpty()) null else {
                                        val open = !readOnly && !activeThreadConvo.isReadOnlyArchive
                                        val owns = open && activeThreadConvo.ownsGroup
                                        fun change(why: String, what: suspend () -> Result<Unit>) = scope.launch {
                                            what().onFailure { Toast.makeText(context, why, Toast.LENGTH_SHORT).show() }
                                        }
                                        GroupActions(
                                            members = activeThreadConvo.groupMembers,
                                            onAdd = if (owns) ({ showChatInfo = false; groupSheet = GroupSheet.ADD }) else null,
                                            onRename = if (owns) ({ showChatInfo = false; groupSheet = GroupSheet.RENAME }) else null,
                                            onRemove = if (owns) ({ member -> change("Couldn’t remove them. Try again.") { controller.removeFromGroup(activeThreadConvo.id, member.account) } }) else null,
                                            onLeave = if (open) ({ showChatInfo = false; change("Couldn’t leave the group. Try again.") { controller.leaveGroup(activeThreadConvo.id) } }) else null,
                                        )
                                    },
                                    onDelete = {
                                        showChatInfo = false
                                        val deletingId = activeThreadConvo.id
                                        deleteError = null
                                        // The others in a group are told first, which can take a while.
                                        if (activeThreadConvo.isGroup) Toast.makeText(context, "Deleting…", Toast.LENGTH_SHORT).show()
                                        scope.launch {
                                            controller.deleteChat(deletingId).onSuccess {
                                                if (screen == BetaScreen.Thread && controller.state.value.activeConversation == null) screen = BetaScreen.Inbox
                                                Toast.makeText(context, "Deleted", Toast.LENGTH_SHORT).show()
                                            }.onFailure {
                                                val msg = (it as? NotDoneException)?.userMessage ?: "Couldn’t delete it. Try again."
                                                if (screen == BetaScreen.Thread && controller.state.value.activeConversation?.id == deletingId) deleteError = deletingId to msg
                                                else Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    },
                                    onArchive = if (activeThreadConvo.isReadOnlyArchive || activeThreadConvo.isNotes || activeThreadConvo.groupMembers.isNotEmpty()) null else ({
                                        showChatInfo = false
                                        scope.launch {
                                            // This archives the original only. A new chat needs a fresh invite.
                                            controller.startReplacementChat(activeThreadConvo.id).onFailure {
                                                Toast.makeText(context, "Couldn’t archive this chat.", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }),
                                )
                            }
                            if (activeThreadConvo != null) groupSheet?.let { sheet ->
                                var progress by remember(sheet) { mutableStateOf<String?>(null) }
                                var problem by remember(sheet) { mutableStateOf<String?>(null) }
                                fun save(what: String, failed: String, change: suspend () -> Result<Unit>) {
                                    progress = what
                                    problem = null
                                    scope.launch {
                                        change().onSuccess { groupSheet = null }.onFailure { problem = (it as? IllegalArgumentException)?.message ?: failed }
                                        progress = null
                                    }
                                }
                                when (sheet) {
                                    GroupSheet.ADD -> AddToGroupSheet(state, activeThreadConvo, progress, problem, { groupSheet = null }) { ids ->
                                        save("Adding…", "Couldn’t add them. Try again.") { controller.addToGroup(activeThreadConvo.id, ids) }
                                    }
                                    GroupSheet.RENAME -> RenameGroupSheet(activeThreadConvo, progress, problem, { groupSheet = null }) { title ->
                                        save("Saving…", "Couldn’t change the name. Try again.") { controller.renameGroup(activeThreadConvo.id, title) }
                                    }
                                }
                            }
                            // Audit Codex R11-L07: read immutable `hasOlderMessages` published atomically in StateFlow!
                            val canLoadOlder = activeThreadConvo?.hasOlderMessages == true
                            val gifCache = rememberGifCache(chatId.takeIf { screen == BetaScreen.Thread })
                            val gifs = remember(activeThreadConvo?.messages) {
                                activeThreadConvo?.messages.orEmpty()
                                    .filter { !it.hiddenLocally && it.fileName != null }.associateBy { it.eventIdHex }
                            }
                            LaunchedEffect(gifs, gifCache) {
                                gifCache?.retain(gifs.values.mapNotNull { it.file?.id }.toSet())
                            }
                            val draft = chatId?.let { activity.drafts.inChat(state.meAccountIdHex, it) }
                            LaunchedEffect(draft, chatId) {
                                // What was there before, from an earlier visit, isn't being written now.
                                if (draft != null && chatId != null) snapshotFlow { draft.text.toString() }.drop(1).collect {
                                    if (activity.drafts.problem?.first === draft) activity.drafts.problem = null
                                    if (it.isNotBlank()) controller.tellTyping(chatId)
                                }
                            }
                            Box(Modifier.fillMaxSize()) {
                            HaydnThreadScreen(
                                fixture = fixture,
                                modifier = Modifier.fillMaxSize(),
                                onLoadOlder = if (canLoadOlder && activeThreadConvo != null) {
                                    { controller.loadOlderMessages(activeThreadConvo.id, pageLimit = 32).isSuccess }
                                } else null,
                                draftKey = state.activeConversation?.id ?: "none",
                                draftState = draft,
                                sendEnabled = screen == BetaScreen.Thread && draft != null && !activity.drafts.isSending(draft) &&
                                    !(attachmentSendBusy && photosIn(chatId).list.isNotEmpty()),
                                hasAttachment = chatId != null && photosIn(chatId).list.isNotEmpty(),
                                showPrivacyBanner = state.showChatPrivacyBanner,
                                onBack = {
                                    activity.drafts.forgetReply()
                                    screen = BetaScreen.Inbox
                                },
                                initialMessageId = searchTarget?.takeIf { it.first == activeThreadConvo?.id }?.second,
                                onOpenChatInfo = { showChatInfo = true },
                                onStartVoiceCall = audioCall,
                                onStartVideoCall = videoCall,
                                onSendMessageConfirmed = { text, clearDraft ->
                                    if (chatId == null || draft == null) return@HaydnThreadScreen
                                    if (photosIn(chatId).list.isNotEmpty()) return@HaydnThreadScreen sendPhotos(chatId, text, done = clearDraft)
                                    val reply = activity.drafts.replyIn(state.meAccountIdHex, chatId)
                                    fun sent() {
                                        activity.drafts.endReply(reply)
                                        clearDraft()
                                    }
                                    activity.drafts.send(draft) {
                                        val problem = controller.sendTextAndCheck(chatId, text, reply)
                                        if (problem == null) sent() else activity.drafts.problem = draft to problem
                                    }
                                },
                                onAttachFile = { openAttachmentSheet(gifs = false) },
                                onOpenGifPicker = { openAttachmentSheet(gifs = true) },
                                onRecordVoiceNote = { startVoiceNote(chatId) },
                                onMessageClick = { msgId -> actionTargetMessageId = msgId },
                                fileNotes = fileNotes,
                                onTapFile = { msgId -> tapLargeFile(activeThreadConvo, msgId) },
                                onReplyToMessage = if (readOnly || chatId == null) null else { msgId ->
                                    if (screen == BetaScreen.Thread && state.activeConversation?.id == chatId) {
                                        activity.drafts.startReply(state.meAccountIdHex, chatId, msgId)
                                    }
                                },
                                imageContent = { message ->
                                    val gif = gifs[message.id]
                                    if (gif?.video != null && activeThreadConvo != null) VideoTile(gif, fileNotes[message.id], canPlay = gif.canPlayNow(state.largeFiles[message.id])) {
                                        if (callHasMicrophone()) Toast.makeText(context, "You can watch it after your call.", Toast.LENGTH_SHORT).show()
                                        else {
                                            releaseActiveAudio()
                                            activity.drafts.openedVideo = OpenedVideo(activeThreadConvo.id, message.id)
                                        }
                                    } else if (gif != null && activeThreadConvo != null) {
                                        InlineImageView(controller, activeThreadConvo, gif, gifCache, isOpen = activity.drafts.openedPhoto?.message == message.id)
                                    }
                                },
                                onReceiveGifUri = if (attachmentThreadId == null || attachmentSendBusy) null else { uri ->
                                    receiveKeyboardGif(attachmentThreadId, uri)
                                },
                                playingVoiceMessageId = activeVoiceMessageId,
                                voicePlaybackLoading = voicePlaybackLoading,
                                voicePlaybackPaused = voicePlaybackPaused,
                                voicePlaybackProgress = voicePlaybackProgress,
                                voicePlaybackElapsedSecs = voicePlaybackElapsedSecs,
                                voicePlaybackSpeed = voicePlaybackSpeed,
                                onCycleVoiceSpeed = ::cycleVoiceSpeed,
                                messageBar = activeThreadConvo?.messages?.firstOrNull { it.eventIdHex == actionTargetMessageId }?.let { target ->
                                    val id = target.eventIdHex
                                    val savedName = target.fileName?.takeIf {
                                        it.isNotBlank() && if (target.largeFileIdHex != null) state.largeFiles[id]?.state == LargeFileState.HERE else target.file != null
                                    }
                                    MessageBarActions(
                                        messageId = id,
                                        onDismiss = { actionTargetMessageId = null },
                                        onReact = if (readOnly || target.isDeleted) null else { emoji ->
                                            scope.launch {
                                                // The same one again takes it back.
                                                val mine = target.reactions[state.meAccountIdHex]
                                                controller.sendReaction(activeThreadConvo.id, id, emoji.takeUnless { it == mine }).onFailure {
                                                    Toast.makeText(
                                                        context, sendError(it, "Couldn’t send your reaction. Try again."), Toast.LENGTH_LONG,
                                                    ).show()
                                                }
                                            }
                                        },
                                        onReply = if (readOnly || target.isDeleted) null else ({ activity.drafts.startReply(state.meAccountIdHex, activeThreadConvo.id, id) }),
                                        onCopy = target.text?.takeIf { it.isNotBlank() && !target.viewOnce }?.let { text -> { copyMessage(context, text) } },
                                        onForward = if (target.canBeForwarded()) ({ forwarding = activeThreadConvo to target }) else null,
                                        onSaveFile = savedName?.let { name ->
                                            { saveFile(activeThreadConvo.id, id, name) }
                                        },
                                        onEdit = if (readOnly || !target.canBeDeletedForEveryone || !target.hasEditableText) null
                                        else ({ editing = activeThreadConvo.id to id }),
                                        onDelete = if (readOnly || !target.canBeDeletedForEveryone) null
                                        else ({ deleting = activeThreadConvo.id to id }),
                                        onHide = {
                                            if (id == activeVoiceMessageId) releaseActiveAudio()
                                            saving { controller.hideMessageLocally(activeThreadConvo.id, id) }
                                        },
                                    )
                                },
                                onToggleVoicePlayback = { msgId ->
                                    if (activeThreadConvo != null) toggleVoicePlayback(activeThreadConvo.id, msgId)
                                },
                                onOpenPhoto = if (activeThreadConvo == null) null else { id -> activity.drafts.openedPhoto = OpenedPhoto(activeThreadConvo.id, id) },
                                onOpenOnce = if (chatId == null) null else { id ->
                                    val words = activeThreadConvo.messages.firstOrNull { it.eventIdHex == id }?.text
                                    if (!openingOnce) {
                                        openingOnce = true
                                        activity.drafts.viewModelScope.launch {
                                            controller.openOnce(chatId, id).onSuccess { bytes ->
                                                val photo = withContext(Dispatchers.Default) { decodePhoto(bytes, side = 4_096) }
                                                bytes.fill(0)
                                                if (photo != null) activity.drafts.openedOnce = OpenedOnce(photo, words)
                                                else Toast.makeText(context.applicationContext, "This phone can’t show this photo.", Toast.LENGTH_LONG).show()
                                            }.onFailure { Toast.makeText(context.applicationContext, HaydnErrorCopy.download(it), Toast.LENGTH_LONG).show() }
                                            openingOnce = false
                                        }
                                    }
                                },
                                composerFooter = {
                                    Box(Modifier.padding(horizontal = 16.dp)) {
                                        InlineFeedback(activity.drafts.problem?.takeIf { it.first === draft }?.second, isError = true)
                                    }
                                    if (activeThreadConvo?.needsWords == true) {
                                        var showWords by remember(activeThreadConvo.id) { mutableStateOf(false) }
                                        val action = rememberEditorAction()
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                                .padding(horizontal = 16.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                "Enter your 24 recovery words to go on with this chat.",
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = { showWords = true }) { Text("Enter 24 words") }
                                        }
                                        if (showWords) {
                                            EditorSheet(
                                                title = "Enter your 24 recovery words",
                                                busy = action.busy,
                                                onDismiss = { showWords = false },
                                            ) {
                                                DeviceConfirmation(
                                                    label = "Go on",
                                                    wordsSaved = true,
                                                    busy = action.busy,
                                                    onCancel = { showWords = false },
                                                ) { words ->
                                                    action.run("Checking your words…", "Check your 24 words and try again.") {
                                                        controller.openChatsWithWords(words.orEmpty()).getOrThrow()
                                                        showWords = false
                                                        null
                                                    }
                                                }
                                                action.Feedback()
                                            }
                                        }
                                    }
                                    SendingFile()
                                    ChosenPhotos()
                                    HaydnReveal(replyTargetMessageId != null) {
                                        val replyId = rememberExitFrame(replyTargetMessageId != null, replyTargetMessageId)
                                        val targetText = state.activeConversation?.messages
                                            ?.firstOrNull { it.eventIdHex == replyId && !it.hiddenLocally }
                                            ?.replyTargetText() ?: "Message"
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                                .padding(horizontal = 16.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                "Replying to: ${targetText.take(48)}",
                                                style = MaterialTheme.typography.labelMedium,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = activity.drafts::forgetReply) { Text("Cancel") }
                                        }
                                    }
                                    VoiceNoteBar()
                                },
                            )
                            deleteError?.takeIf { it.first == chatId }?.let { (_, msg) ->
                                androidx.compose.material3.Surface(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = 64.dp, start = 16.dp, end = 16.dp)
                                        .fillMaxWidth()
                                        .semantics { liveRegion = LiveRegionMode.Polite },
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    shape = MaterialTheme.shapes.medium,
                                    tonalElevation = 2.dp,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(msg, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                        TextButton(onClick = { deleteError = null }) { Text("OK") }
                                    }
                                }
                            }
                            }
                        }

                        BetaScreen.Recovery -> HaydnRecoveryScreen(
                            fixture = mainFixture,
                            modifier = Modifier.fillMaxSize(),
                            initialRevealedCount = 0, // Audit M-03: tap-to-reveal only!
                            opensMessages = state.messageBackupEnabled,
                            onExportEncryptedBackup = { showRecoveryKeyBackupSheet = true },
                            onLater = {
                                showRecoveryKeyBackupSheet = false
                                screen = BetaScreen.Inbox
                            },
                            onConfirmed = {
                                scope.launch {
                                    val confirmed = confirmRecoveryAction(
                                        "Remove recovery words",
                                        "Confirm you saved all 24 words before removing them from this phone.",
                                    )
                                    if (!confirmed || screen != BetaScreen.Recovery) return@launch
                                    if (!saveOrSay(context) { controller.confirmRecoveryWordsSaved() }) return@launch
                                    pendingRecoveryWords = emptyList()
                                    screen = BetaScreen.Inbox
                                }
                            },
                        )

                        BetaScreen.Devices -> HaydnContactDevicesScreen(
                            fixture = mainFixture,
                            modifier = Modifier.fillMaxSize(),
                            onClose = { screen = BetaScreen.Inbox },
                            onShareInvite = { inviteSheet = InviteTab.Invite },
                            onScanOrPasteInvite = { inviteSheet = InviteTab.Join },
                            footerContent = {
                                Button(onClick = { showSettingsSheet = true }, modifier = SheetControl) {
                                    Text("Settings & privacy")
                                }
                            },
                        )
                    }
                }
            }
        }

        inviteSheet?.let { initialTab ->
            InvitesAndRequestsSheet(
                state = state,
                initialTab = initialTab,
                form = waiting.joinForm,
                progress = inviteProgress,
                actionError = inviteError,
                onClearError = { inviteError = null },
                onDismiss = { dismissInvites() },
                onOpenNotes = {
                    runInviteAction("Opening…", "Couldn’t open your notes. Try again.") { done ->
                        controller.openNotes().getOrThrow()
                        done()
                        searchTarget = null
                        screen = BetaScreen.Thread
                    }
                },
                onCreateGroup = { title, ids ->
                    runInviteAction("Creating group…", "Couldn’t create the group. Check that each chat is ready.") { done ->
                        controller.createSmallGroup(title, ids).getOrThrow()
                        done()
                        searchTarget = null
                        screen = BetaScreen.Thread
                    }
                },
                onCreateInvite = {
                    runInviteAction("Creating invite…", "Couldn’t create an invite. Check your connection and try again.") {
                        controller.generateSingleUseInvite().getOrThrow()
                    }
                },
                onTakeBackInvite = { token ->
                    runInviteAction("Taking back the invite…", "Couldn’t take back the invite. Try again.") {
                        controller.takeBackInvite(token).getOrThrow()
                    }
                },
                onShareInviteLink = { link ->
                    onShareText("Chat with me on Haydn. This invite works once, within 7 days. $link\n$GET_HAYDN")
                },
                onAcceptRequest = { req ->
                    runInviteAction("Accepting request…", "Couldn’t accept this request. Wait a few seconds and try again.") { done ->
                        controller.acceptContactRequest(req).getOrThrow()
                        done()
                        screen = BetaScreen.Thread
                    }
                },
                onDeclineRequest = { token ->
                    runInviteAction("Declining request…", "Couldn’t decline this request. Wait a few seconds and try again.") {
                        controller.declineContactRequest(token).getOrThrow()
                    }
                },
                onReserveCode = { code, intro -> sendInviteRequest(code, intro) },
                onSendHandleRequest = { handle, intro -> sendUsernameRequest(handle, intro) },
                onDecideHandleRequest = { hreq, accept, block ->
                    runInviteAction("Updating request…", "Couldn’t update this request. Wait a few seconds and try again.") { done ->
                        if (controller.decideHandleRequest(hreq, accept, block).getOrThrow() != null) {
                            done()
                            screen = BetaScreen.Thread
                        }
                    }
                },
            )
        }

        var laterFor by rememberSaveable { mutableStateOf(listOf<String>()) }
        state.activeConversation?.takeIf { screen == BetaScreen.Thread && it.offeredServer.isNotEmpty() && it.id !in laterFor }?.let { chat ->
            AlertDialog(
                onDismissRequest = { laterFor = laterFor + chat.id },
                title = { Text("Use another server?") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (chat.groupMembers.isNotEmpty()) "The messages of ${chat.title} are on a server you don’t use yet:" else if (chat.isGroup) "Somebody in ${chat.title} is on a server you don’t use yet:" else "${chat.title} also keeps this chat on a server you don’t use yet:")
                        Text(chat.offeredServer, style = MaterialTheme.typography.titleMedium)
                        Text(
                            (if (chat.groupMembers.isNotEmpty()) "Without it, messages of this group can be missing here. " else if (chat.isGroup) "Without it, the two of you can’t see each other’s messages here. " else "With it, the chat goes on when the other server is down. ") +
                                "It can see your IP address unless you use a proxy. It also sees when you write, and can keep that.",
                        )
                    }
                },
                confirmButton = { TextButton(onClick = { saving { controller.useOfferedServer(chat.id).getOrThrow() } }) { Text("Use it") } },
                dismissButton = { TextButton(onClick = { laterFor = laterFor + chat.id }) { Text("Not now") } },
            )
        }

        otherServer?.let { (server, send) ->
            AlertDialog(
                onDismissRequest = { otherServer = null },
                title = { Text("Use another server?") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Your friend uses a server you don’t use yet:")
                        Text(server, style = MaterialTheme.typography.titleMedium)
                        Text("Haydn will use it only for this chat. The server can see your IP address unless you use a proxy. It also sees when you write, and can keep that.")
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        otherServer = null
                        send()
                    }) { Text("Send request") }
                },
                dismissButton = { TextButton(onClick = { otherServer = null }) { Text("Cancel") } },
            )
        }

        if (state.requestNotSent) {
            fun seen() { scope.launch { saveOrSay(context) { controller.acknowledgeRequestNotSent() } } }
            AlertDialog(
                onDismissRequest = ::seen,
                title = { Text("Request not sent") },
                text = { Text("The invite wasn’t used. Open its link again. If that doesn’t work, ask your friend for a new one.") },
                confirmButton = { TextButton(onClick = ::seen) { Text("OK") } },
            )
        }

        updates?.let { AppUpdateOffer(it, enabled = state.isOnboarded) }
        servers?.let { LifecycleResumeEffect(it, state.isOnboarded) {
            val check = if (state.isOnboarded) scope.launch { it.checkDaily() } else null
            onPauseOrDispose { check?.cancel() }
        } }

        val backupDocument = key(state.meAccountIdHex) { rememberKeyBackupDocument() }
        if (showRecoveryKeyBackupSheet && screen == BetaScreen.Recovery) {
            val export = rememberEditorAction()
            EditorSheet(
                title = "Export encrypted backup",
                busy = export.busy || backupDocument.save.busy,
                onDismiss = { showRecoveryKeyBackupSheet = false },
            ) {
                KeyBackupEditor(state, controller, backupDocument, export)
            }
        }

        if (showAttachmentSheet && attachmentThreadId != null && pendingAttachmentConvoId == attachmentThreadId) {
            AttachmentSheet(
                most = state.mostForFilesIn(attachmentThreadId),
                onDismiss = ::dismissAttachmentSheet,
                onPhoto = {
                    launchPicker {
                        photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    }
                },
                onFile = { launchPicker { filePickerLauncher.launch("*/*") } },
            )
        }

        if (showGifPicker && attachmentThreadId != null && pendingAttachmentConvoId == attachmentThreadId) {
            GifPickerSheet(
                controller, attachmentThreadId, favoriteGifs = state.favoriteGifs, drafts = activity.drafts,
                onPickLocal = { launchPicker { filePickerLauncher.launch("image/gif") } },
                onDismiss = ::dismissAttachmentSheet,
            )
        }

        activity.drafts.openedOnce?.let { opened -> OpenedOnceDialog(opened) { activity.drafts.openedOnce = null } }

        activity.drafts.openedPhoto?.let { opened ->
            val message = state.messageIn(opened.chat, opened.message)?.takeIf { !it.hiddenLocally && !it.isDeleted }
            val chat = state.chatWithFiles(opened.chat)
            // It closes with its message, and for a call, which it would cover.
            LaunchedEffect(opened, message, activeCall.phase) {
                if (chat != null && message != null && !activeCall.phase.ongoing) delay(listOf(message).playableForMs(opened.message, PlatformCrypto.nowEpochMillis()))
                activity.drafts.openedPhoto = null
            }
            val photo = message?.file
            if (chat != null && photo != null) PhotoDialog(opened, message.photoDescription(chat), message.text?.takeIf { it.isNotBlank() }, { controller.loadPhoto(chat.coppiceGroupIdHex, photo, isOpened = true) }) {
                activity.drafts.openedPhoto = null
            }
        }

        activity.drafts.openedVideo?.let { opened ->
            val message = state.messageIn(opened.chat, opened.message)?.takeIf { !it.hiddenLocally && !it.isDeleted }
            val chat = state.chatWithFiles(opened.chat)
            // It closes with its message, and for a call.
            LaunchedEffect(opened, message, activeCall.phase) {
                if (chat != null && message != null && !callHasMicrophone()) delay(listOf(message).playableForMs(opened.message, PlatformCrypto.nowEpochMillis()))
                activity.drafts.openedVideo = null
            }
            if (chat != null && message != null) VideoDialog(opened, { controller.loadVideo(chat.coppiceGroupIdHex, message) }) { activity.drafts.openedVideo = null }
        }

        askAboutPlaces?.let { send ->
            val chosen = attachmentThreadId?.let { photosIn(it).list }.orEmpty()
            PhotoPlacesDialog(chosen.size, chosen.singleOrNull()?.isVideo == true, onDismiss = { askAboutPlaces = null }) { tellAgain ->
                askAboutPlaces = null
                if (!tellAgain) saving { controller.updatePrivacySettings(tellAboutPhotoPlaces = false) }
                send()
            }
        }

        // Audit M-14: confirm picked attachment filename & destination chat before encrypting/sending!
        pendingAttachmentConfirm?.let { pending ->
            val size = fileSizeLabel(pending.large?.sizeBytes ?: pending.bytes.size.toLong())
            var notAgain by remember(pending) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { if (!attachmentSendBusy) clearAttachment() },
                title = {
                    Text("Send file?")
                },
                text = {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("To ${pending.conversationTitle}", style = MaterialTheme.typography.titleMedium)
                        Text("${pending.fileName} · $size")
                        Text("Haydn sends this file as it is. Documents can contain the place where they were made.")
                        Row(
                            SheetControl.toggleable(notAgain, !attachmentSendBusy, Role.Checkbox) { notAgain = it },
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(notAgain, onCheckedChange = null, enabled = !attachmentSendBusy)
                            Text("Don’t show this again")
                        }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !attachmentSendBusy,
                        onClick = {
                            if (notAgain) saving { controller.updatePrivacySettings(askBeforeFiles = false) }
                            sendAttachment(pending)
                        },
                    ) {
                        Text(if (attachmentSendBusy) "Sending…" else "Send")
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !attachmentSendBusy,
                        onClick = { if (!attachmentSendBusy) clearAttachment() },
                    ) {
                        Text("Cancel")
                    }
                },
            )
        }

        editing?.let { (chat, id) ->
            val message = state.conversations.firstOrNull { it.id == chat }?.messages?.firstOrNull { it.eventIdHex == id && it.hasEditableText }
            EditMessageSheet(message, onlyMine = chat == NOTES_CHAT, onDismiss = { editing = null }) { text -> controller.editMessage(chat, id, text) }
        }
        deleting?.let { (chat, id) ->
            DeleteMessageDialog(onlyMine = chat == NOTES_CHAT, onDismiss = { deleting = null }) {
                deleting = null
                if (id == activeVoiceMessageId) releaseActiveAudio()
                scope.launch {
                    controller.deleteForEveryone(chat, id).onFailure {
                        Toast.makeText(context, sendError(it, "Couldn’t delete the message. Try again."), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        forwarding?.let { (from, message) ->
            ChatPickerSheet("Forward to", "Forward", state, MOST_FORWARDS, onDismiss = { forwarding = null }) { chats ->
                forwarding = null
                val app = context.applicationContext
                activity.drafts.viewModelScope.launch {
                    val problems = if (from != null) controller.forward(from, message, chats)
                    else controller.forward(BetaConversation("", "", "", ""), message, chats)
                    // One after the other, because only two lines of each are shown.
                    if (problems.isEmpty()) Toast.makeText(app, "Forwarded", Toast.LENGTH_SHORT).show()
                    else for (problem in problems) Toast.makeText(app, problem, Toast.LENGTH_LONG).show()
                }
            }
        }
        waiting.shared?.takeIf { state.isOnboarded }?.let { shared ->
            ChatPickerSheet("Send to", "Continue", state, most = 1, onDismiss = { waiting.shared = null }) { (chat) ->
                waiting.shared = null
                shared.text?.let { text ->
                    activity.drafts.inChat(state.meAccountIdHex, chat).edit {
                        if (length > 0) append("\n")
                        append(text)
                    }
                }
                if (shared.files.isNotEmpty()) sharingTo = chat to shared
                if (attachmentThreadId != chat) {
                    screen = BetaScreen.Inbox
                    openChat(chat)
                }
            }
        }

        if (showSettingsSheet) {
            SettingsSheet(
                state = state,
                controller = controller,
                updates = updates,
                serverList = serverList,
                initials = mainFixture.meInitials,
                onOpenDevices = {
                    showSettingsSheet = false
                    screen = BetaScreen.Devices
                },
                onDismiss = {
                    showSettingsSheet = false
                    usernameError = null
                },
                onSaveRelayUrls = controller::updateRelayUrls,
                onUpdateDisplayName = controller::updateDisplayName,
                usernameProgress = usernameProgress,
                usernameError = usernameError,
                onPublishHandle = { changeUsername(it) },
                onUnpublishHandle = { changeUsername(null) },
                onToggleHideIp = { v -> saving { controller.updatePrivacySettings(hideIpFromContacts = v) } },
                onToggleStayConnected = { v -> saving { controller.updatePrivacySettings(stayConnected = v) } },
                onToggleGenericLockscreen = { v -> saving { controller.updatePrivacySettings(genericLockscreenAlerts = v) } },
                onTogglePrivacyBanner = { v -> saving { controller.updatePrivacySettings(showChatPrivacyBanner = v) } },
                onToggleReadReceipts = { v -> saving { controller.updatePrivacySettings(readReceiptsEnabled = v) } },
                onOpenRecovery = ::openRecovery,
            )
        }

        if (recoveryAuthDialog != null) {
            AlertDialog(
                onDismissRequest = { recoveryAuthDialog = null },
                title = { Text("Set up screen lock") },
                text = {
                    Text(
                        "Set up a fingerprint or PIN on this phone to view your recovery words. " +
                            "You can also turn on a passkey in You settings.",
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                },
                confirmButton = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Button(
                            modifier = SheetControl,
                            onClick = {
                                recoveryAuthDialog = null
                                if (!openSecuritySettings(activity)) {
                                    Toast.makeText(
                                        context, "Open your phone’s Security settings to set up a lock.", Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        ) { Text("Set up fingerprint or PIN") }
                        TextButton(
                            modifier = SheetControl,
                            onClick = {
                                recoveryAuthDialog = null
                                showSettingsSheet = true
                            },
                        ) { Text("Passkey settings") }
                        TextButton(modifier = SheetControl, onClick = { recoveryAuthDialog = null }) { Text("Cancel") }
                    }
                },
            )
        }


        // Use the call's own chat for the honesty flag, even when another thread is open.
        if (activeCall.phase != CallPhase.IDLE && activeCall.phase != CallPhase.ENDED) {
            val callId = activeCall.callIdHex
            HaydnCallOverlay(
                call = activeCall,
                controller = controller,
                privacyClaims = state.conversations.any { it.id == activeCall.conversationId && it.isLocalCoppiceBacked },
                account = state.conversations.firstOrNull { it.id == activeCall.conversationId && !it.isGroup }?.peerAccountIdHex,
                onAnswer = { video -> requestCall(CallAction.Answer(callId, video)) },
                onResumeVideo = { requestCall(CallAction.ResumeVideo(callId)) },
                onHangup = { scope.launch { withContext(NonCancellable) { controller.endActiveCall("hangup", callId) } } },
            )
        }
    } }
}

private const val NO_CALL_SERVER_TEXT = "No call server is available to hide your IP address. Try again later."
