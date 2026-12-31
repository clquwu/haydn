package chat.haydn.app

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import chat.haydn.shared.ActiveCallState
import chat.haydn.shared.AndroidHaydnBetaController
import chat.haydn.shared.CALL_NOT_ANSWERED
import chat.haydn.shared.CallPhase
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.PlatformCrypto
import chat.haydn.shared.StorageInitState
import chat.haydn.shared.SpaceSignal
import chat.haydn.shared.SyncPollingPolicy
import chat.haydn.shared.NetworkWatch
import chat.haydn.shared.WakeAnswer
import chat.haydn.shared.WakeChannels
import chat.haydn.shared.WakeWatch
import chat.haydn.shared.awaitNews
import chat.haydn.shared.awaitWake
import chat.haydn.shared.wakeQuestions
import chat.haydn.shared.checkSecondWake
import chat.haydn.shared.checkWake
import chat.haydn.shared.isIn
import chat.haydn.shared.lookOnNodes
import chat.haydn.shared.saveSpaceNewsTime
import chat.haydn.shared.wakeChannels
import chat.haydn.shared.wakeChannelsOf
import chat.haydn.shared.useBegins
import chat.haydn.shared.watchAccountWhileLocked
import chat.haydn.shared.watchSpaces
import chat.haydn.shared.watchesSpaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

internal val CallPhase.ongoing get() = this != CallPhase.IDLE && this != CallPhase.ENDED

