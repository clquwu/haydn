package chat.haydn.shared

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceAccount
import org.coppice.client.CoppiceApprovalPolicy
import org.coppice.client.CoppiceByteTransport
import org.coppice.client.CoppiceEndpoint
import org.coppice.client.CoppiceFailure
import org.coppice.client.CoppiceKeyStore
import org.coppice.client.CoppiceOwner
import org.coppice.client.CoppiceStorage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Hardened Android Beta messaging engine backed by pinned `coppice-client` JNI (`libcoppice_mobile.so`),
 * Android Keystore `SealedKeyStore`, rollback-witnessed AES-256-GCM local projection under `noBackupFilesDir`,
 * multi-operator `services/haydn-relay` with per-component partial failover, exact-match handles, and TURN calls.
 *
 * Security invariants enforced (Audits C-01..C-04, H-01..H-11, M-03..M-09, L-01..L-03):
 * - True single-writer transaction serialization (`txMutex` + `Dispatchers.IO.limitedParallelism(1)`).
 * - Authenticated NTRU-sealed invitations (`IntroductionInbox`), link-pinned `#a=<root>&o=<offerSha256>`,
 *   and `bind_owner`/`verify_owner` signed acceptance transcripts (C-01, H-11).
 * - `bind_bootstrap`/`verify_bootstrap`, `ApprovalMode::Journal` with exact `approval_id` journal decisions,
 *   `strictOwnerPolicy`, and signed `joiner_ready` proofs (C-02).
 * - Fail-closed consecutive `AccountStatement` freshness checks for BOTH local and peer roots before every send (H-01).
 * - Safe restore distinguishing 404 vs network/divergence, publish-then-readback before local `observe`,
 *   and optional lost-device revocation via `change_devices` (H-02).
 * - Transactional encrypted Android outbox (`PersistedOutboxDraft`) reconciling via `send_operation`,
 *   contiguous-prefix `retire_sends`, and per-conversation egress fencing on revocation (H-03, H-04).
 * - SDK-verified Coppice member attribution + fail-closed DM sender matching (H-05).
 * - Explicit `StorageInitState` (`FRESH`/`READY`/`LOCKED_OR_CORRUPTED`) blocking accidental wipe (H-07).
 * - Independent Keystore rollback witness + dir `fsync`, per-operator `serverId`, mandatory media SHA-256
 *   verification, pre-upload auth checks, and durable verified-root records (M-03, M-05, M-06, M-07).
 */
/** With room for what the SDK adds itself: once it has more than 256 unsent records in a chat, it sends none of them. */
internal const val ANDROID_MAX_DRAFTS_PER_CHAT = 200
internal const val ANDROID_OUTBOX_RETIRE_THRESHOLD = 32
internal const val MAX_CLOCK_DIFFERENCE_SECS = 300L
private const val ENOUGH_HITS = 200
private const val TRENDING_GIFS_LIFE_MS = 10L * 60 * 1000

internal const val ANDROID_MAX_OUTBOX_BYTES = 4 * 1024 * 1024

internal fun expiredInvite(clockWrong: Boolean) =
    if (clockWrong) HaydnErrorCopy.CLOCK_WRONG else "This invite has expired or is no longer available."

internal class MalformedMailboxFrameException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal class CoppiceCommandError(val code: String) : IllegalStateException("Coppice error: $code")

/** Only the debug build says so in its manifest, also when it is shrunk like a release. */
fun Context.isTestBuild(): Boolean =
    packageManager.getApplicationInfo(packageName, android.content.pm.PackageManager.GET_META_DATA).metaData?.getBoolean("chat.haydn.TEST_BUILD") == true