/** What Android has to let the service use while the app isn't in front. */
@RequiresApi(30)
internal fun mediaTypes(call: ActiveCallState, inVoiceChannel: Boolean, allowed: (String) -> Boolean): Int {
    val talking = call.phase.ongoing && call.phase != CallPhase.INCOMING_RINGING
    val microphone = (talking || inVoiceChannel) && allowed(Manifest.permission.RECORD_AUDIO)
    val camera = talking && call.videoEnabled && allowed(Manifest.permission.CAMERA)
    return (if (microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
        (if (camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
}

/** The screens that check for messages themselves. While the phone is turned, the old one can still be closing. Main thread only. */
internal class ScreensInFront {
    private var count = 0
    private val _any = MutableStateFlow(false)
    val any = _any.asStateFlow()

    suspend fun whileInFront(work: suspend () -> Unit) {
        _any.value = ++count > 0
        try { work() } finally { _any.value = --count > 0 }
    }
}

/**
 * Checks for messages and calls while the app is not in front, rings, and keeps the microphone on during a call and in
 * a voice channel. Runs while "Stay connected" is on or one of those is going, and stops itself otherwise.
 */
class HaydnConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var ringtone: Ringtone? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }

    /** A call that rings while the phone is locked. Who is calling can only be read once it is unlocked. */
    private val lockedCall = MutableStateFlow(false)
    private val watch = WakeWatch(RING_MS)

    /** Everything that the servers told the locked phone was alerted. */
    @Volatile private var alertedWhileLocked = false

    /** As of the last check. The phone can lock a while after its screen went off, and nothing tells the app. */
    private val deviceLocked = MutableStateFlow(false)
    /** Locked, and there are no chats that could wake it. */
    private val nothingToCheck = MutableStateFlow(false)

    /** Locking and unlocking the phone changes how to check, so neither waits for the next turn. */
    private val lockChanges = MutableStateFlow(LockChanges())
    private val lockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            lockChanges.value = lockChanges.value.after(unlocked = intent.action == Intent.ACTION_USER_PRESENT)
            if (intent.action == Intent.ACTION_USER_PRESENT) HaydnAppControllerHolder.get(context).useBegins()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android expects this within seconds, before the account is even loaded.
        val controller = HaydnAppControllerHolder.get(this)
        if (!show(controller.activeCall.value, controller.activeSpaceVoice.value.isIn, appInFront.value, lockedCall.value)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_HANG_UP) {
            val call = controller.activeCall.value
            if (call.phase.ongoing && intent.getStringExtra(EXTRA_CALL) == call.callIdHex) {
                scope.launch { controller.endActiveCall("hangup", call.callIdHex) }
            } else if (lockedCall.value) {
                watch.decline(SystemClock.elapsedRealtime())
                lockedCall.value = false
            }
        }
        if (!started) {
            started = true
            controller.turnedAway = { channel, createdAtMs ->
                watch.wasDeclined(channel, createdAtMs, System.currentTimeMillis() - createdAtMs, SystemClock.elapsedRealtime())
            }
            // The lock screen is an app of its own, so only an exported receiver hears of unlocking. No other app may send these.
            ContextCompat.registerReceiver(this, lockReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
            }, ContextCompat.RECEIVER_EXPORTED)
            scope.launch { run(controller) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (started) runCatching { unregisterReceiver(lockReceiver) }
        scope.cancel()
        stopRinging()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private suspend fun run(controller: AndroidHaydnBetaController) {
        // Nothing can be opened on a locked phone, for example right after it restarted.
        var failed = 0
        while (controller.state.value.storageInitState != StorageInitState.READY) {
            val change = lockChanges.value
            val locked = keyguard.isDeviceLocked
            if (!locked) controller.initialize()
            // No account yet, for example after a restart. Setting one up starts this again.
            if (controller.state.value.storageInitState == StorageInitState.FRESH) return stopSelf()
            if (controller.state.value.storageInitState == StorageInitState.READY) break
            // Waiting doesn't help then. Opening the app or the 15-minute check starts this again once it works.
            val waits = controller.state.value.storageInitState == StorageInitState.WAITS_FOR_UNLOCK
            if (!locked && !waits && ++failed == 3) return stopSelf()
            withTimeoutOrNull(60_000L) { lockChanges.first { it != change } }
        }
        val inVoiceChannel = controller.activeSpaceVoice.map { it.isIn }.distinctUntilChanged()
        scope.launch {
            combine(
                controller.state.map { it.isOnboarded && it.stayConnected }, controller.activeCall, controller.endingCalls, inVoiceChannel,
            ) { on, call, ending, inVoice -> on || call.phase.ongoing || ending > 0 || inVoice }.distinctUntilChanged().first { !it }
            stopSelf()
        }
        scope.launch {
            // Locking the phone hides the name in a notification that is already there.
            val phoneLock = combine(lockChanges, deviceLocked) { change, device -> change to device }
            combine(controller.activeCall, inVoiceChannel, appInFront, lockedCall, phoneLock) { call, inVoice, front, locked, lock ->
                Triple(call, front, locked) to (inVoice to lock)
            }
                .distinctUntilChanged().collect { (now, more) -> show(now.first, more.first, now.second, now.third) }
        }
        scope.launch { appInFront.collect { if (it) lockedCall.value = false } }
        scope.launch {
            val hurried = HashMap<String, QuickAnswers>()
            val pauseMs = { hub: String, askedAtMs: Long, mostMs: Long -> synchronized(hurried) { hurried.getOrPut(hub, ::QuickAnswers) }.pauseMs(askedAtMs, mostMs) }
            controller.watchSpaces(pauseMs) { hub, signals ->
                // In the open app, this shows on the Spaces tab.
                if (appInFront.value) controller.refreshSpacesOn(hub)
                for (signal in signals) HaydnAlerts.postFromSpaces(this@HaydnConnectionService, signal)
            }
        }
        scope.launch { appInFront.collect { if (!it) controller.saveSpaceNewsTime() } }
        scope.launch(Dispatchers.Default) { controller.state.collect { HaydnAlerts.follow(this@HaydnConnectionService, it) } }
        scope.launch {
            // During a call, somebody else's waits until this one is over.
            combine(lockedCall, controller.activeCall) { locked, call -> locked && !call.phase.ongoing }.distinctUntilChanged().collectLatest { ringing ->
                if (!ringing) return@collectLatest
                try {
                    startRinging()
                    delay(RING_MS)
                    // Nobody answered. The next check would say so too, but not if this comes first.
                    alertedWhileLocked = HaydnAlerts.post(this@HaydnConnectionService)
                    lockedCall.value = false
                } finally {
                    stopRinging()
                }
            }
        }
        scope.launch {
            controller.activeCall.map { it.callIdHex to it.phase }.distinctUntilChanged().collectLatest { (callId, phase) ->
                stopRinging()
                when (phase) {
                    CallPhase.INCOMING_RINGING -> {
                        val cameOver = controller.wakeChannelsOf(controller.activeCall.value)
                        watch.rangInApp(cameOver, SystemClock.elapsedRealtime())
                        // Already turned away on the lock screen, which couldn't tell the caller.
                        if (watch.takeDeclined(cameOver, SystemClock.elapsedRealtime())) {
                            controller.endActiveCall("hangup", callId)
                            return@collectLatest
                        }
                        startRinging()
                        delay(RING_MS)
                        controller.endActiveCall(CALL_NOT_ANSWERED, callId)
                    }
                    CallPhase.OUTGOING_RINGING -> {
                        // Longer than the other phone rings, so its answer decides first.
                        delay(RING_MS + 15_000L)
                        controller.endActiveCall(CALL_NOT_ANSWERED, callId)
                    }
                    CallPhase.CONNECTING -> {
                        // WebRTC reports no failure when the other phone sends no route at all.
                        delay(CONNECT_MS)
                        controller.endActiveCall("could not connect", callId)
                    }
                    else -> Unit
                }
            }
        }
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "haydn:connection")
        wakeLock = lock
        scope.launch {
            val inCall = combine(controller.activeCall, lockedCall, controller.endingCalls, inVoiceChannel) { call, ringing, ending, inVoice ->
                call.phase.ongoing || ringing || ending > 0 || inVoice
            }
            combine(inCall, appInFront, NetworkWatch.online, nothingToCheck, SyncPollingPolicy::keepsPhoneAwake).collect { if (it && !lock.isHeld) lock.acquire() else if (!it && lock.isHeld) lock.release() }
        }
        // Found at times that have nothing to do with the rounds below, see OwnAccount.kt.
        scope.launch {
            controller.state.map { state -> state.pendingHandleRequests.map { it.id } }.distinctUntilChanged().drop(1).collect {
                if (!appInFront.value) runCatching { HaydnAlerts.postUnread(this@HaydnConnectionService, controller) { alertedWhileLocked } }
            }
        }
        withContext(Dispatchers.Default) { keepChecking(controller) }
    }

    /** The open app checks for itself, so this waits until it is closed or locked. */
    private suspend fun keepChecking(controller: AndroidHaydnBetaController) {
        var offline = 0
        var channels: WakeChannels = controller.wakeChannels()
        val startedAtMs = SystemClock.elapsedRealtime()
        val hurried = QuickAnswers()
        while (true) {
            val wasOpen = appInFront.value
            if (wasOpen) {
                appInFront.first { !it }
                // Chats that were made meanwhile. The phone may be locked by now, and this only reads memory.
                channels = controller.wakeChannels()
            }
            // The open app syncs too, and what it read was seen there.
            val read = controller.readUpTo
            val readUpTo = { channel: String -> maxOf(startedAtMs, read.of(channel)) }
            val lockChange = lockChanges.value
            val returns = NetworkWatch.returns.value
            val locked = keyguard.isDeviceLocked
            // After a short look at the app, the message it was unlocked for is still no news. What the locked phone knew
            // is only good for the first check after that.
            if (wasOpen && (locked || !alertedWhileLocked)) {
                watch.clear()
                alertedWhileLocked = false
            }
            deviceLocked.value = locked
            val noChats = locked && channels.isEmpty()
            nothingToCheck.value = noChats && !controller.watchesSpaces
            fun interruptions(phase: CallPhase, lock: Flow<LockChanges> = lockChanges.filter { it != lockChange }) = merge(
                controller.activeCall.filter { it.phase.ongoing && it.phase != phase },
                lock,
                NetworkWatch.returns.filter { it != returns },
                appInFront.filter { it },
            )
            if (locked && !controller.activeCall.value.phase.ongoing && !lockedCall.value && channels.isNotEmpty()) {
                // While the phone stays locked, a new start would only send all questions again, and together.
                val unlocked = lockChanges.filter { change -> change.endsLockedWatch(lockChange) { keyguard.isDeviceLocked } }
                watchWhileLocked(controller, channels, readUpTo, merge(interruptions(CallPhase.IDLE, unlocked), lockedCall.filter { it }))
                continue
            }
            val reached = try {
                if (locked) {
                    checkWhileLocked(controller, channels, readUpTo)
                } else {
                    lockedCall.value = false
                    val watched = channels
                    val synced = controller.syncNow().isSuccess && controller.state.value.relayConnected
                    channels = controller.wakeChannels()
                    HaydnAlerts.postUnread(this, controller) { alertedWhileLocked && nothingSince(controller, watched, readUpTo) }
                    // Until then, what the locked phone alerted about is still to be read.
                    if (synced) {
                        watch.clear()
                        alertedWhileLocked = false
                    }
                    controller.state.value.relayConnected
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            offline = if (reached) 0 else offline + 1
            val phase = controller.activeCall.value.phase
            val wait = SyncPollingPolicy.backgroundDelayMs(phase.ongoing || lockedCall.value, offline, noChats)
            val mayHold = reached && !locked && !phase.ongoing
            merge(
                interruptions(phase),
                flow {
                    val askedAtMs = SystemClock.elapsedRealtime()
                    delay(if (mayHold && controller.awaitNews()) hurried.pauseMs(askedAtMs, wait) else wait)
                    emit(Unit)
                },
            ).first()
        }
    }

    /** Asks every server what is new and lets it wait with the answer, until there is an [interruption]. */
    private suspend fun watchWhileLocked(
        controller: AndroidHaydnBetaController, channels: WakeChannels, readUpTo: (String) -> Long, interruption: Flow<Any>,
    ) = coroutineScope {
        launch { controller.watchAccountWhileLocked() }
        for ((relay, names) in channels) launch {
            while (true) {
                val questions = controller.wakeQuestions(relay, names)
                val lookedAtMs = AtomicLong()
                coroutineScope {
                    // Whether each chat can have a question of its own depends on the network settings.
                    val isOutdated = CompletableDeferred<Unit>()
                    for (some in questions) launch {
                        watchWhileLocked(controller, relay, names, some, lookedAtMs, readUpTo) {
                            if (controller.wakeQuestions(relay, names).size != questions.size) isOutdated.complete(Unit)
                        }
                    }
                    isOutdated.await()
                    coroutineContext.cancelChildren()
                }
            }
        }
        interruption.first()
        coroutineContext.cancelChildren()
    }

    /** The same for [some] of the channels on one server. When it is down, only one of these looks for all [names] on the nodes. */
    private suspend fun watchWhileLocked(
        controller: AndroidHaydnBetaController, relay: String, names: List<String>, some: List<String>, lookedAtMs: AtomicLong,
        readUpTo: (String) -> Long, answered: () -> Unit,
    ) = coroutineScope {
        var last: WakeAnswer? = null
        var offline = 0
        var silentSinceMs = 0L
        val hurried = QuickAnswers()
        while (true) {
            val askedAtMs = SystemClock.elapsedRealtime()
            val answers = try {
                controller.awaitWake(relay, some, last)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val isBack = last == null
            last = answers.singleOrNull()?.takeIf { it.server == relay }
            offline = if (answers.isEmpty()) offline + 1 else 0
            if (offline == 1) silentSinceMs = askedAtMs
            val now = SystemClock.elapsedRealtime()
            val before = lookedAtMs.get()
            if (offline > 0 && NetworkWatch.online.value && SyncPollingPolicy.looksOnNodes(now - silentSinceMs, now - before) && lookedAtMs.compareAndSet(before, now)) {
                if (controller.lookOnNodes(names)) alertedWhileLocked = HaydnAlerts.post(this@HaydnConnectionService)
            }
            if (answers.isNotEmpty()) alertAbout(controller, answers, readUpTo)
            // After what this one knows, so that a call that is over doesn't ring.
            if (isBack && last != null) launch { alertAbout(controller, controller.checkSecondWake(some), readUpTo) }
            answered()
            val wait = SyncPollingPolicy.backgroundDelayMs(hasActiveCall = false, offline)
            // Not all phones at once, for example after the server was restarted.
            delay(if (last?.report?.waits == true) hurried.pauseMs(askedAtMs, wait) else wait + Random.nextLong(1_000L))
        }
    }

    /** A locked phone can't open its keys, so it can't read what arrived. The relay only says that something did. */
    private suspend fun checkWhileLocked(
        controller: AndroidHaydnBetaController, channels: WakeChannels, readUpTo: (String) -> Long,
    ): Boolean {
        val answers = askAll(controller, channels)
        if (answers.isEmpty()) return channels.isEmpty()
        alertAbout(controller, answers, readUpTo)
        return true
    }

    /** Whether the locked phone already alerted about all that is on the servers. If none answers, nobody knows. */
    private suspend fun nothingSince(controller: AndroidHaydnBetaController, channels: WakeChannels, readUpTo: (String) -> Long): Boolean {
        return watch.nothingSince(askAll(controller, channels), readUpTo, SystemClock.elapsedRealtime())
    }

    /** At once, so that a server that is down doesn't hold up hearing that a call is over. */
    private suspend fun askAll(controller: AndroidHaydnBetaController, channels: WakeChannels): List<WakeAnswer> =
        coroutineScope {
            channels.map { (relay, names) ->
                async {
                    try {
                        controller.checkWake(relay, names)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }

    @Synchronized
    private fun alertAbout(controller: AndroidHaydnBetaController, answers: List<WakeAnswer>, readUpTo: (String) -> Long) {
        val onCall = controller.wakeChannelsOf(controller.activeCall.value)
        val signal = watch.take(answers, readUpTo, SystemClock.elapsedRealtime(), onCall, controller.quietWakeChannels)
        // Also for a call that rang and wasn't answered.
        if (signal.message || (lockedCall.value && !signal.ringing)) alertedWhileLocked = HaydnAlerts.post(this)
        lockedCall.value = signal.ringing
    }

    /** Shows the notification that fits [call]. Returns false if Android refuses to keep the service running. */
    private fun show(call: ActiveCallState, inVoiceChannel: Boolean, appInFront: Boolean, lockedCall: Boolean): Boolean {
        HaydnAlerts.createChannels(this)
        val ongoing = call.phase.ongoing || lockedCall
        val locked = keyguard.isKeyguardLocked
        val screenOff = !getSystemService(PowerManager::class.java).isInteractive
        val app = HaydnAppControllerHolder.get(this).state.value
        val hide = (locked || screenOff) && app.genericLockscreenAlerts
        // Whoever has the unlocked phone may still not be allowed to open Haydn.
        val name = if (hide || AuthRequirementPolicy.requiresAppLock(app)) null else call.peerName.ifBlank { null }
        val notification = when {
            app.storageInitState != StorageInitState.READY ->
                quiet(
                    if (keyguard.isDeviceLocked) "Unlock your phone to connect"
                    else if (app.storageInitState == StorageInitState.WAITS_FOR_UNLOCK) "Unlock with your PIN or fingerprint to connect" else "Starting",
                )
            lockedCall && !call.phase.ongoing && !appInFront -> ringing(ActiveCallState(), null, locked = true)
            // The app shows its own call screen.
            !ongoing || appInFront -> quiet(if (ongoing) "Call in progress" else if (inVoiceChannel && !hide) "In a voice channel" else "Connected")
            call.phase == CallPhase.INCOMING_RINGING -> ringing(call, name, locked)
            else -> inCall(call, name, keyguard.isDeviceLocked)
        }
        val id = if (ongoing && !appInFront) CALL_NOTIFICATION else CONNECTED_NOTIFICATION
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val media = if (Build.VERSION.SDK_INT >= 30) mediaTypes(call, inVoiceChannel, ::allowed) else 0
        // Android only allows adding the microphone while the app is in front. The call goes on either way.
        return runCatching { ServiceCompat.startForeground(this, id, notification, base or media) }
            .recoverCatching { ServiceCompat.startForeground(this, id, notification, base) }
            .isSuccess
    }

    private fun allowed(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun quiet(text: String): Notification =
        NotificationCompat.Builder(this, HaydnAlerts.CONNECTED_CHANNEL)
            .setSmallIcon(chat.haydn.ui.R.drawable.haydn_mark)
            .setContentTitle("Haydn")
            .setContentText(text)
            .setContentIntent(HaydnAlerts.openApp(this))
            .setOngoing(true)
            .setSilent(true)
            .build()

    private fun ringing(call: ActiveCallState, name: String?, locked: Boolean): Notification {
        val builder = callBuilder(HaydnAlerts.CALL_CHANNEL)
            .callText(when {
                call.callIdHex.isEmpty() -> "Incoming call"
                call.videoEnabled -> "Incoming video call"
                else -> "Incoming audio call"
            })
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(person(name), hangUp(call), answer(call)))
        // Keeps the banner up until it is answered. Behind a lock screen it would open the app instead.
        if (!locked) builder.setFullScreenIntent(HaydnAlerts.openApp(this), true)
        return builder.build()
    }

    private fun inCall(call: ActiveCallState, name: String?, deviceLocked: Boolean): Notification =
        callBuilder(HaydnAlerts.CONNECTED_CHANNEL)
            // Until both phones are connected, this one has to read messages, and it can't while it is locked.
            .callText(if (deviceLocked && call.phase != CallPhase.ACTIVE) "Unlock your phone to connect the call" else "Call in progress")
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(person(name), hangUp(call)))
            .build()

    /** Before Android 12 the call style only shows a text of its own, unless it is also among the extras. */
    private fun NotificationCompat.Builder.callText(text: String) = setContentText(text)
        .addExtras(Bundle().apply { putCharSequence(NotificationCompat.EXTRA_TEXT, text) })

    private fun callBuilder(channel: String) = NotificationCompat.Builder(this, channel)
        .setSmallIcon(android.R.drawable.stat_sys_phone_call)
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setContentIntent(HaydnAlerts.openApp(this))
        .setOngoing(true)

    /** Without a [name], because it is unknown or hidden, the logo stands for the caller. */
    private fun person(name: String?) = Person.Builder().setName(name ?: "Haydn").setImportant(true)
        .apply { if (name == null) setIcon(IconCompat.createWithResource(this@HaydnConnectionService, R.mipmap.ic_launcher)) }
        .build()

    private fun hangUp(call: ActiveCallState): PendingIntent = PendingIntent.getService(
        this, 1,
        Intent(this, HaydnConnectionService::class.java).setAction(ACTION_HANG_UP).putExtra(EXTRA_CALL, call.callIdHex),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun answer(call: ActiveCallState): PendingIntent = PendingIntent.getActivity(
        this, 2,
        Intent(this, MainActivity::class.java).setAction(ACTION_ANSWER)
            .putExtra(EXTRA_CALL, call.callIdHex).putExtra(EXTRA_KEY, answerKey)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Rings with the phone's own ringtone, which follows its volume and silent mode, and lights the screen. */
    private fun startRinging() {
        stopRinging()
        ringtone = runCatching {
            RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                isLooping = true
                play()
            }
        }.getOrNull()
        @Suppress("DEPRECATION")
        runCatching {
            getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "haydn:ringing",
            ).acquire(10_000L)
        }
    }

    private fun stopRinging() {
        runCatching { ringtone?.stop() }
        ringtone = null
    }

    companion object {
        private const val CONNECTED_NOTIFICATION = 1
        private const val CALL_NOTIFICATION = 2
        private const val RING_MS = 45_000L
        private const val CONNECT_MS = 45_000L
        private const val ACTION_HANG_UP = "chat.haydn.app.HANG_UP"
        private const val ACTION_ANSWER = "chat.haydn.app.ANSWER"
        private const val ACTION_OPEN_CHAT = "chat.haydn.app.OPEN_CHAT"
        private const val EXTRA_CALL = "call"
        private const val EXTRA_KEY = "key"

        /** Other apps can open the main screen too. Only an intent carrying this may answer a call. */
        private val answerKey: String by lazy { PlatformCrypto.randomBytes(16).joinToString("") { "%02x".format(it) } }

        internal val screens = ScreensInFront()

        /** True while the app is open, unlocked and checking for messages itself. */
        internal val appInFront: StateFlow<Boolean> get() = screens.any

        /** Android can refuse this while the app is closed. Then it returns false, and the 15-minute check tries again. */
        fun start(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, HaydnConnectionService::class.java))
        }.isSuccess

        /** The call to answer if [intent] is this app's own Answer button. Empty if it was still locked away. */
        fun answeredCall(intent: Intent?): String? = intent
            ?.takeIf { it.action == ACTION_ANSWER && it.getStringExtra(EXTRA_KEY) == answerKey }
            ?.getStringExtra(EXTRA_CALL)

        /** Opens this chat, from its alert. */
        fun openChat(context: Context, chat: String): PendingIntent = PendingIntent.getActivity(
            context, 3,
            Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_CHAT).setData(Uri.fromParts("haydn-chat", chat, null))
                .putExtra(ChatAlerts.EXTRA_CHAT, chat).putExtra(EXTRA_KEY, answerKey)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** The chat to open if [intent] is from one of this app's own alerts. */
        fun chatToOpen(intent: Intent?): String? = intent
            ?.takeIf { it.action == ACTION_OPEN_CHAT && it.getStringExtra(EXTRA_KEY) == answerKey }
            ?.getStringExtra(ChatAlerts.EXTRA_CHAT)
    }
}

/** Starts checking again after the phone restarts or the app is updated. The service stops itself if it is not wanted. */
class HaydnStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            HaydnConnectionService.start(context)
        }
    }
}

/** Alerts about messages. They only name a sender or quote something while the phone is unlocked, see [ChatAlerts]. */
internal object HaydnAlerts {
    const val CONNECTED_CHANNEL = "haydn_connected"
    const val CALL_CHANNEL = "haydn_calls"
    const val MESSAGE_CHANNEL = "haydn_generic_alerts"
    const val MESSAGE_NOTIFICATION = 1001
    private const val SPACES_CHANNEL = "haydn_spaces"
    private const val SPACES_NOTIFICATION = 1002
    /** Not the same as for a mention, or only one of the two would show. Nothing else says it, so opening the app leaves it there. */
    private const val FULL_SPACE_NOTIFICATION = 1004

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannels(listOf(
            NotificationChannel(CONNECTED_CHANNEL, "Connection", NotificationManager.IMPORTANCE_MIN),
            // The service plays the ringtone.
            NotificationChannel(CALL_CHANNEL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
                .apply { setSound(null, null) },
            NotificationChannel(MESSAGE_CHANNEL, "Haydn messages", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE },
            NotificationChannel(SPACES_CHANNEL, "Spaces", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE },
        ))
    }

    fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * Alerts about anything new, and marks it as alerted only once the notification is really up. [alreadyAlerted]: the
     * locked phone, which couldn't read them, has already alerted about all messages.
     */
    suspend fun postUnread(
        context: Context, controller: AndroidHaydnBetaController, alreadyAlerted: suspend () -> Boolean = { false },
    ): Unit = posting.withLock {
        val keys = controller.peekUnnotifiedIncomingKeys()
        // Saving can fail, for example if the phone was just locked. That must not repeat the alert.
        if (!alerted.containsAll(keys)) {
            // Requests to chat don't wake a locked phone.
            val known = keys.all { it.startsWith("msg|") } && alreadyAlerted()
            val chats = keys.filter { it.startsWith("msg|") }.map { it.split('|')[1] }.toSet()
            val alerts = controller.state.value.chatAlerts(chats, ChatAlerts.isLocked(context))
            if (!post(context, alerts, silent = known) && !known) return@withLock
            alerted = keys.toSet()
        }
        if (keys.isNotEmpty()) controller.acknowledgeNotifiedIncomingKeys(keys)
    }

    /** The service and the regular check would otherwise both alert about the same messages. */
    private val posting = Mutex()
    private var alerted = emptySet<String>()

    fun clearUnread(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(MESSAGE_NOTIFICATION)
        manager.cancel(SPACES_NOTIFICATION)
        ChatAlerts.cancelAll(context)
    }

    /** True if the user knows now, also because the app is on the screen. */
    fun post(context: Context): Boolean = post(context, emptyList(), silent = false)

    /** With [alerts], this one stands for them on the lock screen and makes no sound. [silent]: the user knows already. */
    private fun post(context: Context, alerts: List<ChatAlert>, silent: Boolean): Boolean {
        if (silent && alerts.isEmpty()) return true
        if (!mayPost(context, MESSAGE_CHANNEL)) return HaydnConnectionService.appInFront.value
        ChatAlerts.post(context, MESSAGE_CHANNEL, alerts, silent)
        return post(context, MESSAGE_CHANNEL, MESSAGE_NOTIFICATION, "You may have new messages", stands = alerts.isNotEmpty())
    }

    /** Alerts follow what happens to their messages. */
    fun follow(context: Context, state: HaydnAppState) = ChatAlerts.follow(context, MESSAGE_CHANNEL, state)

    fun postFromSpaces(context: Context, signal: SpaceSignal): Boolean = post(
        context, SPACES_CHANNEL, if (signal == SpaceSignal.FULL) FULL_SPACE_NOTIFICATION else SPACES_NOTIFICATION,
        when (signal) {
            SpaceSignal.MENTIONED -> "Somebody mentioned you in a Space"
            SpaceSignal.FULL -> "Too many files came into one of your Spaces today. The moderation log says where and from whom."
            SpaceSignal.POSTED -> "There are new posts in a Space"
        },
        whileOpen = signal == SpaceSignal.FULL,
    )

    private fun mayPost(context: Context, channel: String, whileOpen: Boolean = false): Boolean {
        if (HaydnConnectionService.appInFront.value && !whileOpen) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        createChannels(context)
        // The person may have turned off this kind of notification only.
        return manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun post(context: Context, channel: String, id: Int, text: String, stands: Boolean = false, whileOpen: Boolean = false): Boolean {
        val appInFront = HaydnConnectionService.appInFront
        if (appInFront.value && !whileOpen) return true
        if (!mayPost(context, channel, whileOpen)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.notify(id, NotificationCompat.Builder(context, channel)
            .setSmallIcon(chat.haydn.ui.R.drawable.haydn_mark)
            .setContentTitle("Haydn")
            .setContentText(text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .apply { if (stands) setGroup(ChatAlerts.GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN) }
            .build())
        // It was opened just now, and has cleared the alerts already.
        if (appInFront.value) clearUnread(context)
        return true
    }
}

/**
 * A server that always answers at once, for whatever reason, would keep the phone awake all day. Several answers in a row are
 * normal while a chat is set up or people write quickly, so the pause between them starts short and gets longer.
 */
internal class QuickAnswers {
    private var inARow = 0

    /** How long to wait after an answer to the question from [askedAtMs], [mostMs] at most. */
    fun pauseMs(askedAtMs: Long, mostMs: Long, nowMs: Long = SystemClock.elapsedRealtime()): Long {
        inARow = if (nowMs - askedAtMs < 1_000L) inARow + 1 else 0
        return if (inARow <= 3) 0L else (50L shl minOf(inARow - 3, 12)).coerceAtMost(mostMs)
    }
}

/** How often the phone was unlocked or its screen went off, and how often it was unlocked. */
internal data class LockChanges(val all: Int = 0, val unlocks: Int = 0) {
    fun after(unlocked: Boolean) = LockChanges(all + 1, if (unlocked) unlocks + 1 else unlocks)

    /** Whether a locked phone's questions from [seen] have to end. A screen that only lit up and went dark again changes nothing. */
    fun endsLockedWatch(seen: LockChanges, isLocked: () -> Boolean): Boolean =
        unlocks != seen.unlocks || all != seen.all && !isLocked()
}