class AndroidHaydnBetaController(
    context: Context,
) : HaydnBetaController {

    internal val appContext = context.applicationContext.also(NetworkWatch::start)
    internal val stateStore = AndroidEncryptedStateStore(appContext)
    init {
        val isTest = appContext.isTestBuild()
        WebSocketConnection.allowsPlain = isTest
        PhotoWriter.logs = isTest
        stateStore.mediaCache.waiting = { state.value.spaces.flatMap { space -> space.waitingPosts.flatMap { post -> post.files.flatMap { file -> (0 until FilePieces.partsIn(file.size)).map { partName(file.id, it) } } } } }
    }
    private val sdkLog: (String) -> Unit = { if (testBuild) android.util.Log.w("HaydnSdk", it) }
    /** Everything in the SDK is opened with this. */
    internal val sdkRoom = SdkRoom(log = sdkLog, now = android.os.SystemClock::elapsedRealtime)
    internal val p0Engine = AndroidCoppiceEngine()
    internal val callSm = CallStateMachine()
    internal val groupCall = GroupCallPeers()
    internal val directWays = DirectWays { hidesAddressIn(it) }
    internal val directFiles = DirectFiles(appContext, directWays)
    private val addressForFiles = AddressForFiles()
    internal val brokenUploads = BrokenUploads()
    internal val fullChats = FullChats()
    internal val largeFileWork = LargeFileWork()
    override val largeFileProgress get() = largeFileWork.moving
    internal val webRtcEngine: AndroidWebRtcEngine by lazy {
        AndroidWebRtcEngine(
            appContext = appContext,
            onLocalIceCandidate = { callIdHex, peerKey, sdpMid, sdpMLineIndex, candidateSdp ->
                controllerScope.launch {
                    txMutex.withLock {
                        val cur = synchronized(callSm) { callSm.state }
                        if (cur.callIdHex != callIdHex || cur.phase == CallPhase.IDLE || cur.phase == CallPhase.ENDED) {
                            return@withLock
                        }
                        if (!synchronized(callSm) { callSm.allowIceCandidate(candidateSdp, cur.iceMode) }) {
                            return@withLock
                        }
                        val iceEvent = HaydnEvent(
                            eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                            createdAtMs = PlatformCrypto.nowEpochMillis(),
                            kind = EventKind.CallIce(
                                callIdHex = callIdHex,
                                sdpMid = sdpMid,
                                sdpMlineIndex = sdpMLineIndex,
                                candidate = candidateSdp,
                            ),
                        )
                        if (cur.isGroupCall) {
                            runCatching {
                                sendGroupCallEvent(cur.conversationId, iceEvent.kind, to = peerKey)
                            }
                        } else {
                            val meta = runCatching { ensureAuthorizedForCall(cur.conversationId) }.getOrNull()
                            if (meta != null && meta.enrollmentComplete && !meta.egressFenced) {
                                runCatching { enqueueAndTransmitControlEvent(meta, iceEvent) }
                            }
                        }
                    }
                }
            },
            onPeerConnected = { callIdHex, _ ->
                synchronized(callSm) {
                    _activeCall.value = callSm.markMediaConnected(callIdHex, android.os.SystemClock.elapsedRealtime())
                }
            },
            onPeerDisconnected = { callIdHex, peerKey, reason ->
                val cur = synchronized(callSm) { callSm.state }
                if (cur.callIdHex == callIdHex && cur.isGroupCall) {
                    controllerScope.launch { serializedTx { groupCallPeerLeft(callIdHex, peerKey) } }
                    if (reason == NO_CALL_SERVER) noCallServer.tryEmit(Unit)
                } else if (reason == NO_CALL_SERVER) {
                    // The other phone may still be ringing.
                    if (cur.callIdHex == callIdHex) {
                        noCallServer.tryEmit(Unit)
                        controllerScope.launch { endActiveCall(reason, callIdHex) }
                    }
                } else {
                    val ended = synchronized(callSm) {
                        callSm.endOnly(callIdHex, reason)?.also { _activeCall.value = callSm.resetToIdle() }
                    }
                    // The next call may have started by now.
                    if (ended != null) webRtcEngine.endSession(callIdHex)
                }
            },
            onCameraFacing = { callIdHex, front -> synchronized(callSm) { _activeCall.value = callSm.onCameraFacing(callIdHex, front) } },
            onCameraFailed = { callIdHex -> synchronized(callSm) { _activeCall.value = callSm.onCameraFailed(callIdHex) } },
            onPeerCamera = ::noteCamera,
        )
    }

    override val webRtcEglContext: Any?
        get() = runCatching { webRtcEngine.eglBaseContext }.getOrNull()

    override fun attachLocalVideoSink(sink: Any?) {
        runCatching { webRtcEngine.attachLocalVideoSink(sink as? org.webrtc.VideoSink) }
    }

    override fun attachRemoteVideoSink(sink: Any?) {
        runCatching { webRtcEngine.attachRemoteVideoSink(sink as? org.webrtc.VideoSink) }
    }

    override fun attachPeerVideoSink(account: String, sink: Any?) {
        runCatching { webRtcEngine.attachPeerVideoSink(account, sink as? org.webrtc.VideoSink) }
    }

    @Volatile
    private var cameraOnAtMs = 0L

    /** Somebody else in the group call turned their camera on or off. */
    internal fun noteCamera(callIdHex: String, account: String, on: Boolean) = synchronized(callSm) {
        val group = bundle.smallGroups[callSm.state.conversationId]
        val camera = CallCamera(account, group?.memberDisplayNames?.get(account).orEmpty().ifEmpty { "Member" })
        _activeCall.value = callSm.onCamera(callIdHex, camera, on)
        val justNow = android.os.SystemClock.elapsedRealtime() - cameraOnAtMs < 5_000L
        if (on && callSm.losesPlaceTo(account, bundle.appState.meAccountIdHex, justNow)) toggleCallVideo()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val singleWriter: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    internal val txMutex = Mutex()
    private val uncaughtHandler = CoroutineExceptionHandler { _, error ->
        if (error is Error) {
            Thread.currentThread().let { thread -> thread.uncaughtExceptionHandler?.uncaughtException(thread, error) }
        } else if (testBuild) {
            android.util.Log.e("Haydn", "Uncaught in controllerScope: ${error.javaClass.simpleName}")
        }
    }
    internal val controllerScope = CoroutineScope(SupervisorJob() + singleWriter + uncaughtHandler)

    /** How many are waiting for their turn. */
    internal val waitingTurns = java.util.concurrent.atomic.AtomicInteger()

    internal suspend inline fun <T> serializedTx(crossinline block: suspend () -> T): T =
        withContext(singleWriter) {
            waitingTurns.incrementAndGet()
            try {
                txMutex.lock()
            } finally {
                waitingTurns.decrementAndGet()
            }
            try {
                block()
            } finally {
                txMutex.unlock()
            }
        }

    internal val givingWay = GivingWay()

    /** For what the user does, and for calls. With a slow connection, checking the account takes long, and stops for this. */
    internal suspend inline fun <T> urgentTx(crossinline block: suspend () -> T): T {
        val request = givingWay.request()
        try {
            return serializedTx {
                request.end()
                block()
            }
        } finally {
            request.end()
        }
    }

    /** One sync at a time. Always taken before [txMutex], never while holding it. */
    internal val syncMutex = Mutex()

    /** One check of the servers at a time, see [checkServers]. */
    internal val serverCheck = Mutex()

    internal val savedProxy = SavedProxy(File(appContext.noBackupFilesDir, "haydn-crash"))

    @Volatile
    internal var bundle: PersistedBetaBundle = PersistedBetaBundle()
        set(value) {
            field = value
            if (value.appState.storageInitState == StorageInitState.READY) {
                WayOut.use(Way(value.appState.socks5ProxyAddress.trim()))
            }
        }
    internal var usernamesLeftBehindAskedAtMs = 0L
    internal val deletedCheckedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    internal val lookingAtHeld = HashSet<String>()
    /** Only touched while holding [callSm]. */
    internal var callOver: CallOver? = null
    /** One question at a time. */
    internal val askingIfHungUp = Mutex()
    /** One restored chat goes on after the other, see [goOnNow]. */
    internal val goingOn = Mutex()
    internal val browserSessions = mutableMapOf<String, BrowserSession>()
    internal val browserPolls = BrowserPolls(controllerScope)
    internal val browserChats = BrowserChats()
    internal val _state = MutableStateFlow(HaydnAppState())
    override val state: StateFlow<HaydnAppState> = _state.asStateFlow()

    override val noCallServer = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    internal val _activeCall = MutableStateFlow(ActiveCallState())
    override val activeCall: StateFlow<ActiveCallState> = _activeCall.asStateFlow()

    internal val deploymentHex = HaydnConstants.DEPLOYMENT_BETA_V1_HEX

    internal var cachedRelayUrls: List<String> = emptyList()
    private var cachedChatServers: Set<String> = emptySet()
    internal val serverOutages = ServerOutages()
    /** The signed list of servers, once it was read. */
    @Volatile
    internal var serverList: ServerList? = null
        private set
    @Volatile
    internal var spareServers: List<String> = emptyList()

    /** Only during a request that the user agreed to. */
    @Volatile
    internal var asksSpareDirectly = false

    internal fun useServerList(list: ServerList?) {
        serverList = list
        controllerScope.launch {
            quietly {
                serializedTx {
                    val next = bundle.appState.withServersFrom(list)
                    // Written with the next change. Until then it follows from the list each time.
                    if (next != bundle.appState) {
                        bundle = bundle.copy(appState = next)
                        _state.update { it.withServersFrom(list) }
                    }
                    leaveServersOffTheList()
                }
            }
        }
    }

    /**
     * Before anything is sent, so that nothing goes through a server that was taken off the list. Also in every full sync: a new
     * account has to know the first list as well, or it couldn't tell later what is missing.
     */
    internal fun leaveServersOffTheList() {
        val list = serverList ?: return
        if (bundle.appState.storageInitState != StorageInitState.READY) return
        val next = bundle.withServerList(list, PlatformCrypto.nowEpochMillis())
        if (next == bundle) return
        for (server in next.wereListed - bundle.wereListed) list.identityOf(server)?.let { serverKeyring.learned.putIfAbsent(server, it) }
        val moved = next.appState.relayUrls != bundle.appState.relayUrls
        commitBundle(if (moved) syncHandleDiscoveryFields(next) else next)
        if (!moved) return
        cachedOwnerSessions.clear()
        closeCachedEndpoint()
        cachedRelayClient = null
        lastFullHousekeepingAtMs = 0L
    }

    /** True when [server] is silent although others answer. */
    private suspend fun doesNotAnswer(server: String, askedThrough: List<String>): Boolean {
        val client = relayClientFor(listOf(server), through = (askedThrough + bundle.appState.relayUrls).distinct())
        val account = bundle.appState.meAccountIdHex
        if (client.accountStatus(server, account) != null) return false
        // Only an answer from another one shows that it isn't the phone that has no connection.
        askedThrough.any { it.trim().trimEnd('/') != server && client.accountStatus(it.trim().trimEnd('/'), account) != null }
        return serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(server))
    }

    internal val serverKeyring = ServerKeyring({ serverList }, { bundle.serverIdentities }, { bundle.serverDelays })
    internal val delayWatch = DelayWatch()
    private val uploadChoice = UploadChoice()
    private val passingOn = PassingOn()
    private val downloadChoice = DownloadChoice()
    internal val downTimes = DownTimes()
    /** What the servers last said about their room. */
    internal val rooms = java.util.concurrent.ConcurrentHashMap<String, Room>()
    /** Which version of the user's own account record each chat server has, since the app started. */
    internal val sharedAccountRecords = java.util.concurrent.ConcurrentHashMap<String, String>()
    internal val chatServerRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** By chat, when to try adding its second server again. */
    internal val secondServerRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** By chat, servers that didn't want to be its second one in this round. */
    internal val refusedSecondServers = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    /** Chats for which one of them doesn't work with others at all. */
    internal val refusedForLong: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** By server and chat, when to read again what is left there, and how often that failed although it answers. */
    internal val leftServerRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    internal val leftServerTries = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** When a server last heard of an account of a chat, by the account's namespace and the server. */
    internal val toldAtMs: MutableMap<String, Long> = java.util.concurrent.ConcurrentHashMap()

    /** Chats that one of their two servers doesn't know any more. The owner registers them again. */
    internal val chatsLostByServer: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Chats that no server knows any more. Usually their owner archived them. */
    internal val refusedChats: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** By server, when to ask it again to close old chats. */
    internal val closeRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Read while the phone is locked: where to ask about a wake channel when the first server is down. */
    @Volatile internal var secondWakeServers: Map<String, String> = emptyMap()
    /** By wake channel, the chats that go over Quilibrium. */
    @Volatile internal var chatsOnNodes: Map<String, String> = emptyMap()
    /** Chats with something that came from the nodes while the phone was locked. They are read first after that. */
    internal val cameWhileLocked: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    internal var cachedRelayClient: HttpRelayClient? = null
        set(value) {
            // The servers or the way to them may be others now.
            if (value == null) {
                questionLines.cut()
                standingQuestions.stop()
                recordWatch.stop()
                ownNews.stop()
                ownWatch.stop()
            }
            field = value
        }

    internal val cachedKeyStores = mutableMapOf<String, CoppiceKeyStore>()
    internal var lastFullHousekeepingAtMs: Long = 0L
    /** What the screen says while only [OwnClock] has a problem. It says nothing about the chats. */
    internal var ownError: String? = null
    /** Whether every server said last which requests for invites there are. */
    internal var knowsInviteRequests = false
    /** A server made this network wait with new accounts. */
    internal var newAccountAgainAtMs: Long = 0L
    /** When this phone last put its username back on a server that had lost it. */
    internal val usernamesPutBackAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** When the next account for later chats is made. */
    internal var spareAgainAtMs: Long = 0L
    internal var spareInMaking: Job? = null
    internal val chatAccountNames by lazy { ChatAccountNames(File(appContext.noBackupFilesDir, CHAT_ACCOUNT_NAMES)) }
    internal val changeMemory = ChangeMemory()
    internal val groupWork = GroupWork()
    internal val holdTimes = HoldTimes()
    private val questionLines = QuestionLines(controllerScope, holdTimes)
    internal val standingQuestions = StandingQuestions(controllerScope, ask = ::askOnLine)
    internal val spreadPace = SpreadPace()
    @Volatile internal var spreading: kotlinx.coroutines.Job? = null
    internal val recordWatch = RecordWatch(controllerScope, android.os.SystemClock::elapsedRealtime, awaitTurn = { kotlinx.coroutines.withTimeoutOrNull(100_000L) { questionLines.awaitPing() } }, plannedAtMs = { server, contact ->
        val now = PlatformCrypto.nowEpochMillis()
        bundle.plannedToAskAtMs(contact, server, now)?.let { it - now + android.os.SystemClock.elapsedRealtime() }
    }, ask = ::askOnLine)
    internal val expectedMarks = ExpectedMarks()
    internal val vainMarks = VainMarks(android.os.SystemClock::elapsedRealtime)
    internal val ownAccount = OwnMemory(android.os.SystemClock::elapsedRealtime)
    /** Whether something happened for the user's own account. */
    internal val ownNews = StandingQuestions(controllerScope, unusedMs = 180_000L, ask = ::askOnLine)
    internal val ownWatch: RecordWatch = RecordWatch(controllerScope, android.os.SystemClock::elapsedRealtime, startsAfterMs = { ownStartsAfterMs() }, ask = ::askOnLine)
    internal val ownClock: OwnClock = OwnClock(
        controllerScope, android.os.SystemClock::elapsedRealtime, firstAfterMs = { ownStartsAfterMs() },
        keepOpen = { keepOwnQuestions(it) }, turn = { ownTurn() }, isUrgent = { bundle.hasUrgentOwnWork() }, listen = { hearOwnNews() },
        isLocked = ::isPhoneLocked,
    )
    internal val shortUses = ShortUses(controllerScope, android.os.SystemClock::elapsedRealtime, isLocked = ::isPhoneLocked, ways = ControllerShortUses(this))
    internal val keysAtLock = KeysAtLock(
        controllerScope, isLocked = ::isPhoneLocked, isScreenOn = { appContext.getSystemService(android.os.PowerManager::class.java).isInteractive },
        forgetKeys = { forgetKeysNow() }, closeAccounts = { closeUnusedAccounts() },
    )
    internal val needAccounts = java.util.concurrent.atomic.AtomicInteger()
    internal fun stillLocked() = isPhoneLocked()
    /** What came while the phone was locked. Only touched inside [serializedTx], or set once. */
    @Volatile internal var foundRequests: FoundRequests? = null
    internal val aheadMemory = AheadMemory()
    internal val missingRecords = MissingRecords(android.os.SystemClock::elapsedRealtime)
    internal fun isPhoneLocked() = appContext.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == true
    @Volatile internal var preparedAtMs = 0L

    private suspend fun askOnLine(server: String, question: ChangeQuestion): ChangeReply =
        relayClientForChat(server).askOnLine(question, server).also { recordWatch.heard(server); ownWatch.heard(server) }

    internal val quilibrium = QuilibriumDelivery(File(appContext.noBackupFilesDir, "haydn-quilibrium"), { WayOut.current().proxy }) {
        bundle.chatsStartingOnNodes().mapValues { it.value.secret } +
            bundle.conversationMeta.mapNotNull { (group, meta) -> meta.quilibrium.route?.let { group to it.secret } }
    }.also {
        NetworkWatch.endOthers = { it.networkChanged(); questionLines.cut() }
        WayOut.proxyChanged = { it.proxyChanged(); endCallsFromBefore() }
    }
    internal val quilibriumMemory = QuilibriumMemory()
    internal val groupsOnNodes = GroupsOnNodes()
    internal val newsMemory = NewsMemory()
    /** Only touched inside `serializedTx`. */
    internal var allHealthy: AllHealthy? = null
    internal var nextHistoryAtMs = 0L

    /**
     * Content-addressed LRU cache for standalone `verifyStatementJsonAndMeta` (when `previousJson == null`).
     * Keyed by `"$accountIdHex|${sha256(statementJson)}"` — strictly deterministic for fixed namespace/deployment,
     * avoiding 6× redundant Falcon-1024 JNI verifications per send & 1.5s poll with zero security downgrade.
     */
    internal val verifiedStatementCache = LinkedHashMap<String, VerifiedStatementInfo>(64)

    /**
     * Single serialized cached active `CoppiceOwner` + `CoppiceEndpoint` handle owned strictly inside
     * `serializedTx` (AGENTS.md §2.2: one SDK writer per protected store). Eliminates SQLite reopen/close
     * overhead on every message send and 1.5s active-chat poll. Closed cleanly on chat switch, enrollment
     * direct-open, fence, error, init, onboarding, or relay change.
     */
    internal class DelegatingEndpointTransport : CoppiceByteTransport {
        @Volatile
        var delegate: CoppiceByteTransport? = null

        override fun exchange(kind: Int, route: ByteArray, request: ByteArray): ByteArray {
            val d = delegate ?: throw IOException("Endpoint transport unbound")
            return d.exchange(kind, route, request)
        }
    }

    internal data class CachedEndpointKey(
        val groupIdHex: String,
        val endpointAttempt: Int,
        val isOwner: Boolean,
        val myMemberIdHex: String,
        val peerMemberIdHex: String,
        /** Also says for which server it is. */
        val config: String,
    )

    internal var cachedEndpointKey: CachedEndpointKey? = null
    internal var cachedEndpointOwner: CoppiceOwner? = null
    internal var cachedEndpoint: CoppiceEndpoint? = null
    internal var cachedEndpointTransport: DelegatingEndpointTransport? = null

    internal fun closeCachedEndpoint() {
        val ep = cachedEndpoint
        val owner = cachedEndpointOwner
        cachedEndpoint = null
        cachedEndpointOwner = null
        cachedEndpointKey = null
        cachedEndpointTransport?.delegate = null
        cachedEndpointTransport = null
        // Always close child endpoint BEFORE parent owner (exact LIFO order)
        if (ep != null) {
            sdkRoom.close(ep)
        }
        if (owner != null) {
            sdkRoom.close(owner)
        }
    }

    internal fun keyStoreFor(ns: String): CoppiceKeyStore =
        cachedKeyStores.getOrPut(ns) { CoppiceKeyStore(appContext, ns) }

    internal fun invalidateCachedKeyStore(ns: String) {
        cachedKeyStores.remove(ns)
    }

    internal fun clearCachedKeyStores() {
        cachedKeyStores.clear()
    }

    /** Searching and copying a Space sign requests outside the transaction lock, and the account has one user at a time. */
    private val accountLock = Any()

    internal var backupMemory = BackupMemory()
    /** When the server was last asked about each request by username. */
    internal val handleAskedAtMs = mutableMapOf<String, Long>()
    /** By invite, when it was last asked about with nothing left to do. Only touched inside [serializedTx]. */
    internal val openInviteAskedAtMs = mutableMapOf<String, Long>()
    internal val sentInviteAskedAtMs = mutableMapOf<String, Long>()

    internal fun closeOpenAccounts(): Unit = synchronized(accountLock) { sdkRoom.closeAllKept() }

    internal fun closeOpenAccount(ns: String): Unit = synchronized(accountLock) { sdkRoom.closeKept(ns) }

    internal fun defaultLocalDebugRelayUrl(): String = "http://127.0.0.1:8787"

    /** Audit R4-H01: fail-closed in-memory egress fence engaged BEFORE disk commits so failed saves cannot re-open egress! */
    internal val liveFencedConversations = mutableSetOf<String>()

    /** Audit R4-M07: cache short-lived Owner RPC session tokens per (groupId|originOp) to avoid minting on every tick. */
    internal val cachedOwnerSessions = mutableMapOf<String, Triple<String, String, Long>>() // key -> (token, baseUrl, expiresAtMs)

    /** Audit R7-M19: actual foreground thread screen visibility (separate from persisted activeConversationId). */
    @Volatile
    internal var foregroundThreadConversationId: String? = null

    /**
     * Audit Neon R10-M01 / Codex R10-M11: in-memory hydrated older-history pages merged into `_state.value`
     * WITHOUT writing >500 messages through `stateStore.save()` (keeping `state.*.enc` bounded while older
     * messages remain visible in the thread UI!).
     */
    internal val hydratedOlderMessages = mutableMapOf<String, List<BetaMessage>>()
    /** Files of [LocalHistory] that are in [hydratedOlderMessages]. */
    internal val loadedHistoryPages = mutableSetOf<String>()
    /** Files that couldn't be read once, see [readOrSkip]. */
    internal val unreadHistoryPages = mutableSetOf<String>()
    /** See [withReactionsInPages]. */
    private val reactionsWaiting = mutableMapOf<String, Int>()

    private val shownChats = ShownChats()

    private fun unloadedPages(conversationId: String, b: PersistedBetaBundle = bundle): List<HistoryPage> =
        b.localHistory[conversationId]?.pages.orEmpty()
            // Every change of the state asks this for every chat, and only one or two have loaded any.
            .let { pages -> if (conversationId in hydratedOlderMessages) pages.filter { it.file !in loadedHistoryPages } else pages }

    internal fun forgetLoadedHistory() {
        hydratedOlderMessages.clear()
        loadedHistoryPages.clear()
        shownChats.clear()
    }

    /** Only the open chat and this one, which can be a vault in a Space, keep their older messages in memory. */
    private fun forgetOtherHistory(conversationId: String) = forgetOtherChats(
        setOfNotNull(bundle.appState.activeConversationId, conversationId),
        bundle.localHistory, hydratedOlderMessages, loadedHistoryPages,
    )

    internal fun applyReactionOverlay(
        msg: BetaMessage,
        chatReactionIndex: Map<String, Map<String, String>>?,
    ): BetaMessage {
        val reactions = msg.reactions.changedBy(chatReactionIndex?.get(msg.eventIdHex))
        return if (msg.reactions == reactions) msg else msg.copy(reactions = reactions)
    }

    internal fun buildUiStateFromBundle(b: PersistedBetaBundle): HaydnAppState {
        val needingWords = b.chatsNeedingWords()
        val mergedConvos = shownChats.of(
            b.appState.conversations,
            PlatformCrypto.nowEpochMillis(),
            from = { chat ->
                val id = chat.id
                listOf(
                    chat, b.reactionIndex[id], hydratedOlderMessages[id], b.conversationMeta[id],
                    b.localHistory[id], b.smallGroups[id], unloadedPages(id, b), b.restoredChats[id], b.firstIds[id], chat.peerAccountIdHex in b.blockedAccounts,
                )
            },
        ) { chat ->
            val chatReactions = b.reactionIndex[chat.id]
            val older = hydratedOlderMessages[chat.id]
            val hasOlder = unloadedPages(chat.id, b).isNotEmpty()
            val baseMsgs = if (older.isNullOrEmpty()) {
                if (chatReactions.isNullOrEmpty()) chat.messages else chat.messages.map { applyReactionOverlay(it, chatReactions) }
            } else {
                val hiddenSet = b.hiddenMessageIds(chat.id)
                val recentIds = chat.messages.map { it.eventIdHex }.toSet()
                val filteredOlder = older
                    .filter { it.eventIdHex !in recentIds }
                    .map { m ->
                        val withHide = if (m.eventIdHex in hiddenSet) m.copy(hiddenLocally = true) else m
                        applyReactionOverlay(withHide, chatReactions)
                    }
                val recentWithReactions = chat.messages.map { applyReactionOverlay(it, chatReactions) }
                (filteredOlder + recentWithReactions).sortedBy { it.createdAtMs }
            }
            chat.waiting(b.waitsSinceMs(chat.id), needsWords = chat.id in needingWords).copy(
                firstId = b.nameOf(chat.id),
                messages = baseMsgs.withQuotes(b.hiddenMessageIds(chat.id)),
                hasOlderMessages = hasOlder,
                olderUpToMs = unloadedPages(chat.id, b).maxOfOrNull { it.newestAtMs },
            )
        }
        return b.appState.copy(
            conversations = mergedConvos.map { if (it.isGroup) it.withGroup(b, ::mayContact) else it },
            oldBackupsToDelete = if (b.appState.messageBackupEnabled) 0 else b.backupCopies.size,
            waitingSpaces = b.pendingSpaceRestores,
            spacesOpenLater = b.spaceTurns().filterValues { !SavedLater.isTime(it, System.currentTimeMillis()) }.keys.let { later ->
                b.pendingSpaceRestores.map { it.spaceId }.filterTo(HashSet()) { openAgain(it) in later }
            },
            joinsChosenSpace = b.spaceToJoin.isNotEmpty(),
            largeFiles = b.largeFileViews(PlatformCrypto.nowEpochMillis()),
        )
    }

    internal fun publishUiState(b: PersistedBetaBundle = bundle) {
        _state.value = buildUiStateFromBundle(b)
    }

    /** Audit Codex R11-H04 / R12-H04: project exact per-operator public handle publication, ambiguous publish, pending removal & post-restore unknown state into HaydnAppState. */
    internal fun syncHandleDiscoveryFields(b: PersistedBetaBundle): PersistedBetaBundle {
        val pubOrigins = b.publishedHandleBindings.map { it.originOperatorUrl }.distinct()
        val pendPubOrigins = b.pendingHandlePublications.map { it.originOperatorUrl }.distinct()
        val remOrigins = b.pendingHandleRemovals.map { it.originOperatorUrl }.distinct()
        val unknown = !b.handleDiscoveryReconciled && pubOrigins.isEmpty() && pendPubOrigins.isEmpty() && remOrigins.isEmpty()
        return b.copy(
            appState = b.appState.copy(
                publicHandlePublished = pubOrigins.isNotEmpty(),
                publishedHandleOrigins = pubOrigins,
                pendingHandlePublishOrigins = pendPubOrigins,
                pendingHandleUnpublishOrigins = remOrigins,
                handleDiscoveryUnknown = unknown,
            ),
        )
    }

    /** Audit Neon R10-M02 / Neon R11-H01 / Codex R11-L11: distinct exception class for permanent wire/format corruption in enrollment mailbox frames. */
    internal fun decodeMailboxFrameJson(payloadB64: String): JSONObject {
        val raw = try {
            Base64.decode(payloadB64, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw MalformedMailboxFrameException("Malformed Base64 in enrollment mailbox frame", e)
        }
        val frame = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: org.json.JSONException) {
            throw MalformedMailboxFrameException("Malformed JSON in enrollment mailbox frame", e)
        } catch (e: StackOverflowError) {
            // Android's parser calls itself for each level.
            throw MalformedMailboxFrameException("Too deep JSON in enrollment mailbox frame", e)
        }
        if (isDeeperThan(MOST_LEVELS, frame, ::insideOf)) throw MalformedMailboxFrameException("Too deep JSON in enrollment mailbox frame")
        return frame
    }

    override fun setForegroundThread(conversationId: String?) {
        foregroundThreadConversationId = conversationId
        if (conversationId == null) return
        prepareToSend(conversationId, opened = true)
        goOnSoon(conversationId)
        // What arrived in the background is on the screen now.
        controllerScope.launch {
            serializedTx {
                if (foregroundThreadConversationId == conversationId) runCatching { markReadLocked(conversationId) }
            }
        }
    }

    override suspend fun markRead(conversationId: String) = serializedTx { markReadLocked(conversationId) }

    private fun markReadLocked(conversationId: String) {
        val read = bundle.withChatRead(conversationId)
            .withReceiptDue(conversationId)
        if (read != bundle) commitBundle(read)
        if (conversationId in bundle.chatsToTellRead) tellReadSoon(conversationId)
    }

    internal fun isConversationFenced(groupId: String): Boolean =
        groupId in liveFencedConversations || bundle.conversationMeta[groupId]?.egressFenced == true

    internal fun currentAccountNamespace(): String =
        bundle.activeAccountNamespace.ifBlank { "haydn.beta.account.v1" }

    internal fun relayClient(): HttpRelayClient {
        val app = bundle.appState
        val urls = app.relayUrls
        val chatServers = bundle.chatServers()
        val existing = cachedRelayClient
        if (existing != null && cachedRelayUrls == urls && cachedChatServers == chatServers) {
            return existing
        }
        val created = relayClientFor(urls)
        cachedRelayUrls = urls
        cachedChatServers = chatServers
        cachedRelayClient = created
        return created
    }

    /**
     * A client for [urls] with the same proxy as every other request, routed through each other or [through], or always through
     * [gateway]. For what runs beside everything else, [holdsUpNobody] leaves it alone.
     */
    internal fun relayClientFor(urls: List<String>, through: List<String> = urls, givesWay: Boolean = false, gateway: String = "", holdsUpNobody: Boolean = false) = HttpRelayClient(
        operatorUrls = urls,
        liveWay = { WayOut.current().copy(gateway = gateway) },
        routingUrls = through,
        otherChatServers = bundle.chatServers() + bundle.boxesByServer().keys,
        keyring = serverKeyring,
        outages = serverOutages,
        lines = questionLines,
        givesWay = if (holdsUpNobody) null else if (givesWay) ({ waitingTurns.get() > 0 }) else givingWay::mustStop,
        delays = delayWatch,
        roomOf = { rooms[it.trim().trimEnd('/')] ?: Room.FREE },
        uploads = uploadChoice,
        passing = passingOn,
        usualDelays = { bundle.serverDelays },
        downloads = downloadChoice,
        seen = if (testBuild) requestKinds::sent else null,
        compute = { account, bits -> accountWorks.compute(account, bits, mustStop = { !holdsUpNobody && givingWay.mustStop() }) },
    )

    internal val accountWorks by lazy { AccountWorks({ bundle.accountWork }, if (testBuild) ({ android.util.Log.i("HaydnWork", it) }) else null) }

    internal val comingAccount by lazy {
        ComingAccount(accountWorks) { words ->
            val seed = Bip39.toSeed64(words)
            try { p0Engine.deriveIdentity(HaydnConstants.IDENTITY_NAMESPACE, seed.toHexLower()).accountIdHex } finally { seed.fill(0) }
        }
    }
    override suspend fun prepareAccount() = comingAccount.prepare()
    override fun forgetPreparedAccount() = comingAccount.forget()

    private val requestKinds by lazy { RequestKinds { bundle } }

    /**
     * Origin-scoped `RequestProof.target` matching `services/haydn-relay::origin_scoped_target`
     * (`/origin/<clientKnownHost[:port]><routeTarget>`) derived strictly from TLS-authenticated URL
     * (NEVER from server-reported `/v1/health` — Audit R3-H01 / H-05).
     */
    internal fun originScopedTarget(originAuthority: String, routeTarget: String): String {
        val cleanOrigin = originAuthority
            .trim()
            .lowercase()
            .filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == ':' || it == '[' || it == ']' }
        return "/origin/$cleanOrigin$routeTarget"
    }

    /**
     * What names a chat, or an invite, is signed with the account of that chat, so nothing can tie it to the user's own by
     * mistake. For anything else that belongs to one, say so with [me].
     */
    internal fun proofSigner(
        method: String,
        routeTarget: String,
        body: ByteArray = ByteArray(0),
        me: ChatAccount? = bundle.accountNamedIn(routeTarget),
    ): OperatorProofSigner = { originAuthority ->
        signHttpRequestProof(method, originScopedTarget(originAuthority, routeTarget), body, me)
    }

    internal fun signOwnerGroupRegistrationDoc(
        owner: CoppiceOwner,
        originAuthority: String,
        accountIdHex: String,
        bodySha256: ByteArray,
    ): String {
        val cleanOrigin = originAuthority
            .trim()
            .lowercase()
            .filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == ':' || it == '[' || it == ']' }
        val regScope = PlatformCrypto.sha256(
            "haydn.register.v1|$cleanOrigin|$accountIdHex".toByteArray(Charsets.UTF_8),
        ).toHexLower()
        val cmd = JSONObject()
            .put("op", "sign_group_document")
            .put("scope", regScope)
            .put("revision", 1)
            .put("digest", bodySha256.toHexLower())
            .toString()
            .toByteArray(Charsets.UTF_8)
        return decodeOk(owner.call(cmd)).getString("signature")
    }

    internal fun statementVerifier(): StatementSignatureVerifier = { accountIdHex, statementJson ->
        verifyStatementJsonAndMeta(accountIdHex, statementJson, previousJson = null).digestHex
    }

    /** Deterministic 32-byte server identifier derived from the conversation's exact origin operator URL (Audit M-05 / R4-H12). */
    internal fun serverIdForOperator(originOperatorUrl: String? = null): String {
        val op = originOperatorUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: bundle.appState.relayUrls.firstOrNull()?.trim()?.trimEnd('/')
            ?: "local"
        return PlatformCrypto.sha256("haydn.server.v1|$op".toByteArray(Charsets.UTF_8)).toHexLower()
    }

    internal fun accountLeasePath(ns: String = currentAccountNamespace()): File =
        File(CoppiceStorage.directory(appContext, ns), "account.lease")

    internal fun accountKeyStore(ns: String = currentAccountNamespace()): CoppiceKeyStore =
        keyStoreFor(ns)

    internal fun endpointNs(groupIdHex: String, attempt: Int = 0): String =
        if (attempt <= 0) "haydn.ep.$groupIdHex" else "haydn.ep.$groupIdHex.a$attempt"

    internal fun endpointPath(groupIdHex: String, attempt: Int = 0): File =
        File(CoppiceStorage.directory(appContext, endpointNs(groupIdHex, attempt)), "endpoint.sqlite")

    internal fun bootstrapNs(groupIdHex: String, attempt: Int = 0): String =
        if (attempt <= 0) "haydn.bs.$groupIdHex" else "haydn.bs.$groupIdHex.a$attempt"

    internal fun bootstrapPath(groupIdHex: String, attempt: Int = 0): File =
        File(CoppiceStorage.directory(appContext, bootstrapNs(groupIdHex, attempt)), "bootstrap.lease")

    private val date = LocalFormat("d MMM")

    internal fun formatTime(ms: Long): String = clockTimeOf(ms)

    internal fun formatDate(ms: Long): String = date.format(ms)

    internal fun reconcileVaultBindings(target: PersistedBetaBundle): PersistedBetaBundle {
        val app = target.appState
        if (app.spaces.isEmpty()) return target
        val updatedSpaces = SpaceVaultBindingPolicy.withOffers(
            spaces = app.spaces,
            conversations = app.conversations,
            adminByGroup = target.smallGroups.mapValues { it.value.vaultAdmin },
            vaultByGroup = target.smallGroups.mapValues { it.value.vault }.filterValues { it.isNotEmpty() },
        )
        return if (updatedSpaces != app.spaces) {
            target.copy(appState = app.copy(spaces = updatedSpaces))
        } else target
    }

    internal val lateSaves = LateSaves()
    internal val holdUps = HoldUps()
    internal val keyForLateLists = KeyForLateLists(controllerScope)

    /** How often the state couldn't be saved, see [skipUnlessUnsaved]. */
    private var failedSaves = 0

    /** What [handle] can't make sense of is skipped for good. If something couldn't be saved, it throws, so the same can be read again. */
    internal suspend fun skipUnlessUnsaved(handle: suspend () -> Unit) = skipUnless({ failedSaves }, handle)

    /** Only the disk knows whether a save that was cut off went through. */
    internal fun reloadState() {
        val open = bundle.appState.activeConversationId
        bundle = syncHandleDiscoveryFields(reopenExistingAccountStatus(stateStore.load())).stillOpen(open)
        lateSaves.saved()
        publishUiState(bundle)
    }

    internal fun commitBundle(next: PersistedBetaBundle) {
        val following = next.copy(appState = next.appState.copy(openInvites = next.openInvites()).followingSpaceOwners(bundle.appState).withSpaceMessagesInRoom(bundle.appState))
            .rememberingSpaceHubs().tyingAccounts()
        var normalized = reconcileVaultBindings(following.copy(
            serverIdentities = next.identitiesInUse(serverKeyring.learned),
            accountWork = accountWorks.forAccounts(next.accountsWithKeys().mapTo(hashSetOf(next.appState.meAccountIdHex)) { it.accountIdHex }),
        ))
        val reactions = normalized.reactionIndex
        stateStore.firstIds = normalized.firstIds
        val persisted = try {
            normalized = normalized.withReactionsInPages(stateStore::readHistoryPage, stateStore::writeHistoryPage, reactionsWaiting) { old, new ->
                if (old in loadedHistoryPages) loadedHistoryPages += new
            }
            stateStore.save(normalized)
        } catch (e: Throwable) {
            failedSaves++
            if (testBuild) android.util.Log.w("HaydnSave", "not saved", e)
            throw if (e.saysKeysWait() && !isPhoneLocked()) NotDoneException(HaydnErrorCopy.UNLOCK_ONCE).also { it.initCause(e) } else e
        }
        // Their pages have these reactions now, but those that are loaded don't.
        if (normalized.reactionIndex !== reactions) for ((chat, older) in hydratedOlderMessages.toMap()) {
            hydratedOlderMessages[chat] = older.map { applyReactionOverlay(it, reactions[chat]) }
        }
        // Audit Codex R11-M09: whenever stateStore.save() compacts a >500-message chat while older history
        // is already hydrated for that chat, retain any displaced messages in hydratedOlderMessages so ZERO
        // gap ever opens between hydrated older pages and the compacted recent tail!
        // The same for the chat on the screen, whose messages must not vanish from it.
        val open = foregroundThreadConversationId
        if (hydratedOlderMessages.isNotEmpty() || open != null) {
            val persistedById = persisted.appState.conversations.associateBy { it.id }
            for (preChat in next.appState.conversations) {
                val cid = preChat.id
                if (cid != open && !hydratedOlderMessages.containsKey(cid)) continue
                val postChat = persistedById[cid] ?: continue
                if (preChat.messages.size > postChat.messages.size) {
                    val keptIds = postChat.messages.map { it.eventIdHex }.toSet()
                    val displaced = preChat.messages.filter { it.eventIdHex !in keptIds }
                    if (displaced.isNotEmpty()) {
                        val existingOlder = hydratedOlderMessages[cid].orEmpty()
                        hydratedOlderMessages[cid] = (existingOlder + displaced.map { applyReactionOverlay(it, next.reactionIndex[cid]) })
                            .distinctBy { it.eventIdHex }
                            .sortedBy { it.createdAtMs }
                        // The new pages hold just these.
                        val pagesBefore = normalized.localHistory[cid]?.pages.orEmpty().mapTo(HashSet()) { it.file }
                        persisted.localHistory[cid]?.pages.orEmpty().mapNotNullTo(loadedHistoryPages) { page -> page.file.takeIf { it !in pagesBefore } }
                    }
                }
            }
        }
        bundle = persisted
        openChatIsSaved = true
        lateSaves.saved()
        publishUiState(persisted)
        endWhatShowsAddress()
    }

    /**
     * Strict owner approval policy paired with Coppice's witnessed `ApprovalMode::Journal` (Audit C-02 / R4-H09):
     * verifies exact group, exact bootstrap recipient, exact verified approval IDs (when specified),
     * exact publisher/producer/author, exact member roster, and `Policy::None`.
     */
    internal fun strictOwnerPolicy(
        expectedGroup: String?,
        allowedMembers: Set<String> = emptySet(),
        expectedPublisherOrAuthor: String? = null,
        allowedInventoryPublishers: Set<String>? = null,
        expectedInventoryProducer: String? = null,
        allowedBootstrapRecipient: String? = null,
        allowedApprovalIds: Set<String>? = null,
    ): CoppiceApprovalPolicy = CoppiceApprovalPolicy { rawDecision ->
        try {
            val v = JSONObject(rawDecision.toString(Charsets.UTF_8))
            val group = v.optString("group", "")
            if (expectedGroup != null && group != expectedGroup) return@CoppiceApprovalPolicy false
            val approvalId = v.optString("approval_id", "")
            if (allowedApprovalIds != null && approvalId !in allowedApprovalIds) {
                return@CoppiceApprovalPolicy false
            }
            when (v.optString("kind", "")) {
                "bootstrap" -> {
                    val rec = v.optString("recipient", "")
                    allowedBootstrapRecipient != null && rec.isNotEmpty() && rec == allowedBootstrapRecipient
                }
                "inventory" -> {
                    val publisher = v.optString("publisher", "")
                    val validPublishers = allowedInventoryPublishers
                        ?: expectedPublisherOrAuthor?.let { setOf(it) }
                    if (validPublishers != null && publisher !in validPublishers) {
                        return@CoppiceApprovalPolicy false
                    }
                    val targetProducer = expectedInventoryProducer ?: expectedPublisherOrAuthor
                    val members = v.optJSONArray("members") ?: return@CoppiceApprovalPolicy false
                    val memberSet = (0 until members.length()).map { members.getString(it) }.toSet()
                    // Audit R5-H04: Coppice reports the holder union for THIS publisher's assignment
                    // (a non-empty subset of the DM roster — e.g. singleton `[m1]` for the second publisher!).
                    // Exact scope/holder/plan validation happens via SDK `verify_inventory_assignment` in the journal!
                    if (allowedMembers.isEmpty() ||
                        members.length() == 0 ||
                        members.length() > allowedMembers.size ||
                        !memberSet.all { it in allowedMembers }
                    ) {
                        return@CoppiceApprovalPolicy false
                    }
                    val producers = v.optJSONArray("producers") ?: return@CoppiceApprovalPolicy false
                    if (producers.length() == 0 ||
                        (targetProducer != null &&
                            !(0 until producers.length()).all { producers.getString(it) == targetProducer })
                    ) {
                        return@CoppiceApprovalPolicy false
                    }
                    val scopes = v.optJSONArray("scopes") ?: return@CoppiceApprovalPolicy false
                    if (scopes.length() == 0) return@CoppiceApprovalPolicy false
                    for (sIdx in 0 until scopes.length()) {
                        val sObj = scopes.optJSONObject(sIdx) ?: return@CoppiceApprovalPolicy false
                        if (targetProducer != null && sObj.optString("producer") != targetProducer) {
                            return@CoppiceApprovalPolicy false
                        }
                        val tickets = sObj.optInt("tickets", 0)
                        if (tickets !in 1..32) return@CoppiceApprovalPolicy false
                        val holders = sObj.optJSONArray("holders") ?: return@CoppiceApprovalPolicy false
                        if (holders.length() == 0 ||
                            !(0 until holders.length()).all { holders.getString(it) in allowedMembers }
                        ) {
                            return@CoppiceApprovalPolicy false
                        }
                    }
                    true
                }
                "membership" -> {
                    val author = v.optString("author", "")
                    if (expectedPublisherOrAuthor != null && author != expectedPublisherOrAuthor) {
                        return@CoppiceApprovalPolicy false
                    }
                    val members = v.optJSONArray("members") ?: return@CoppiceApprovalPolicy false
                    val memberSet = (0 until members.length()).map { members.getString(it) }.toSet()
                    val policyKind = v.optJSONObject("policy")?.optString("kind", "")
                    policyKind == "none" &&
                        !v.optBoolean("compaction", false) &&
                        allowedMembers.isNotEmpty() &&
                        members.length() == allowedMembers.size &&
                        memberSet == allowedMembers
                }
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    internal val testBuild by lazy { appContext.isTestBuild() }

    /** What a test put into the app's folder, or into its outer one, where a computer can write to a shrunk app. Only for test builds. */
    internal fun testLines(name: String): List<String>? = if (!testBuild) null else listOf(appContext.filesDir, appContext.getExternalFilesDir(null)).firstNotNullOfOrNull { folder ->
        runCatching { File(folder, name).readLines().map { it.trim() }.filter { it.isNotEmpty() } }.getOrNull()
    }

    /**
     * Audit R8-M13 / Codex R9-M14: canonicalize & validate operator URLs against the active Android build's
     * network security policy (`https://` always; loopback/emulator `http://10.0.2.2` / `127.0.0.1` / `localhost`
     * only in debuggable builds, matching `network_security_config.xml`, Kotlin `HaydnEvent.kt`, & Rust `event.rs`!).
     */
    internal fun canonicalizeConfiguredRelayUrls(urls: List<String>): List<String> {
        val rawList = urls.map { it.trim() }.filter { it.isNotEmpty() }
        require(rawList.isNotEmpty()) { HaydnErrorCopy.SERVER_ADDRESS }
        val normalized = rawList.map { u ->
            val canon = canonicalizeOperatorOriginUrl(u, allowLanHttp = false)
                ?: throw IllegalArgumentException(
                    HaydnErrorCopy.SERVER_ADDRESS,
                )
            if (!testBuild && canon.startsWith("http://")) {
                throw IllegalArgumentException(HaydnErrorCopy.SERVER_ADDRESS)
            }
            canon
        }.distinct()
        require(normalized.isNotEmpty()) { HaydnErrorCopy.SERVER_ADDRESS }
        return normalized
    }

    /**
     * Audit R8-M14 / Codex R9-M11 / Codex R10-M10: return exact durable unnotified incoming event & request keys
     * recorded AT INGESTION (never reconstructed from `unreadCount`, so hiding a message never resurfaces an old
     * read message and acknowledged items never get forgotten past a rolling cap!).
     */
    suspend fun peekUnnotifiedIncomingKeys(): List<String> = serializedTx {
        val app = bundle.appState
        if (!app.isOnboarded) return@serializedTx emptyList()
        val fgConvo = foregroundThreadConversationId
        bundle.unnotifiedIncomingKeys.filter { key ->
            if (fgConvo != null && key.startsWith("msg|$fgConvo|")) false else true
        }
    }

    /** Audit Codex R9-M11 / Codex R10-M10: remove acknowledged keys ONLY AFTER confirmed delivery or explicit read/hide! */
    suspend fun acknowledgeNotifiedIncomingKeys(keys: List<String>) = serializedTx {
        if (keys.isEmpty() || !bundle.appState.isOnboarded) return@serializedTx
        val ackSet = keys.toSet()
        val remaining = bundle.unnotifiedIncomingKeys.filterNot { it in ackSet }
        if (remaining != bundle.unnotifiedIncomingKeys) {
            commitBundle(bundle.copy(unnotifiedIncomingKeys = remaining))
        }
    }

    /** The screen, the service and the background check can all ask for this at the same time. */
    override suspend fun initialize() {
        serializedTx { if (_state.value.storageInitState != StorageInitState.READY) openAccount() }
        // Not in the way of the first screen. With a bad connection this takes long.
        if (_state.value.storageInitState == StorageInitState.READY) controllerScope.launch { runCatching { checkServers() } }
    }

    /** Also after the account was erased. */
    internal suspend fun openAgain() = serializedTx { openAccount() }

    private suspend fun openAccount() {
        // Audit M-05: sweep any orphaned plaintext voice drafts left from a prior crash
        File(appContext.noBackupFilesDir, "haydn-voice-drafts")
            .listFiles()
            ?.forEach { it.delete() }

        // Audit R5-H09: NEVER clear liveFencedConversations on re-init so an unpersisted volatile fence survives!
        cachedOwnerSessions.clear()
        closeCachedEndpoint()
        clearCachedKeyStores()
        verifiedStatementCache.clear()
        lastFullHousekeepingAtMs = 0L
        newAccountAgainAtMs = 0L
        usernamesPutBackAtMs.clear()
        spareAgainAtMs = 0L
        spareInMaking?.cancel()
        typing.clear()
        closeOpenAccounts()

        try {
            // Nothing that is left of the account may be opened before that, or it would count as damaged.
            if (erasure.unfinished) eraseEverythingLocked()
            // Audit R5-H07 / Neon R6-M03 / R7-M01 / Codex R9-H01 / Codex R11-M01:
            // Keep ALL protected-store probes INSIDE try/catch,
            // and NEVER expose an older onboarded bundle while an unresolved PendingRestoreTransaction exists!
            val pendingRestore = stateStore.readPendingRestoreTransaction()
            var restoreStillPending = false
            var restoreErrorMsg: String? = null
            if (pendingRestore != null) {
                (savedProxy.read() ?: pendingRestore.socks5ProxyAddress)?.let { WayOut.use(Way(it)) }
                val resumeRes = runCatching { WayOut.current(); resumePendingRestoreTransaction(pendingRestore) }
                val resumed = resumeRes.getOrDefault(false)
                resumeRes.exceptionOrNull()?.let {
                    if (it.saysKeysWait() || stateStore.keysWait()) throw it
                    restoreErrorMsg = HaydnErrorCopy.account(
                        it,
                        restoring = true,
                        reason = whyUnreachable(_state.value.copy(socks5ProxyAddress = WayOut.now?.proxy.orEmpty()), it),
                    )
                }
                restoreStillPending = !resumed && stateStore.readPendingRestoreTransaction() != null
            }

            if (restoreStillPending) {
                // Audit Codex R9-H01 / R11-M02: keep unresolved transactions visible & exclusive AND keep
                // bundle.appState.relayUrls synchronized with pendingRestore.relayUrls!
                if (WayOut.now == null) savedProxy.read()?.let { WayOut.use(Way(it)) }
                val hasState = stateStore.hasExistingEncryptedState()
                val txRelays = pendingRestore?.relayUrls?.takeIf { it.isNotEmpty() } ?: HaydnAppState().relayUrls
                val pendingApp = HaydnAppState(
                    storageInitState = if (hasState) StorageInitState.LOCKED_OR_CORRUPTED else StorageInitState.FRESH,
                    hasPendingRestore = true,
                    // Otherwise it opens once the servers answer.
                    accountLost = hasState && (pendingRestore?.wasLockedOrCorrupted == true ||
                        (stateStore.loadResult() as? BundleLoadResult.Unreadable)?.cause?.let { it.losesAccount(it.saysPhoneFull()) } == true),
                    relayUrls = txRelays,
                    socks5ProxyAddress = WayOut.now?.proxy.orEmpty(),
                    lastError = restoreErrorMsg ?: HaydnErrorCopy.SETUP_PENDING,
                )
                bundle = PersistedBetaBundle(appState = pendingApp)
                _state.value = pendingApp
                return
            }

            var loaded = stateStore.load()
            if (loaded.appState.accountDeletion?.erasing == true) {
                eraseEverythingLocked()
                loaded = stateStore.load()
            }
            val hasState = stateStore.hasExistingEncryptedState()
            if (loaded.appState.isOnboarded) {
                // Audit H-04 / R4-H03 / Neon M-05: validate native account credential, non-retired state,
                // and pin revision/digest compatibility BEFORE assigning `bundle = loaded`!
                val reconciled = reopenExistingAccountStatus(loaded).withPicturesInUse()
                stateStore.pictures.keepOnly(reconciled.appState.pictures.values)
                stateStore.postFiles.keepOnly(reconciled.appState.spaces.flatMap { space -> space.waitingPosts.flatMap { post -> post.files.flatMap { file -> (0 until FilePieces.partsIn(file.size)).map { partName(file.id, it) } } } })
                // Hydrate fail-closed in-memory fence from persisted conversation metadata (Audit R4-H01 / R5-H09)
                reconciled.conversationMeta.forEach { (gid, m) ->
                    if (m.egressFenced) liveFencedConversations.add(gid)
                }
                // Audit R4-H08 / R5-M11: if wordsSaved or cleanup pending, erase AND verify absence before clearing flag!
                var cleanupStillPending = reconciled.recoveryCleanupPending
                if (reconciled.appState.wordsSaved || cleanupStillPending) {
                    val erasedAndAbsent = runCatching {
                        stateStore.erasePendingRecoveryWords()
                        !stateStore.hasPendingRecoveryWords(reconciled.appState.meAccountIdHex)
                    }.getOrDefault(false)
                    cleanupStillPending = !erasedAndAbsent
                }
                // Newer than the state if it was set while the account couldn't be read, or if the app ended before the state was saved.
                val proxy = proxyToUse(savedProxy.read(), reconciled.appState.socks5ProxyAddress)
                val readyBundle = reconcileVaultBindings(
                    syncLinkedDevicesState(
                        syncHandleDiscoveryFields(
                            reconciled.copy(
                                recoveryCleanupPending = cleanupStillPending,
                                appState = reconciled.appState.copy(
                                    storageInitState = StorageInitState.READY,
                                    socks5ProxyAddress = proxy,
                                    hasPendingRestore = false,
                                    lastError = null,
                                ).withServersFrom(serverList),
                            ),
                        ),
                    ),
                )
                if (reconciled.pendingOwnAccountStatements != loaded.pendingOwnAccountStatements ||
                    cleanupStillPending != loaded.recoveryCleanupPending ||
                    readyBundle.appState.spaces != loaded.appState.spaces ||
                    readyBundle.appState.socks5ProxyAddress != loaded.appState.socks5ProxyAddress
                ) {
                    commitBundle(readyBundle)
                } else {
                    bundle = readyBundle
                    publishUiState(readyBundle)
                }
                runCatching { savedProxy.write(bundle.appState.socks5ProxyAddress.trim()) }
                leaveServersOffTheList()
            } else if (hasState) {
                // Audit H-07 & R2-H07: existing protected state without onboarded projection -> fail closed!
                if (WayOut.now == null) savedProxy.read()?.let { WayOut.use(Way(it)) }
                bundle = PersistedBetaBundle()
                serverKeyring.clear()
                _state.value = HaydnAppState(
                    storageInitState = StorageInitState.LOCKED_OR_CORRUPTED,
                    accountLost = true,
                    socks5ProxyAddress = WayOut.now?.proxy.orEmpty(),
                    lastError = HaydnErrorCopy.ACCOUNT_UNAVAILABLE,
                )
            } else {
                val smartDefaultRelays = if (loaded.appState.relayUrls == listOf("http://10.0.2.2:8787")) {
                    listOf(defaultLocalDebugRelayUrl())
                } else {
                    loaded.appState.relayUrls
                }
                // A file that is there but can't be read could name a proxy. Then nothing goes out until the user says so.
                val proxy = savedProxy.read() ?: if (savedProxy.isMissing()) "" else null
                if (proxy != null) WayOut.use(Way(proxy))
                bundle = loaded.copy(
                    appState = loaded.appState.copy(
                        storageInitState = StorageInitState.FRESH,
                        relayUrls = smartDefaultRelays,
                        socks5ProxyAddress = proxy.orEmpty(),
                        hasPendingRestore = false,
                        lastError = restoreErrorMsg ?: HaydnErrorCopy.PROXY_UNKNOWN.takeIf { proxy == null },
                    ).withServersFrom(serverList),
                )
                _state.value = bundle.appState
            }
        } catch (t: Throwable) {
            // Audit H-07 & H-04: NEVER retain an unvalidated bundle or treat locked/corrupted Keystore as fresh!
            if (WayOut.now == null) savedProxy.read()?.let { WayOut.use(Way(it)) }
            val proxy = WayOut.now?.proxy.orEmpty()
            bundle = PersistedBetaBundle()
            serverKeyring.clear()
            _state.value = if (t.saysKeysWait() || isPhoneLocked() || stateStore.keysWait()) {
                HaydnAppState(storageInitState = StorageInitState.WAITS_FOR_UNLOCK, socks5ProxyAddress = proxy, lastError = HaydnErrorCopy.UNLOCK_ONCE)
            } else {
                // SQLite and the SDK don't always say it.
                val isFull = t.saysPhoneFull() || runCatching { stateStore.freeBytes() < 10L * 1024 * 1024 }.getOrDefault(false)
                HaydnAppState(
                    storageInitState = StorageInitState.LOCKED_OR_CORRUPTED,
                    accountLost = t.losesAccount(isFull),
                    socks5ProxyAddress = proxy,
                    lastError = when {
                        t is OldAccountException -> t.userMessage
                        isFull -> HaydnErrorCopy.PHONE_FULL
                        else -> HaydnErrorCopy.ACCOUNT_UNAVAILABLE
                    },
                )
            }
        }
    }

    override suspend fun completeOnboarding(
        displayName: String,
        restoreWords: List<String>?,
        inviteToken: String?,
        introText: String?,
        relayUrls: List<String>?,
        revokeOtherDevicesOnRestore: Boolean,
        forceResetCorruptedStorage: Boolean,
        publicUsername: String?,
        spaceToJoin: String?,
    ): Result<Unit> = controllerScope.async {
        // Not in the screen's scope: closing it after the account is saved would drop the request without a word.
        completeOnboardingInternal(
            displayName = displayName,
            restoreWords = restoreWords,
            // A restore must never send a request left in the new-account form.
            inviteToken = inviteToken.takeIf { restoreWords == null },
            introText = introText,
            relayUrls = relayUrls,
            revokeOtherDevicesOnRestore = revokeOtherDevicesOnRestore,
            forceResetCorruptedStorage = forceResetCorruptedStorage,
            publicUsername = publicUsername,
            // Restored accounts come back into the Spaces that they were in.
            spaceToJoin = spaceToJoin.takeIf { restoreWords == null },
        )
    }.await()

    override suspend fun updateDisplayName(newName: String): Result<Unit> = serializedTx {
        runCatching { updateDisplayNameLocked(newName) }
    }

    override suspend fun setProfilePicture(picture: ByteArray?): Result<Unit> = serializedTx {
        runCatching { setProfilePictureLocked(picture) }
    }.onSuccess { updateFacesSoon() }

    override suspend fun showPictureInSpace(spaceId: String, show: Boolean): Result<Unit> =
        runCatching { showPictureInSpaceNow(spaceId, show) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun spacePictures(spaceId: String, accounts: Set<String>): SpacePictures = spacePicturesNow(spaceId, accounts)

    override suspend fun profilePicture(id: String): ByteArray? = withContext(Dispatchers.IO) { stateStore.pictures.get(id) }

    override suspend fun updateRelayUrls(urls: List<String>): Result<Unit> = serializedTx {
        runCatching {
            // Audit Neon M-07 / R7-M15 / R8-M13 / R8-M02: canonicalize ALL entered URLs atomically,
            // stage new operator(s), backfill complete verified statement history & verify exact head agreement
            // BEFORE committing the new relay list (preserving previous working config on failure)!
            val cleaned = canonicalizeConfiguredRelayUrls(urls)
            // Audit Neon H-09 / R2-H07: NEVER write the state before onboarding finishes!
            if (!bundle.appState.isOnboarded || bundle.appState.storageInitState != StorageInitState.READY) {
                bundle = bundle.copy(appState = bundle.appState.copy(relayUrls = cleaned, lastError = null))
                cachedRelayClient = null
                _state.value = bundle.appState
                return@runCatching
            }

            // Chats, invites and groups keep using their server without it. Only usernames need it.
            val newSet = cleaned.map { it.trim().trimEnd('/').lowercase() }.toSet()
            // A server that is gone can't give a username back, and must not keep anybody from leaving it.
            val gone = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }
                .filter { it !in cleaned && (isGivenUp(it) || doesNotAnswer(it, askedThrough = cleaned)) }.toSet()
            val old = bundle.appState.relayUrls.map { it.trim().trimEnd('/').lowercase() }.toSet()
            fun leaves(origin: String) = origin in old && origin !in newSet && origin !in gone.map { it.lowercase() }
            val dependentOrigins = bundle.usernameWorkOn(::leaves)
            require(dependentOrigins.isEmpty()) {
                if (dependentOrigins.all { it == CHECKING_USERNAME }) {
                    "Haydn is still checking whether you have a username on this server. Try again in a minute."
                } else {
                    "You still need this server for your username. Keep it in the list for now."
                }
            }

            // Audit Neon R9-H03 / Codex R10-H01: idempotent per-destination suffix backfill (tolerating unreachable
            // removed dead operators while failing immediately on verified forks, and NEVER replaying rev 1 onto rev 2!),
            // then enforce strict verification (`requireAllOperators = cleaned.size >= 2`) strictly against `cleaned`!
            val me = bundle.appState.meAccountIdHex
            val cachedStmt = bundle.myLatestStatementJson
            if (me.isNotEmpty() && !cachedStmt.isNullOrBlank()) {
                val cachedInfo = verifyStatementJsonAndMeta(me, cachedStmt, previousJson = null)
                // One that was there before may be down. That is when people add others.
                val before = bundle.appState.relayUrls.map(OhttpRoutingPolicy::normalizeOrigin)
                val added = cleaned.filter { OhttpRoutingPolicy.normalizeOrigin(it) !in before }
                val newRequireAll = added.size >= 2
                try {
                    backfillAccountHistoryToOperators(
                        accountIdHex = me,
                        targetUrls = cleaned,
                        donorUrls = bundle.appState.relayUrls,
                        extraKnownStatements = listOf(cachedStmt),
                        requireAllDestinations = cleaned.size >= 2,
                        allowOutage = true,
                        mustAnswer = added.toSet(),
                    )
                } catch (e: IOException) {
                    val silent = cleaned.filter { it !in added && serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }
                    if (silent.isEmpty() || added.any { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }) throw e
                    val names = silent.joinToString { it.substringAfter("://") }
                    throw IllegalArgumentException("Too few of these servers answer. If they are gone for good, delete them above and save again: $names")
                }
                val newRelay = relayClientFor(added.ifEmpty { cleaned }, through = cleaned)
                val verifyRes = newRelay.fetchAccountStatementsFromChecked(
                    accountIdHex = me,
                    fromRevision = cachedInfo.revision + 1L,
                    verifier = statementVerifier(),
                    requireAllOperators = newRequireAll,
                    expectedMinRevision = cachedInfo.revision,
                    expectedDigestAtMinRev = cachedInfo.digestHex,
                )
                verifyRes.getOrThrow()
            }

            cachedOwnerSessions.clear()
            closeCachedEndpoint()
            cachedRelayClient = null
            lastFullHousekeepingAtMs = 0L
            val entered = cleaned.filter { it !in old && (!serverChoice.isListed(it) || serverChoice.onlyPassesOn(it)) }
            commitBundle(
                syncHandleDiscoveryFields(
                    bundle.withOwnServers(cleaned, gone, PlatformCrypto.nowEpochMillis())
                        .let { it.copy(pendingStatementPublicationJson = null, enteredServers = it.enteredServers + entered) },
                ),
            )
            // Observe any newer own statements discovered on the new operator set immediately!
            runCatching { refreshOwnStatementsStrict() }
            checkRelayHealthInternal()
        }
    }

    override suspend fun updateNetworkPrivacyConfig(
        socks5ProxyAddress: String?,
    ): Result<Unit> = serializedTx {
        runCatching {
            val cur = bundle.appState
            val cleanSocks = (socks5ProxyAddress ?: cur.socks5ProxyAddress).trim()
            if (cleanSocks.isNotEmpty()) {
                require(parseSocks5Address(cleanSocks) != null) {
                    "SOCKS5 proxy must be in host:port format (for example 127.0.0.1:9050)."
                }
            }
            if (!cur.isOnboarded || cur.storageInitState != StorageInitState.READY) {
                // First, so that no start in between goes around it.
                savedProxy.write(cleanSocks)
                // The state is never written before the setup is done.
                WayOut.use(Way(cleanSocks))
                bundle = bundle.copy(appState = cur.copy(socks5ProxyAddress = cleanSocks))
                _state.value = _state.value.run {
                    copy(socks5ProxyAddress = cleanSocks, lastError = lastError.takeIf { it != HaydnErrorCopy.PROXY_UNKNOWN })
                }
                WayOut.awaitOnlyNew()
                return@runCatching
            }
            savedProxy.around(cleanSocks, cur.socks5ProxyAddress.trim()) {
                cachedRelayClient = null
                commitBundle(
                    bundle.copy(
                        appState = cur.copy(
                            socks5ProxyAddress = cleanSocks,
                            lastError = null,
                        ),
                    ),
                )
            }
            // Requests that still run with the old settings end by themselves.
            WayOut.awaitOnlyNew()
            runCatching { checkRelayHealthInternal() }
            Unit
        }
    }.also { leaveDirectVoice() }

    /** Audit H02: if user enables IP hiding during a direct voice call, disconnect voice immediately! */
    private suspend fun leaveDirectVoice() {
        if (bundle.appState.callsHideIp && voice.isInitialized() && spaceVoiceController.activeVoice.value?.relayOnlyEnforced == false) spaceVoiceController.leave()
    }

    /** WebRTC connects to the servers for calls itself, so what began with another proxy would still go around the new one. */
    private fun endCallsFromBefore() {
        val call = synchronized(callSm) { callSm.state }
        if (call.isConnecting) controllerScope.launch { endActiveCall("hangup", call.callIdHex) }
        if (voice.isInitialized() && spaceVoiceController.activeVoice.value != null) controllerScope.launch { spaceVoiceController.leave() }
    }

    private fun checkSameProxy(proxy: String?) = check(proxy == WayOut.now?.proxy) { "The network settings changed. Try again." }

    override suspend fun setAppLockEnabled(enabled: Boolean): Result<Unit> = serializedTx {
        runCatching {
            commitBundle(
                bundle.copy(
                    appState = bundle.appState.copy(appLockEnabled = enabled),
                ),
            )
        }
    }

    override suspend fun turnOffLostPasskey(words: List<String>): Result<Unit> {
        val account = bundle.appState.meAccountIdHex
        return runCatching {
            withContext(Dispatchers.Default) { checkRecoveryWords(account, words) }
            serializedTx { checkAccountLockLocked(words) }
        }
            .mapCatching { setPasskeyAuthConfig(false).getOrThrow() }
    }

    override suspend fun openChatsWithWords(words: List<String>): Result<Unit> {
        val account = bundle.appState.meAccountIdHex
        return runCatching {
            val checked = withContext(Dispatchers.Default) { checkRecoveryWords(account, words) }
            val opened = serializedTx {
                val before = bundle.chatsNeedingWords()
                checkAccountLockLocked(checked)
                before - bundle.chatsNeedingWords()
            }
            val openChat = state.value.activeConversationId
            if (openChat != null && openChat in opened) goOnSoon(openChat)
        }
    }

    override suspend fun setPasskeyAuthConfig(
        enabled: Boolean,
        label: String,
        publicKeyHex: String,
    ): Result<Unit> = serializedTx {
        runCatching {
            val cleanPub = publicKeyHex.trim().lowercase()
            if (enabled) {
                require(cleanPub.isNotEmpty() && cleanPub.all { it in '0'..'9' || it in 'a'..'f' }) {
                    "Valid hardware passkey public key is required."
                }
            }
            val cleanLabel = if (enabled) label.trim().take(48).ifEmpty { "Device passkey" } else ""
            commitBundle(
                bundle.copy(
                    appState = bundle.appState.copy(
                        passkeyEnabled = enabled,
                        passkeyLabel = cleanLabel,
                        passkeyPublicKeyHex = if (enabled) cleanPub else "",
                        lastSyncLabel = if (enabled) "Passkey turned on" else "Passkey turned off",
                        lastError = null,
                    ),
                ),
            )
            Unit
        }
    }

    override val canUseQuilibrium: Boolean get() = quilibriumNodes().isNotEmpty()
    override val readsQuilibrium: Boolean get() = bundle.conversationMeta.values.any { it.readsQuilibrium() }

    override suspend fun updatePrivacySettings(
        hideIpFromContacts: Boolean?,
        genericLockscreenAlerts: Boolean?,
        readReceiptsEnabled: Boolean?,
        showChatPrivacyBanner: Boolean?,
        stayConnected: Boolean?,
        keepChatsOnTwoServers: Boolean?,
        tellAboutPhotoPlaces: Boolean?,
        askBeforeFiles: Boolean?,
        messagesOverQuilibrium: Boolean?,
        typingIndicatorEnabled: Boolean?,
        messagesInAlerts: Boolean?,
    ) {
        serializedTx {
            val cur = bundle.appState
            val nextHideIp = hideIpFromContacts ?: cur.hideIpFromContacts
            // Turned off, the servers hear it with the next sync, also after a try that failed just now.
            if (keepChatsOnTwoServers != null) secondServerRetryAtMs.clear()
            if (messagesOverQuilibrium != null) {
                quilibriumMemory.routeRetryAtMs.clear()
                if (testBuild) android.util.Log.i("HaydnQuilibrium", if (messagesOverQuilibrium) "turned on" else "turned off")
            }
            commitBundle(
                bundle.copy(
                    appState = cur.copy(
                        hideIpFromContacts = nextHideIp,
                        genericLockscreenAlerts = genericLockscreenAlerts ?: cur.genericLockscreenAlerts,
                        readReceiptsEnabled = readReceiptsEnabled ?: cur.readReceiptsEnabled,
                        showChatPrivacyBanner = showChatPrivacyBanner ?: cur.showChatPrivacyBanner,
                        stayConnected = stayConnected ?: cur.stayConnected,
                        keepChatsOnTwoServers = keepChatsOnTwoServers ?: cur.keepChatsOnTwoServers,
                        tellAboutPhotoPlaces = tellAboutPhotoPlaces ?: cur.tellAboutPhotoPlaces,
                        askBeforeFiles = askBeforeFiles ?: cur.askBeforeFiles,
                        messagesOverQuilibrium = messagesOverQuilibrium ?: cur.messagesOverQuilibrium,
                        typingIndicatorEnabled = typingIndicatorEnabled ?: cur.typingIndicatorEnabled,
                        messagesInAlerts = messagesInAlerts ?: cur.messagesInAlerts,
                    ),
                ).let { if (readReceiptsEnabled == false) it.withoutReadReceipts() else it },
            )
        }
        leaveDirectVoice()
        // The other phones have to hear it. The round that waits for news would only notice after up to two minutes.
        if (keepChatsOnTwoServers != null || messagesOverQuilibrium != null) controllerScope.launch { syncNow() }
    }

    // --- Single-Use Private Invitations (Coppice NTRU-Sealed + Falcon Proof Authenticated — Audit C-01) ---

    override suspend fun generateSingleUseInvite(): Result<Pair<String, String>> = serializedTx { runCatching { createInvite() } }

    override suspend fun takeBackInvite(token: String): Result<Unit> = serializedTx { runCatching { takeBackInviteLocked(token) } }

    private suspend fun createInvite(): Pair<String, String> = try {
        createInviteInternal()
    } catch (e: Exception) {
        if (testBuild) android.util.Log.w("HaydnAccounts", "no invite", e)
        throw e
    }

    private suspend fun createInviteInternal(): Pair<String, String> {
        val app = bundle.appState
        require(app.isOnboarded) { "Set up your account first." }
        val token = PlatformCrypto.randomBytes(16).toHexLower()
        val expires = PlatformCrypto.nowEpochMillis() + INVITE_LIFE_MS

        // Audit R2-C01, R2-M01, R5-M10: prepare offer, record its true SDK `offer.expires` AND persist
        // `PublishedInviteOfferMeta` BEFORE calling relay `createInvite` so an interrupted crash never orphans a live slot!
        val offerMeta = publishOffer(token, takeChatAccount(app.relayUrls), expires)
        val me = offerMeta.me
        val originOp = offerMeta.originOperatorUrl

        val base = originOp.trimEnd('/')
        val encodedOrigin = java.net.URLEncoder.encode(base, "UTF-8")
        val nameFrag = SealedIntroCrypto.encodeFragmentName(app.meName)
        // Audit R2-C01 + Metadata reduction: bind creator root (#a=), offer commitment (#o=), client-only display name (#n=), and pinned relay (?r=).
        // No server gets what is after the #, so only the other person sees whose account it is.
        val link = "haydn://invite/$token?r=$encodedOrigin#a=${me.accountIdHex}&o=${offerMeta.offerSha256}&$REAL_ACCOUNT_PART=${app.meAccountIdHex}&n=$nameFrag"
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(
                    activeInviteCode = token,
                    activeInviteLink = link,
                    lastSyncLabel = "One-time invite ready (ends in 7 days)",
                    lastError = null,
                ),
            ),
        )
        return token to link
    }

    /** Leaves an invite on a server that knows [me]. [again]: the old chat that it is for, see `ChatAgain.kt`. */
    internal suspend fun publishOffer(token: String, me: ChatAccount, expires: Long, again: String = ""): PublishedInviteOfferMeta {
        val prepared = prepareIntroductionOffer(me)
        val preMeta = PublishedInviteOfferMeta(
            token = token,
            offerSha256 = prepared.offerSha256,
            slot = prepared.slot,
            offerIdHex = prepared.offerIdHex,
            originOperatorUrl = "",
            expiresAtMs = expires,
            me = me,
            again = again,
        )
        commitBundle(bundle.withoutSpare(me).copy(publishedInviteOffers = bundle.publishedInviteOffers + (token to preMeta)))

        // Metadata reduction: keep creator_display_name off the relay (carried only in client-side URL #n= fragment).
        val bodyObj = JSONObject()
            .put("token", token)
            .put("creator_account", me.accountIdHex)
            .put("creator_offer_json", prepared.offerJson)
            .put("expires_at_ms", expires)
        val bodyBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val originOp = try {
            publishInvite(token, bodyBytes, me)
        } catch (t: Throwable) {
            // Roll back pre-persisted unpublished mapping cleanly if relay creation failed. The name of one for an old chat is
            // always the same, so there it stays, in case only the answer got lost.
            if (again.isEmpty()) runCatching {
                commitBundle(bundle.copy(publishedInviteOffers = bundle.publishedInviteOffers - token))
            }
            throw t
        }
        markIntroductionOfferPublished(prepared.slot, prepared.offerIdHex, me)
        val offerMeta = preMeta.copy(originOperatorUrl = originOp)
        commitBundle(bundle.copy(publishedInviteOffers = bundle.publishedInviteOffers + (token to offerMeta)))
        return offerMeta
    }

    override suspend fun previewInvite(token: String): Result<InvitePreview?> = serializedTx {
        runCatching {
            // Audit R2-C01 / Neon H-01 / R5-M03: require full root + offer pins (#a=...&o=...) and pin explicit link origin strictly!
            val parsed = parseInviteLinkPins(token, requirePins = true)
            val preview = relayClient().previewInvite(
                parsed.token,
                strictOperatorUrl = parsed.strictOriginUrl,
            ) ?: return@runCatching null
            if (preview.creatorAccount != parsed.accountPin) {
                error("Invite creator identity mismatch. Refusing tampered relay preview.")
            }
            val actualSha = PlatformCrypto.sha256(preview.creatorOfferJson.toByteArray(Charsets.UTF_8)).toHexLower()
            if (actualSha != parsed.offerSha256Pin) {
                error("Invite introduction-offer commitment mismatch. Refusing tampered preview.")
            }
            val resolvedName = DisplayNamePolicy.clean(parsed.creatorDisplayName.orEmpty()) ?: "Haydn contact"
            preview.copy(creatorDisplayName = resolvedName)
        }
    }

    override suspend fun reserveInvite(token: String, introText: String, allowServer: String?): Result<Boolean> =
        serializedTx {
            runCatching {
                val parsed = parseInviteLinkPins(token, requirePins = true, allowServer = allowServer)
                reserveInviteInternal(
                    token = parsed.token,
                    introText = introText,
                    expectedCreatorAccount = parsed.accountPin!!,
                    expectedOfferSha256 = parsed.offerSha256Pin!!,
                    strictOriginUrl = parsed.strictOriginUrl,
                    creatorName = parsed.creatorDisplayName.orEmpty(),
                    creatorReal = parsed.realAccount,
                )
            }.onFailure {
                if (testBuild) android.util.Log.w("HaydnInvite", "request not sent: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

    internal suspend fun reserveInviteInternal(
        token: String,
        introText: String,
        expectedCreatorAccount: String,
        expectedOfferSha256: String,
        strictOriginUrl: String? = null,
        creatorName: String = "",
        /** Who made the invite. [expectedCreatorAccount] is only for this chat. */
        creatorReal: String,
        /** Once the request is saved, the note that it wasn't sent goes. */
        atSetup: Boolean = false,
        /** The old chat that goes on with it. Its account stays the same. */
        again: String = "",
    ): Boolean {
        val app = bundle.appState
        fun PersistedBetaBundle.requestSaved() = if (atSetup) copy(appState = appState.copy(requestNotSent = false)) else this
        val trimmed = introText.trim().truncateUtf8Bytes(HaydnConstants.MAX_INTRO_TEXT_BYTES)
        require(trimmed.isNotEmpty()) { "Write a short hello first." }
        val relay = relayClientForChat(strictOriginUrl)
        val preview = requireNotNull(relay.previewInvite(token, strictOperatorUrl = strictOriginUrl)) {
            "Invite not found or expired."
        }
        if (preview.creatorAccount != expectedCreatorAccount) {
            error("Invite creator identity mismatch. Refusing substituted relay preview.")
        }
        require(preview.creatorOfferJson.isNotBlank()) {
            "Invite is missing its cryptographic introduction offer. Refusing unauthenticated invite."
        }
        val creatorOfferSha = PlatformCrypto.sha256(preview.creatorOfferJson.toByteArray(Charsets.UTF_8)).toHexLower()
        if (creatorOfferSha != expectedOfferSha256) {
            error("Invite offer commitment mismatch. Refusing tampered relay offer.")
        }

        // Audit R2-C01, R2-M01, R4-H02: ALWAYS seal intro with Coppice NTRU IntroductionInbox and require full anchor quorum when >=2 ops!
        val creatorStmt = when (
            val r = relay.fetchLatestAccountStatementChecked(
                preview.creatorAccount,
                statementVerifier(),
                requireAllOperators = (relay.operatorUrls.size >= 2),
                allowOutage = true,
            )
        ) {
            is StatementFetchResult.Found -> {
                verifyStatementJsonAndMeta(preview.creatorAccount, r.statementJson, null)
                r.statementJson
            }
            else -> error("Could not verify creator's signed account statement across operators.")
        }
        val offerObj = JSONObject(requireShallowJson(preview.creatorOfferJson))
        val offerExpiresSecs = offerObj.getLong("expires")
        val inviteExpiresSecs = preview.expiresAtMs / 1000L
        val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
        val boundedExpires = minOf(offerExpiresSecs, inviteExpiresSecs, nowSecs + 7L * 24 * 3600L)
        if (boundedExpires <= nowSecs) throw NotDoneException(expiredInvite(PhoneClock.isWrong.value))
        // Coppice refuses an invite made even one second in the future, but two phones' clocks always differ a little.
        val issuedSecs = offerObj.optLong("issued", 0L)
        if (issuedSecs > nowSecs) {
            if (again.isNotEmpty()) throw IOException("The clock of the other phone is ahead")
            if (issuedSecs - nowSecs > MAX_CLOCK_DIFFERENCE_SECS) throw NotDoneException("Check the date and time on this phone, then try again.")
            val held = HeldInviteRequest(token, trimmed, expectedCreatorAccount, expectedOfferSha256, strictOriginUrl, issuedSecs, preview.expiresAtMs, creatorName, creatorReal)
            commitBundle(
                bundle.copy(
                    heldInviteRequests = bundle.heldInviteRequests + (token to held),
                    appState = bundle.appState.copy(lastSyncLabel = "Sending your request…", lastError = null),
                ).requestSaved(),
            )
            return true
        }

        require(Regex("^[0-9a-f]{64}$").matches(creatorReal)) { "This invite doesn't say who it is from." }
        if (creatorReal == app.meAccountIdHex) throw NotDoneException("This is your own invite.")

        // Audit R7-H05: if we already persisted an unsubmitted PendingOutgoingInvite for this token, reuse its
        // exact sealed envelope & receipt for idempotent reservation retry!
        // Metadata reduction: carry joiner display name inside the NTRU-sealed body (v2) instead of relay plaintext!
        val existingPending = bundle.pendingOutgoingInvites[token]
        var setup = existingPending?.setup
        val me = existingPending?.me ?: (if (again.isEmpty()) takeChatAccount(listOf(preview.originOperatorUrl)) else bundle.accountForAgain(again))
        val replyKeyHex = existingPending?.replyKeyHex ?: ChatIdentity.newReplyKey()
        val (sealedIntroJson, introReceiptHex) = if (existingPending != null &&
            existingPending.creatorAccount == expectedCreatorAccount &&
            existingPending.creatorOfferSha256 == expectedOfferSha256
        ) {
            existingPending.sealedIntroJson to existingPending.introReceiptHex
        } else {
            setup = newSetup()
            sealIntroductionEnvelopeJson(
                recipientStatementJson = creatorStmt,
                offerJson = preview.creatorOfferJson,
                introPlaintext = SealedIntroCrypto.encodeInviteIntro(
                    app.meName, trimmed, whoAsks(token, me, creatorReal, expectedCreatorAccount, replyKeyHex), setup?.offer,
                ),
                expiresSecs = boundedExpires,
                me = me,
            )
        }

        // Audit R7-H05 / Codex R9-M03: persist PendingOutgoingInvite (with sealedIntroJson, receipt & expiresAtMs)
        // BEFORE network reservation so an interrupted HTTP response NEVER loses the receipt AND expired invites stop polling!
        val fallbackExpiry = PlatformCrypto.nowEpochMillis() + 24L * 3600_000L
        val resolvedExpiry = preview.expiresAtMs.takeIf { it > 0L } ?: fallbackExpiry
        val resolvedCreatorName = DisplayNamePolicy.clean(creatorName) ?: NEW_CONTACT
        val prePinned = PendingOutgoingInvite(
            token = token,
            creatorAccount = expectedCreatorAccount,
            creatorDisplayName = resolvedCreatorName,
            creatorOfferSha256 = expectedOfferSha256,
            introReceiptHex = introReceiptHex,
            originOperatorUrl = preview.originOperatorUrl,
            sealedIntroJson = sealedIntroJson,
            submitted = existingPending?.submitted == true,
            expiresAtMs = resolvedExpiry,
            setup = setup,
            me = me,
            creatorReal = creatorReal,
            replyKeyHex = replyKeyHex,
            again = again,
            requestedAtMs = existingPending?.requestedAtMs ?: PlatformCrypto.nowEpochMillis(),
        )
        commitBundle(bundle.withoutSpare(me).copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites + (token to prePinned)).requestSaved())

        val bodyObj = JSONObject()
            .put("joiner_account", me.accountIdHex)
            .put("sealed_intro_json", sealedIntroJson)
        val bodyBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val target = "/v1/invites/$token/reserve"
        // Audit R4-H13: strictly pin reserveInvite to the exact operator that served previewInvite!
        val (ok, originOp) = relay.reserveInvite(
            token,
            bodyBytes,
            proofSigner("POST", target, bodyBytes),
            strictOperatorUrl = preview.originOperatorUrl.ifEmpty { null },
        )
        if (ok) {
            commitBundle(
                bundle.copy(
                    pendingOutgoingInvites = bundle.pendingOutgoingInvites + (
                        token to prePinned.copy(originOperatorUrl = originOp, submitted = true)
                    ),
                    appState = bundle.appState.copy(
                        lastSyncLabel = if (again.isEmpty()) "Waiting for $resolvedCreatorName to accept" else bundle.appState.lastSyncLabel,
                        lastError = null,
                    ),
                ),
            )
        } else {
            // Audit Codex R9-M03: before discarding on 410, check authenticated decision (distinguishing transient error vs 404)!
            val decCheckRes = runCatching {
                val decTarget = "/v1/invites/$token/decision"
                relay.fetchInviteDecision(
                    token,
                    proofSigner("GET", decTarget),
                    strictOperatorUrl = preview.originOperatorUrl.ifEmpty { null },
                )
            }
            if (decCheckRes.isSuccess) {
                val dec = decCheckRes.getOrNull()
                if (dec != null && (dec.status == "accepted" || dec.status == "reserved")) {
                    commitBundle(
                        bundle.copy(
                            pendingOutgoingInvites = bundle.pendingOutgoingInvites + (
                                token to prePinned.copy(submitted = true)
                            ),
                        ),
                    )
                    return true
                }
                // Authoritative 404 or declined -> safe to remove!
                commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites - token))
            }
            // If decCheckRes failed transiently, keep prePinned for syncNow() reconciliation!
        }
        return ok
    }

    override suspend fun acceptContactRequest(request: PendingInviteRequest): Result<String> =
        urgentTx { runCatching { acceptInviteRequest(request.token) } }

    internal suspend fun acceptInviteRequest(token: String): String {
        // Audit R5-H06: if a durable PendingOwnerDecision already exists for this invite token, replay it
        // instead of creating a duplicate owner group!
        val decisionKey = "invite:$token"
        val existingPending = bundle.pendingOwnerDecisions[decisionKey]
        if (existingPending != null) {
            return when (val res = replayPendingOwnerDecision(existingPending)) {
                is DecisionReplayResult.Published -> res.groupIdHex
                is DecisionReplayResult.TerminalFailed -> error(res.reason)
            }
        }
        // Audit R2-H01: resolve sender root, intro text, offer commitment & receipt EXCLUSIVELY
        // from locally persisted immutable VerifiedIntroductionRecord!
        val verified = bundle.verifiedIntroductions[token]
            ?: error("Cannot accept unverified invitation. Sync and verify sealed introduction first.")
        val me = checkNotNull(bundle.publishedInviteOffers[token]?.me) { "This invite can't be answered any more." }
        val groupId = createDirectDmAsOwner(
            peerAccount = verified.senderAccount,
            peerDisplayName = verified.senderDisplayName,
            introText = verified.introText,
            originOperatorUrl = verified.originOperatorUrl,
            setup = verified.setup,
            me = me,
            peer = verified.peer,
            again = bundle.publishedInviteOffers[token]?.again.orEmpty(),
            allowInheritVerified = true,
            decisionBindContext = InviteDecisionBindContext(
                token = verified.token,
                offerSha256 = verified.offerSha256,
                introReceiptHex = verified.receiptHex,
            ),
            handleRequestId = null,
            pendingDecisionMeta = PendingOwnerDecisionMeta(
                key = decisionKey,
                isHandleFlow = false,
                inviteToken = verified.token,
                handleReqId = 0L,
            ),
            publishDecision = { answer ->
                sendInviteAnswer(verified.token, answer, verified.peer.side, verified.peer.replyKeyHex, verified.originOperatorUrl, me)
            },
            onCommitted = { b ->
                b.copy(
                    // Audit Codex R11-M05: clear exact invite notification key atomically on acceptance!
                    unnotifiedIncomingKeys = b.unnotifiedIncomingKeys.filterNot { it == "inv|${verified.token}" },
                    appState = b.appState.copy(
                        pendingRequests = b.appState.pendingRequests.filterNot { it.token == verified.token },
                    ),
                )
            },
        )
        commitBundle(
            bundle.copy(
                verifiedIntroductions = bundle.verifiedIntroductions - verified.token,
                publishedInviteOffers = bundle.publishedInviteOffers - verified.token,
            ),
        )
        return groupId
    }

    override suspend fun declineContactRequest(token: String): Result<Unit> = serializedTx { runCatching { declineInviteRequest(token) } }

    internal suspend fun declineInviteRequest(token: String) {
        val cleanToken = parseInviteLinkPins(token, requirePins = false).token
        val verified = bundle.verifiedIntroductions[cleanToken]
        val pubMeta = bundle.publishedInviteOffers[cleanToken]
        val originOp = (verified?.originOperatorUrl ?: pubMeta?.originOperatorUrl).orEmpty()
        val target = "/v1/invites/$cleanToken/decision"
        val bodyBytes = JSONObject()
            .put("accept", false)
            .put("decision_payload", JSONObject.NULL)
            .toString()
            .toByteArray(Charsets.UTF_8)
        relayClient().decideInvite(
            cleanToken,
            bodyBytes,
            proofSigner("POST", target, bodyBytes),
            strictOperatorUrl = originOp.ifEmpty { null },
        )
        val declineKey = "invite:$cleanToken"
        commitBundle(
            bundle.copy(
                verifiedIntroductions = bundle.verifiedIntroductions - cleanToken,
                publishedInviteOffers = bundle.publishedInviteOffers - cleanToken,
                pendingGroupRegistrations = bundle.pendingGroupRegistrations - declineKey,
                unnotifiedIncomingKeys = bundle.unnotifiedIncomingKeys.filterNot { it == "inv|$cleanToken" },
                appState = bundle.appState.withoutInvite(cleanToken).copy(
                    pendingRequests = bundle.appState.pendingRequests.filterNot { it.token == cleanToken },
                    lastSyncLabel = "Request declined",
                ),
            ),
        )
    }

    // --- Optional Exact-Match Public Handles (Falcon RequestProof Authenticated — Audit Codex R11-H04 / R12-H04) ---

    override suspend fun publishExactHandle(rawHandle: String): Result<String> = serializedTx {
        runCatching {
            val clean = requireNotNull(HandlePolicy.normalizeExact(rawHandle)) { HandlePolicy.FORMAT_ERROR }
            val nowMs = PlatformCrypto.nowEpochMillis()
            val app = bundle.appState
            requireUsernameFree(app.meAccountIdHex, app.relayUrls) { relayClient().lookupExactHandleOnOperator(clean, it) }
            // Audit Codex R11-H04 / R12-H04:
            // 1. On handle rename, durably record removal obligations for ALL prior published/pending handle bindings!
            // 2. Persist pre-PUT PendingHandlePublication for EVERY target operator BEFORE network PUT so an
            //    ambiguous/interrupted PUT NEVER leaves an undisclosed live listing claiming "invitation-only"!
            val oldBindings = bundle.publishedHandleBindings.filter { it.handle != clean }
            val oldPendingPubs = bundle.pendingHandlePublications.filter { it.handle != clean }
            val oldRemovals = (
                oldBindings.map { PendingHandleRemoval(handle = it.handle, originOperatorUrl = it.originOperatorUrl, requestedAtMs = nowMs) } +
                    oldPendingPubs.map { PendingHandleRemoval(handle = it.handle, originOperatorUrl = it.originOperatorUrl, requestedAtMs = nowMs) }
                ).distinctBy { it.handle to it.originOperatorUrl }
            val instead = oldBindings.firstOrNull()?.handle ?: bundle.pendingHandlePublications.firstNotNullOfOrNull { it.insteadOf }?.takeIf { it != clean }
            // With the name, so that a server that is down now gets the username once it is back. By then it has lost the old one.
            val prePutTargets = app.relayUrls.map { op ->
                PendingHandlePublication(handle = clean, originOperatorUrl = op, requestedAtMs = nowMs, onboardingDisplayName = app.meName, insteadOf = instead)
            }
            val preCommitBundle = syncHandleDiscoveryFields(
                bundle.copy(
                    publishedHandleBindings = bundle.publishedHandleBindings.filter { it.handle == clean },
                    pendingHandlePublications = (
                        prePutTargets + bundle.pendingHandlePublications.filter { it.handle == clean }
                        ).distinctBy { it.handle to it.originOperatorUrl },
                    pendingHandleRemovals = (bundle.pendingHandleRemovals + oldRemovals)
                        .distinctBy { it.handle to it.originOperatorUrl },
                    appState = bundle.appState.copy(
                        meHandle = clean,
                        lastSyncLabel = WAITING_FOR_USERNAME,
                    ),
                ).withGivenUp(oldRemovals.map { it.handle }, nowMs).run { copy(givenUpUsernameHashesAtMs = givenUpUsernameHashesAtMs - usernameHash(clean), askedOwnAccountAtMs = nowMs) },
            )
            val before = bundle
            commitBundle(preCommitBundle)
            bringOwnRecord(someoneWaits = true)
            try {
                publishQueuedHandleInternal(clean)
            } catch (taken: UsernameTakenException) {
                commitBundle(syncHandleDiscoveryFields(bundle.withUsernameFrom(before, clean, taken.mayHaveIt, nowMs)))
                if (taken.mayHaveIt.isNotEmpty()) {
                    runCatching { drainPendingHandleRemovalsInternal() }
                    runCatching { reconcilePendingHandlePublicationsInternal() }
                }
                throw taken
            }
            clean
        }
    }

    override suspend fun unpublishExactHandle(): Result<Unit> = serializedTx {
        runCatching {
            val nowMs = PlatformCrypto.nowEpochMillis()
            val app = bundle.appState
            val targetRoute = "/v1/handles/account/${app.meAccountIdHex}"
            val relevantOperators = (
                app.relayUrls +
                    bundle.publishedHandleBindings.map { it.originOperatorUrl } +
                    bundle.pendingHandlePublications.map { it.originOperatorUrl } +
                    bundle.pendingHandleRemovals.map { it.originOperatorUrl }
                ).filter { it.isNotBlank() }.distinct()

            // Audit Neon R13-H02 / Codex R13-H04 / Codex R14-H01:
            // ALWAYS run fresh authenticated account-scoped discovery across ALL relevant operators BEFORE deletion
            // (never trusting cached discovery, because another device may have renamed the handle!).
            val preDiscovered = mutableListOf<PublishedHandleBinding>()
            for (op in relevantOperators) {
                val probe = runCatching {
                    relayClient().fetchOwnHandleOnOperator(app.meAccountIdHex, op, proofSigner("GET", targetRoute))
                }
                if (probe.isSuccess) {
                    val found = probe.getOrNull()
                    if (found != null && found.accountId == app.meAccountIdHex) {
                        preDiscovered += PublishedHandleBinding(found.handle, op, nowMs)
                    }
                }
            }

            val cleanCurrent = HandlePolicy.normalizeExact(bundle.appState.meHandle)
            // Audit Codex R11-H04 / R12-H04 / R14-H01: durably journal EVERY discovered + locally known handle
            // obligation BEFORE issuing DELETE, and keep `handleDiscoveryReconciled = false` until post-DELETE
            // account-level lookup confirms absence on ALL relevant operators!
            val allObligations = buildList {
                addAll(bundle.pendingHandleRemovals)
                preDiscovered.forEach { b ->
                    add(PendingHandleRemoval(handle = b.handle, originOperatorUrl = b.originOperatorUrl, requestedAtMs = nowMs))
                }
                bundle.publishedHandleBindings.forEach { b ->
                    add(PendingHandleRemoval(handle = b.handle, originOperatorUrl = b.originOperatorUrl, requestedAtMs = nowMs))
                }
                bundle.pendingHandlePublications.forEach { p ->
                    add(PendingHandleRemoval(handle = p.handle, originOperatorUrl = p.originOperatorUrl, requestedAtMs = nowMs))
                }
                if (cleanCurrent != null) {
                    relevantOperators.forEach { op ->
                        add(PendingHandleRemoval(handle = cleanCurrent, originOperatorUrl = op, requestedAtMs = nowMs))
                    }
                }
            }.distinctBy { it.handle to it.originOperatorUrl }

            if (allObligations.isNotEmpty()) {
                commitBundle(
                    syncHandleDiscoveryFields(
                        bundle.copy(
                            publishedHandleBindings = emptyList(),
                            pendingHandlePublications = emptyList(),
                            pendingHandleRemovals = allObligations,
                            givenUpUsernameHashesAtMs = bundle.withGivenUp(allObligations.map { it.handle }, nowMs).givenUpUsernameHashesAtMs,
                            askedOwnAccountAtMs = nowMs,
                            reconciledHandleDiscoveryOrigins = emptyList(),
                            handleDiscoveryReconciled = false,
                            appState = bundle.appState.copy(
                                lastSyncLabel = WAITING_TO_REMOVE_USERNAME,
                            ),
                        ),
                    ),
                )
            } else {
                // Even when no local obligations exist, invalidate reconciliation until fresh post-check confirms 404!
                commitBundle(
                    syncHandleDiscoveryFields(
                        bundle.copy(
                            askedOwnAccountAtMs = nowMs,
                            reconciledHandleDiscoveryOrigins = emptyList(),
                            handleDiscoveryReconciled = false,
                        ),
                    ),
                )
            }

            // Audit Codex R14-H01 / R15-H01: delegate DELETE + authoritative post-DELETE account-level verification
            // to the single shared routine used by BOTH explicit removal and background recovery!
            val unresolvedCount = drainPendingHandleRemovalsInternal(
                requeueDiscoveredAsRemoval = true,
                extraRelevantOperators = relevantOperators,
            )

            val allConfirmedAbsent = unresolvedCount == 0 &&
                bundle.handleDiscoveryReconciled &&
                bundle.publishedHandleBindings.isEmpty() &&
                bundle.pendingHandlePublications.isEmpty() &&
                bundle.pendingHandleRemovals.isEmpty()

            if (allConfirmedAbsent) {
                commitBundle(
                    syncHandleDiscoveryFields(
                        bundle.copy(
                            appState = bundle.appState.copy(
                                meHandle = "",
                                lastSyncLabel = "Public username removed",
                                lastError = null,
                            ),
                        ),
                    ),
                )
            } else {
                val msg = "$WAITING_TO_REMOVE_USERNAME. People may still be able to find you."
                commitBundle(
                    syncHandleDiscoveryFields(
                        bundle.copy(
                            appState = bundle.appState.copy(
                                lastSyncLabel = WAITING_TO_REMOVE_USERNAME,
                                lastError = msg,
                            ),
                        ),
                    ),
                )
                error(msg)
            }
        }
    }

    /** On all of the user's servers. */
    private suspend fun lookupUsername(relay: HttpRelayClient, name: String): ExactHandleLookup? = relay.lookupExactHandle(
        name, asked = bundle.pendingOutgoingHandles.values.filter { it.targetDisplayName == "@$name" }.mapTo(HashSet()) { it.targetAccount },
        isSameOperator = { one, other -> serverList?.haveSameOperator(one, other) == true },
    )

    override suspend fun sendHandleContactRequest(rawHandle: String, introText: String, allowServer: String?): Result<Boolean> =
        serializedTx {
            runCatching {
                val address = requireNotNull(HandlePolicy.parseAddress(rawHandle)) { "Invalid username format" }
                val clean = address.handle
                val server = address.host?.let { otherServerOf(it, allowServer) }
                val typed = introText.trim().truncateUtf8Bytes(HaydnConstants.MAX_INTRO_TEXT_BYTES)
                require(typed.isNotEmpty()) { "Write a short hello first." }
                val relay = if (server == null) relayClient() else relayClientForChat(server)
                val found = if (server == null) lookupUsername(relay, clean) else relay.lookupExactHandleOnOperator(clean, server)
                val lookup = requireNotNull(found) { "No account found for exact username @$address." }
                val nowMs = PlatformCrypto.nowEpochMillis()
                // The same name can be somebody else on another server.
                val (pendingKey, asked) = bundle.requestTo(if (server == null) clean else address.toString(), lookup, typed, nowMs) { takeAskingAccounts(it) }
                val existingReq = bundle.pendingOutgoingHandles[pendingKey]
                val requestId = asked.requestId
                val setup = if (asked.sealedRequestJson.isNotBlank()) asked.setup else newSetup()
                val request = asked.sealedRequestJson.takeIf { it.isNotBlank() }
                    ?.let { SealedUsernameRequest(it, signUsernameRequest(clean, lookup.accountId, requestId, it, asked.askedBy)) }
                    ?: sealUsernameRequest(relay, clean, lookup, requestId, asked.introText, setup?.offer, asked.askedBy, asked.me, asked.replyKeyHex)
                val bodyJson = request.body(requestId)
                val target = "/v1/handles/$clean/request"
                val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
                // Saved before it is sent, because the answer can get lost.
                val pendingPre = asked.copy(sealedRequestJson = request.sealedJson, introProofJson = request.proofJson, setup = setup)
                commitBundle(bundle.withoutSpare(asked.me).copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles + (pendingKey to pendingPre)))
                val sent = runCatching {
                    relay.submitHandleRequest(
                        clean,
                        bodyBytes,
                        proofSigner("POST", target, bodyBytes, pendingPre.askedBy),
                        strictOperatorUrl = pendingPre.originOperatorUrl.ifEmpty { null },
                    )
                }
                // That server took it before, so it doesn't have to answer now.
                val isThere = asked.submitted && (sent.exceptionOrNull() is IOException || sent.getOrNull() is HandleSubmitResult.NotFound)
                // Audit Codex R10-M05: handle typed Accepted / NotFound / RateLimited explicitly (NEVER discard on 429!)
                when (val submitRes = if (isThere) HandleSubmitResult.Accepted(pendingPre.originOperatorUrl, requestId) else sent.getOrThrow()) {
                    is HandleSubmitResult.Accepted -> {
                        val finalReqId = submitRes.requestId
                            .takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: requestId
                        commitBundle(
                            bundle.copy(
                                pendingOutgoingHandles = bundle.pendingOutgoingHandles + (
                                    pendingKey to pendingPre.copy(
                                        requestId = finalReqId,
                                        originOperatorUrl = submitRes.originOperatorUrl,
                                        submitted = true,
                                        retryAfterMs = 0L,
                                    )
                                ),
                                appState = bundle.appState.copy(
                                    lastSyncLabel = if (!asked.submitted && asked.introText == typed) "Request sent to @$address" else HaydnErrorCopy.ALREADY_ASKED,
                                    lastError = null,
                                ),
                            ),
                        )
                        true
                    }
                    is HandleSubmitResult.NotFound -> {
                        // Audit Codex R14-M02 / R15-M02: mirror background R13-M01 — if retrying a previously
                        // persisted durable requestId, query the exact outgoing decision endpoint (`handle = clean`,
                        // `requestId = pendingPre.requestId`) and retain unless terminal!
                        if (existingReq != null) {
                            val decTarget = "/v1/handles/outgoing/$clean/decision?request_id=${pendingPre.requestId}"
                            val decCheck = runCatching {
                                relay.fetchHandleDecision(
                                    handle = clean,
                                    proofForOp = proofSigner("GET", decTarget, me = pendingPre.askedBy),
                                    strictOperatorUrl = pendingPre.originOperatorUrl.ifEmpty { null },
                                    requestId = pendingPre.requestId,
                                )
                            }
                            val decStatus = decCheck.getOrNull()?.status
                            if (decStatus == "declined" || decStatus == "expired") {
                                commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles - pendingKey))
                            }
                        } else {
                            commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles - pendingKey))
                        }
                        false
                    }
                    is HandleSubmitResult.RateLimited -> {
                        commitBundle(
                            bundle.copy(
                                pendingOutgoingHandles = bundle.pendingOutgoingHandles + (
                                    pendingKey to pendingPre.copy(
                                        originOperatorUrl = submitRes.originOperatorUrl,
                                        submitted = false,
                                        retryAfterMs = nowMs + 600_000L,
                                    )
                                ),
                                appState = bundle.appState.copy(
                                    lastError = "@$clean’s inbox is full. Haydn tries again later.",
                                ),
                            ),
                        )
                        false
                    }
                }
            }
        }

    override suspend fun useOfferedServer(conversationId: String): Result<Unit> = runCatching {
        serializedTx { useOfferedServerLocked(conversationId) }
    }

    override suspend fun decideHandleRequest(
        request: PendingHandleRequest,
        accept: Boolean,
        blockSender: Boolean,
    ): Result<String?> = serializedTx {
        runCatching {
            val originOp = request.originOperatorUrl.ifEmpty { bundle.appState.relayUrls.firstOrNull().orEmpty() }
            val decisionKey = "handle:$originOp:${request.id}"
            val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L

            // Audit R5-H06 / R8-M04: replay persisted PendingOwnerDecision; fail explicitly on terminal 404/410/409!
            if (accept) {
                val existingPending = bundle.pendingOwnerDecisions[decisionKey]
                if (existingPending != null) {
                    return@runCatching when (val res = replayPendingOwnerDecision(existingPending)) {
                        is DecisionReplayResult.Published -> res.groupIdHex
                        is DecisionReplayResult.TerminalFailed -> error(res.reason)
                    }
                }
            }

            // Audit R5-M09: extract proof nonce & expiry for expiry-tracked replay consumption on BOTH accept and decline!
            val parsedProofNonceAndExpiry: Pair<String, Long>? = runCatching {
                val env = JSONObject(request.introProofJson)
                val n = env.getString("nonce").lowercase()
                val exp = env.getLong("expires")
                if (Regex("^[0-9a-f]{64}$").matches(n)) n to exp else null
            }.getOrNull()

            if (!accept) {
                // First, because the answer of the server can get lost. A sync declines what blocked people ask.
                if (blockSender) commitBundle(bundle.withBlockedAsker(request))
                declineOnServer(relayClient(), request)
                val nextReplayMap = bundle.usedScopedReplayNonces
                    .filterValues { it >= nowSecs }
                    .let { pruned ->
                        if (parsedProofNonceAndExpiry != null) {
                            val scopedKey = "${request.asker}|$HANDLE_REQUEST_SCOPE|${parsedProofNonceAndExpiry.first}"
                            pruned + (scopedKey to parsedProofNonceAndExpiry.second)
                        } else pruned
                    }
                commitBundle(
                    bundle.withDeclined(request).copy(
                        usedScopedReplayNonces = nextReplayMap,
                        pendingGroupRegistrations = bundle.pendingGroupRegistrations - decisionKey,
                        unnotifiedIncomingKeys = bundle.unnotifiedIncomingKeys.filterNot {
                            it == "hreq|${request.originOperatorUrl}|${request.id}"
                        },
                        appState = bundle.appState.copy(
                            pendingHandleRequests = bundle.appState.pendingHandleRequests.filterNot {
                                (it.id == request.id && it.originOperatorUrl == request.originOperatorUrl) ||
                                    (blockSender && it.senderAccount == request.senderAccount)
                            },
                            lastSyncLabel = if (blockSender) "Request declined and sender blocked" else "Request declined",
                        ),
                    ),
                )
                return@runCatching null
            }
            // Audit H-06 / Neon H-01 / Codex H-11 / R5-M08 / R5-M09: re-verify DeviceDocument intro_proof_json
            // bound to `clientRequestId` and check expiry-tracked scoped replay map BEFORE accepting!
            val peer = request.peer
            require(request.isSealed && request.askedBy.isNotEmpty() && peer != null) {
                "Cannot accept unauthenticated or unbound handle request."
            }
            val senderStmt = statementOfSide(request.asker, originOp)
            val handleGroupHex = SetupTexts.requestSubject(request.handle)
            val (verifiedNonce, verifiedExpires) = verifyPeerAsyncDeviceDocument(
                peerAccountIdHex = request.asker,
                peerLatestStmtJson = senderStmt,
                docEnvObj = JSONObject(requireShallowJson(request.introProofJson)),
                groupHex = handleGroupHex,
                scopeLabel = HANDLE_REQUEST_SCOPE,
                transcriptBytes = request.transcript(bundle.appState.meAccountIdHex),
                maxLifetimeSecs = 30L * 86_400L,
            )
            val scopedKey = "${request.asker}|$HANDLE_REQUEST_SCOPE|$verifiedNonce"
            require(scopedKey !in bundle.usedScopedReplayNonces) {
                "Replayed handle introduction proof rejected."
            }
            createDirectDmAsOwner(
                peerAccount = request.senderAccount,
                peerDisplayName = request.senderDisplayName,
                introText = request.introText,
                originOperatorUrl = originOp,
                setup = request.setup,
                // The server knows who was asked, so nothing may say that this chat is from there.
                me = accountForAnswer(decisionKey, originOp),
                peer = peer,
                allowInheritVerified = false,
                decisionBindContext = null,
                handleRequestId = request.clientRequestId,
                pendingDecisionMeta = PendingOwnerDecisionMeta(
                    key = decisionKey,
                    isHandleFlow = true,
                    inviteToken = "",
                    handleReqId = request.id,
                ),
                publishDecision = { answer -> sendHandleAnswer(request.id, answer, peer.side, peer.replyKeyHex, originOp) },
                // Audit R5-M09 / Neon L-02 / Codex R11-M05: record expiry-tracked replay nonce AND remove exact
                // handle request notification key ATOMICALLY inside group creation commit!
                onCommitted = { b ->
                    val nextReplay = b.usedScopedReplayNonces.filterValues { it >= nowSecs } + (scopedKey to verifiedExpires)
                    b.copy(
                        usedScopedReplayNonces = nextReplay,
                        unnotifiedIncomingKeys = b.unnotifiedIncomingKeys.filterNot {
                            it == "hreq|${request.originOperatorUrl}|${request.id}"
                        },
                        appState = b.appState.copy(
                            pendingHandleRequests = b.appState.pendingHandleRequests.filterNot {
                                it.id == request.id && it.originOperatorUrl == request.originOperatorUrl
                            },
                        ),
                    )
                },
            )
        }
    }

    // --- Conversations, Small Groups & Messaging ---

    override suspend fun selectConversation(conversationId: String) = serializedTx {
        forgetOtherChats(setOf(conversationId), bundle.localHistory, hydratedOlderMessages, loadedHistoryPages)
        // It counts as read once it is on the screen, see setForegroundThread.
        // Writing everything takes a moment, so that waits for the next change, or until the user leaves the app.
        val open = bundle.withOpenChat(conversationId)
        if (open != bundle) openChatIsSaved = false
        bundle = open
        publishUiState()
    }

    private var openChatIsSaved = true

    override fun saveOpenChat() {
        controllerScope.launch {
            serializedTx { if (!openChatIsSaved) runCatching { commitBundle(bundle) } }
        }
    }

    override suspend fun openNotes(): Result<Unit> = openNotesNow()

    override suspend fun createSmallGroup(
        title: String,
        memberConversationIds: List<String>,
    ): Result<String> = createSmallGroupInternal(title, memberConversationIds)

    override suspend fun renameGroup(groupId: String, title: String): Result<Unit> = renameGroupInternal(groupId, title)

    override suspend fun addToGroup(groupId: String, conversationIds: List<String>): Result<Unit> = addToGroupInternal(groupId, conversationIds)

    override suspend fun removeFromGroup(groupId: String, account: String): Result<Unit> = removeFromGroupInternal(groupId, account)

    override suspend fun leaveGroup(groupId: String): Result<Unit> = leaveGroupInternal(groupId)

    override suspend fun deleteChat(conversationId: String): Result<Unit> = runCatching {
        // It goes on if the user leaves the screen: the group may have heard of it already.
        controllerScope.async { deleteChatNow(conversationId) }.await()
    }

    override suspend fun sendText(
        conversationId: String,
        body: String,
        replyToEventIdHex: String?,
    ): Result<Unit> {
        CrashTrail.step(CrashStep.TEXT)
        return urgentTx { sendTextLocked(conversationId, body, replyToEventIdHex) }
    }

    /** [eventId] lets a linked browser repeat a request without sending the message twice. */
    internal suspend fun sendTextLocked(
        conversationId: String,
        body: String,
        replyToEventIdHex: String?,
        eventId: String = PlatformCrypto.randomBytes(16).toHexLower(),
    ): Result<Unit> {
        val clean = body.trim()
        if (clean.isEmpty()) return Result.success(Unit)
        if (conversationId == NOTES_CHAT) return addNoteLocked(clean, replyToEventIdHex)
        val now = PlatformCrypto.nowEpochMillis()
        val expiresAt = disappearingDeadline(conversationId, now)
        val event = HaydnEvent(
            eventIdHex = eventId,
            createdAtMs = now,
            expiresAtMs = expiresAt,
            kind = EventKind.Text(
                body = clean,
                replyToHex = replyToEventIdHex?.let(::sentId),
                replyToSender = replyToEventIdHex?.let { groupMessages(conversationId)?.senderOf(it) },
            ),
        )
        if (conversationId in bundle.smallGroups) {
            val quoted = bundle.quotedMessage(conversationId, replyToEventIdHex, hydratedOlderMessages, now)
            return sendGroupInnerEvent(
                groupIdHex = conversationId,
                innerEvent = event,
                localPreviewMessage = { delivery ->
                    BetaMessage(
                        eventIdHex = eventId,
                        fromMe = true,
                        senderName = null,
                        text = clean,
                        replyToEventIdHex = replyToEventIdHex,
                        replyPreviewText = quoted?.summary()?.take(80),
                        replyExpiresAtMs = quoted?.expiresAtMs,
                        createdAtMs = now,
                        timeLabel = formatTime(now),
                        expiresAtMs = expiresAt,
                        delivery = delivery,
                    )
                },
            )
        }
        return sendEventInternal(
            conversationId = conversationId,
            event = event,
            asyncTransmit = true,
            localPreviewMessage = { seq, delivery, replyPreview ->
                BetaMessage(
                    eventIdHex = eventId,
                    outboxSequence = seq,
                    fromMe = true,
                    senderName = null,
                    text = clean,
                    replyToEventIdHex = replyToEventIdHex,
                    replyPreviewText = replyPreview,
                    createdAtMs = now,
                    timeLabel = formatTime(now),
                    expiresAtMs = expiresAt,
                    delivery = delivery,
                )
            },
        )
    }

    override suspend fun sendReaction(
        conversationId: String,
        targetEventIdHex: String,
        emoji: String?,
    ): Result<Unit> = urgentTx {
        runCatching {
            if (conversationId == NOTES_CHAT) {
                commitBundle(bundle.withReaction(conversationId, targetEventIdHex, bundle.appState.meAccountIdHex, emoji, hydratedOlderMessages))
                return@runCatching
            }
            val event = HaydnEvent(
                eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                createdAtMs = PlatformCrypto.nowEpochMillis(),
                kind = EventKind.Reaction(sentId(targetEventIdHex), emoji, groupMessages(conversationId)?.senderOf(targetEventIdHex)),
            )
            if (conversationId in bundle.smallGroups) {
                val actorAccountId = bundle.appState.meAccountIdHex
                sendGroupInnerEvent(conversationId, event, alongside = { b ->
                    b.withReaction(conversationId, targetEventIdHex, actorAccountId, emoji, hydratedOlderMessages)
                }).getOrThrow()
                return@runCatching
            }
            sendQuietly(conversationId, event) {
                it.withReaction(conversationId, targetEventIdHex, it.appState.meAccountIdHex, emoji, hydratedOlderMessages)
            }
        }
    }

    internal fun sendInBackground(chat: String, account: String) {
        controllerScope.launch {
            urgentTx {
                runCatching {
                    if (bundle.appState.meAccountIdHex != account) return@runCatching
                    val meta = bundle.conversationMeta[chat] ?: return@runCatching
                    // Nothing is encrypted before this. Without a connection it waits for the next sync.
                    if (!meta.enrollmentComplete || !areAccountsChecked(meta) || isConversationFenced(chat)) return@runCatching
                    if (sendWaiting(chat)) runCatching { retireResolvedPrefixIfNeeded(chat, forceIfAny = false) }
                }
            }
        }
    }

    override suspend fun editMessage(conversationId: String, eventIdHex: String, text: String): Result<Unit> =
        urgentTx { editMessageLocked(conversationId, eventIdHex, text) }

    override suspend fun deleteForEveryone(conversationId: String, eventIdHex: String): Result<Unit> =
        urgentTx { deleteMessageLocked(conversationId, eventIdHex) }

    override suspend fun sendVoiceNote(
        conversationId: String,
        audioBytes: ByteArray,
        durationMs: Int,
        waveform: List<Int>,
        caption: String?,
    ): Result<Unit> = withContext(Dispatchers.Default) {
        CrashTrail.step(CrashStep.VOICE_NOTE)
        SpaceChat.of(conversationId)?.let { return@withContext sendSpaceVoiceNote(it, audioBytes, durationMs) }
        // Audit R4-M15: always zeroize caller plaintext audio buffer even if early authorization/validation fails!
        try {
            runCatching {
                val account = bundle.appState.meAccountIdHex
                val cacheTurn = stateStore.mediaCache.turn
                // Audit M-06 & H-01 & Codex R10-M09 & Codex R11-M07 & Neon/Codex R12-H01:
                // Generate the REAL non-zero 16-byte eventId BEFORE prototype validation (reusing it in the final
                // event!) and cap worstCaseMirrors to at most 2 (matching HttpRelayClient.putEncryptedBlob & validate() <= 4)!
                require(audioBytes.isNotEmpty()) { HaydnErrorCopy.EMPTY_RECORDING }
                requireOpenGroup(conversationId)
                require(audioBytes.size <= MAX_FILE_BYTES) { HaydnErrorCopy.LONG_RECORDING }
                val safeDurationMs = durationMs.coerceAtLeast(500)
                if (conversationId == NOTES_CHAT) {
                    addNoteFile(account, audioBytes) { file ->
                        copy(voiceDurationMs = safeDurationMs, voiceCaption = caption, file = file)
                    }
                    return@runCatching
                }
                val safeWaveform = waveform.ifEmpty { listOf(20, 45, 70, 50, 35) }.take(256)
                sendWithFile(
                    conversationId, account, audioBytes, cacheTurn,
                    kind = { ref, brought ->
                        EventKind.VoiceNote(
                            durationMs = safeDurationMs,
                            waveform = safeWaveform,
                            sizeBytes = audioBytes.size.toLong(),
                            objectRef = ref,
                            caption = caption,
                            comesLater = brought?.waiting != null,
                        )
                    },
                    shown = { copy(voiceDurationMs = safeDurationMs, voiceCaption = caption) },
                )
            }
        } finally {
            audioBytes.fill(0)
        }
    }

    override suspend fun sendFile(
        conversationId: String,
        displayName: String,
        mimeType: String,
        rawBytes: ByteArray,
        caption: String,
        viewOnce: Boolean,
    ): Result<Unit> = withContext(Dispatchers.Default) {
        CrashTrail.step(CrashStep.FILE)
        val words = caption.trim().ifEmpty { null }
        require(!viewOnce || (SpaceChat.of(conversationId) == null && conversationId != NOTES_CHAT)) { "Not in this chat." }
        SpaceChat.of(conversationId)?.let { return@withContext sendSpaceFile(it, displayName, mimeType, rawBytes) }
        // Audit R4-M15 / Neon L-04 / R5-M12: zeroize plaintext attachment bytes on ALL exit paths,
        // sanitize filename BEFORE upload, and validate declared image MIME + magic bytes together!
        try {
            runCatching {
                val account = bundle.appState.meAccountIdHex
                val cacheTurn = stateStore.mediaCache.turn
                // Audit M-06 & H-01 & Codex R10-M09 & Codex R11-M07: sanitize & validate non-empty attachment AND
                // validate the complete prototype FileCard event with worst-case shareable mirror URLs BEFORE
                // encrypting or uploading any blob to relay storage!
                require(rawBytes.isNotEmpty()) { HaydnErrorCopy.EMPTY_FILE }
                requireOpenGroup(conversationId)
                val most = if (conversationId == NOTES_CHAT) MAX_NOTE_FILE_BYTES else MAX_FILE_BYTES
                require(rawBytes.size <= most) { if (conversationId == NOTES_CHAT) HaydnErrorCopy.LARGE_FILE_IN_NOTES else HaydnErrorCopy.LARGE_FILE }
                val (safeName, safeMime, sanitizedBytes) = fileToSend(displayName, mimeType, rawBytes, most)
                val sanitizedSize = sanitizedBytes.size.toLong()
                val look = if (safeMime.startsWith("video/")) videoLook(sanitizedBytes) else null
                if (conversationId == NOTES_CHAT) {
                    require(sanitizedSize > 0L) { HaydnErrorCopy.EMPTY_FILE }
                    addNoteFile(account, sanitizedBytes, isPhoto = safeMime.startsWith("image/")) { file ->
                        copy(
                            text = words, fileName = safeName, fileMimeType = safeMime, fileSizeLabel = sizeLabel(sanitizedSize),
                            video = look, file = file,
                        )
                    }
                    return@runCatching
                }
                if (sanitizedBytes !== rawBytes) rawBytes.fill(0)
                sendWithFile(
                    conversationId, account, sanitizedBytes, cacheTurn, isPhoto = safeMime.startsWith("image/"), isOnce = viewOnce,
                    kind = { ref, brought ->
                        EventKind.FileCard(
                            displayName = safeName,
                            mimeType = safeMime,
                            sizeBytes = sanitizedSize,
                            objectRef = ref,
                            width = brought?.file?.width ?: 0,
                            height = brought?.file?.height ?: 0,
                            caption = words,
                            video = look,
                            comesLater = brought?.waiting != null,
                        ).let { if (viewOnce) EventKind.ViewOnce(it) else it }
                    },
                    shown = {
                        copy(text = words, fileName = safeName, fileMimeType = safeMime, fileSizeLabel = sizeLabel(sanitizedSize), video = look)
                            .let { if (viewOnce) it.asSentOnce() else it }
                    },
                )
            }
        } finally {
            rawBytes.fill(0)
        }
    }

    /**
     * Encrypts [content], brings it to the others and sends the message about it. [kind] makes that message. It is asked twice: at
     * first without the file, to see whether the message fits before anything is uploaded. [account] and [cacheTurn] are from the start.
     */
    private suspend fun sendWithFile(
        chat: String, account: String, content: ByteArray, cacheTurn: Int, isPhoto: Boolean = false, isOnce: Boolean = false,
        kind: (EncryptedMediaRef, BroughtFile?) -> EventKind, shown: BetaMessage.() -> BetaMessage,
    ) {
        val eventId = PlatformCrypto.randomBytes(16).toHexLower()
        try {
            require(content.isNotEmpty()) { HaydnErrorCopy.EMPTY_FILE }
            val now = PlatformCrypto.nowEpochMillis()
            val longestMirrors = (bundle.mediaServers(chat) + bundle.appState.relayUrls).distinct()
                .filter { isShareableMediaMirrorUrl(it, allowDebugLoopback = testBuild) }
                .sortedByDescending { it.length }
                .take(HaydnConstants.MAX_MEDIA_COPIES)
            val ref = EncryptedMediaRef("1".repeat(64), "1".repeat(64), "1".repeat(64), longestMirrors)
            val draftLength = Base64.encodeToString(HaydnEvent(eventIdHex = eventId, createdAtMs = now, kind = kind(ref, null)).encode(), Base64.NO_WRAP).length + 256
            if (chat !in bundle.smallGroups) urgentTx {
                prepareOutboxAdmission(chat, candidateDraftB64Len = draftLength)
                ensureAuthorizedForCall(chat)
            }
        } catch (t: Throwable) {
            content.fill(0)
            throw t
        }

        // Not inside serializedTx: a large upload would hold up every message and call.
        val brought = bringFile(chat, sealForSending(chat, content, isPhoto), cacheTurn, isKept = !isOnce)

        urgentTx {
            check(bundle.appState.meAccountIdHex == account) { "The account changed." }
            val now = PlatformCrypto.nowEpochMillis()
            val expiresAt = disappearingDeadline(chat, now)
            val event = HaydnEvent(eventIdHex = eventId, createdAtMs = now, expiresAtMs = expiresAt, kind = kind(brought.ref(), brought), important = isOnce)
            fun message(sequence: Long?, delivery: BetaDeliveryStatus) = BetaMessage(
                eventIdHex = eventId,
                outboxSequence = sequence,
                fromMe = true,
                senderName = null,
                file = brought.file,
                createdAtMs = now,
                timeLabel = formatTime(now),
                expiresAtMs = expiresAt,
                delivery = delivery,
            ).shown()
            if (chat in bundle.smallGroups) {
                sendGroupInnerEvent(groupIdHex = chat, innerEvent = event, localPreviewMessage = { message(null, it) }).getOrThrow()
            } else {
                putAside(chat, eventId, brought, expiresAt, now, isOnce) { alongside ->
                    sendEventInternal(
                        conversationId = chat, event = event, asyncTransmit = true, alongside = alongside,
                        localPreviewMessage = { sequence, delivery, _ -> message(sequence, delivery) },
                    )
                }
            }
        }
    }

    override suspend fun openOnce(conversationId: String, eventIdHex: String): Result<ByteArray> = withContext(Dispatchers.Default) { openPhotoOnce(conversationId, eventIdHex) }

    override fun loadPhoto(conversationId: String, photo: ChatFile, isOpened: Boolean): Flow<PhotoNow> = photoNow(conversationId, photo, isOpened)

    override suspend fun loadFile(conversationId: String, file: ChatFile): Result<ByteArray> = loadFileNow(conversationId, file)

    /** Trending GIFs come from far away and change slowly, so opening the picker again shows the last ones at once. */
    @Volatile private var trendingGifs: Pair<Long, GifSearchResponse>? = null

    override suspend fun searchGifsPage(query: String, limit: Int, pos: String?): Result<GifSearchResponse> = runCatching {
        if (pos != null) return@runCatching relayClient().searchGifs(query, limit, pos)
        val now = PlatformCrypto.nowEpochMillis()
        val kept = trendingGifs?.takeIf { query.isBlank() && now - it.first in 0..TRENDING_GIFS_LIFE_MS }?.second
        kept ?: relayClient().searchGifs(query, limit).also { if (query.isBlank() && it.items.isNotEmpty()) trendingGifs = now to it }
    }

    override suspend fun downloadRelayGif(pathOrUrl: String, again: Boolean): Result<ByteArray> =
        runCatching {
            val cacheTurn = stateStore.mediaCache.turn
            if (again) withContext(Dispatchers.IO) { stateStore.mediaCache.forget("gif:$pathOrUrl") }
            withContext(Dispatchers.IO) { stateStore.mediaCache.get("gif:$pathOrUrl") }
                ?: relayClient().downloadRelayGif(pathOrUrl).also { gif ->
                    withContext(Dispatchers.IO) { stateStore.mediaCache.put("gif:$pathOrUrl", gif, cacheTurn) }
                }
        }

    override suspend fun toggleFavoriteGif(gif: GifSearchItem): Result<Boolean> = serializedTx {
        runCatching {
            val current = bundle.appState.favoriteGifs
            val exists = current.any { it.id == gif.id || it.mediaUrl == gif.mediaUrl }
            val updated = if (exists) {
                current.filterNot { it.id == gif.id || it.mediaUrl == gif.mediaUrl }
            } else {
                (listOf(gif.copy(blur = "")) + current.filterNot { it.id == gif.id || it.mediaUrl == gif.mediaUrl }).take(64)
            }
            commitBundle(bundle.copy(appState = bundle.appState.copy(favoriteGifs = updated)))
            !exists
        }
    }

    // --- End-to-End Encrypted Live WebRTC + TURN Voice / Video Calls (1:1 Audio+Video; Group Audio-Only!) ---

    /** A call and a Space voice channel must never share the microphone. Goes on when the screen that started it is closed. */
    private suspend inline fun <T> aloneOnMicrophone(crossinline block: suspend () -> T): T {
        spaceVoiceController.silence()
        // Not while holding the data lock: joining a voice channel holds its own lock while waiting for that one.
        controllerScope.launch { spaceVoiceController.leave() }
        return controllerScope.async { urgentTx { block() } }.await()
    }

    override suspend fun startCall(conversationId: String, video: Boolean): Result<ActiveCallState> =
        aloneOnMicrophone {
            runCatching {
                val convo = bundle.appState.conversations.first { it.id == conversationId }
                val isGroup = convo.isGroup || conversationId in bundle.smallGroups
                if (isGroup && video) {
                    error("Group calls support audio only.")
                }
                val effectiveVideo = if (isGroup) false else video
                requireOpenGroup(conversationId)
                val groupMeta = if (isGroup) requireNotNull(bundle.smallGroups[conversationId]) { "Group not found." } else null
                // Before anybody is asked for this phone's address.
                if (groupMeta != null) needServerForCall(groupMeta)
                val dmMeta = if (!isGroup) {
                    val m = ensureAuthorizedForCall(conversationId)
                    require(m.enrollmentComplete) {
                        "Wait for this chat to finish setting up before starting a call."
                    }
                    m
                } else null

                val proxy = WayOut.now?.proxy
                val turnServers = turnServersFor(conversationId)
                val addressServers = addressServersFor(conversationId, turnServers)
                val callId = PlatformCrypto.randomBytes(16).toHexLower()
                fun hungUp() = synchronized(callSm) { callSm.state.callIdHex } != callId
                val callState = synchronized(callSm) {
                    checkSameProxy(proxy)
                    callSm.startOutgoingMultiTurn(
                        callIdHex = callId,
                        conversationId = conversationId,
                        peerName = convo.title,
                        video = effectiveVideo,
                        hideIpFromContacts = hidesAddressIn(conversationId),
                        turnServers = turnServers,
                        isGroupCall = isGroup,
                        groupParticipants = groupMeta?.memberDisplayNames?.values?.toList().orEmpty(),
                        addressServers = addressServers,
                    ).getOrThrow().also { _activeCall.value = it }
                }

                try {
                    if (groupMeta != null) {
                        groupCall.startCall(callId, groupMeta.memberAccountIds - bundle.appState.meAccountIdHex)
                        sendGroupCallEvent(conversationId, EventKind.GroupRing(callId, relayOnly = callState.iceMode == IceTransportMode.RELAY_ONLY))
                    } else if (dmMeta != null) {
                        val offerSdp = webRtcEngine.createOutgoingOfferSdp(
                            callIdHex = callId,
                            peerKey = dmMeta.peerAccountIdHex,
                            video = effectiveVideo,
                            isGroupCall = false,
                            iceMode = callState.iceMode,
                            turnServers = callState.turnServers,
                            addressServers = callState.addressServers,
                        )
                        check(!hungUp())
                        val offerEvent = HaydnEvent(
                            eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                            createdAtMs = PlatformCrypto.nowEpochMillis(),
                            kind = EventKind.CallOffer(
                                callIdHex = callId,
                                video = effectiveVideo,
                                relayOnly = callState.iceMode == IceTransportMode.RELAY_ONLY,
                                sdp = offerSdp,
                            ),
                        )
                        enqueueAndTransmitControlEvent(dmMeta, offerEvent)
                    }
                } catch (t: Throwable) {
                    val failed = synchronized(callSm) {
                        callSm.endOnly(callId, "offer_failed")?.also { _activeCall.value = callSm.resetToIdle() }
                    }
                    webRtcEngine.endSession(callId)
                    groupCall.endCall()
                    // Otherwise the user hung up meanwhile, which is no failure.
                    if (failed != null) throw t
                }
                callState
            }
        }

    /**
     * Nobody else is asked while a server for calls still answers, or while this phone hides its address. Ours may have
     * stopped a moment ago, when the app doesn't know it yet, so each call asks.
     */
    private suspend fun addressServersFor(conversationId: String, turnServers: List<TurnCredentials>): List<String> {
        val app = bundle.appState
        if (hidesAddressIn(conversationId) || app.relayConnected && turnServers.needTcp()) return emptyList()
        val public = if (testBuild) testLines("address-servers") else null
        val found = findAddressServer(relayClient().knownCallServers(), public ?: serverList?.addressServers.orEmpty().map { it.address }, app.meAccountIdHex)
        if (testBuild) android.util.Log.i("HaydnCalls", "finds its address: ${if (found == null) "nowhere" else if (public?.contains(found) == true) "public" else "own"}")
        return listOfNotNull(found)
    }

    override suspend fun sendLargeFile(
        conversationId: String, displayName: String, mimeType: String, sizeBytes: Long, caption: String, video: VideoLook?, read: suspend (ByteArray, Int, Int) -> Int,
    ): Result<Unit> = sendLargeFileNow(conversationId, displayName, mimeType, sizeBytes, caption, video, read)

    override suspend fun getLargeFile(eventIdHex: String): Result<Unit> = wantLargeFile(eventIdHex)

    override suspend fun readLargeFile(eventIdHex: String, write: (ByteArray) -> Unit): Result<Unit> = readLargeFileNow(eventIdHex, write)

    override suspend fun openLargeFile(eventIdHex: String): Result<PieceReader> = openLargeFileNow(eventIdHex)

    private suspend fun turnServersFor(conversationId: String): List<TurnCredentials> {
        val me = try {
            accountFor(AccountUse.CALLS, conversationId)
        } catch (e: IOException) {
            return emptyList()
        }
        return askForCallServers(me)
    }

    /**
     * Who tells this phone its address for a file. No account asks for it, so no server hears for which chat it is. Null if
     * this network lets no phone connect directly.
     */
    internal suspend fun addressServersForFiles(conversationId: String): List<String>? {
        if (hidesAddressIn(conversationId)) return null
        // Two emulators only reach each other at an address that the test's own server tells them.
        if (testBuild) testLines("address-servers")?.let { return it }
        val chat = bundle.conversationMeta[conversationId]
        val ofChat = bundle.mediaServers(conversationId) + chat?.me?.on.orEmpty() +
            listOfNotNull(chat?.originOperatorUrl, chat?.secondOperatorUrl)
        val ours = placesForAddress(
            own = bundle.appState.relayUrls.filterNot(::isDown), listed = serverList?.servers.orEmpty().map { it.address }.filterNot(::isDown),
            ofChat = ofChat, accountIdHex = bundle.appState.meAccountIdHex, choice = serverChoice, isDown = ::isDown,
        )
        val found = addressForFiles.find(ours, serverList?.addressServers.orEmpty().map { it.address }, bundle.appState.meAccountIdHex)
        if (testBuild) android.util.Log.i("HaydnDirect", "asked for its address: ${if (found == null) "no answer" else "answered"}")
        // Our servers answer, but nobody does over UDP. Two phones in one Wi-Fi may still find each other without any server.
        return if (found == null && bundle.appState.relayConnected) null else listOfNotNull(found)
    }

    override suspend fun answerIncomingCall(callIdHex: String, withVideo: Boolean): Result<ActiveCallState> =
        aloneOnMicrophone {
            // Only a call this tap took over is ended when something fails, not one a first tap already answered.
            var answering: ActiveCallState? = null
            runCatching {
                val cur = synchronized(callSm) { callSm.state }
                val convId = cur.conversationId
                val isGroup = cur.isGroupCall || convId in bundle.smallGroups
                requireOpenGroup(convId)
                val effectiveVideo = if (isGroup) false else withVideo
                val dmMeta = if (!isGroup) {
                    val m = ensureAuthorizedForCall(convId)
                    require(m.enrollmentComplete) {
                        "Wait for this chat to finish setting up before answering the call."
                    }
                    m
                } else null
                val proxy = WayOut.now?.proxy
                val turnServers = turnServersFor(convId)
                val addressServers = if (cur.iceMode == IceTransportMode.RELAY_ONLY) emptyList() else addressServersFor(convId, turnServers)
                val accepted = synchronized(callSm) {
                    checkSameProxy(proxy)
                    callSm.acceptIncomingMultiTurn(effectiveVideo, turnServers, callIdHex, addressServers).getOrThrow().also { _activeCall.value = it }
                }
                answering = accepted
                // From here on it can't become a missed call.
                if (bundle.ringing?.callIdHex == callIdHex) commitBundle(bundle.copy(ringing = null))

                if (isGroup) {
                    joinGroupCall(accepted)
                    return@runCatching accepted
                }
                val remoteSdp = accepted.remoteOfferSdp.orEmpty()
                check(remoteSdp.startsWith("v=")) { "The caller's phone sent no connection details." }
                val answerSdp = webRtcEngine.acceptIncomingOfferSdp(
                    callIdHex = accepted.callIdHex,
                    peerKey = dmMeta!!.peerAccountIdHex,
                    remoteOfferSdp = remoteSdp,
                    withVideo = effectiveVideo,
                    isGroupCall = false,
                    iceMode = accepted.iceMode,
                    turnServers = accepted.turnServers,
                    addressServers = accepted.addressServers,
                )

                val answerEvent = HaydnEvent(
                    eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                    createdAtMs = PlatformCrypto.nowEpochMillis(),
                    kind = EventKind.CallAnswer(
                        callIdHex = accepted.callIdHex,
                        video = effectiveVideo,
                        relayOnly = accepted.iceMode == IceTransportMode.RELAY_ONLY,
                        sdp = answerSdp,
                    ),
                )
                enqueueAndTransmitControlEvent(dmMeta, answerEvent)
                accepted
            }.recoverCatching {
                val call = answering ?: throw it
                // Hung up meanwhile, which is no failure.
                if (synchronized(callSm) { callSm.state.callIdHex } != callIdHex) return@recoverCatching call
                // Tells the caller too, or their phone would keep ringing.
                controllerScope.launch { endActiveCall("answer_failed", callIdHex) }
                throw it
            }
        }

    /** How many calls are over here while the other phone isn't told yet. The app has to keep running until it is. */
    val endingCalls: StateFlow<Int> get() = _endingCalls
    private val _endingCalls = MutableStateFlow(0)

    /** The call is over here at once. Returns when the other side was told, as far as that was possible. */
    override suspend fun endActiveCall(reason: String, callIdHex: String?) {
        val cur = synchronized(callSm) {
            val cur = callSm.state
            if (cur.phase == CallPhase.IDLE || (callIdHex != null && cur.callIdHex != callIdHex)) return
            _endingCalls.update { it + 1 }
            callOver = CallOver(cur.callIdHex, missed = cur.phase == CallPhase.INCOMING_RINGING && reason == CALL_NOT_ANSWERED)
            callSm.endCall(reason)
            _activeCall.value = callSm.resetToIdle()
            cur
        }
        // Not in the scope of whoever hung up, which may end with the call. Queued right away, so it goes out after the
        // offer or answer of this call and before the offer of the next one.
        val telling = controllerScope.launch {
            try {
                urgentTx { tellCallEnded(cur, reason) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The other phone finds out by itself when the connection is gone.
            } finally {
                _endingCalls.update { it - 1 }
            }
        }
        // Must not wait for a server either, and takes too long for the main thread.
        controllerScope.launch(Dispatchers.Default) { webRtcEngine.endSession(cur.callIdHex) }.join()
        telling.join()
    }

    private suspend fun tellCallEnded(cur: ActiveCallState, reason: String) {
        if (groupCall.isIn(cur.callIdHex)) groupCall.endCall()
        settleRinging()
        if (cur.callIdHex.isNotEmpty() && cur.conversationId.isNotEmpty()) {
            val endEvent = HaydnEvent(
                eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                createdAtMs = PlatformCrypto.nowEpochMillis(),
                kind = EventKind.CallEnd(callIdHex = cur.callIdHex, reason = reason),
            )
            if (cur.isGroupCall) {
                val group = bundle.smallGroups[cur.conversationId]
                runCatching {
                    if (group != null) sendCallToBoxes(group, endEvent, to = null, quiet = cur.callerAccountIdHex.isNotEmpty())
                }
            } else {
                // Audit R3-H02 / M-01: gate CallEnd on statement freshness & egress fence (never transmit stale ciphertext!)
                val told = runCatching {
                    val authedMeta = ensureAuthorizedForCall(cur.conversationId)
                    if (authedMeta.enrollmentComplete && !authedMeta.egressFenced) enqueueAndTransmitControlEvent(authedMeta, endEvent) else null
                }
                // A locked phone can't send messages, and the server for them may be down. This way the other one still hears that the call is over.
                val meta = bundle.conversationMeta[cur.conversationId]
                if (told.getOrNull() != BetaDeliveryStatus.SENT_TO_RELAY && meta != null && !isConversationFenced(cur.conversationId)) wakePeer(meta, endEvent.encode())
            }
        }
    }

    override fun toggleCallMute() = changeCall({ toggleMute() }) { setMuted(it.muted) }

    override fun toggleCallSpeaker() = changeCall({ toggleSpeaker() }) { setSpeaker(it.speakerOn) }

    override fun toggleCallVideo() = changeCall({ toggleVideo() }) {
        if (it.videoEnabled) cameraOnAtMs = android.os.SystemClock.elapsedRealtime()
        setVideoEnabled(it.videoEnabled)
    }

    override fun toggleCallCamera() {
        if (activeCall.value.videoEnabled) webRtcEngine.switchCamera()
    }

    /** In one step, or a call that ends meanwhile would come back on the screen, or leave its sound settings behind. */
    private inline fun changeCall(change: CallStateMachine.() -> ActiveCallState, apply: AndroidWebRtcEngine.(ActiveCallState) -> Unit) {
        synchronized(callSm) {
            val before = callSm.state
            val next = callSm.change()
            if (next === before) return
            webRtcEngine.apply(next)
            _activeCall.value = next
        }
    }

    // --- Trust, Recovery & Lifecycle ---

    override suspend fun readPendingRecoveryWords(): List<String> = serializedTx {
        // Audit R5-M11: suppress ordinary recovery-phrase reads immediately once wordsSaved is confirmed!
        if (bundle.appState.wordsSaved) return@serializedTx emptyList()
        val acctId = bundle.appState.meAccountIdHex
        if (acctId.isBlank()) emptyList()
        else stateStore.readPendingRecoveryWords(acctId).orEmpty()
    }

    override suspend fun confirmRecoveryWordsSaved(): Unit = serializedTx {
        // Audit C-03 / R4-H08 / R5-M11: commit wordsSaved=true + recoveryCleanupPending=true FIRST
        // (immediately suppressing reads), erase cache, VERIFY absence, and ONLY THEN report cleared!
        val acctId = bundle.appState.meAccountIdHex
        if (acctId.isBlank()) return@serializedTx
        val existingWords = stateStore.readPendingRecoveryWords(acctId)
        if (existingWords.isNullOrEmpty() && !bundle.recoveryCleanupPending) return@serializedTx
        commitBundle(
            bundle.copy(
                recoveryCleanupPending = true,
                appState = bundle.appState.copy(
                    wordsSaved = true,
                    showProgressiveRecoveryNudge = false,
                    lastSyncLabel = "Recovery words saved · Removing them from this phone…",
                ),
            ),
        )
        val erasedAndVerified = runCatching {
            stateStore.erasePendingRecoveryWords()
            !stateStore.hasPendingRecoveryWords(acctId)
        }.getOrDefault(false)
        if (erasedAndVerified) {
            commitBundle(
                bundle.copy(
                    recoveryCleanupPending = false,
                    appState = bundle.appState.copy(
                        lastSyncLabel = "Recovery words saved and removed from this phone",
                    ),
                ),
            )
        }
        Unit
    }

    internal val spaceNews = SpaceNewsState(::newSpaceNewsWait)

    override suspend fun muteChat(conversationId: String, muted: Boolean) = change { it.withMuted(conversationId, muted) }

    override suspend fun pinChat(conversationId: String, pinned: Boolean) =
        change { b -> b.withChat(conversationId) { it.copy(pinnedAtMs = if (pinned) PlatformCrypto.nowEpochMillis() else 0L) } }

    override suspend fun markUnread(conversationId: String) = change { b -> b.withChat(conversationId) { it.copy(markedUnread = true) } }

    override suspend fun blockContact(conversationId: String, blocked: Boolean) =
        change { if (blocked) it.withBlocked(conversationId) else it.withUnblocked(conversationId) }.onSuccess { if (!blocked) tellSoon() }

    override fun blockedPeople(): List<BlockedPerson> = bundle.blockedPeople()

    override suspend fun unblockPerson(accountIdHex: String) = change { it.withUnblockedAccount(accountIdHex) }.onSuccess { tellSoon() }

    /** If a server doesn't answer, a later sync tells it. */
    private fun tellSoon() {
        controllerScope.launch { serializedTx { runCatching { tellServersOfUnblocks() } } }
    }

    private suspend fun change(next: (PersistedBetaBundle) -> PersistedBetaBundle): Result<Unit> = serializedTx {
        runCatching {
            val changed = next(bundle)
            if (changed != bundle) commitBundle(changed)
        }
    }

    internal val typing = Typing()

    /** Messages there don't alert while the phone is locked. Read together with [wakeChannels]. */
    @Volatile
    var quietWakeChannels: Set<String> = emptySet()
        internal set

    override suspend fun setDisappearingTimer(conversationId: String, seconds: Int): Result<Unit> =
        serializedTx { setDisappearingTimerLocked(conversationId, seconds) }

    override suspend fun hideMessageLocally(conversationId: String, eventIdHex: String) =
        serializedTx {
            // Audit Codex R10-L12: retain ALL locally-hidden event IDs without truncating at 2,048!
            val curMeta = bundle.conversationMeta[conversationId]
            val nextMetaMap = if (curMeta != null) {
                val updatedHidden = if (eventIdHex in curMeta.hiddenEventIds) {
                    curMeta.hiddenEventIds
                } else {
                    curMeta.hiddenEventIds + eventIdHex
                }
                bundle.conversationMeta + (conversationId to curMeta.copy(hiddenEventIds = updatedHidden))
            } else {
                bundle.conversationMeta
            }
            val history = bundle.localHistory[conversationId]
            val inPages = history != null && bundle.appState.conversations
                .none { chat -> chat.id == conversationId && chat.messages.any { it.eventIdHex == eventIdHex } }
            val updated = bundle.appState.conversations.map { chat ->
                if (chat.id != conversationId) chat
                else chat.copy(
                    messages = chat.messages.map { m ->
                        // Audit L-02: hide target message AND clear any cached reply preview referencing it!
                        when {
                            m.eventIdHex == eventIdHex -> m.copy(hiddenLocally = true)
                            m.replyToEventIdHex == eventIdHex -> m.copy(replyPreviewText = null)
                            else -> m
                        }
                    },
                )
            }
            // Audit Codex R10-M10 / R12-M08: remove hidden event's exact key atomically, AND mutate in-memory
            // hydratedOlderMessages ONLY AFTER commitBundle succeeds!
            val nextUnnotified = bundle.unnotifiedIncomingKeys.filterNot { it == "msg|$conversationId|$eventIdHex" }
            // If it isn't in the backup after all, that costs one look at a chunk.
            val backupId = backupId(bundle.nameOf(conversationId), eventIdHex)
            val inBackup = bundle.mayBeInBackup(conversationId, eventIdHex)
            val hiddenAt = (hydratedOlderMessages[conversationId].orEmpty() + updated.firstOrNull { it.id == conversationId }?.messages.orEmpty())
                .firstOrNull { it.eventIdHex == eventIdHex }?.takeIf { inBackup }?.let { hiddenFrom(it.createdAtMs) }
            commitBundle(
                bundle.copy(
                    conversationMeta = nextMetaMap,
                    hiddenInBackup = if (hiddenAt == null) bundle.hiddenInBackup else bundle.hiddenInBackup + (backupId to hiddenAt),
                    unnotifiedIncomingKeys = nextUnnotified,
                    appState = bundle.appState.copy(conversations = updated),
                    localHistory = if (history == null || !inPages) bundle.localHistory
                    else bundle.localHistory + (conversationId to history.copy(hiddenEventIds = (history.hiddenEventIds + eventIdHex).distinct())),
                ),
            )
            hydratedOlderMessages[conversationId]?.let { older ->
                hydratedOlderMessages[conversationId] = older.map { m ->
                    when {
                        m.eventIdHex == eventIdHex -> m.copy(hiddenLocally = true)
                        m.replyToEventIdHex == eventIdHex -> m.copy(replyPreviewText = null)
                        else -> m
                    }
                }
                publishUiState(bundle)
            }
            Unit
        }

    /**
     * Audit Codex R9-M12 / Neon R10-M01 / Codex R10-M11:
     * Bounded older-history paging backed by canonical native Coppice SQLite (`messages` command).
     * Starts strictly before the earliest displayed native cursor, keeps hydrated older pages in
     * `hydratedOlderMessages` (merged into `_state.value` via `publishUiState()` WITHOUT truncating
     * back through the 500-message `stateStore.save()` compaction!), and honors durable `hiddenEventIds`.
     */
    override suspend fun loadOlderMessages(conversationId: String, pageLimit: Int): Result<Int> =
        serializedTx {
            runCatching {
                forgetOtherHistory(conversationId)
                val before = hydratedOlderMessages[conversationId].orEmpty().size
                if (loadHistoryPage(conversationId)) {
                    publishUiState(bundle)
                    return@runCatching (hydratedOlderMessages[conversationId].orEmpty().size - before).coerceAtLeast(1)
                }
                if (unloadedPages(conversationId).isNotEmpty()) throw IOException("Some older messages can’t be read right now.")
                0
            }
        }

    /**
     * Audit Codex R9-M12 / Neon R10-M01 / Codex R10-M11 / Codex R11-M10:
     * Resumable canonical local search across native Coppice SQLite history that explicitly reports
     * `truncated = true` + `nextResumeCursors` whenever any conversation scan stops before exhaustion,
     * so the UI NEVER falsely reports "No matches" on a partially scanned conversation!
     */
    override suspend fun searchLocalHistoryPaged(
        query: String,
        resumeCursors: Map<String, Long>,
        maxPagesPerConversation: Int,
    ): LocalSearchResult = withContext(Dispatchers.Default) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return@withContext LocalSearchResult(hits = emptyList(), truncated = false)
        val pageCap = maxPagesPerConversation.coerceIn(1, 256)
        val shown = state.value
        val nowMs = PlatformCrypto.nowEpochMillis()
        // First the loaded messages of every chat, then the older ones.
        val isNew = { chat: BetaConversation -> resumeCursors.isEmpty() || (resumeCursors[chat.id] ?: 0L) < 0L }
        val (visible, notYet) = shown.conversations.filter(isNew).searchVisible(query, ENOUGH_HITS, resumeCursors) { formatTime(it.createdAtMs) }
        val hits = visible.filterTo(mutableListOf()) { hit -> hit.expiresAtMs?.let { it > nowMs } ?: true }
        val seenKeys = hits.mapTo(HashSet()) { it.conversationId to it.messageId }
        val nextResume = notYet.toMutableMap()
        var incomplete = false
        for (chat in shown.conversations) {
            if (chat.isLocked || chat.id in nextResume || (resumeCursors.isNotEmpty() && chat.id !in resumeCursors)) continue
            fun addHits(messages: List<BetaMessage>) {
                for (m in messages) {
                    if (m.hiddenLocally || m.isExpired(nowMs)) continue
                    if (m.viewOnce) continue
                    val text = m.text ?: m.voiceCaption ?: m.fileName ?: continue
                    if (text.lowercase().contains(needle) && seenKeys.add(chat.id to m.eventIdHex)) {
                        hits += LocalSearchHit(
                            conversationId = chat.id,
                            conversationTitle = chat.title,
                            messageId = m.eventIdHex,
                            snippet = text.take(120),
                            timeLabel = formatTime(m.createdAtMs),
                            expiresAtMs = m.expiresAtMs,
                        )
                    }
                }
            }
            val goOnAt = readInSteps(
                start = (resumeCursors[chat.id] ?: 0L).coerceAtLeast(0L),
                maxSteps = pageCap,
                enough = { hits.size >= ENOUGH_HITS },
                step = { at, read ->
                    serializedTx {
                        if (bundle.appState.meAccountIdHex != shown.meAccountIdHex) null
                        else searchStep(chat, at, read)
                    }.also { if (it?.incomplete == true) incomplete = true }
                },
                found = ::addHits,
            )
            if (goOnAt != null) nextResume[chat.id] = goOnAt
        }
        LocalSearchResult(
            hits = hits,
            truncated = nextResume.isNotEmpty(),
            nextResumeCursors = nextResume,
            incomplete = incomplete,
        )
    }

    /**
     * The messages of [chat] after [at], the time up to which its pages were read. Pages come and go between two steps, so
     * their places in the list would not do. Null when nothing is left. Without [read] it only says whether there is more.
     */
    private fun searchStep(chat: BetaConversation, at: Long, read: Boolean): SearchStep? {
        if (bundle.appState.conversations.firstOrNull { it.id == chat.id }?.isLocked != false) return null
        val hidden = bundle.hiddenMessageIds(chat.id)
        val pages = bundle.localHistory[chat.id]?.pages.orEmpty().nextAfter(at)
        if (pages.isEmpty()) return null
        if (!read) return SearchStep(null, at)
        val messages = pages.flatMap { page ->
            readOrSkip(page.file, unreadHistoryPages) { stateStore.readHistoryPage(chat.id, it) } ?: return SearchStep(null, at)
        }
        return SearchStep(messages.filterNot { it.eventIdHex in hidden }, pages.first().newestAtMs, incomplete = pages.any { it.file in unreadHistoryPages })
    }

    /**
     * Audit Codex R11-M10: hydrate older canonical pages until [eventIdHex] is present in the displayed
     * thread messages so tapping a search result jumps directly to that message!
     */
    override suspend fun ensureMessageLoadedInThread(
        conversationId: String,
        eventIdHex: String,
    ): Result<Boolean> = runCatching {
        val read = mutableListOf<List<BetaMessage>>()
        val files = mutableSetOf<String>()
        var found = false
        // The messages only go into the thread together at the end, but nothing else has to wait for that.
        readInSteps(start = 0L, maxSteps = Int.MAX_VALUE, enough = { false }, step = { at, _ ->
            serializedTx {
                val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId } ?: return@serializedTx null
                if ((chat.messages + hydratedOlderMessages[conversationId].orEmpty()).any { it.eventIdHex == eventIdHex }) {
                    found = true
                    return@serializedTx null
                }
                val page = bundle.localHistory[conversationId]?.pages.orEmpty()
                    .loadNext(loadedHistoryPages + files) { stateStore.readHistoryPage(conversationId, it) } ?: return@serializedTx null
                files += page.file
                read += listOf(page.messages)
                if (page.messages.none { it.eventIdHex == eventIdHex }) return@serializedTx SearchStep(null, at + 1)
                forgetOtherHistory(conversationId)
                loadedHistoryPages += files
                // A page that was written again in the meantime was read twice, and the later one counts.
                hydratedOlderMessages[conversationId] = hydratedOlderMessages[conversationId].orEmpty().withOlder(read)
                publishUiState()
                found = true
                null
            }
        }, found = {})
        found
    }.onFailure { if (it is CancellationException) throw it }

    /**
     * Audit Codex R11-M06: cold-reload encrypted state after an [UncertainAdmissionException] and report
     * whether [eventIdHex] was durably admitted to the outbox or conversation projection!
     */
    override suspend fun reconcileUncertainSendEvent(
        conversationId: String,
        eventIdHex: String,
    ): Result<Boolean> = serializedTx {
        runCatching {
            reloadState()
            val inOutbox = bundle.outboxDrafts[conversationId].orEmpty().any { it.eventIdHex == eventIdHex }
            val inMsgs = bundle.appState.conversations
                .firstOrNull { it.id == conversationId }
                ?.messages?.any { it.eventIdHex == eventIdHex } == true
            inOutbox || inMsgs
        }
    }

    internal fun fetchCanonicalMessagesRange(
        meta: ConversationCryptoMeta,
        convo: BetaConversation,
        afterCursor: Long,
        limit: Int,
    ): Pair<List<BetaMessage>, Long> {
        val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
        val epKs = CoppiceKeyStore(appContext, epNs)
        val epCfg = existingEndpointConfig(meta, epNs)
        val noEgressTransport = makeEndpointTransport(meta, relayClient(), allowEgress = false, ownerSession = null)
        val hiddenSet = meta.hiddenEventIds.toSet()
        val page = withEndpoint(meta, epCfg, epKs, noEgressTransport) { ep ->
            decodeOk(
                ep.call(
                    JSONObject()
                        .put("op", "messages")
                        .put("after", afterCursor)
                        .put("limit", limit.coerceIn(1, 32))
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                ),
            )
        }
        val nextCursor = page.optLong("after", afterCursor)
        val arr = page.optJSONArray("messages") ?: return emptyList<BetaMessage>() to nextCursor
        val out = mutableListOf<BetaMessage>()
        val nowMs = PlatformCrypto.nowEpochMillis()
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            val senderMember = m.optString("sender", "")
            val fromMe = senderMember == meta.myMemberIdHex
            if (!fromMe && !convo.isGroup && (meta.peerMemberIdHex.isEmpty() || senderMember != meta.peerMemberIdHex)) {
                continue
            }
            val rawBytes = m.optString("bytes", "").takeIf { it.isNotEmpty() }?.hexToBytes() ?: continue
            val decoded = runCatching { HaydnEvent.decode(rawBytes) }.getOrNull() ?: continue
            // Its row can still be here after its time, because deleting it has to be tried again.
            val expiresAt = DisappearingMessages.localDeadline(decoded, nowMs, bundle.expiringRows[meta.groupIdHex]?.get(m.optString("id", "")))
            if (expiresAt != null && expiresAt <= nowMs) continue
            val safeTs = messageTime(decoded.createdAtMs, nowMs)
            val isHidden = decoded.eventIdHex in hiddenSet
            val senderLabel = if (fromMe) null else convo.title
            val coppiceId = m.optString("id", "").ifEmpty { null }
            val msgCursor = m.optLong("cursor", 0L).takeIf { it > 0L }
            val indexedReactions = emptyMap<String, String>().changedBy(bundle.reactionIndex[convo.id]?.get(decoded.eventIdHex))
            when (val k = decoded.kind) {
                is EventKind.Text -> out += BetaMessage(
                    eventIdHex = decoded.eventIdHex,
                    coppiceMessageIdHex = coppiceId,
                    coppiceCursor = msgCursor,
                    fromMe = fromMe,
                    senderName = senderLabel,
                    text = k.body,
                    replyToEventIdHex = k.replyToHex,
                    reactions = indexedReactions,
                    createdAtMs = safeTs,
                    timeLabel = formatTime(safeTs),
                    delivery = if (fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null,
                    hiddenLocally = isHidden,
                    expiresAtMs = expiresAt,
                )
                is EventKind.VoiceNote -> out += BetaMessage(
                    eventIdHex = decoded.eventIdHex,
                    coppiceMessageIdHex = coppiceId,
                    coppiceCursor = msgCursor,
                    fromMe = fromMe,
                    senderName = senderLabel,
                    reactions = indexedReactions,
                    voiceDurationMs = k.durationMs,
                    voiceCaption = k.caption,
                    file = k.file,
                    createdAtMs = safeTs,
                    timeLabel = formatTime(safeTs),
                    delivery = if (fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null,
                    hiddenLocally = isHidden,
                    expiresAtMs = expiresAt,
                )
                // Whether it was opened isn't known here, so it counts as that.
                is EventKind.ViewOnce -> out += BetaMessage(
                    eventIdHex = decoded.eventIdHex, coppiceMessageIdHex = coppiceId, coppiceCursor = msgCursor, fromMe = fromMe, senderName = senderLabel,
                    createdAtMs = safeTs, timeLabel = formatTime(safeTs), delivery = if (fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null,
                    hiddenLocally = isHidden, expiresAtMs = expiresAt, isDeleted = true, viewOnce = true,
                )
                is EventKind.FileCard -> out += BetaMessage(
                    eventIdHex = decoded.eventIdHex,
                    coppiceMessageIdHex = coppiceId,
                    coppiceCursor = msgCursor,
                    fromMe = fromMe,
                    senderName = senderLabel,
                    reactions = indexedReactions,
                    text = k.caption,
                    fileName = safeAttachmentName(k.displayName),
                    fileMimeType = k.mimeType,
                    fileSizeLabel = sizeLabel(k.sizeBytes),
                    video = k.video,
                    file = k.file,
                    createdAtMs = safeTs,
                    timeLabel = formatTime(safeTs),
                    delivery = if (fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null,
                    hiddenLocally = isHidden,
                    expiresAtMs = expiresAt,
                )
                else -> Unit
            }
        }
        return out to nextCursor
    }

    override suspend fun markContactVerified(conversationId: String) = serializedTx {
        val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId } ?: return@serializedTx
        val meta = bundle.conversationMeta[conversationId]
        // Audit R7-H09: restrict direct contact verification STRICTLY to enrolled 1:1 conversations with
        // valid 64-hex peer account ID (never groups or placeholders!). The chat info shows the code of these two accounts.
        if (chat.isGroup ||
            !chat.isLocalCoppiceBacked ||
            meta == null ||
            !meta.enrollmentComplete ||
            !Regex("^[0-9a-f]{64}$").matches(chat.peerAccountIdHex)
        ) {
            return@serializedTx
        }
        val expectedSafety = SafetyCode.compute(bundle.appState.meAccountIdHex, chat.peerAccountIdHex)
        val now = PlatformCrypto.nowEpochMillis()
        val today = formatDate(now)
        val fenced = isConversationFenced(conversationId)
        // Audit M-07 & R4-M18: durably bind verified contact root pair, but NEVER falsely clear KEY_CHANGED on a fenced chat!
        val record = VerifiedContactRecord(
            meAccountIdHex = bundle.appState.meAccountIdHex,
            peerAccountIdHex = chat.peerAccountIdHex,
            safetyCode = expectedSafety,
            device = meta.peerDeviceIdHex,
        )
        val updated = bundle.appState.conversations.map { c ->
            if (c.id != conversationId) c
            else c.copy(
                trustStatus = if (fenced) BetaTrustStatus.KEY_CHANGED else BetaTrustStatus.VERIFIED,
                safetyCode = expectedSafety,
                verifiedDateLabel = today,
                isNewPhoneSinceCheck = false,
            )
        }
        commitBundle(
            bundle.copy(
                verifiedContacts = bundle.verifiedContacts + (chat.peerAccountIdHex to record),
                appState = bundle.appState.copy(
                    conversations = updated,
                    lastSyncLabel = if (fenced) {
                        "Security code checked · Start a new chat to send messages"
                    } else {
                        bundle.appState.lastSyncLabel
                    },
                ),
            ),
        )
    }

    override suspend fun startReplacementChat(oldConversationId: String): Result<String> =
        serializedTx {
            runCatching {
                fun chat() = bundle.appState.conversations.firstOrNull { it.id == oldConversationId }
                checkNotNull(chat()) { "Conversation not found" }
                // Never makes a new chat by itself. The user shares a new invite for that.
                saveOrReload(
                    save = { commitBundle(bundle.withArchivedChat(oldConversationId)) },
                    reload = ::reloadState,
                    isSaved = { chat()?.isReadOnlyArchive == true },
                )
                oldConversationId
            }
        }

    /** What the syncs have read, whoever asked for them. By the clock that goes on while the phone sleeps. */
    @Volatile
    var readUpTo = ReadUpTo()
        internal set

    /** Whether the user declined the call that began then on this wake channel while the phone was locked. */
    @Volatile
    var turnedAway: (channel: String, createdAtMs: Long) -> Boolean = { _, _ -> false }

    override suspend fun syncNow(): Result<Unit> = syncNowInternal().also {
        if (state.value.accountDeletion != null) return@also
        runCatching { tellGroupMembers() }
        spreadInBackground()
        keepSpaceHubsInStep()
        takeSpaceTurn()
        takeChatTurns()
        sendAllWaitingPosts()
    }

    override suspend fun exportEncryptedKeyBackup(
        passphrase: CharArray,
        explicitWords: List<String>?,
    ): Result<String> = exportEncryptedKeyBackupInternal(passphrase, explicitWords)

    override suspend fun importEncryptedKeyBackup(
        rawBackupJson: String,
        passphrase: CharArray,
    ): Result<HaydnKeyBackup.DecryptedKeyBackup> = importEncryptedKeyBackupInternal(rawBackupJson, passphrase)

    override suspend fun syncRecoveryDirectoryNow(): Result<Unit> = serializedTx {
        runCatching {
            // Contacts that don't exist, to test multi-page contact list backup and restore.
            if (testBuild) {
                val extra = testLines("contacts-extra")?.firstOrNull()?.toIntOrNull()?.coerceIn(0, 500) ?: 0
                File(appContext.filesDir, "contacts-extra").delete()
                if (extra > 0) {
                    val existingIds = bundle.appState.conversations.mapTo(HashSet()) { it.id }
                    val fake = (1..extra).mapNotNull { i ->
                        val id = i.toString(16).padStart(64, '0')
                        if (id in existingIds) null else BetaConversation(
                            id = id,
                            coppiceGroupIdHex = id,
                            title = "Fake Contact ${i.toString().padStart(3, '0')}",
                            peerAccountIdHex = i.toString(16).padStart(64, 'f'),
                        )
                    }
                    if (fake.isNotEmpty()) commitBundle(bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations + fake)))
                }
            }
            // False if it couldn't even start, because the connection or the key is gone.
            check(syncRecoveryDirectoryLocked(force = true)) { "The contact list wasn’t sent" }
        }
    }

    override suspend fun setMessageBackupEnabled(enabled: Boolean): Result<Unit> = serializedTx {
        runCatching { setMessageBackupEnabledLocked(enabled) }
    }.onSuccess { if (!enabled) runCatching { syncMessageArchiveNow() } }

    override suspend fun backupMessageArchiveNow(): Result<MessageBackupResult> = runCatching { syncMessageArchiveNow() }

    override suspend fun stopRestoringMessages(): Result<Unit> = serializedTx {
        runCatching { commitBundle(bundle.withoutMissingChunks()) }
    }

    // --- Seed-Free Multi-Device & Browser Linking (AGENTS.md §2.6) ---

    override suspend fun startDeviceLinkSession(): Result<DeviceLinkSession> =
        startDeviceLinkSessionInternal()

    override suspend fun pollDeviceLinkSession(): Result<CompanionLinkRequest?> = serializedTx {
        runCatching { pollDeviceLinkSessionLocked() }
    }

    override suspend fun approveDeviceLinkRequest(recoveryWords: List<String>?): Result<LinkedDeviceInfo> =
        approveDeviceLinkRequestInternal(recoveryWords)

    override suspend fun cancelDeviceLinkSession() = cancelDeviceLinkSessionInternal()

    override suspend fun revokeLinkedDevice(
        deviceIdHex: String,
        recoveryWords: List<String>?,
    ): Result<Unit> = revokeLinkedDeviceInternal(deviceIdHex, recoveryWords)

    // --- Zero-SPOF Multi-Hub Spaces ---

    internal val spaceHubUpkeep = SpaceHubUpkeep()
    internal val unprovenDeletionPauses = RestorePauses()
    internal val leaversLooks = LeaversLooks()
    internal val spaceSessionTokens = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    internal val spaceVaultMutex = Mutex()

    private val voice = lazy {
        SpaceVoiceController(
            appContext = appContext,
            meAccountProvider = { spaceId -> state.value.spaces.firstOrNull { it.id == spaceId }?.me.orEmpty() },
            hideIpProvider = { state.value.callsHideIp },
            socks5Provider = { state.value.socks5ProxyAddress },
            turnCredsProvider = { spaceId ->
                try {
                    askForCallServers(serializedTx { accountForVoice(spaceId) })
                        .also { if (testBuild) android.util.Log.i("HaydnCalls", "servers for a voice channel: ${it.size}") }
                } catch (e: Exception) {
                    // The room goes on without them, so nothing else would show it.
                    if (testBuild) android.util.Log.i("HaydnCalls", "no servers for a voice channel: ${e.javaClass.simpleName} at ${e.stackTrace.take(6).joinToString { "${it.fileName}:${it.lineNumber}" }}")
                    throw e
                }
            },
            tokenProvider = { hubUrl, spaceId -> spaceClient(spaceId).obtainSessionToken(hubUrl) },
            sfuGrantProvider = { hubUrl, spaceId, channelId ->
                quietly { spaceClient(spaceId).fetchStageSfuGrant(listOf(hubUrl), spaceId, channelId).second }
            },
            onAuthRejected = { hubUrl, spaceId -> spaceClient(spaceId).evictSessionToken(hubUrl) },
            onVoiceSnapshot = { snap ->
                serializedTx { applySpaceVoiceSnapshotLocked(snap) }
            },
        ).also { voice ->
            controllerScope.launch {
                // A refresh can take a Space or a channel away, for example when its owner deleted it.
                state.map { it.spaces }.distinctUntilChanged { a, b -> a === b }.collect { spaces ->
                    val here = voice.activeVoice.value ?: return@collect
                    val space = spaces.firstOrNull { it.id == here.spaceId }
                    if (space == null || space.isOverOnMain || space.manifest.channels.none { it.channelId == here.channelId }) voice.leave()
                }
            }
        }
    }

    private val spaceVoiceController: SpaceVoiceController by voice

    override val activeSpaceVoice: StateFlow<ActiveSpaceVoiceState?>
        get() = spaceVoiceController.activeVoice

    override suspend fun setSpaceHubUrls(urls: List<String>): Result<Unit> = serializedTx {
        runCatching { setSpaceHubUrlsLocked(urls) }
    }

    override suspend fun whoCreatesSpaces(hub: String): SpaceCreators? = whoCreatesSpacesNow(hub)

    override suspend fun createSpace(name: String, description: String, myName: String?, code: String): Result<BetaSpace> =
        runCatching { createSpaceNow(name, description, myName, code) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun joinSpace(spaceId: String, inviteCode: String, hubUrl: String?, backupHubUrls: List<String>, myName: String?): Result<BetaSpace> =
        runCatching { joinSpaceNow(spaceId, inviteCode, hubUrl, backupHubUrls, myName) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun sendSpaceMessage(
        spaceId: String,
        channelId: String,
        body: String,
        replyToEventId: String?,
        mentions: List<SpaceMention>,
    ): Result<Unit> = runCatching {
        CrashTrail.step(CrashStep.POST)
        val vaultConvId = serializedTx {
            val app = bundle.appState
            val sp = app.spaces.firstOrNull { it.id == spaceId }
            val ch = sp?.manifest?.channels?.firstOrNull { it.channelId == channelId }
            if (ch?.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT || sp?.vaultConversationIdByChannel?.containsKey(channelId) == true) {
                val cid = sp!!.vaultConversationIdByChannel[channelId]
                    ?: error("Activate this private vault with approved contacts first.")
                require(app.conversations.any { it.id == cid && it.isLocalCoppiceBacked }) {
                    "Private vault encryption is not active on this device yet."
                }
                cid
            } else null
        }
        if (vaultConvId != null) {
            sendInVault(vaultConvId, body.trim(), replyToEventId).getOrThrow()
        } else {
            serializedTx { addPostLocked(spaceId, channelId, body, replyToEventId, mentions) }
            sendWaitingPosts(spaceId)
        }
    }

    override suspend fun setSpaceAlerts(spaceId: String, alerts: SpaceAlerts) = change { it.withSpaceAlerts(spaceId, alerts) }

    override suspend fun findSpaceMembers(spaceId: String, typed: String) =
        runCatching { findSpaceMembersNow(spaceId, typed) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun retrySpacePost(spaceId: String, eventId: String): Result<Unit> = runCatching {
        serializedTx { changePostLocked(spaceId, eventId) { it.copy(problem = null) } }
        sendWaitingPosts(spaceId)
    }

    override suspend fun discardSpacePost(spaceId: String, eventId: String): Result<Unit> = serializedTx {
        runCatching {
            val files = bundle.appState.spaces.firstOrNull { it.id == spaceId }?.waitingPosts?.firstOrNull { it.eventId == eventId }?.files.orEmpty()
            changeSpaceLocked(spaceId) { it.withoutPosts(setOf(eventId)) }
            files.forEach { file -> (0 until FilePieces.partsIn(file.size)).forEach { stateStore.postFiles.forget(partName(file.id, it)) } }
        }
    }

    override suspend fun loadOlderSpaceMessages(
        spaceId: String,
        channelId: String,
        beforeSeq: Long,
        limit: Int,
    ): Result<Int> =
        runCatching { loadOlderSpaceMessagesNow(spaceId, channelId, beforeSeq, limit) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun editSpaceMessage(
        spaceId: String,
        channelId: String,
        eventId: String,
        newBody: String,
        found: SpaceMessageInfo?,
    ): Result<SpaceMessageInfo> =
        runCatching { editSpaceMessageNow(spaceId, channelId, eventId, newBody, found) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun deleteSpaceMessage(
        spaceId: String,
        channelId: String,
        eventId: String,
    ): Result<SpaceMessageInfo> =
        runCatching { deleteSpaceMessageNow(spaceId, channelId, eventId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun toggleSpaceMessagePin(
        spaceId: String,
        channelId: String,
        eventId: String,
        pinned: Boolean,
    ): Result<SpaceMessageInfo> =
        runCatching { toggleSpaceMessagePinNow(spaceId, channelId, eventId, pinned) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun fetchSpacePinnedMessages(
        spaceId: String,
        channelId: String,
    ): Result<List<SpaceMessageInfo>> =
        runCatching { fetchSpacePinnedMessagesNow(spaceId, channelId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun toggleSpaceMessageReaction(
        spaceId: String,
        channelId: String,
        eventId: String,
        emoji: String,
        found: SpaceMessageInfo?,
    ): Result<SpaceMessageInfo> =
        runCatching { toggleSpaceMessageReactionNow(spaceId, channelId, eventId, emoji, found) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun createSpaceChannel(
        spaceId: String,
        channelId: String,
        name: String,
        topic: String,
        kind: SpaceChannelKind,
        privacyTier: SpaceChannelPrivacyTier,
        onlyRoles: List<String>,
    ): Result<SpaceManifestInfo> =
        runCatching { createSpaceChannelNow(spaceId, channelId, name, topic, kind, privacyTier, onlyRoles) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun updateSpace(spaceId: String, name: String?, description: String?, icon: ByteArray?, newMembersWaitHours: Int?): Result<SpaceManifestInfo> =
        runCatching { updateSpaceNow(spaceId, name, description, icon, newMembersWaitHours) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun spaceIcon(spaceId: String): ByteArray? = spaceIconNow(spaceId)

    override suspend fun sortSpaceChannels(spaceId: String, channels: List<PlacedChannel>): Result<SpaceManifestInfo> =
        runCatching { sortSpaceChannelsNow(spaceId, channels) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun updateSpaceChannel(
        spaceId: String,
        channelId: String,
        name: String?,
        topic: String?,
        slowModeSecs: Int?,
        minSendPerm: Long?,
        onlyRoles: List<String>?,
        keepFilesDays: Int?,
    ): Result<SpaceManifestInfo> =
        runCatching { updateSpaceChannelNow(spaceId, channelId, name, topic, slowModeSecs, minSendPerm, onlyRoles, keepFilesDays) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun deleteSpaceChannel(
        spaceId: String,
        channelId: String,
    ): Result<SpaceManifestInfo> =
        runCatching { deleteSpaceChannelNow(spaceId, channelId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun searchSpace(spaceId: String, channelId: String?, query: String): Result<SpaceSearchPage> =
        runCatching { searchSpaceNow(spaceId, channelId, query) }.onFailure { if (it is CancellationException) throw it }

    /** The user is in the Spaces, so none of them waits any more. */
    override suspend fun refreshSpacesAndDigests(open: String?): Result<Unit> {
        spaceNews.wait.open()
        return runCatching { refreshSpacesNow(open = open) }.onFailure { if (it is CancellationException) throw it }
    }

    /** One hub had news while the user was elsewhere in the app. */
    suspend fun refreshSpacesOn(hub: String): Result<Unit> =
        runCatching { refreshSpacesNow(onlyOn = hub) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun rotateSpaceInviteCode(spaceId: String): Result<SpaceManifestInfo> =
        runCatching { rotateSpaceInviteCodeNow(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun streamForegroundSpaceChannel(spaceId: String, channelId: String) {
        streamForegroundSpaceChannelLoop(spaceId, channelId)
    }

    override suspend fun spaceMembers(spaceId: String, cursor: Int): Result<SpaceMembersPage> = runCatching {
        val app = state.value
        val space = app.spaces.single { it.id == spaceId }
        val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(space.activeHubUrl) + space.hubs, emptyList())
        spaceClient(spaceId).members(hubs, spaceId, cursor).second
    }.onFailure { if (it is CancellationException) throw it }

    override suspend fun upsertSpaceRole(spaceId: String, role: SpaceRoleInfo): Result<SpaceManifestInfo> =
        runCatching { upsertSpaceRoleNow(spaceId, role) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun deleteSpaceRole(spaceId: String, roleId: String): Result<SpaceManifestInfo> =
        runCatching { deleteSpaceRoleNow(spaceId, roleId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun assignSpaceMemberRoles(
        spaceId: String,
        targetAccountIdHex: String,
        roleIds: List<String>,
    ): Result<SpaceManifestInfo> =
        runCatching { assignSpaceMemberRolesNow(spaceId, targetAccountIdHex, roleIds) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun spaceDesk(spaceId: String): Result<SpaceDesk> =
        runCatching { spaceDeskNow(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun setSpaceTimeout(spaceId: String, accountIdHex: String, seconds: Long): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs) -> setTimeout(hubs, spaceId, accountIdHex, seconds) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun reportSpaceMessage(spaceId: String, channelId: String, eventId: String, reason: String): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs) -> reportMessage(hubs, spaceId, channelId, eventId, reason.trim()) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun closeSpaceReport(spaceId: String, reportId: String): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs) -> closeReport(hubs, spaceId, reportId) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun createSpaceInvite(spaceId: String, hours: Int, uses: Int?): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs) -> createInvite(hubs, spaceId, hours, uses) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun replaceSpaceInvites(spaceId: String): Result<Unit> =
        runCatching { replaceSpaceInvitesNow(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun endSpaceInvite(spaceId: String, code: String): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs) -> endInvite(hubs, spaceId, code) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun kickSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        runCatching { kickSpaceMemberNow(spaceId, accountIdHex) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun banSpaceMember(spaceId: String, accountIdHex: String, deleteFiles: Boolean): Result<Unit> =
        runCatching { banSpaceMemberNow(spaceId, accountIdHex, deleteFiles) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun unbanSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        runCatching { unbanSpaceMemberNow(spaceId, accountIdHex) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun leaveSpace(spaceId: String): Result<Unit> = runCatching {
        if (spaceVoiceController.activeVoice.value?.spaceId == spaceId) {
            spaceVoiceController.leave()
        }
        leaveSpaceNow(spaceId)
    }.onFailure { if (it is CancellationException) throw it }

    override suspend fun forgetSpace(spaceId: String): Result<Unit> = notInterrupted {
        if (spaceVoiceController.activeVoice.value?.spaceId == spaceId) spaceVoiceController.leave()
        forgetSpaceNow(spaceId)
    }

    override suspend fun joinChosenSpace(): Result<Unit> = notInterrupted { joinChosenSpace(byHand = true) }

    override suspend fun retryWaitingSpace(spaceId: String): Result<Unit> = notInterrupted { openWaitingSpacesNow(spaceId) }

    override suspend fun openWaitingSpaces(): Result<Unit> = notInterrupted { openWaitingSpacesNow() }

    override suspend fun transferSpaceOwner(
        spaceId: String,
        newOwnerAccountIdHex: String,
    ): Result<SpaceManifestInfo> =
        runCatching { transferSpaceOwnerNow(spaceId, newOwnerAccountIdHex) }.onFailure { if (it is CancellationException) throw it }

    internal val _deletingAccount = MutableStateFlow(false)
    override val deletingAccount: StateFlow<Boolean> = _deletingAccount.asStateFlow()

    override suspend fun startOver(): Result<Unit> = notInterrupted { startOverNow() }

    override suspend fun deleteAccount(agreedSpaces: Set<String>?): Result<Unit> = notInterrupted { deleteAccountNow(agreedSpaces) }

    override suspend fun eraseThisPhone(): Result<Unit> = notInterrupted { eraseThisPhoneNow() }

    override suspend fun keepAccount() = keepAccountNow()

    override suspend fun deleteSpace(spaceId: String): Result<Unit> = notInterrupted {
        if (spaceVoiceController.activeVoice.value?.spaceId == spaceId) spaceVoiceController.leave()
        deleteSpaceNow(spaceId)
    }

    override suspend fun acknowledgeDeletedSpace(spaceId: String) = serializedTx {
        commitBundle(bundle.copy(appState = bundle.appState.updateDeletedSpace(spaceId) { it.copy(seen = true) }))
    }

    override suspend fun acknowledgeRequestNotSent() = serializedTx {
        commitBundle(bundle.copy(appState = bundle.appState.copy(requestNotSent = false)))
    }

    override suspend fun changeSpaceHubs(spaceId: String, hubs: List<String>, code: String): Result<Unit> = notInterrupted {
        changeSpaceHubsNow(spaceId, hubs, code)
    }

    override suspend fun useOfferedSpaceHubs(spaceId: String, hubs: List<String>): Result<Unit> = serializedTx {
        runCatching { useOfferedSpaceHubsLocked(spaceId, hubs) }
    }

    /** Goes on when the screen that started it is closed: half done would be worse. */
    private suspend fun notInterrupted(work: suspend () -> Unit): Result<Unit> =
        controllerScope.async { runCatching { work() } }.await()

    override suspend fun joinSpaceVoice(
        spaceId: String,
        channelId: String,
        channelName: String,
    ): Result<Unit> = runCatching {
        val hub = serializedTx {
            val app = bundle.appState
            val sp = app.spaces.firstOrNull { it.id == spaceId } ?: error("Space not found.")
            sp.activeHubUrl.ifBlank { app.spaceHubUrls.firstOrNull().orEmpty() }
                .takeIf { it.isNotBlank() } ?: error("No Space hub configured.")
        }
        spaceVoiceController.join(hub, spaceId, channelId, channelName)
    }.onFailure { if (it is CancellationException) throw it }

    override suspend fun leaveSpaceVoice() {
        spaceVoiceController.leave()
    }

    override fun toggleSpaceVoiceMute() {
        spaceVoiceController.toggleMute()
    }

    override fun toggleSpaceVoiceSpeaker() {
        spaceVoiceController.toggleSpeaker()
    }

    override suspend fun refreshSpaceVoice(spaceId: String): Result<SpaceVoiceSnapshot> =
        runCatching { refreshVoiceOf(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override fun raiseSpaceVoiceHand(raised: Boolean) {
        spaceVoiceController.raiseHand(raised)
    }

    override suspend fun setSpaceVoiceRole(
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        role: VoiceStageRole,
    ): Result<Unit> =
        runCatching { setSpaceVoiceRoleNow(spaceId, channelId, targetAccountIdHex, role) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun modMuteSpaceVoice(
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        muted: Boolean,
    ): Result<Unit> =
        runCatching { modMuteSpaceVoiceNow(spaceId, channelId, targetAccountIdHex, muted) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun refreshSpaceAnchor(spaceId: String): Result<SpaceAnchorStatusInfo> =
        runCatching { refreshSpaceAnchorNow(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun publishSpaceManifestAnchor(spaceId: String): Result<SpaceManifestAnchorInfo> =
        runCatching { publishSpaceManifestAnchorNow(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun activateSpacePrivateVault(
        spaceId: String,
        channelId: String,
        memberConversationIds: List<String>,
    ): Result<String> = runCatching {
        activateSpacePrivateVaultFlow(spaceId, channelId, memberConversationIds)
    }

    override suspend fun useOfferedVault(spaceId: String, channelId: String): Result<Unit> = serializedTx {
        runCatching {
            val spaces = bundle.appState.spaces.map { space ->
                val group = space.offeredVaultByChannel[channelId]
                if (space.id != spaceId || group == null) space
                else space.copy(vaultConversationIdByChannel = space.vaultConversationIdByChannel + (channelId to group))
            }
            commitBundle(bundle.copy(appState = bundle.appState.copy(spaces = spaces)))
        }
    }

    /** Opens the endpoint for reading the messages on [server]. */
    internal fun existingEndpointConfig(
        meta: ConversationCryptoMeta,
        epNs: String,
        server: String? = inboxServers(meta).firstOrNull(),
    ): ByteArray =
        JSONObject()
            .put("version", 1)
            .put("path", endpointPath(meta.groupIdHex, meta.endpointAttempt).absolutePath)
            .put("namespace", epNs)
            .put("server", if (server == null) meta.serverIdHex.ifEmpty { serverIdForOperator(null) } else serverIdForOperator(server))
            .put("owner_contact", meta.ownerContactHex)
            .put("mode", JSONObject().put("kind", "existing"))
            // [makeEndpointTransport] takes several requests in one call.
            .put("together", true)
            .toString()
            .toByteArray(Charsets.UTF_8)

    internal fun makeEndpointTransport(
        meta: ConversationCryptoMeta,
        relay: HttpRelayClient,
        allowEgress: Boolean,
        ownerSession: Pair<String, String>?,
        /** The server that the endpoint is for didn't give its list of messages. */
        onNoInbox: (refused: Boolean) -> Unit = {},
        /** Begins with the second server of the chat instead of the first. */
        otherFirst: Boolean = false,
        /** For a chat over Quilibrium: ask its servers now, instead of what came from the nodes. */
        atServer: () -> Boolean = { false },
    ): CoppiceByteTransport = CoppiceByteTransport { kind, route, req ->
        val one = { request: ByteArray -> exchangeOne(meta, relay, allowEgress, ownerSession, onNoInbox, otherFirst, atServer, kind and 1, route, request) }
        // What goes to the nodes is only written down here, which can't be done at the same time.
        if (kind == 2) exchangeTogether(req, atOnce = if (meta.isOnQuilibrium()) 1 else SERVER_REQUESTS_AT_ONCE, one) else one(req)
    }

    private fun exchangeOne(
        meta: ConversationCryptoMeta, relay: HttpRelayClient, allowEgress: Boolean, ownerSession: Pair<String, String>?,
        onNoInbox: (refused: Boolean) -> Unit, otherFirst: Boolean, atServer: () -> Boolean, kind: Int, route: ByteArray, req: ByteArray,
    ): ByteArray {
        // Audit H-04, R2-C02, R4-H01: fence delivery egress whenever live OR persisted quarantine is active!
        if (!allowEgress || meta.egressFenced || isConversationFenced(meta.groupIdHex)) {
            throw IOException("Transport egress fenced pending device revocation reconciliation")
        }
        var strictOp = meta.originOperatorUrl.ifEmpty { null }
        return if (kind == 0) {
            var second = meta.secondOperatorUrl.ifEmpty { null }
            // One that was taken off the list could take a message and keep it to itself.
            if (strictOp != null && second != null && isOffTheList(strictOp) && !isOffTheList(second)) strictOp = second.also { second = strictOp }
            val swapped = otherFirst && strictOp != null && second != null
            fun askServer(request: ByteArray) = relay.exchangeDeliveryBlocking(
                request, if (swapped) second else strictOp, if (swapped) strictOp else second,
                inboxOn = second?.takeIf { route.toHexLower() == serverIdForOperator(it) } ?: strictOp,
                onNoInbox = onNoInbox,
                onLostChat = { chatsLostByServer += meta.groupIdHex },
                onRefused = { refusedChats += meta.groupIdHex },
            )
            if (atServer() || !meta.usesQuilibriumFor(req)) {
                // What still comes from the nodes is only read with it too. It isn't sent there, see [syncQuilibrium].
                if (!atServer() && req.isRegistration() && meta.readsQuilibrium()) runCatching { quilibrium.exchange(meta.groupIdHex, req) { throw IOException() } }
                askServer(req)
            } else quilibrium.exchange(meta.groupIdHex, req, ::askServer)
        } else {
            // Audit M-05: NEVER reenter CoppiceAccount inside a CoppiceEndpoint transport callback!
            val (tok, base) = ownerSession
                ?: throw IOException("Owner RPC session unavailable. Refusing FFI reentry.")
            relay.forwardOwnerRpcBlocking(meta.groupIdHex, req, tok, strictOp ?: base)
        }
    }

    /** Its store can only be open once. Whoever needs the account meanwhile waits, instead of making [block] fail. */
    internal fun <T> withAccountClosed(ns: String, block: () -> T): T = synchronized(accountLock) {
        closeOpenAccount(ns)
        block()
    }

    /** With the account that is only for one chat, or without [me] with the user's own. */
    internal fun <T> withAccount(me: ChatAccount? = null, block: (CoppiceAccount) -> T): T = synchronized(accountLock) {
        val ns = me?.namespace ?: currentAccountNamespace()
        val acctId = me?.accountIdHex ?: bundle.appState.meAccountIdHex
        val cfg = JSONObject()
            .put("version", 1)
            .put("path", accountLeasePath(ns).absolutePath)
            .put("namespace", ns)
            .put("application", HaydnConstants.IDENTITY_NAMESPACE)
            .put("deployment", deploymentHex)
            .put("mode", JSONObject().put("kind", "existing").put("account", acctId))
            .toString()
            .toByteArray(Charsets.UTF_8)
        // After an unexpected error in the SDK or its storage, the next one opens it again.
        sdkRoom.useKept(
            "account", ns, acctId, MOST_OPEN_ACCOUNTS, make = { CoppiceAccount.open(cfg, accountKeyStore(ns)) },
            isBroken = { it is CoppiceFailure || it is IllegalStateException }, block = block,
        )
    }

    /** With [atMs], for a request at that time. Servers take it from five minutes before that until five minutes after. */
    internal fun signHttpRequestProofJson(method: String, target: String, body: ByteArray, me: ChatAccount? = null, atMs: Long? = null): JSONObject {
        if (testBuild && atMs == null) requestKinds.signed(method, target, me)
        if (me == null && isOnlyForChatAccounts(target)) throw IOException("The account of this chat is gone")
        val stmtJson = requireNotNull(me?.statementJson ?: bundle.myLatestStatementJson) { "Missing signed account statement" }
        val metadata = JSONObject()
            .put("statement", JSONObject(stmtJson))
            .put("method", method)
            .put("target", target)
            .put("timestamp", (atMs ?: PlatformCrypto.nowEpochMillis()) / 1000L)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return withAccount(me) { acct ->
            decodeOk(acct.request(metadata, body)).getJSONObject("proof")
        }
    }

    internal fun signHttpRequestProof(method: String, target: String, body: ByteArray, me: ChatAccount? = null, atMs: Long? = null): String {
        val proofJson = signHttpRequestProofJson(method, target, body, me, atMs).toString()
        return Base64.encodeToString(proofJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    /**
     * The user's own account signs something now that goes to [servers] at [atMs]. Only for what does no harm if it comes then, whatever
     * happened in between. It is never saved, and each server takes it once, within five minutes around that time.
     */
    internal fun signForLater(method: String, routeTarget: String, servers: List<String>, atMs: Long, body: ByteArray = ByteArray(0)): OperatorProofSigner {
        val proofs = servers.map { relayClient().originAuthority(it) }.associateWith { signHttpRequestProof(method, originScopedTarget(it, routeTarget), body, atMs = atMs) }
        return { server ->
            if (testBuild) requestKinds.signed(method, originScopedTarget(server, routeTarget), null, ahead = true)
            proofs[server] ?: throw IOException("Nothing is signed for this server")
        }
    }

    internal fun <T> withEndpoint(
        meta: ConversationCryptoMeta,
        epCfg: ByteArray,
        epKs: CoppiceKeyStore,
        transport: CoppiceByteTransport,
        block: (CoppiceEndpoint) -> T,
    ): T {
        val key = CachedEndpointKey(
            groupIdHex = meta.groupIdHex,
            endpointAttempt = meta.endpointAttempt,
            isOwner = meta.isOwner,
            myMemberIdHex = meta.myMemberIdHex,
            peerMemberIdHex = meta.peerMemberIdHex,
            config = epCfg.toString(Charsets.UTF_8),
        )
        val canReuse = meta.enrollmentComplete && !isConversationFenced(meta.groupIdHex)
        if (!canReuse) {
            if (cachedEndpointKey?.groupIdHex == meta.groupIdHex) closeCachedEndpoint()
            return openEndpointTransient(meta, epCfg, epKs, transport, block)
        }
        if (cachedEndpoint == null || cachedEndpointKey != key || cachedEndpointTransport == null) {
            closeCachedEndpoint()
            val delegating = DelegatingEndpointTransport()
            delegating.delegate = transport
            try {
                if (meta.isOwner) {
                    val ownerNsFile = File(CoppiceStorage.directory(appContext, "haydn.owner.${meta.groupIdHex}"), "owner.ns")
                    if (ownerNsFile.exists()) {
                        val ownerNs = ownerNsFile.readText().trim()
                        val ownerFile = File(CoppiceStorage.directory(appContext, ownerNs), "owner.sqlite")
                        val ownerKs = keyStoreFor(ownerNs)
                        val ownerCfg = JSONObject()
                            .put("version", 1)
                            .put("path", ownerFile.absolutePath)
                            .put("namespace", ownerNs)
                            .put("approval_mode", "journal")
                            .put("mode", JSONObject().put("kind", "existing"))
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                        val allowed = setOfNotNull(meta.myMemberIdHex.ifEmpty { null }, meta.peerMemberIdHex.ifEmpty { null })
                        val policy = strictOwnerPolicy(
                            expectedGroup = meta.groupIdHex,
                            allowedMembers = allowed,
                            expectedPublisherOrAuthor = meta.myMemberIdHex.ifEmpty { null },
                            allowedInventoryPublishers = allowed,
                            expectedInventoryProducer = meta.myMemberIdHex.ifEmpty { null },
                        )
                        val owner = sdkRoom.open("owner") { CoppiceOwner.open(ownerCfg, ownerKs, policy) }
                        val ep = try {
                            sdkRoom.open("chat") { owner.openEndpoint(epCfg, epKs, delegating) }
                        } catch (t: Throwable) {
                            sdkRoom.close(owner)
                            throw t
                        }
                        cachedEndpointOwner = owner
                        cachedEndpoint = ep
                    } else {
                        cachedEndpoint = sdkRoom.open("chat") { CoppiceEndpoint.open(epCfg, epKs, delegating) }
                    }
                } else {
                    cachedEndpoint = sdkRoom.open("chat") { CoppiceEndpoint.open(epCfg, epKs, delegating) }
                }
                cachedEndpointKey = key
                cachedEndpointTransport = delegating
            } catch (t: Throwable) {
                closeCachedEndpoint()
                throw t
            }
        }
        val activeEp = cachedEndpoint!!
        val activeTransport = cachedEndpointTransport!!
        activeTransport.delegate = transport
        return try {
            block(activeEp)
        } catch (t: Throwable) {
            // Never reuse a native handle after any error or conflict
            closeCachedEndpoint()
            throw t
        } finally {
            activeTransport.delegate = null
        }
    }

    internal fun <T> openEndpointTransient(
        meta: ConversationCryptoMeta,
        epCfg: ByteArray,
        epKs: CoppiceKeyStore,
        transport: CoppiceByteTransport,
        block: (CoppiceEndpoint) -> T,
    ): T {
        if (meta.isOwner) {
            val ownerNsFile = File(CoppiceStorage.directory(appContext, "haydn.owner.${meta.groupIdHex}"), "owner.ns")
            if (ownerNsFile.exists()) {
                val ownerNs = ownerNsFile.readText().trim()
                val ownerFile = File(CoppiceStorage.directory(appContext, ownerNs), "owner.sqlite")
                val ownerKs = keyStoreFor(ownerNs)
                val ownerCfg = JSONObject()
                    .put("version", 1)
                    .put("path", ownerFile.absolutePath)
                    .put("namespace", ownerNs)
                    .put("approval_mode", "journal")
                    .put("mode", JSONObject().put("kind", "existing"))
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                val allowed = setOfNotNull(meta.myMemberIdHex.ifEmpty { null }, meta.peerMemberIdHex.ifEmpty { null })
                val policy = strictOwnerPolicy(
                    expectedGroup = meta.groupIdHex,
                    allowedMembers = allowed,
                    expectedPublisherOrAuthor = meta.myMemberIdHex.ifEmpty { null },
                    allowedInventoryPublishers = allowed,
                    expectedInventoryProducer = meta.myMemberIdHex.ifEmpty { null },
                )
                return sdkRoom.use("owner", make = { CoppiceOwner.open(ownerCfg, ownerKs, policy) }) { owner ->
                    sdkRoom.use("chat", make = { owner.openEndpoint(epCfg, epKs, transport) }, block = block)
                }
            }
        }
        return sdkRoom.use("chat", make = { CoppiceEndpoint.open(epCfg, epKs, transport) }, block = block)
    }

    internal fun directAudienceJson(accountA: String, accountB: String): JSONObject =
        JSONObject()
            .put("kind", "direct")
            .put("application", HaydnConstants.IDENTITY_NAMESPACE)
            .put("deployment", deploymentHex)
            .put("accounts", JSONArray().put(accountA).put(accountB))

    internal fun decodeOk(bytes: ByteArray): JSONObject {
        val text = try {
            bytes.toString(Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
        val root = JSONObject(text)
        if (root.has("error")) throw CoppiceCommandError(root.getString("error"))
        return root.getJSONObject("ok")
    }
}

/** A few chats at once, because opening one for every signature would take long. They make room for anything else, see [SdkRoom]. */
private const val MOST_OPEN_ACCOUNTS = 3

internal const val MOST_LEVELS = 32

/** Goes through it level by level, because calling itself could fill the stack too. */
internal fun isDeeperThan(most: Int, root: Any, inside: (Any) -> List<Any>): Boolean {
    var level = listOf(root)
    repeat(most) { level = level.flatMap(inside); if (level.isEmpty()) return false }
    return true
}

private fun insideOf(json: Any): List<Any> = when (json) {
    is JSONObject -> json.keys().asSequence().map(json::get).toList()
    is JSONArray -> (0 until json.length()).map(json::get)
    else -> emptyList()
}.filter { it is JSONObject || it is JSONArray }

private val clockTime = LocalFormat("HH:mm")

/** The time of day at [ms], where the phone is now. */
fun clockTimeOf(ms: Long): String = clockTime.format(ms)

/** One formatter for many messages, for the language and time zone the phone has now. */
internal class LocalFormat(private val pattern: String) {
    private var locale: Locale? = null
    private var format = SimpleDateFormat()

    @Synchronized
    fun format(ms: Long): String {
        val current = Locale.getDefault()
        if (locale != current) {
            locale = current
            format = SimpleDateFormat(pattern, current)
        }
        format.timeZone = TimeZone.getDefault()
        return format.format(Date(ms))
    }
}
