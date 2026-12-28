package chat.haydn.shared

import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import org.coppice.client.CoppiceBootstrap
import org.coppice.client.CoppiceByteTransport
import org.coppice.client.CoppiceEndpoint
import org.coppice.client.CoppiceFailure
import org.coppice.client.CoppiceIdentity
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
/** Later than any message, see [AndroidHaydnBetaController.searchLocalHistoryPaged]. */
private const val SDK_PART = 1L shl 62
private const val ENOUGH_HITS = 200
private const val TRENDING_GIFS_LIFE_MS = 10L * 60 * 1000
internal const val INVITE_LIFE_MS = 24L * 60 * 60 * 1000

/** As long as Coppice keeps the slot anyway, so a member who is away for days needs only one. */
internal const val GROUP_INVITE_LIFE_MS = 6L * INVITE_LIFE_MS
internal const val MAX_FILE_BYTES = 7 * 1024 * 1024
internal const val ANDROID_MAX_OUTBOX_BYTES = 4 * 1024 * 1024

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
    internal val p0Engine = AndroidCoppiceEngine(appContext)
    internal val callSm = CallStateMachine()
    internal val groupCall = GroupCallPeers()
    internal val directFiles = DirectFiles(appContext)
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
                                sendGroupInnerEvent(
                                    groupIdHex = cur.conversationId,
                                    innerEvent = iceEvent,
                                    action = "call",
                                    targetMemberAccountIds = listOf(peerKey),
                                )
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
    internal val controllerScope = CoroutineScope(SupervisorJob() + singleWriter)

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

    internal var bundle: PersistedBetaBundle = PersistedBetaBundle()
    internal var usernamesLeftBehindAskedAtMs = 0L
    /** Only touched while holding [callSm]. */
    internal var callOver: CallOver? = null
    /** One question at a time. */
    internal val askingIfHungUp = Mutex()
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
            txMutex.withLock {
                val next = bundle.appState.withServersFrom(list)
                // Written with the next change. Until then it follows from the list each time.
                if (next != bundle.appState) {
                    bundle = bundle.copy(appState = next)
                    _state.update { it.withServersFrom(list) }
                }
            }
        }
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

    internal val serverKeyring = ServerKeyring({ serverList }) { bundle.serverIdentities }
    /** Which version of the user's own account record each chat server has, since the app started. */
    internal val sharedAccountRecords = java.util.concurrent.ConcurrentHashMap<String, String>()
    internal val chatServerRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** By chat, when to try adding its second server again. */
    internal val secondServerRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** By chat, servers that didn't want to be its second one in this round. */
    internal val refusedSecondServers = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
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
    internal var cachedRelaySocks5: String = ""
    internal var cachedRelayOhttp: String = ""
    internal var cachedRelayClient: HttpRelayClient? = null

    /**
     * Single serialized open CoppiceAccount handle owned strictly inside `serializedTx`
     * (AGENTS.md §2.2: one SDK writer per protected store). Eliminates repeated SQLite +
     * AndroidKeyStore unwrap + native open/close overhead on every proof signing & inbox call.
     */
    internal var cachedAccountNs: String? = null
    internal var cachedAccountIdHex: String? = null
    internal var cachedAccount: CoppiceAccount? = null
    internal val cachedKeyStores = mutableMapOf<String, CoppiceKeyStore>()
    internal var lastFullHousekeepingAtMs: Long = 0L
    /** A server made this network wait with new accounts. */
    internal var newAccountAgainAtMs: Long = 0L
    internal val changeMemory = ChangeMemory()
    internal val holdTimes = HoldTimes()
    internal val quilibrium = QuilibriumDelivery(File(appContext.noBackupFilesDir, "haydn-quilibrium"), { bundle.appState.socks5ProxyAddress }) {
        bundle.chatsStartingOnNodes().mapValues { it.value.secret } +
            bundle.conversationMeta.mapNotNull { (group, meta) -> meta.quilibrium.route?.let { group to it.secret } }
    }.also { NetworkWatch.endOthers = it::networkChanged }
    internal val quilibriumMemory = QuilibriumMemory()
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
            runCatching { ep.close() }
        }
        if (owner != null) {
            runCatching { owner.close() }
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

    internal fun closeCachedAccount(): Unit = synchronized(accountLock) {
        val acct = cachedAccount
        cachedAccount = null
        cachedAccountNs = null
        cachedAccountIdHex = null
        if (acct != null) {
            runCatching { acct.close() }
        }
    }

    internal fun isAndroidEmulator(): Boolean {
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val product = Build.PRODUCT.lowercase()
        val hw = Build.HARDWARE.lowercase()
        return fp.startsWith("generic") ||
            fp.startsWith("unknown") ||
            fp.contains("emulator") ||
            model.contains("emulator") ||
            model.contains("android sdk built for") ||
            product.contains("sdk_gphone") ||
            product.contains("emulator") ||
            hw.contains("goldfish") ||
            hw.contains("ranchu")
    }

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
    internal val hydratedEarliestCursor = mutableMapOf<String, Long>()
    /** Files of [LocalHistory] that are in [hydratedOlderMessages]. */
    internal val loadedHistoryPages = mutableSetOf<String>()
    /** Files that couldn't be read once, and chats whose rows in the SDK couldn't, see [sdkStep]. */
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
        hydratedEarliestCursor.clear()
        loadedHistoryPages.clear()
        shownChats.clear()
    }

    /** Only the open chat and this one, which can be a vault in a Space, keep their older messages in memory. */
    private fun forgetOtherHistory(conversationId: String) = forgetOtherChats(
        setOfNotNull(bundle.appState.activeConversationId, conversationId),
        bundle.localHistory, hydratedOlderMessages, hydratedEarliestCursor, loadedHistoryPages,
    )

    /** Audit Codex R11-L07: pure snapshot check computed atomically inside `buildUiStateFromBundle` under `serializedTx`. */
    internal fun hasOlderMessagesLocked(
        conversationId: String,
        b: PersistedBetaBundle,
        convo: BetaConversation,
    ): Boolean {
        if (unloadedPages(conversationId, b).isNotEmpty()) return true
        val meta = b.conversationMeta[conversationId] ?: return false
        if (!meta.enrollmentComplete || meta.messageCursor <= 0L) return false
        return earliestDisplayedCursorFor(conversationId, meta, convo) > 0L
    }

    /** Backwards-compatible accessor reading immutable published StateFlow (never mutable controller maps!). */
    fun hasOlderMessages(conversationId: String): Boolean =
        _state.value.conversations.firstOrNull { it.id == conversationId }?.hasOlderMessages == true

    internal fun earliestDisplayedCursorFor(
        conversationId: String,
        meta: ConversationCryptoMeta,
        convo: BetaConversation,
    ): Long {
        hydratedEarliestCursor[conversationId]?.let { return it }
        bundle.localHistory[conversationId]?.let { return it.sdkUpTo }
        // An earlier version may have left messages from any point only in the SDK.
        if (convo.messages.size >= KEPT_IN_STATE) return meta.messageCursor
        val hiddenSet = meta.hiddenEventIds.toSet()
        val displayed = (hydratedOlderMessages[conversationId].orEmpty() + convo.messages)
            .filterNot { it.eventIdHex in hiddenSet }
        val minCursor = displayed.mapNotNull { it.coppiceCursor }.minOrNull()
        if (minCursor != null) return (minCursor - 1L).coerceAtLeast(0L)
        // Legacy fallback when projected messages don't yet have per-message cursors recorded
        return (meta.messageCursor - convo.messages.size.toLong()).coerceAtLeast(0L)
    }

    internal fun applyReactionOverlay(
        msg: BetaMessage,
        chatReactionIndex: Map<String, Map<String, String>>?,
    ): BetaMessage {
        val reactions = msg.reactions.changedBy(chatReactionIndex?.get(msg.eventIdHex))
        return if (msg.reactions == reactions) msg else msg.copy(reactions = reactions)
    }

    internal fun buildUiStateFromBundle(b: PersistedBetaBundle): HaydnAppState {
        val mergedConvos = shownChats.of(
            b.appState.conversations.filterNot { it.groupOnly },
            PlatformCrypto.nowEpochMillis(),
            from = { chat ->
                val id = chat.id
                listOf(
                    chat, b.reactionIndex[id], hydratedOlderMessages[id], hydratedEarliestCursor[id], b.conversationMeta[id],
                    b.localHistory[id], b.smallGroups[id], unloadedPages(id, b),
                )
            },
        ) { chat ->
            val chatReactions = b.reactionIndex[chat.id]
            val older = hydratedOlderMessages[chat.id]
            val hasOlder = hasOlderMessagesLocked(chat.id, b, chat)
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
            chat.copy(
                messages = baseMsgs.withQuotes(b.hiddenMessageIds(chat.id)).withMissingNames(b.smallGroups[chat.id]),
                hasOlderMessages = hasOlder,
                olderUpToMs = unloadedPages(chat.id, b).maxOfOrNull { it.newestAtMs },
            )
        }
        return b.appState.copy(
            conversations = mergedConvos.map { if (it.isGroup) it.copy(offeredServer = b.serverOfMember(it.id)) else it },
            oldBackupsToDelete = if (b.appState.messageBackupEnabled) 0 else b.backupCopies.size,
            waitingSpaces = b.pendingSpaceRestores,
            connectingMembers = b.groupIntroductions.values.any { !it.waitsForYes } ||
                b.appState.conversations.any { it.groupOnly && !it.isReadOnlyArchive && !it.isLocalCoppiceBacked },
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
        return try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: org.json.JSONException) {
            throw MalformedMailboxFrameException("Malformed JSON in enrollment mailbox frame", e)
        }
    }

    override fun setForegroundThread(conversationId: String?) {
        foregroundThreadConversationId = conversationId
        if (conversationId == null) return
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
        val socks = app.socks5ProxyAddress
        val ohttp = app.ohttpGatewayUrl
        val chatServers = bundle.chatServers()
        val existing = cachedRelayClient
        if (existing != null && cachedRelayUrls == urls && cachedChatServers == chatServers && cachedRelaySocks5 == socks && cachedRelayOhttp == ohttp) {
            return existing
        }
        val created = relayClientFor(urls)
        cachedRelayUrls = urls
        cachedChatServers = chatServers
        cachedRelaySocks5 = socks
        cachedRelayOhttp = ohttp
        cachedRelayClient = created
        return created
    }

    /** A client for [urls] with the same proxy and gateway as every other request, routed through each other or [through]. */
    internal fun relayClientFor(urls: List<String>, through: List<String> = urls, givesWay: Boolean = false, gateway: String = bundle.appState.ohttpGatewayUrl) = HttpRelayClient(
        operatorUrls = urls,
        socks5ProxyAddress = bundle.appState.socks5ProxyAddress,
        ohttpGatewayUrl = gateway,
        routingUrls = through,
        otherChatServers = bundle.chatServers(),
        keyring = serverKeyring,
        outages = serverOutages,
        ticketServers = ticketServers,
        givesWay = if (givesWay) ({ waitingTurns.get() > 0 }) else givingWay::mustStop,
        // Only for servers on the signed list. Nobody else learns that somebody uses a server of their own.
        spareForwarders = { target -> serverList?.takeIf { it.identityOf(target) != null }?.let { list -> spareServers + list.servers.map { it.address } }.orEmpty() },
    )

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

    internal fun proofSigner(
        method: String,
        routeTarget: String,
        body: ByteArray = ByteArray(0),
    ): OperatorProofSigner = { originAuthority ->
        signHttpRequestProof(method, originScopedTarget(originAuthority, routeTarget), body)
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

    internal fun primaryServerIdHex(): String = serverIdForOperator(null)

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
            groupOwnerById = target.smallGroups.mapValues { it.value.ownerAccountIdHex },
            vaultByGroup = target.smallGroups.mapValues { it.value.vault }.filterValues { it.isNotEmpty() },
        )
        return if (updatedSpaces != app.spaces) {
            target.copy(appState = app.copy(spaces = updatedSpaces))
        } else target
    }

    internal val lateSaves = LateSaves()
    internal val holdUps = HoldUps()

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
        val following = next.copy(appState = next.appState.followingSpaceOwners(bundle.appState).withSpaceMessagesInRoom(bundle.appState))
            .rememberingSpaceHubs()
        var normalized = reconcileVaultBindings(following.copy(serverIdentities = next.identitiesInUse(serverKeyring.learned)))
        val reactions = normalized.reactionIndex
        val persisted = try {
            normalized = normalized.withReactionsInPages(stateStore::readHistoryPage, stateStore::writeHistoryPage, reactionsWaiting) { old, new ->
                if (old in loadedHistoryPages) loadedHistoryPages += new
            }
            stateStore.save(normalized)
        } catch (e: Throwable) {
            failedSaves++
            throw e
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
        if (hydratedOlderMessages.isNotEmpty() || hydratedEarliestCursor.isNotEmpty() || open != null) {
            val persistedById = persisted.appState.conversations.associateBy { it.id }
            for (preChat in next.appState.conversations) {
                val cid = preChat.id
                if (cid != open && !hydratedOlderMessages.containsKey(cid) && !hydratedEarliestCursor.containsKey(cid)) continue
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

    /** What a test put into the app's folder. Only for test builds. */
    internal fun testLines(name: String): List<String>? =
        runCatching { File(appContext.filesDir, name).readLines().map { it.trim() }.filter { it.isNotEmpty() } }.getOrNull()

    internal fun isDebuggableBuild(): Boolean = testBuild

    /**
     * Audit R8-M13 / Codex R9-M14: canonicalize & validate operator URLs against the active Android build's
     * network security policy (`https://` always; loopback/emulator `http://10.0.2.2` / `127.0.0.1` / `localhost`
     * only in debuggable builds, matching `network_security_config.xml`, Kotlin `HaydnEvent.kt`, & Rust `event.rs`!).
     */
    internal fun canonicalizeConfiguredRelayUrls(urls: List<String>): List<String> {
        val isDebuggable = isDebuggableBuild()
        val rawList = urls.map { it.trim() }.filter { it.isNotEmpty() }
        require(rawList.isNotEmpty()) { HaydnErrorCopy.SERVER_ADDRESS }
        val normalized = rawList.map { u ->
            val canon = canonicalizeOperatorOriginUrl(u, allowLanHttp = false)
                ?: throw IllegalArgumentException(
                    HaydnErrorCopy.SERVER_ADDRESS,
                )
            if (!isDebuggable && canon.startsWith("http://")) {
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
            val curTotal = bundle.appState.conversations.sumOf { it.unreadCount } +
                bundle.appState.pendingRequests.size +
                bundle.appState.pendingHandleRequests.size
            commitBundle(
                bundle.copy(
                    unnotifiedIncomingKeys = remaining,
                    lastNotifiedUnreadTotal = curTotal,
                ),
            )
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
        typing.clear()
        closeCachedAccount()

        try {
            // Nothing that is left of the account may be opened before that, or it would count as damaged.
            if (erasure.unfinished) eraseEverythingLocked()
            // Audit R5-H07 / Neon R6-M03 / R7-M01 / Codex R9-H01 / Codex R11-M01:
            // Keep ALL protected-store probes INSIDE try/catch, migrate any legacy pre-R8 blank txId first,
            // and NEVER expose an older onboarded bundle while an unresolved PendingRestoreTransaction exists!
            val pendingRestore = stateStore.migrateLegacyRestoreTransactionIdIfNeeded()
            var restoreStillPending = false
            var restoreErrorMsg: String? = null
            if (pendingRestore != null) {
                val resumeRes = runCatching { resumePendingRestoreTransaction(pendingRestore) }
                val resumed = resumeRes.getOrDefault(false)
                if (resumeRes.isFailure) {
                    restoreErrorMsg = resumeRes.exceptionOrNull()?.let { HaydnErrorCopy.account(it, restoring = true) }
                }
                restoreStillPending = !resumed && stateStore.readPendingRestoreTransaction() != null
            }

            if (restoreStillPending) {
                // Audit Codex R9-H01 / R11-M02: keep unresolved transactions visible & exclusive AND keep
                // bundle.appState.relayUrls synchronized with pendingRestore.relayUrls!
                val hasState = stateStore.hasExistingEncryptedState()
                val txRelays = pendingRestore?.relayUrls?.takeIf { it.isNotEmpty() } ?: HaydnAppState().relayUrls
                val pendingApp = HaydnAppState(
                    storageInitState = if (hasState) StorageInitState.LOCKED_OR_CORRUPTED else StorageInitState.FRESH,
                    hasPendingRestore = true,
                    relayUrls = txRelays,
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
                // Audit Codex R11-H04: migrate legacy single-boolean publicHandlePublished into per-operator bindings once!
                var migratedBindings = reconciled.publishedHandleBindings
                val cleanMeHandle = HandlePolicy.normalizeExact(reconciled.appState.meHandle)
                if (reconciled.appState.publicHandlePublished && migratedBindings.isEmpty() && cleanMeHandle != null) {
                    val nowMigrate = PlatformCrypto.nowEpochMillis()
                    migratedBindings = reconciled.appState.relayUrls.map { op ->
                        PublishedHandleBinding(handle = cleanMeHandle, originOperatorUrl = op, publishedAtMs = nowMigrate)
                    }
                }
                val readyBundle = reconcileVaultBindings(
                    syncLinkedDevicesState(
                        syncHandleDiscoveryFields(
                            reconciled.copy(
                                recoveryCleanupPending = cleanupStillPending,
                                publishedHandleBindings = migratedBindings,
                                appState = reconciled.appState.copy(
                                    storageInitState = StorageInitState.READY,
                                    hasPendingRestore = false,
                                    lastError = null,
                                ).withServersFrom(serverList),
                            ),
                        ),
                    ),
                )
                if (reconciled.pendingOwnAccountStatements != loaded.pendingOwnAccountStatements ||
                    cleanupStillPending != loaded.recoveryCleanupPending ||
                    migratedBindings != loaded.publishedHandleBindings ||
                    readyBundle.appState.spaces != loaded.appState.spaces
                ) {
                    commitBundle(readyBundle)
                } else {
                    bundle = readyBundle
                    publishUiState(readyBundle)
                }
            } else if (hasState) {
                // Audit H-07 & R2-H07: existing protected state without onboarded projection -> fail closed!
                bundle = PersistedBetaBundle()
                serverKeyring.clear()
                _state.value = HaydnAppState(
                    storageInitState = StorageInitState.LOCKED_OR_CORRUPTED,
                    hasPendingRestore = restoreStillPending,
                    lastError = HaydnErrorCopy.ACCOUNT_UNAVAILABLE,
                )
            } else {
                val smartDefaultRelays = if (loaded.appState.relayUrls == listOf("http://10.0.2.2:8787")) {
                    listOf(defaultLocalDebugRelayUrl())
                } else {
                    loaded.appState.relayUrls
                }
                bundle = loaded.copy(
                    appState = loaded.appState.copy(
                        storageInitState = StorageInitState.FRESH,
                        relayUrls = smartDefaultRelays,
                        hasPendingRestore = restoreStillPending,
                        lastError = if (restoreStillPending) {
                            HaydnErrorCopy.SETUP_PENDING
                        } else restoreErrorMsg,
                    ).withServersFrom(serverList),
                )
                _state.value = bundle.appState
            }
        } catch (t: Throwable) {
            // Audit H-07 & H-04: NEVER retain an unvalidated bundle or treat locked/corrupted Keystore as fresh!
            bundle = PersistedBetaBundle()
            serverKeyring.clear()
            _state.value = HaydnAppState(
                storageInitState = StorageInitState.LOCKED_OR_CORRUPTED,
                lastError = HaydnErrorCopy.ACCOUNT_UNAVAILABLE,
            )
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

    override suspend fun spacePictures(spaceId: String, accounts: Set<String>): Map<String, ByteArray> = spacePicturesNow(spaceId, accounts)

    override suspend fun profilePicture(id: String): ByteArray? = withContext(Dispatchers.IO) { stateStore.pictures.get(id) }

    override suspend fun updateRelayUrls(urls: List<String>): Result<Unit> = serializedTx {
        runCatching {
            // Audit Neon M-07 / R7-M15 / R8-M13 / R8-M02: canonicalize ALL entered URLs atomically,
            // stage new operator(s), backfill complete verified statement history & verify exact head agreement
            // BEFORE committing the new relay list (preserving previous working config on failure)!
            val cleaned = canonicalizeConfiguredRelayUrls(urls)
            bundle.appState.run { requireWayTo(cleaned, ohttpGatewayUrl, socks5ProxyAddress) }
            // Audit Neon H-09 / R2-H07: NEVER write state.enc before onboarding finishes!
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
            var pendingPubRemaining: String? = null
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
                val newerStmts = verifyRes.getOrThrow()
                if (newerStmts.isNotEmpty()) {
                    pendingPubRemaining = null
                }
            }

            cachedOwnerSessions.clear()
            closeCachedEndpoint()
            cachedRelayClient = null
            lastFullHousekeepingAtMs = 0L
            // Audit Codex R14-H01: invalidate handle discovery cache for newly added/changed operators!
            val retainedReconciled = bundle.reconciledHandleDiscoveryOrigins.filter { it in cleaned }
            val nextDiscoveryReconciled = cleaned.isNotEmpty() && cleaned.all { it in retainedReconciled }
            commitBundle(
                syncHandleDiscoveryFields(
                    bundle.copy(
                        pendingStatementPublicationJson = pendingPubRemaining,
                        reconciledHandleDiscoveryOrigins = retainedReconciled,
                        handleDiscoveryReconciled = nextDiscoveryReconciled,
                        publishedHandleBindings = bundle.publishedHandleBindings.filterNot { it.originOperatorUrl.trim().trimEnd('/') in gone },
                        pendingHandlePublications = bundle.pendingHandlePublications.filterNot { it.originOperatorUrl.trim().trimEnd('/') in gone },
                        pendingHandleRemovals = bundle.pendingHandleRemovals.filterNot { it.originOperatorUrl.trim().trimEnd('/') in gone },
                        usernamesLeftBehind = bundle.usernamesLeftBehindOn(gone, cleaned, PlatformCrypto.nowEpochMillis()),
                        pendingOutgoingHandles = bundle.pendingOutgoingHandles.filterValues { it.originOperatorUrl.trim().trimEnd('/') !in gone },
                        // The user's own chats leave it too.
                        serversDownSinceMs = bundle.serversDownSinceMs - cleaned.toSet() +
                            bundle.appState.relayUrls.map { it.trim().trimEnd('/') }.filter { it !in cleaned }.associateWith { REMOVED_BY_USER },
                        appState = bundle.appState.copy(relayUrls = cleaned, lastError = null),
                    ).withServersLeavingBackup(
                        removed = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }.filter { it !in cleaned },
                        gone = gone,
                        nowMs = PlatformCrypto.nowEpochMillis(),
                    ),
                ),
            )
            // Observe any newer own statements discovered on the new operator set immediately!
            runCatching { refreshOwnStatementsStrict() }
            checkRelayHealthInternal()
        }
    }

    private fun requireWayTo(servers: List<String>, gateway: String, proxy: String) {
        if (proxy.isBlank() && servers.any { OhttpRoutingPolicy.hasNoWay(it, servers, gateway) }) {
            throw NotDoneException("This gateway would be your only server, so nobody could hide your IP address from it. Use another gateway, or add a server.")
        }
    }

    override suspend fun updateNetworkPrivacyConfig(
        socks5ProxyAddress: String?,
        ohttpGatewayUrl: String?,
        pinnedTeeMeasurements: List<String>?,
    ): Result<Unit> = serializedTx {
        runCatching {
            val cur = bundle.appState
            val cleanSocks = (socks5ProxyAddress ?: cur.socks5ProxyAddress).trim()
            if (cleanSocks.isNotEmpty()) {
                require(RelayAttestationVerifier.parseSocks5Address(cleanSocks) != null) {
                    "SOCKS5 proxy must be in host:port format (for example 127.0.0.1:9050)."
                }
            }
            val cleanOhttpRaw = (ohttpGatewayUrl ?: cur.ohttpGatewayUrl).trim()
            val cleanOhttp = if (cleanOhttpRaw.isNotEmpty()) {
                canonicalizeOperatorOriginUrl(cleanOhttpRaw, allowLanHttp = isDebuggableBuild())
                    ?: throw IllegalArgumentException("Enter a valid HTTPS OHTTP gateway URL.")
            } else ""
            requireWayTo(cur.relayUrls, cleanOhttp, cleanSocks)
            val cleanPins = (pinnedTeeMeasurements ?: cur.pinnedTeeMeasurements)
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .onEach { pin ->
                    require(Regex("^[0-9a-f]{64,128}$").matches(pin)) {
                        "Pinned enclave measurements must be 64–128 hex characters."
                    }
                }
                .distinct()
            cachedRelayClient = null
            commitBundle(
                bundle.copy(
                    appState = cur.copy(
                        socks5ProxyAddress = cleanSocks,
                        ohttpGatewayUrl = cleanOhttp,
                        pinnedTeeMeasurements = cleanPins,
                        lastError = null,
                    ),
                ),
            )
            // Requests that still run without the new proxy.
            if (cleanSocks != cur.socks5ProxyAddress) {
                quilibrium.proxyChanged()
                NetworkWatch.endAll()
            }
            runCatching { checkRelayHealthInternal() }
            Unit
        }
    }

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
        return runCatching { withContext(Dispatchers.Default) { checkRecoveryWords(account, words) } }
            .mapCatching { setPasskeyAuthConfig(false).getOrThrow() }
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
        hideFromSia: Boolean?,
        typingIndicatorEnabled: Boolean?,
        messagesInAlerts: Boolean?,
    ) {
        val mustDropDirectVoice = serializedTx {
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
                        hideFromSia = hideFromSia ?: cur.hideFromSia,
                        typingIndicatorEnabled = typingIndicatorEnabled ?: cur.typingIndicatorEnabled,
                        messagesInAlerts = messagesInAlerts ?: cur.messagesInAlerts,
                    ),
                ).let { if (readReceiptsEnabled == false) it.withoutReadReceipts() else it },
            )
            // Audit H02: if user enables IP hiding during a direct voice call, disconnect voice immediately!
            nextHideIp && spaceVoiceController.activeVoice.value?.relayOnlyEnforced == false
        }
        if (mustDropDirectVoice) {
            spaceVoiceController.leave()
        }
        // The other phones have to hear it. The round that waits for news would only notice after up to two minutes.
        if (keepChatsOnTwoServers != null || messagesOverQuilibrium != null) controllerScope.launch { syncNow() }
    }

    // --- Single-Use Private Invitations (Coppice NTRU-Sealed + Falcon Proof Authenticated — Audit C-01) ---

    override suspend fun generateSingleUseInvite(): Result<Pair<String, String>> = serializedTx { runCatching { createInvite() } }

    /**
     * With [forGroupMember], the invite is for that account only and stays off the screen.
     * [server] puts it on that server instead of one of the user's own.
     */
    internal suspend fun createInvite(forGroupMember: String = "", server: String? = null): Pair<String, String> {
        val app = bundle.appState
        require(app.isOnboarded) { "Set up your account first." }
        val token = PlatformCrypto.randomBytes(16).toHexLower()
        val expires = PlatformCrypto.nowEpochMillis() + if (forGroupMember.isEmpty()) INVITE_LIFE_MS else GROUP_INVITE_LIFE_MS

        // Audit R2-C01, R2-M01, R5-M10: prepare offer, record its true SDK `offer.expires` AND persist
        // `PublishedInviteOfferMeta` BEFORE calling relay `createInvite` so an interrupted crash never orphans a live slot!
        val prepared = prepareIntroductionOffer()
        val preMeta = PublishedInviteOfferMeta(
            token = token,
            offerSha256 = prepared.offerSha256,
            slot = prepared.slot,
            offerIdHex = prepared.offerIdHex,
            originOperatorUrl = "",
            sdkOfferExpiresSecs = prepared.sdkExpiresSecs,
            expiresAtMs = expires,
            forGroupMember = forGroupMember,
        )
        commitBundle(
            bundle.copy(
                publishedInviteOffers = bundle.publishedInviteOffers + (token to preMeta),
            ),
        )

        // Metadata reduction: keep creator_display_name off the relay (carried only in client-side URL #n= fragment).
        val bodyObj = JSONObject()
            .put("token", token)
            .put("creator_account", app.meAccountIdHex)
            .put("creator_display_name", "")
            .put("creator_offer_json", prepared.offerJson)
            .put("expires_at_ms", expires)
        val bodyBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val originOp = try {
            publishInvite(token, bodyBytes, server)
        } catch (t: Throwable) {
            // Roll back pre-persisted unpublished mapping cleanly if relay creation failed
            runCatching {
                commitBundle(bundle.copy(publishedInviteOffers = bundle.publishedInviteOffers - token))
            }
            throw t
        }
        markIntroductionOfferPublished(prepared.slot, prepared.offerIdHex)

        val base = originOp.trimEnd('/')
        val encodedOrigin = java.net.URLEncoder.encode(base, "UTF-8")
        val nameFrag = SealedIntroCrypto.encodeFragmentName(app.meName)
        // Audit R2-C01 + Metadata reduction: bind creator root (#a=), offer commitment (#o=), client-only display name (#n=), and pinned relay (?r=).
        val link = "haydn://invite/$token?r=$encodedOrigin#a=${app.meAccountIdHex}&o=${prepared.offerSha256}&n=$nameFrag"
        val offerMeta = preMeta.copy(originOperatorUrl = originOp)
        commitBundle(
            bundle.copy(
                publishedInviteOffers = bundle.publishedInviteOffers + (token to offerMeta),
                appState = if (forGroupMember.isNotEmpty()) bundle.appState else bundle.appState.copy(
                    activeInviteCode = token,
                    activeInviteLink = link,
                    lastSyncLabel = "One-time invite ready (expires in 24 hours)",
                    lastError = null,
                ),
            ),
        )
        return token to link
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
            val resolvedName = DisplayNamePolicy.clean(parsed.creatorDisplayName ?: preview.creatorDisplayName) ?: "Haydn contact"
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
                )
            }.onFailure {
                if (isDebuggableBuild()) android.util.Log.w("HaydnInvite", "request not sent: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

    internal suspend fun reserveInviteInternal(
        token: String,
        introText: String,
        expectedCreatorAccount: String,
        expectedOfferSha256: String,
        strictOriginUrl: String? = null,
        groupOnly: Boolean = false,
        creatorName: String = "",
        /** Once the request is saved, the note that it wasn't sent goes. */
        atSetup: Boolean = false,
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
        val offerObj = JSONObject(preview.creatorOfferJson)
        val offerExpiresSecs = offerObj.getLong("expires")
        val inviteExpiresSecs = preview.expiresAtMs / 1000L
        val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
        val boundedExpires = minOf(offerExpiresSecs, inviteExpiresSecs, nowSecs + 7L * 24 * 3600L)
        require(boundedExpires > nowSecs) { "This invitation has expired." }
        // Coppice refuses an invite made even one second in the future, but two phones' clocks always differ a little.
        val issuedSecs = offerObj.optLong("issued", 0L)
        if (issuedSecs > nowSecs) {
            require(issuedSecs - nowSecs <= MAX_CLOCK_DIFFERENCE_SECS) { "Check the date and time on this phone, then try again." }
            val held = HeldInviteRequest(token, trimmed, expectedCreatorAccount, expectedOfferSha256, strictOriginUrl, groupOnly, issuedSecs, preview.expiresAtMs, creatorName)
            commitBundle(
                bundle.copy(
                    heldInviteRequests = bundle.heldInviteRequests + (token to held),
                    appState = if (groupOnly) bundle.appState else bundle.appState.copy(lastSyncLabel = "Sending your request…", lastError = null),
                ).requestSaved(),
            )
            return true
        }

        // Audit R7-M05: advance IntroductionInbox's persistent peer checkpoint before sealing!
        ensureIntroductionPeerCheckpointUpToDate(preview.creatorAccount, creatorStmt, relay)
        shareAccountWithChatServer(preview.originOperatorUrl)

        // Audit R7-H05: if we already persisted an unsubmitted PendingOutgoingInvite for this token, reuse its
        // exact sealed envelope & receipt for idempotent reservation retry!
        // Metadata reduction: carry joiner display name inside the NTRU-sealed body (v2) instead of relay plaintext!
        val existingPending = bundle.pendingOutgoingInvites[token]
        var setup = existingPending?.setup
        val (sealedIntroJson, introReceiptHex) = if (existingPending != null &&
            existingPending.creatorAccount == expectedCreatorAccount &&
            existingPending.creatorOfferSha256 == expectedOfferSha256 &&
            existingPending.sealedIntroJson.isNotBlank()
        ) {
            existingPending.sealedIntroJson to existingPending.introReceiptHex
        } else {
            setup = newSetup()
            sealIntroductionEnvelopeJson(
                recipientStatementJson = creatorStmt,
                offerJson = preview.creatorOfferJson,
                introPlaintext = SealedIntroCrypto.encodeInviteIntroV2(app.meName, trimmed, setup?.offer),
                expiresSecs = boundedExpires,
            )
        }

        // Audit R7-H05 / Codex R9-M03: persist PendingOutgoingInvite (with sealedIntroJson, receipt & expiresAtMs)
        // BEFORE network reservation so an interrupted HTTP response NEVER loses the receipt AND expired invites stop polling!
        val fallbackExpiry = PlatformCrypto.nowEpochMillis() + 24L * 3600_000L
        val resolvedExpiry = preview.expiresAtMs.takeIf { it > 0L } ?: fallbackExpiry
        val resolvedCreatorName = DisplayNamePolicy.clean(creatorName.ifBlank { preview.creatorDisplayName }) ?: NEW_CONTACT
        val prePinned = PendingOutgoingInvite(
            token = token,
            creatorAccount = expectedCreatorAccount,
            creatorDisplayName = resolvedCreatorName,
            creatorOfferSha256 = expectedOfferSha256,
            introReceiptHex = introReceiptHex,
            originOperatorUrl = preview.originOperatorUrl,
            sealedIntroJson = sealedIntroJson,
            joinerDisplayName = "",
            submitted = existingPending?.submitted == true,
            expiresAtMs = resolvedExpiry,
            groupOnly = groupOnly,
            setup = setup,
        )
        commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites + (token to prePinned)).requestSaved())

        val bodyObj = JSONObject()
            .put("joiner_account", app.meAccountIdHex)
            .put("joiner_display_name", "")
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
                    appState = if (groupOnly) bundle.appState else bundle.appState.copy(
                        lastSyncLabel = "Waiting for $resolvedCreatorName to accept",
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
        val groupOnly = bundle.publishedInviteOffers[token]?.forGroupMember.orEmpty().isNotEmpty()
        val activeBefore = bundle.appState.activeConversationId
        val groupId = createDirectDmAsOwner(
            peerAccount = verified.senderAccount,
            peerDisplayName = verified.senderDisplayName,
            introText = verified.introText,
            originOperatorUrl = verified.originOperatorUrl,
            setup = verified.setup,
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
            publishDecision = { decisionPayload ->
                val target = "/v1/invites/${verified.token}/decision"
                val bodyBytes = JSONObject()
                    .put("accept", true)
                    .put("decision_payload", decisionPayload)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                relayClient().decideInvite(
                    verified.token,
                    bodyBytes,
                    proofSigner("POST", target, bodyBytes),
                    strictOperatorUrl = verified.originOperatorUrl.ifEmpty { null },
                )
            },
            onCommitted = { b ->
                b.copy(
                    // Audit Codex R11-M05: clear exact invite notification key atomically on acceptance!
                    unnotifiedIncomingKeys = b.unnotifiedIncomingKeys.filterNot { it == "inv|${verified.token}" },
                    appState = b.appState.copy(
                        // Connecting a group member in the background says nothing about the open chat.
                        realCoppiceEncryptionActive = if (groupOnly) bundle.appState.realCoppiceEncryptionActive else b.appState.realCoppiceEncryptionActive,
                        lastSyncLabel = if (groupOnly) bundle.appState.lastSyncLabel else b.appState.lastSyncLabel,
                        pendingRequests = b.appState.pendingRequests.filterNot { it.token == verified.token },
                        activeConversationId = if (groupOnly) activeBefore else b.appState.activeConversationId,
                        conversations = if (!groupOnly) b.appState.conversations else b.appState.conversations.map {
                            if (it.id != b.appState.activeConversationId) it
                            else it.copy(groupOnly = true, unreadCount = 0, unreadIds = emptyList(), messages = emptyList())
                        },
                    ),
                )
            },
        )
        // Audit R3-H04 / R4-M12 / R5-M10: persist durable slot retirement with true SDK expiry & receipt!
        val pubMeta = bundle.publishedInviteOffers[verified.token]
        val retireEntry = if (verified.offerSlot != null && !verified.offerIdHex.isNullOrEmpty()) {
            PendingIntroSlotRetirement(
                slot = verified.offerSlot,
                offerIdHex = verified.offerIdHex,
                receiptHex = verified.receiptHex,
                sdkOfferExpiresSecs = maxOf(verified.sdkOfferExpiresSecs, pubMeta?.sdkOfferExpiresSecs ?: 0L),
                expiresAtMs = pubMeta?.expiresAtMs ?: 0L,
            )
        } else null
        val retiredOk = retireEntry != null &&
            retireAndAcknowledgeIntroductionSlot(retireEntry.slot, retireEntry.offerIdHex, retireEntry.receiptHex)
        val nextRetirements = if (retireEntry != null && !retiredOk) {
            (bundle.pendingSlotRetirements + retireEntry).distinctBy { it.slot to it.offerIdHex }
        } else {
            bundle.pendingSlotRetirements
        }
        commitBundle(
            bundle.copy(
                verifiedIntroductions = bundle.verifiedIntroductions - verified.token,
                publishedInviteOffers = bundle.publishedInviteOffers - verified.token,
                pendingSlotRetirements = nextRetirements,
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
        val slot = verified?.offerSlot ?: pubMeta?.slot
        val offerId = verified?.offerIdHex ?: pubMeta?.offerIdHex
        val retireEntry = if (slot != null && !offerId.isNullOrEmpty()) {
            PendingIntroSlotRetirement(
                slot = slot,
                offerIdHex = offerId,
                receiptHex = verified?.receiptHex,
                sdkOfferExpiresSecs = maxOf(verified?.sdkOfferExpiresSecs ?: 0L, pubMeta?.sdkOfferExpiresSecs ?: 0L),
                expiresAtMs = pubMeta?.expiresAtMs ?: 0L,
            )
        } else null
        val retiredOk = retireEntry != null &&
            retireAndAcknowledgeIntroductionSlot(retireEntry.slot, retireEntry.offerIdHex, retireEntry.receiptHex)
        val nextRetirements = if (retireEntry != null && !retiredOk) {
            (bundle.pendingSlotRetirements + retireEntry).distinctBy { it.slot to it.offerIdHex }
        } else {
            bundle.pendingSlotRetirements
        }
        val declineKey = "invite:$cleanToken"
        commitBundle(
            bundle.copy(
                verifiedIntroductions = bundle.verifiedIntroductions - cleanToken,
                publishedInviteOffers = bundle.publishedInviteOffers - cleanToken,
                pendingGroupRegistrations = bundle.pendingGroupRegistrations - declineKey,
                pendingSlotRetirements = nextRetirements,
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
            // With the name, so that a server that is down now gets the username once it is back. By then it has lost the old one.
            val prePutTargets = app.relayUrls.map { op ->
                PendingHandlePublication(handle = clean, originOperatorUrl = op, requestedAtMs = nowMs, onboardingDisplayName = app.meName)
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
                ),
            )
            commitBundle(preCommitBundle)
            publishQueuedHandleInternal(clean)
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
                            reconciledHandleDiscoveryOrigins = emptyList(),
                            handleDiscoveryReconciled = false,
                        ),
                    ),
                )
            }

            // Audit Codex R14-H01 / R15-H01: delegate DELETE + authoritative post-DELETE account-level verification
            // to the single shared routine used by BOTH explicit removal and background recovery!
            val unresolvedCount = drainPendingHandleRemovalsInternal(
                verifyAfterDrain = true,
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

    override suspend fun lookupExactHandle(rawHandle: String): Result<ExactHandleLookup?> =
        serializedTx {
            runCatching {
                val clean = HandlePolicy.normalizeExact(rawHandle) ?: return@runCatching null
                relayClient().lookupExactHandle(clean)
            }
        }

    override suspend fun sendHandleContactRequest(rawHandle: String, introText: String, allowServer: String?): Result<Boolean> =
        serializedTx {
            runCatching {
                val address = requireNotNull(HandlePolicy.parseAddress(rawHandle)) { "Invalid username format" }
                val clean = address.handle
                val server = address.host?.let { otherServerOf(it, allowServer) }
                val typed = introText.trim().truncateUtf8Bytes(HaydnConstants.MAX_INTRO_TEXT_BYTES)
                require(typed.isNotEmpty()) { "Write a short hello first." }
                val relay = if (server == null) relayClient() else relayClientForChat(server)
                val found = if (server == null) relay.lookupExactHandle(clean) else relay.lookupExactHandleOnOperator(clean, server)
                val lookup = requireNotNull(found) { "No account found for exact username @$address." }
                val nowMs = PlatformCrypto.nowEpochMillis()
                // The same name can be somebody else on another server.
                val (pendingKey, asked) = bundle.requestTo(if (server == null) clean else address.toString(), lookup, typed, nowMs)
                val existingReq = bundle.pendingOutgoingHandles[pendingKey]
                val requestId = asked.requestId
                val setup = if (asked.sealedRequestJson.isNotBlank()) asked.setup else newSetup()
                val request = asked.sealedRequestJson.takeIf { it.isNotBlank() }
                    ?.let { SealedUsernameRequest(it, signUsernameRequest(clean, lookup.accountId, requestId, it)) }
                    ?: sealUsernameRequest(relay, clean, lookup, requestId, asked.introText, setup?.offer)
                val bodyJson = request.body(requestId)
                val target = "/v1/handles/$clean/request"
                val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
                // Saved before it is sent, because the answer can get lost.
                val pendingPre = asked.copy(sealedRequestJson = request.sealedJson, introProofJson = request.proofJson, setup = setup)
                commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles + (pendingKey to pendingPre)))
                // A server refuses requests from accounts it doesn't know.
                if (server != null) shareAccountWithChatServer(server)
                val sent = runCatching {
                    relay.submitHandleRequest(
                        clean,
                        bodyBytes,
                        proofSigner("POST", target, bodyBytes),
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
                        val hasDurableExisting = existingReq != null &&
                            Regex("^[0-9a-f]{64}$").matches(pendingPre.requestId)
                        if (hasDurableExisting) {
                            val decTarget = "/v1/handles/outgoing/$clean/decision?request_id=${pendingPre.requestId}"
                            val decCheck = runCatching {
                                relay.fetchHandleDecision(
                                    handle = clean,
                                    proofForOp = proofSigner("GET", decTarget),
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
                                    lastError = "@$clean's request inbox is temporarily full. Haydn will retry automatically.",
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
            val target = "/v1/handles/requests/${request.id}/decision"
            val originOp = request.originOperatorUrl.ifEmpty { bundle.appState.relayUrls.firstOrNull().orEmpty() }
            val strictOp = request.originOperatorUrl.ifEmpty { null }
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
                declineOnServer(relayClient(), request, blockSender)
                val nextReplayMap = bundle.usedScopedReplayNonces
                    .filterValues { it >= nowSecs }
                    .let { pruned ->
                        if (parsedProofNonceAndExpiry != null) {
                            val scopedKey = "${request.senderAccount}|${request.proofScope}|${parsedProofNonceAndExpiry.first}"
                            pruned + (scopedKey to parsedProofNonceAndExpiry.second)
                        } else pruned
                    }
                commitBundle(
                    bundle.copy(
                        usedScopedReplayNonces = nextReplayMap,
                        blockedAccounts = if (blockSender) bundle.blockedAccounts + request.senderAccount else bundle.blockedAccounts,
                        blockedNames = if (blockSender && request.senderDisplayName.isNotBlank()) {
                            bundle.blockedNames + (request.senderAccount to request.senderDisplayName)
                        } else bundle.blockedNames,
                        unblocksToTell = if (blockSender) bundle.unblocksToTell - request.senderAccount else bundle.unblocksToTell,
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
            require(request.introProofJson.isNotBlank() && Regex("^[0-9a-f]{64}$").matches(request.clientRequestId)) {
                "Cannot accept unauthenticated or unbound handle request."
            }
            val relay = relayClient()
            val senderStmt = when (
                val r = relay.fetchLatestAccountStatementChecked(
                    request.senderAccount,
                    statementVerifier(),
                    requireAllOperators = (relay.operatorUrls.size >= 2),
                    allowOutage = true,
                )
            ) {
                is StatementFetchResult.Found -> {
                    verifyStatementJsonAndMeta(request.senderAccount, r.statementJson, null)
                    r.statementJson
                }
                else -> error("Could not verify sender's signed account statement.")
            }
            val handleGroupHex = PlatformCrypto.sha256("haydn.handle.group.v1|${request.handle}".toByteArray(Charsets.UTF_8)).toHexLower()
            val isSealedV4 = request.sealedRequestJson.isNotBlank()
            val scopeLabel = request.proofScope
            val expectedTranscript = if (isSealedV4) {
                val sealedSha = PlatformCrypto.sha256(request.sealedRequestJson.toByteArray(Charsets.UTF_8)).toHexLower()
                "haydn.handle.v4|${request.handle}|${request.senderAccount}|${bundle.appState.meAccountIdHex}|${request.clientRequestId}|$sealedSha"
                    .toByteArray(Charsets.UTF_8)
            } else {
                "haydn.handle.v3|${request.handle}|${request.senderAccount}|${bundle.appState.meAccountIdHex}|${request.clientRequestId}|${request.introText}"
                    .toByteArray(Charsets.UTF_8)
            }
            val (verifiedNonce, verifiedExpires) = verifyPeerAsyncDeviceDocument(
                peerAccountIdHex = request.senderAccount,
                peerLatestStmtJson = senderStmt,
                docEnvObj = JSONObject(request.introProofJson),
                groupHex = handleGroupHex,
                scopeLabel = scopeLabel,
                transcriptBytes = expectedTranscript,
                maxLifetimeSecs = 30L * 86_400L,
            )
            val scopedKey = "${request.senderAccount}|$scopeLabel|$verifiedNonce"
            require(scopedKey !in bundle.usedScopedReplayNonces && verifiedNonce !in bundle.usedHandleIntroNonces) {
                "Replayed handle introduction proof rejected."
            }
            createDirectDmAsOwner(
                peerAccount = request.senderAccount,
                peerDisplayName = request.senderDisplayName,
                introText = request.introText,
                originOperatorUrl = originOp,
                setup = request.setup,
                allowInheritVerified = false,
                decisionBindContext = null,
                handleRequestId = request.clientRequestId,
                pendingDecisionMeta = PendingOwnerDecisionMeta(
                    key = decisionKey,
                    isHandleFlow = true,
                    inviteToken = "",
                    handleReqId = request.id,
                    // An older app sent it in a form its server could read.
                    helloWasReadable = !isSealedV4,
                ),
                publishDecision = { decisionPayload ->
                    val bodyBytes = JSONObject()
                        .put("accept", true)
                        .put("block_sender", false)
                        .put("decision_payload", decisionPayload)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    relayClient().decideHandleRequest(
                        request.id,
                        bodyBytes,
                        proofSigner("POST", target, bodyBytes),
                        strictOperatorUrl = strictOp,
                    )
                },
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
        forgetOtherChats(setOf(conversationId), bundle.localHistory, hydratedOlderMessages, hydratedEarliestCursor, loadedHistoryPages)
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

    override suspend fun sendText(
        conversationId: String,
        body: String,
        replyToEventIdHex: String?,
    ): Result<Unit> = urgentTx { sendTextLocked(conversationId, body, replyToEventIdHex) }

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
                action = "message",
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
                sendGroupInnerEvent(conversationId, event, action = "message", alongside = { b ->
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
                requireGroupForFile(conversationId)
                require(audioBytes.size <= 7 * 1024 * 1024) { HaydnErrorCopy.LONG_RECORDING }
                val safeDurationMs = durationMs.coerceAtLeast(500)
                if (conversationId == NOTES_CHAT) {
                    addNoteFile(account, audioBytes) { file ->
                        copy(voiceDurationMs = safeDurationMs, voiceObjectIdHex = file.objectId, voiceKeyHex = file.keyHex, voiceSha256Hex = file.ciphertextSha256Hex, voiceCaption = caption)
                    }
                    return@runCatching
                }
                val safeWaveform = waveform.ifEmpty { listOf(20, 45, 70, 50, 35) }.take(256)
                val nowPre = PlatformCrypto.nowEpochMillis()
                val eventId = PlatformCrypto.randomBytes(16).toHexLower()
                val worstCaseMirrors = (bundle.mediaServers(conversationId) + bundle.appState.relayUrls).distinct()
                    .filter { isShareableMediaMirrorUrl(it, allowDebugLoopback = isDebuggableBuild()) }
                    .sortedByDescending { it.length }
                    .take(HaydnConstants.MAX_MEDIA_COPIES)
                val protoEvent = HaydnEvent(
                    eventIdHex = eventId,
                    createdAtMs = nowPre,
                    kind = EventKind.VoiceNote(
                        durationMs = safeDurationMs,
                        waveform = safeWaveform,
                        objectRef = EncryptedMediaRef(
                            transport = "sia",
                            objectId = "1".repeat(64),
                            keyHex = "1".repeat(64),
                            ciphertextSha256Hex = "1".repeat(64),
                            expiresAtMs = nowPre + 7L * 24 * 60 * 60 * 1000,
                            mirrors = worstCaseMirrors,
                        ),
                        caption = caption,
                    ),
                )
                val isSmallGroup = conversationId in bundle.smallGroups
                val protoEncodedB64Len = Base64.encodeToString(protoEvent.encode(), Base64.NO_WRAP).length + 256
                if (!isSmallGroup) {
                    urgentTx {
                        prepareOutboxAdmission(conversationId, candidateDraftB64Len = protoEncodedB64Len)
                        ensureAuthorizedForCall(conversationId)
                    }
                }

                val objectId = PlatformCrypto.randomBytes(32).toHexLower()
                val mediaKey = PlatformCrypto.randomBytes(32)
                val mediaKeyHex = mediaKey.toHexLower()
                val aad = "haydn.media.v1|$conversationId|$objectId".toByteArray(Charsets.UTF_8)
                val paddedAudio = MediaBlobPadding.pad(audioBytes)
                val ciphertext = try {
                    PlatformCrypto.aes256GcmEncrypt(mediaKey, paddedAudio, aad)
                } finally {
                    mediaKey.fill(0)
                    paddedAudio.fill(0)
                    audioBytes.fill(0)
                }
                val shaHex = PlatformCrypto.sha256(ciphertext).toHexLower()

                // Not inside serializedTx: a large upload would hold up every message and call.
                val direct = sendDirectly(conversationId, objectId, ciphertext, shaHex)
                val stored = if (direct) StoredFile(emptyList()) else relayClient().putEncryptedBlob(
                    objectIdHex = objectId,
                    ciphertext = ciphertext,
                    proofForOp = proofSigner("PUT", "/v1/blobs/$objectId", ciphertext),
                    mirrorAllHealthy = ciphertext.size <= 512 * 1024,
                    recipients = bundle.mediaRecipients(conversationId),
                )
                // The sender's own chat shows it without downloading it again.
                if (!direct) stateStore.mediaCache.put("file:$objectId", ciphertext, cacheTurn)
                // Audit Neon R8-M04 / R8-M13 / Codex R9-M14: apply explicit shareable media-mirror eligibility policy!
                val wireMirrors = stored.servers.filter { isShareableMediaMirrorUrl(it, allowDebugLoopback = isDebuggableBuild()) }

                urgentTx {
                    check(bundle.appState.meAccountIdHex == account) { "The account changed." }
                    val now = PlatformCrypto.nowEpochMillis()
                    val expiresAt = disappearingDeadline(conversationId, now)
                    val event = HaydnEvent(
                        eventIdHex = eventId,
                        createdAtMs = now,
                        expiresAtMs = expiresAt,
                        kind = EventKind.VoiceNote(
                            durationMs = durationMs.coerceAtLeast(500),
                            waveform = waveform.ifEmpty { listOf(20, 45, 70, 50, 35) }.take(256),
                            objectRef = EncryptedMediaRef(
                                transport = "sia",
                                objectId = objectId,
                                keyHex = mediaKeyHex,
                                ciphertextSha256Hex = shaHex,
                                expiresAtMs = now + 7L * 24 * 60 * 60 * 1000,
                                mirrors = wireMirrors,
                            ),
                            caption = caption,
                        ),
                    )
                    if (isSmallGroup) {
                        sendGroupInnerEvent(
                            groupIdHex = conversationId,
                            innerEvent = event,
                            action = "message",
                            outOfReach = stored.outOfReach,
                            localPreviewMessage = { delivery ->
                                BetaMessage(
                                    eventIdHex = eventId,
                                    fromMe = true,
                                    senderName = null,
                                    voiceDurationMs = durationMs.coerceAtLeast(500),
                                    voiceObjectIdHex = objectId,
                                    voiceKeyHex = mediaKeyHex,
                                    voiceSha256Hex = shaHex,
                                    voiceCaption = caption,
                                    mediaMirrors = stored.servers,
                                    createdAtMs = now,
                                    timeLabel = formatTime(now),
                                    expiresAtMs = expiresAt,
                                    delivery = delivery,
                                )
                            },
                        ).getOrThrow()
                    } else {
                        sendEventInternal(
                            conversationId = conversationId,
                            event = event,
                            asyncTransmit = true,
                            localPreviewMessage = { seq, delivery, _ ->
                                BetaMessage(
                                    eventIdHex = eventId,
                                    outboxSequence = seq,
                                    fromMe = true,
                                    senderName = null,
                                    voiceDurationMs = durationMs.coerceAtLeast(500),
                                    voiceObjectIdHex = objectId,
                                    voiceKeyHex = mediaKeyHex,
                                    voiceSha256Hex = shaHex,
                                    voiceCaption = caption,
                                    mediaMirrors = stored.servers,
                                    createdAtMs = now,
                                    timeLabel = formatTime(now),
                                    expiresAtMs = expiresAt,
                                    delivery = delivery,
                                )
                            },
                        ).getOrThrow()
                    }
                }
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
                requireGroupForFile(conversationId)
                require(rawBytes.size <= MAX_FILE_BYTES) { HaydnErrorCopy.LARGE_FILE }
                val (safeName, safeMime, sanitizedBytes) = fileToSend(displayName, mimeType, rawBytes)
                val sanitizedSize = sanitizedBytes.size.toLong()
                if (conversationId == NOTES_CHAT) {
                    require(sanitizedSize > 0L) { HaydnErrorCopy.EMPTY_FILE }
                    addNoteFile(account, sanitizedBytes) { file ->
                        copy(
                            text = words, fileName = safeName, fileMimeType = safeMime, fileSizeLabel = sizeLabel(sanitizedSize),
                            isSmallPhoto = safeMime.startsWith("image/"),
                            fileObjectIdHex = file.objectId, fileKeyHex = file.keyHex, fileSha256Hex = file.ciphertextSha256Hex,
                        )
                    }
                    return@runCatching
                }
                val eventId = PlatformCrypto.randomBytes(16).toHexLower()
                try {
                    require(sanitizedSize > 0L) { HaydnErrorCopy.EMPTY_FILE }
                    val nowPre = PlatformCrypto.nowEpochMillis()
                    // Audit Neon/Codex R12-H01: use REAL non-zero eventId & cap worstCaseMirrors to <= 2!
                    val worstCaseMirrors = (bundle.mediaServers(conversationId) + bundle.appState.relayUrls).distinct()
                        .filter { isShareableMediaMirrorUrl(it, allowDebugLoopback = isDebuggableBuild()) }
                        .sortedByDescending { it.length }
                        .take(HaydnConstants.MAX_MEDIA_COPIES)
                    val protoEvent = HaydnEvent(
                        eventIdHex = eventId,
                        createdAtMs = nowPre,
                        kind = EventKind.FileCard(
                            displayName = safeName,
                            mimeType = safeMime,
                            sizeBytes = sanitizedSize,
                            objectRef = EncryptedMediaRef(
                                transport = "sia",
                                objectId = "1".repeat(64),
                                keyHex = "1".repeat(64),
                                ciphertextSha256Hex = "1".repeat(64),
                                expiresAtMs = nowPre + 7L * 24 * 60 * 60 * 1000,
                                mirrors = worstCaseMirrors,
                            ),
                            caption = words,
                        ),
                    )
                    val protoEncodedB64Len = Base64.encodeToString(protoEvent.encode(), Base64.NO_WRAP).length + 256
                    if (conversationId !in bundle.smallGroups) {
                        urgentTx {
                            prepareOutboxAdmission(conversationId, candidateDraftB64Len = protoEncodedB64Len)
                            ensureAuthorizedForCall(conversationId)
                        }
                    }
                } catch (t: Throwable) {
                    sanitizedBytes.fill(0)
                    throw t
                }

                val mediaKey = PlatformCrypto.randomBytes(32)
                val mediaKeyHex = mediaKey.toHexLower()
                // Without a preview the others just load the whole photo.
                val preview = if (!viewOnce && safeMime.startsWith("image/") && !isGifFile(safeName, safeMime)) {
                    runCatching { sealPreview(conversationId, mediaKey, sanitizedBytes) }.getOrNull()
                } else null
                val objectId = preview?.photoIdHex ?: PlatformCrypto.randomBytes(32).toHexLower()
                val aad = mediaAad(conversationId, objectId)
                val paddedBytes = MediaBlobPadding.pad(sanitizedBytes)
                val ciphertext = try {
                    PlatformCrypto.aes256GcmEncrypt(mediaKey, paddedBytes, aad)
                } finally {
                    mediaKey.fill(0)
                    paddedBytes.fill(0)
                    sanitizedBytes.fill(0)
                    rawBytes.fill(0)
                }
                val shaHex = PlatformCrypto.sha256(ciphertext).toHexLower()

                // Not inside serializedTx: a large upload would hold up every message and call.
                val recipients = bundle.mediaRecipients(conversationId)
                // The other phone then has the whole photo, and needs no preview.
                val direct = sendDirectly(conversationId, objectId, ciphertext, shaHex)
                val (stored, previewStored) = if (direct) StoredFile(emptyList()) to false else coroutineScope {
                    val previewStored = async {
                        preview != null && runCatching {
                            relayClient().putEncryptedBlob(
                                objectIdHex = preview.idHex,
                                ciphertext = preview.sealed,
                                proofForOp = proofSigner("PUT", "/v1/blobs/${preview.idHex}", preview.sealed),
                                mirrorAllHealthy = true,
                                recipients = recipients,
                            )
                            stateStore.mediaCache.put("file:${preview.idHex}", preview.sealed, cacheTurn)
                        }.onFailure { if (it is CancellationException) throw it }.isSuccess
                    }
                    relayClient().putEncryptedBlob(
                        objectIdHex = objectId,
                        ciphertext = ciphertext,
                        proofForOp = proofSigner("PUT", "/v1/blobs/$objectId", ciphertext),
                        mirrorAllHealthy = ciphertext.size <= 512 * 1024,
                        recipients = recipients,
                    ) to previewStored.await()
                }
                val noPreview = !previewStored && safeMime.startsWith("image/") && !isGifFile(safeName, safeMime)
                // The sender's own chat shows it without downloading it again.
                if (viewOnce) stateStore.directFiles.forget("file:$objectId")
                else if (!direct) stateStore.mediaCache.put("file:$objectId", ciphertext, cacheTurn)
                // Audit Neon R8-M04 / R8-M13 / Codex R9-M14: apply explicit shareable media-mirror eligibility policy!
                val wireMirrors = stored.servers.filter { isShareableMediaMirrorUrl(it, allowDebugLoopback = isDebuggableBuild()) }

                urgentTx {
                    check(bundle.appState.meAccountIdHex == account) { "The account changed." }
                    val now = PlatformCrypto.nowEpochMillis()
                    val sizeLabel = sizeLabel(sanitizedSize)
                    val expiresAt = disappearingDeadline(conversationId, now)
                    val event = HaydnEvent(
                        eventIdHex = eventId,
                        createdAtMs = now,
                        expiresAtMs = expiresAt,
                        kind = EventKind.FileCard(
                            displayName = safeName,
                            mimeType = safeMime,
                            sizeBytes = sanitizedSize,
                            objectRef = EncryptedMediaRef(
                                transport = "sia",
                                objectId = objectId,
                                keyHex = mediaKeyHex,
                                ciphertextSha256Hex = shaHex,
                                expiresAtMs = now + 7L * 24 * 60 * 60 * 1000,
                                mirrors = wireMirrors,
                            ),
                            noPreview = noPreview,
                            caption = words,
                        ).let { if (viewOnce) EventKind.ViewOnce(it) else it },
                        important = viewOnce,
                    )
                    if (conversationId in bundle.smallGroups) {
                        sendGroupInnerEvent(
                            groupIdHex = conversationId,
                            innerEvent = event,
                            action = "message",
                            outOfReach = stored.outOfReach,
                            localPreviewMessage = { delivery ->
                                BetaMessage(
                                    eventIdHex = eventId,
                                    fromMe = true,
                                    senderName = null,
                                    text = words,
                                    fileName = safeName,
                                    fileMimeType = safeMime,
                                    fileSizeLabel = sizeLabel,
                                    isSmallPhoto = noPreview,
                                    fileObjectIdHex = objectId,
                                    fileKeyHex = mediaKeyHex,
                                    fileSha256Hex = shaHex,
                                    mediaMirrors = stored.servers,
                                    createdAtMs = now,
                                    timeLabel = formatTime(now),
                                    expiresAtMs = expiresAt,
                                    delivery = delivery,
                                ).let { if (viewOnce) it.asSentOnce() else it }
                            },
                        ).getOrThrow()
                    } else {
                        sendEventInternal(
                            conversationId = conversationId,
                            event = event,
                            asyncTransmit = true,
                            localPreviewMessage = { seq, delivery, _ ->
                                BetaMessage(
                                    eventIdHex = eventId,
                                    outboxSequence = seq,
                                    fromMe = true,
                                    senderName = null,
                                    text = words,
                                    fileName = safeName,
                                    fileMimeType = safeMime,
                                    fileSizeLabel = sizeLabel,
                                    isSmallPhoto = noPreview,
                                    fileObjectIdHex = objectId,
                                    fileKeyHex = mediaKeyHex,
                                    fileSha256Hex = shaHex,
                                    mediaMirrors = stored.servers,
                                    createdAtMs = now,
                                    timeLabel = formatTime(now),
                                    expiresAtMs = expiresAt,
                                    delivery = delivery,
                                ).let { if (viewOnce) it.asSentOnce() else it }
                            },
                        ).getOrThrow()
                    }
                }
            }
        } finally {
            rawBytes.fill(0)
        }
    }

    internal fun mediaAad(conversationId: String, objectIdHex: String) = "haydn.media.v1|$conversationId|$objectIdHex".toByteArray(Charsets.UTF_8)

    private class SealedPreview(val idHex: String, val sealed: ByteArray, val photoIdHex: String)

    private fun sealPreview(conversationId: String, photoKey: ByteArray, photo: ByteArray): SealedPreview? {
        val preview = photoPreview(photo) ?: return null
        val address = PreviewAddress(photoKey)
        val padded = MediaBlobPadding.pad(preview)
        val sealed = try {
            PlatformCrypto.aes256GcmEncrypt(address.key, padded, mediaAad(conversationId, address.idHex))
        } finally {
            address.key.fill(0)
            padded.fill(0)
            preview.fill(0)
        }
        return SealedPreview(address.idHex, sealed, PreviewAddress.photoIdHex(photoKey, sealed))
    }

    override suspend fun openOnce(conversationId: String, eventIdHex: String): Result<ByteArray> = withContext(Dispatchers.Default) { openPhotoOnce(conversationId, eventIdHex) }

    override suspend fun loadPhoto(
        groupIdHex: String,
        objectIdHex: String,
        keyHex: String,
        expectedSha256Hex: String,
        mirrorOperators: List<String>,
    ): Result<ByteArray> = withContext(Dispatchers.Default) {
        val preview = runCatching { loadPreview(groupIdHex, objectIdHex, keyHex, mirrorOperators) }
            .onFailure { if (it is CancellationException) throw it }.getOrNull()
        if (preview != null) Result.success(preview)
        else downloadAndDecryptMedia(groupIdHex, objectIdHex, keyHex, expectedSha256Hex, mirrorOperators)
    }

    private suspend fun loadPreview(groupIdHex: String, photoIdHex: String, photoKeyHex: String, servers: List<String>): ByteArray? {
        val photoKey = photoKeyHex.hexToBytes()
        val address = PreviewAddress(photoKey)
        try {
            val cache = stateStore.mediaCache
            val cacheTurn = cache.turn
            val name = "file:${address.idHex}"
            val kept = withContext(Dispatchers.IO) { cache.get(name) }
            // Nothing to save when the whole photo is here already.
            if (kept == null && withContext(Dispatchers.IO) { cache.has("file:$photoIdHex") || stateStore.directFiles.has("file:$photoIdHex") }) return null
            val sealed = kept ?: (relayClient().getEncryptedBlobChecked(address.idHex, servers, null) as? MediaDownloadResult.Ok)?.bytes ?: return null
            if (PreviewAddress.photoIdHex(photoKey, sealed) != photoIdHex) return null
            val padded = PlatformCrypto.aes256GcmDecrypt(address.key, sealed, mediaAad(groupIdHex, address.idHex))
            if (kept == null) withContext(Dispatchers.IO) { cache.put(name, sealed, cacheTurn) }
            return MediaBlobPadding.unpad(padded)
        } finally {
            address.key.fill(0)
            photoKey.fill(0)
        }
    }

    override val siaQuestion = SiaQuestion(PlatformCrypto::nowEpochMillis)

    private val ticketServers = TicketServers()

    private val siaFiles = SiaFiles(
        read = { ticket, sha256, limitMs ->
            SiaNative.read(ticket.text, sha256, HttpRelayClient.MAX_BLOB_BYTES, limitMs, ownNetwork = testBuild && ticket.fromTestServer)
        },
    )

    /** The file straight from the Sia nodes, or `null` when it isn't there, they don't send it or it isn't [allowed]. */
    private suspend fun fromSia(objectIdHex: String, sha256: String, servers: List<String>, afterFailure: Boolean = false, allowed: () -> Boolean): ByteArray? {
        if (!allowed() || !siaFiles.worthTrying()) return null
        val (server, answer) = relayClient().siaTicket(objectIdHex, servers, afterFailure) ?: return null
        val ticket = SiaFiles.ticketOf(answer, server) ?: return null
        // The switch can have been turned on, or a proxy set, while the server answered.
        if (!allowed()) return null
        val file = siaFiles.load(ticket, sha256)
        if (testBuild) android.util.Log.i("HaydnSia", if (file == null) "nodes didn't send a file" else "read ${file.size} bytes from nodes")
        return file
    }

    /** The servers don't send a file, and the person wants to stay hidden from the nodes. Only they can change that. */
    private suspend fun askForSia(objectIdHex: String, sha256: String, servers: List<String>): ByteArray? {
        fun wantsToHide() = bundle.appState.hideFromSia && bundle.appState.socks5ProxyAddress.isBlank()
        // Without a ticket the nodes can't help either.
        if (!wantsToHide() || relayClient().siaTicket(objectIdHex, servers, afterFailure = true) == null) return null
        when (siaQuestion.ask()) {
            SiaAnswer.WAIT -> return null
            SiaAnswer.ALWAYS -> updatePrivacySettings(hideFromSia = false)
            SiaAnswer.ONCE -> Unit
        }
        return fromSia(objectIdHex, sha256, servers, afterFailure = true, allowed = { bundle.appState.socks5ProxyAddress.isBlank() })
    }

    override suspend fun downloadAndDecryptMedia(
        groupIdHex: String,
        objectIdHex: String,
        keyHex: String,
        expectedSha256Hex: String,
        mirrorOperators: List<String>,
        // Reads no chat state, so it must not hold the transaction lock: photos load on their own.
    ): Result<ByteArray> = withContext(Dispatchers.Default) {
        runCatching {
            SpaceChat.of(groupIdHex)?.let { return@runCatching loadSpaceFile(it, objectIdHex, keyHex) }
            // Audit M-06 / R7-M20 / R8-M17: verify SHA-256 INSIDE mirror loop so corrupted mirrors fall through!
            val expectedShaLower = expectedSha256Hex.lowercase()
            require(Regex("^[0-9a-f]{64}$").matches(expectedShaLower)) {
                "Missing or invalid media SHA-256 commitment. Refusing unauthenticated blob."
            }
            val cacheTurn = stateStore.mediaCache.turn
            val cached = withContext(Dispatchers.IO) { stateStore.keptFile(objectIdHex) }
                ?.takeIf { PlatformCrypto.sha256(it).toHexLower() == expectedShaLower }
            val ciphertext = cached ?: fromSia(objectIdHex, expectedShaLower, mirrorOperators, allowed = { bundle.appState.readsFromSia }) ?: when (
                val res = relayClient().getEncryptedBlobChecked(
                    objectIdHex = objectIdHex,
                    mirrorOperators = mirrorOperators,
                    expectedSha256Hex = expectedShaLower,
                )
            ) {
                is MediaDownloadResult.Ok -> res.bytes
                MediaDownloadResult.NotFoundOrExpired ->
                    error(HaydnErrorCopy.FILE_EXPIRED)
                is MediaDownloadResult.Corrupted ->
                    error(res.reason)
                is MediaDownloadResult.Unavailable ->
                    askForSia(objectIdHex, expectedShaLower, mirrorOperators) ?: error(HaydnErrorCopy.FILE_UNAVAILABLE)
            }
            val key = keyHex.hexToBytes()
            val aad = "haydn.media.v1|$groupIdHex|$objectIdHex".toByteArray(Charsets.UTF_8)
            val decrypted = try {
                PlatformCrypto.aes256GcmDecrypt(key, ciphertext, aad)
            } finally {
                key.fill(0)
            }
            // Only what could be opened is worth keeping.
            if (cached == null) withContext(Dispatchers.IO) { stateStore.mediaCache.put("file:$objectIdHex", ciphertext, cacheTurn) }
            MediaBlobPadding.unpad(decrypted)
        }
    }

    override suspend fun searchGifs(query: String, limit: Int): Result<List<GifSearchItem>> =
        runCatching { relayClient().searchGifs(query, limit).items }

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
                val groupMeta = if (isGroup) bundle.smallGroups[conversationId] else null
                val dmMeta = if (!isGroup) {
                    val m = ensureAuthorizedForCall(conversationId)
                    require(m.enrollmentComplete) {
                        "Wait for this chat to finish setting up before starting a call."
                    }
                    m
                } else null

                val turnServers = relayClient().fetchAllTurnCredentials(
                    state.value.meAccountIdHex,
                    proofSigner("GET", "/v1/turn/credentials"),
                )
                val addressServers = addressServersFor(turnServers)
                val callId = PlatformCrypto.randomBytes(16).toHexLower()
                fun hungUp() = synchronized(callSm) { callSm.state.callIdHex } != callId
                val callState = synchronized(callSm) {
                    callSm.startOutgoingMultiTurn(
                        callIdHex = callId,
                        conversationId = conversationId,
                        peerName = convo.title,
                        video = effectiveVideo,
                        hideIpFromContacts = bundle.appState.callsHideIp,
                        turnServers = turnServers,
                        isGroupCall = isGroup,
                        groupParticipants = groupMeta?.memberDisplayNames?.values?.toList().orEmpty(),
                        addressServers = addressServers,
                    ).getOrThrow().also { _activeCall.value = it }
                }

                try {
                    if (isGroup && groupMeta != null) {
                        val meAcct = bundle.appState.meAccountIdHex
                        val peers = groupMeta.memberAccountIds
                            .filter { it != meAcct && findActiveDmMetaForAccount(it) != null }
                        groupCall.startCall(callId, peers)
                        for (peerAcct in peers) {
                            // Without a real offer this person could never be connected.
                            val offerSdp = runCatching {
                                webRtcEngine.createOutgoingOfferSdp(
                                    callIdHex = callId,
                                    peerKey = peerAcct,
                                    video = false,
                                    isGroupCall = true,
                                    iceMode = callState.iceMode,
                                    turnServers = callState.turnServers,
                                    addressServers = callState.addressServers,
                                )
                            }.getOrElse {
                                groupCall.left(callId, peerAcct)
                                continue
                            }
                            check(!hungUp())
                            val offerEvent = HaydnEvent(
                                eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                                createdAtMs = PlatformCrypto.nowEpochMillis(),
                                kind = EventKind.CallOffer(
                                    callIdHex = callId,
                                    video = false,
                                    relayOnly = callState.iceMode == IceTransportMode.RELAY_ONLY,
                                    sdp = offerSdp,
                                ),
                            )
                            sendGroupInnerEvent(
                                groupIdHex = conversationId,
                                innerEvent = offerEvent,
                                action = "call",
                                targetMemberAccountIds = listOf(peerAcct),
                            ).onFailure { groupCall.left(callId, peerAcct) }
                        }
                        check(!groupCall.isEmpty()) { "Nobody in this group can be called right now." }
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
    private suspend fun addressServersFor(turnServers: List<TurnCredentials>): List<String> {
        val app = bundle.appState
        if (app.callsHideIp || app.relayConnected && turnServers.needTcp()) return emptyList()
        val public = if (testBuild) testLines("address-servers") else null
        val found = findAddressServer(relayClient().knownCallServers(), public ?: serverList?.addressServers.orEmpty().map { it.address }, app.meAccountIdHex)
        if (testBuild) android.util.Log.i("HaydnCalls", "finds its address: ${if (found == null) "nowhere" else if (public?.contains(found) == true) "public" else "own"}")
        return listOfNotNull(found)
    }

    /** The same for a file, which never goes through a server for calls. Null if this network lets no phone connect directly. */
    internal suspend fun addressServersForFiles(withoutServers: Boolean): List<String>? {
        // Two emulators only reach each other at an address that the test's own server tells them.
        if (testBuild) testLines("address-servers")?.let { return it }
        if (withoutServers) return addressServersFor(emptyList())
        val turnServers = runCatching { relayClient().fetchAllTurnCredentials(state.value.meAccountIdHex, proofSigner("GET", "/v1/turn/credentials")) }
            .onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
        return if (turnServers.needTcp()) null else addressServersFor(turnServers)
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
                val turnServers = relayClient().fetchAllTurnCredentials(
                    state.value.meAccountIdHex,
                    proofSigner("GET", "/v1/turn/credentials"),
                )
                val addressServers = if (cur.iceMode == IceTransportMode.RELAY_ONLY) emptyList() else addressServersFor(turnServers)
                val accepted = synchronized(callSm) {
                    callSm.acceptIncomingMultiTurn(effectiveVideo, turnServers, callIdHex, addressServers).getOrThrow().also { _activeCall.value = it }
                }
                answering = accepted
                // From here on it can't become a missed call.
                if (bundle.ringing?.callIdHex == callIdHex) commitBundle(bundle.copy(ringing = null))

                val peerKey = if (isGroup) accepted.callerAccountIdHex else dmMeta!!.peerAccountIdHex
                val remoteSdp = accepted.remoteOfferSdp.orEmpty()
                check(remoteSdp.startsWith("v=")) { "The caller's phone sent no connection details." }
                val answerSdp = webRtcEngine.acceptIncomingOfferSdp(
                    callIdHex = accepted.callIdHex,
                    peerKey = peerKey,
                    remoteOfferSdp = remoteSdp,
                    withVideo = effectiveVideo,
                    isGroupCall = isGroup,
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
                if (isGroup) {
                    sendGroupInnerEvent(
                        groupIdHex = convId,
                        innerEvent = answerEvent,
                        action = "call",
                        targetMemberAccountIds = listOf(peerKey).filter { it.isNotBlank() },
                    ).getOrThrow()
                    check(synchronized(callSm) { callSm.state.callIdHex } == callIdHex)
                    joinOthersInCall(accepted, groupCall.answerCall(accepted.callIdHex, caller = peerKey))
                } else {
                    enqueueAndTransmitControlEvent(dmMeta!!, answerEvent)
                }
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
                runCatching { sendGroupInnerEvent(cur.conversationId, endEvent, action = "call") }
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

    internal val spaceNews = SpaceNewsState()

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
            val backupId = backupId(conversationId, eventIdHex)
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
                val added = loadOlderFromSdk(conversationId, pageLimit)
                if (added == 0 && unloadedPages(conversationId).isNotEmpty()) throw IOException("Some older messages can’t be read right now.")
                added
            }
        }

    private fun loadOlderFromSdk(conversationId: String, pageLimit: Int): Int {
        val meta = bundle.conversationMeta[conversationId] ?: return 0
        if (!meta.enrollmentComplete || meta.messageCursor <= 0L) return 0
        val convo = bundle.appState.conversations.firstOrNull { it.id == conversationId } ?: return 0
        val limit = pageLimit.coerceIn(1, 32)
        var endExclusive = earliestDisplayedCursorFor(conversationId, meta, convo)
        if (endExclusive <= 0L) return 0

        val existingIds = (
            convo.messages.map { it.eventIdHex } +
                hydratedOlderMessages[conversationId].orEmpty().map { it.eventIdHex }
            ).toMutableSet()
        val collected = mutableListOf<BetaMessage>()
        // A range can hold only reactions, or only messages that are here already.
        var attempts = 0
        while (endExclusive > 0L && collected.isEmpty() && attempts < 32) {
            val fetchCount = minOf(limit.toLong(), endExclusive).toInt()
            val startAfter = (endExclusive - fetchCount.toLong()).coerceAtLeast(0L)
            val (hydrated, _) = fetchCanonicalMessagesRange(
                meta = meta,
                convo = convo,
                afterCursor = startAfter,
                limit = fetchCount,
            )
            for (m in hydrated) {
                if (existingIds.add(m.eventIdHex)) {
                    collected += m
                }
            }
            endExclusive = startAfter
            attempts++
        }
        hydratedEarliestCursor[conversationId] = endExclusive
        if (collected.isNotEmpty()) {
            val mergedOlder = (collected + hydratedOlderMessages[conversationId].orEmpty())
                .distinctBy { it.eventIdHex }
                .sortedBy { it.createdAtMs }
            hydratedOlderMessages[conversationId] = mergedOlder
        }
        publishUiState(bundle)
        return collected.size
    }

    override suspend fun searchLocalHistory(query: String): List<LocalSearchHit> =
        searchLocalHistoryPaged(query, resumeCursors = emptyMap(), maxPagesPerConversation = 64).hits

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
                        else searchStep(chat, at, isNew = isNew(chat), read = read)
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
     * The messages of [chat] after [at]: the time up to which its pages were read, and from [SDK_PART] on the SDK's cursor.
     * Pages come and go between two steps, so their places in the list would not do. Null when nothing is left. Without
     * [read] it only says whether there is more.
     */
    private fun searchStep(chat: BetaConversation, at: Long, isNew: Boolean, read: Boolean): SearchStep? {
        if (bundle.appState.conversations.firstOrNull { it.id == chat.id }?.isLocked != false) return null
        val hidden = bundle.hiddenMessageIds(chat.id)
        val local = bundle.localHistory[chat.id]
        val pages = if (at < SDK_PART) local?.pages.orEmpty().nextAfter(at) else emptyList()
        if (pages.isNotEmpty()) {
            if (!read) return SearchStep(null, at)
            val messages = pages.flatMap { page ->
                readOrSkip(page.file, unreadHistoryPages) { stateStore.readHistoryPage(chat.id, it) } ?: return SearchStep(null, at)
            }
            return SearchStep(messages.filterNot { it.eventIdHex in hidden }, pages.first().newestAtMs, incomplete = pages.any { it.file in unreadHistoryPages })
        }
        val meta = bundle.conversationMeta[chat.id] ?: return null
        val upTo = local?.sdkUpTo ?: meta.messageCursor
        val cursor = (at - SDK_PART).coerceAtLeast(0L)
        if (!meta.enrollmentComplete || cursor >= upTo) return null
        if (isNew && cursor == 0L && local == null && earliestDisplayedCursorFor(chat.id, meta, chat) <= 0L) return null
        if (!read) return SearchStep(null, at)
        val step = sdkStep(chat.id, cursor, upTo, unreadHistoryPages) { fetchCanonicalMessagesRange(meta, chat, afterCursor = cursor, limit = SDK_ROWS) }
        return SearchStep(step.messages?.filterNot { it.eventIdHex in hidden }, if (step.messages == null) at else SDK_PART + step.next, step.incomplete)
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
        var sdkFrom: Long? = null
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
                    .loadNext(loadedHistoryPages + files) { stateStore.readHistoryPage(conversationId, it) }
                val part = if (page != null) {
                    files += page.file
                    page.messages
                } else {
                    val meta = bundle.conversationMeta[conversationId]?.takeIf { it.enrollmentComplete && it.messageCursor > 0L }
                        ?: return@serializedTx null
                    val end = sdkFrom ?: earliestDisplayedCursorFor(conversationId, meta, chat)
                    if (end <= 0L) return@serializedTx null
                    val count = minOf(32L, end)
                    sdkFrom = end - count
                    fetchCanonicalMessagesRange(meta, chat, afterCursor = end - count, limit = count.toInt()).first
                }
                read += listOf(part)
                if (part.none { it.eventIdHex == eventIdHex }) return@serializedTx SearchStep(null, at + 1)
                forgetOtherHistory(conversationId)
                loadedHistoryPages += files
                // A page that was written again in the meantime was read twice, and the later one counts.
                hydratedOlderMessages[conversationId] = hydratedOlderMessages[conversationId].orEmpty().withOlder(read)
                sdkFrom?.let { hydratedEarliestCursor[conversationId] = minOf(it, hydratedEarliestCursor[conversationId] ?: it) }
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
                    voiceObjectIdHex = k.objectRef.objectId,
                    voiceKeyHex = k.objectRef.keyHex,
                    voiceSha256Hex = k.objectRef.ciphertextSha256Hex,
                    voiceCaption = k.caption,
                    mediaMirrors = k.objectRef.mirrors,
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
                    isSmallPhoto = k.hasNoPreview(),
                    fileObjectIdHex = k.objectRef.objectId,
                    fileKeyHex = k.objectRef.keyHex,
                    fileSha256Hex = k.objectRef.ciphertextSha256Hex,
                    mediaMirrors = k.objectRef.mirrors,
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
            verifiedAtMs = now,
        )
        val updated = bundle.appState.conversations.map { c ->
            if (c.id != conversationId) c
            else c.copy(
                trustStatus = if (fenced) BetaTrustStatus.KEY_CHANGED else BetaTrustStatus.VERIFIED,
                safetyCode = expectedSafety,
                verifiedDateLabel = today,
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
        runCatching { connectGroupMembers() }
        keepSpaceHubsInStep()
        reopenRestoredSpaces()
        joinWaitingSpace()
        sendAllWaitingPosts()
    }

    override suspend fun runP0DeviceSelfTest(): P0SelfTestReport = p0Engine.runP0DeviceSelfTest()

    override suspend fun exportEncryptedKeyBackup(
        passphrase: CharArray,
        explicitWords: List<String>?,
    ): Result<String> = exportEncryptedKeyBackupInternal(passphrase, explicitWords)

    override suspend fun exportEncryptedKeyBackupWithPasskey(
        prfDeriver: HaydnKeyBackup.PasskeyPrfKeyDeriver,
        explicitWords: List<String>?,
    ): Result<String> = exportEncryptedKeyBackupWithPasskeyInternal(prfDeriver, explicitWords)

    override suspend fun importEncryptedKeyBackup(
        rawBackupJson: String,
        passphrase: CharArray,
    ): Result<HaydnKeyBackup.DecryptedKeyBackup> = importEncryptedKeyBackupInternal(rawBackupJson, passphrase)

    override suspend fun importEncryptedKeyBackupWithPasskey(
        rawBackupJson: String,
        prfDeriver: HaydnKeyBackup.PasskeyPrfKeyDeriver,
    ): Result<HaydnKeyBackup.DecryptedKeyBackup> = importEncryptedKeyBackupWithPasskeyInternal(rawBackupJson, prfDeriver)

    override suspend fun syncRecoveryDirectoryNow(): Result<Unit> = serializedTx {
        runCatching {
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
    internal val spaceSessionTokens = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    internal val spaceVaultMutex = Mutex()

    private val spaceVoiceController: SpaceVoiceController by lazy {
        SpaceVoiceController(
            appContext = appContext,
            meAccountProvider = { state.value.meAccountIdHex },
            hideIpProvider = { state.value.callsHideIp },
            socks5Provider = { state.value.socks5ProxyAddress },
            turnCredsProvider = {
                serializedTx { relayClient() }.fetchAllTurnCredentials(state.value.meAccountIdHex, proofSigner("GET", "/v1/turn/credentials"))
            },
            tokenProvider = { hubUrl, acct ->
                spaceClient().obtainSessionToken(hubUrl, acct)
            },
            sfuGrantProvider = { hubUrl, spaceId, channelId ->
                quietly { spaceClient().fetchStageSfuGrant(listOf(hubUrl), state.value.meAccountIdHex, spaceId, channelId).second }
            },
            onAuthRejected = { hubUrl ->
                val hubPrefix = hubUrl.trim().trimEnd('/') + "|"
                spaceSessionTokens.keys.removeIf { it.startsWith(hubPrefix) }
            },
            onVoiceSnapshot = { snap ->
                serializedTx { applySpaceVoiceSnapshotLocked(snap) }
            },
        ).also { voice ->
            controllerScope.launch {
                // A refresh can take a Space or a channel away, for example when its owner deleted it.
                state.map { it.spaces }.distinctUntilChanged { a, b -> a === b }.collect { spaces ->
                    val here = voice.activeVoice.value ?: return@collect
                    val space = spaces.firstOrNull { it.id == here.spaceId }
                    if (space?.manifest?.channels.orEmpty().none { it.channelId == here.channelId }) voice.leave()
                }
            }
        }
    }

    override val activeSpaceVoice: StateFlow<ActiveSpaceVoiceState?>
        get() = spaceVoiceController.activeVoice

    override suspend fun setSpaceHubUrls(urls: List<String>): Result<Unit> = serializedTx {
        runCatching { setSpaceHubUrlsLocked(urls) }
    }

    override suspend fun createSpace(name: String, description: String): Result<BetaSpace> =
        runCatching { createSpaceNow(name, description) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun joinSpace(spaceId: String, inviteCode: String, hubUrl: String?, backupHubUrls: List<String>): Result<BetaSpace> =
        runCatching { joinSpaceNow(spaceId, inviteCode, hubUrl, backupHubUrls) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun sendSpaceMessage(
        spaceId: String,
        channelId: String,
        body: String,
        replyToEventId: String?,
        mentions: List<SpaceMention>,
    ): Result<Unit> = runCatching {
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
        runCatching { changeSpaceLocked(spaceId) { it.withoutPosts(setOf(eventId)) } }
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

    override suspend fun updateSpace(spaceId: String, name: String?, description: String?, icon: ByteArray?): Result<SpaceManifestInfo> =
        runCatching { updateSpaceNow(spaceId, name, description, icon) }.onFailure { if (it is CancellationException) throw it }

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
    ): Result<SpaceManifestInfo> =
        runCatching { updateSpaceChannelNow(spaceId, channelId, name, topic, slowModeSecs, minSendPerm, onlyRoles) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun deleteSpaceChannel(
        spaceId: String,
        channelId: String,
    ): Result<SpaceManifestInfo> =
        runCatching { deleteSpaceChannelNow(spaceId, channelId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun searchSpace(spaceId: String, channelId: String?, query: String): Result<SpaceSearchPage> =
        runCatching { searchSpaceNow(spaceId, channelId, query) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun refreshSpacesAndDigests(): Result<Unit> =
        runCatching { refreshSpacesNow() }.onFailure { if (it is CancellationException) throw it }

    override suspend fun rotateSpaceInviteCode(spaceId: String): Result<SpaceManifestInfo> =
        runCatching { rotateSpaceInviteCodeNow(spaceId) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun streamForegroundSpaceChannel(spaceId: String, channelId: String) {
        streamForegroundSpaceChannelLoop(spaceId, channelId)
    }

    override suspend fun spaceMembers(spaceId: String, cursor: Int): Result<SpaceMembersPage> = runCatching {
        val app = state.value
        val space = app.spaces.single { it.id == spaceId }
        val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(space.activeHubUrl) + space.hubs, emptyList())
        spaceClient().members(hubs, app.meAccountIdHex, spaceId, cursor).second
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
        runCatching { atDesk(spaceId) { (_, hubs, me) -> setTimeout(hubs, me, spaceId, accountIdHex, seconds) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun reportSpaceMessage(spaceId: String, channelId: String, eventId: String, reason: String): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs, me) -> reportMessage(hubs, me, spaceId, channelId, eventId, reason.trim()) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun closeSpaceReport(spaceId: String, reportId: String): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs, me) -> closeReport(hubs, me, spaceId, reportId) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun createSpaceInvite(spaceId: String, hours: Int, uses: Int?): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs, me) -> createInvite(hubs, me, spaceId, hours, uses) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun endSpaceInvite(spaceId: String, code: String): Result<Unit> =
        runCatching { atDesk(spaceId) { (_, hubs, me) -> endInvite(hubs, me, spaceId, code) } }.onFailure { if (it is CancellationException) throw it }

    override suspend fun kickSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        runCatching { kickSpaceMemberNow(spaceId, accountIdHex) }.onFailure { if (it is CancellationException) throw it }

    override suspend fun banSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        runCatching { banSpaceMemberNow(spaceId, accountIdHex) }.onFailure { if (it is CancellationException) throw it }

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

    override suspend fun retryWaitingSpace(spaceId: String): Result<Unit> = notInterrupted { retryWaitingSpaceNow(spaceId) }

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

    override suspend fun changeSpaceHubs(spaceId: String, hubs: List<String>): Result<Unit> = notInterrupted {
        changeSpaceHubsNow(spaceId, hubs)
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

    override suspend fun replicateSpaceToBackupHubs(spaceId: String): Result<Int> = runCatching {
        val space = state.value.spaces.first { it.id == spaceId }
        if (space.hubs.size < 2) 0
        else spaceHubUpkeep.lock.withLock { copyBetweenHubs(space, space.activeHubUrl.ifBlank { space.hubs.first() }) }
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
        /** For a chat over Quilibrium: ask its servers now, instead of what came from the nodes. */
        atServer: () -> Boolean = { false },
    ): CoppiceByteTransport = CoppiceByteTransport { kind, route, req ->
        val one = { request: ByteArray -> exchangeOne(meta, relay, allowEgress, ownerSession, onNoInbox, atServer, kind and 1, route, request) }
        // What goes to the nodes is only written down here, which can't be done at the same time.
        if (kind == 2) exchangeTogether(req, atOnce = if (meta.isOnQuilibrium()) 1 else SERVER_REQUESTS_AT_ONCE, one) else one(req)
    }

    private fun exchangeOne(
        meta: ConversationCryptoMeta, relay: HttpRelayClient, allowEgress: Boolean, ownerSession: Pair<String, String>?,
        onNoInbox: (refused: Boolean) -> Unit, atServer: () -> Boolean, kind: Int, route: ByteArray, req: ByteArray,
    ): ByteArray {
        // Audit H-04, R2-C02, R4-H01: fence delivery egress whenever live OR persisted quarantine is active!
        if (!allowEgress || meta.egressFenced || isConversationFenced(meta.groupIdHex)) {
            throw IOException("Transport egress fenced pending device revocation reconciliation")
        }
        val strictOp = meta.originOperatorUrl.ifEmpty { null }
        return if (kind == 0) {
            val second = meta.secondOperatorUrl.ifEmpty { null }
            fun askServer(request: ByteArray) = relay.exchangeDeliveryBlocking(
                request, strictOp, second,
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
        if (cachedAccountNs == ns) closeCachedAccount()
        block()
    }

    internal fun <T> withAccount(block: (CoppiceAccount) -> T): T = synchronized(accountLock) {
        val ns = currentAccountNamespace()
        val acctId = bundle.appState.meAccountIdHex
        val existing = cachedAccount
        val acct = if (existing != null && cachedAccountNs == ns && cachedAccountIdHex == acctId) {
            existing
        } else {
            closeCachedAccount()
            val cfg = JSONObject()
                .put("version", 1)
                .put("path", accountLeasePath(ns).absolutePath)
                .put("namespace", ns)
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", deploymentHex)
                .put("mode", JSONObject().put("kind", "existing").put("account", acctId))
                .toString()
                .toByteArray(Charsets.UTF_8)
            CoppiceAccount.open(cfg, accountKeyStore(ns)).also { opened ->
                cachedAccount = opened
                cachedAccountNs = ns
                cachedAccountIdHex = acctId
            }
        }
        try {
            block(acct)
        } catch (t: Throwable) {
            // Invalidate cached handle on unexpected native/storage error so the next op reopens cleanly.
            if (t is CoppiceFailure || t is IllegalStateException) {
                closeCachedAccount()
            }
            throw t
        }
    }

    internal fun signHttpRequestProofJson(method: String, target: String, body: ByteArray): JSONObject {
        val stmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing signed account statement" }
        val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
        val metadata = JSONObject()
            .put("statement", JSONObject(stmtJson))
            .put("method", method)
            .put("target", target)
            .put("timestamp", nowSecs)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return withAccount { acct ->
            decodeOk(acct.request(metadata, body)).getJSONObject("proof")
        }
    }

    internal fun signHttpRequestProof(method: String, target: String, body: ByteArray): String {
        val proofJson = signHttpRequestProofJson(method, target, body).toString()
        return Base64.encodeToString(proofJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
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
                        val owner = CoppiceOwner.open(ownerCfg, ownerKs, policy)
                        val ep = try {
                            owner.openEndpoint(epCfg, epKs, delegating)
                        } catch (t: Throwable) {
                            runCatching { owner.close() }
                            throw t
                        }
                        cachedEndpointOwner = owner
                        cachedEndpoint = ep
                    } else {
                        cachedEndpoint = CoppiceEndpoint.open(epCfg, epKs, delegating)
                    }
                } else {
                    cachedEndpoint = CoppiceEndpoint.open(epCfg, epKs, delegating)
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
                return CoppiceOwner.open(ownerCfg, ownerKs, policy).use { owner ->
                    owner.openEndpoint(epCfg, epKs, transport).use(block)
                }
            }
        }
        return CoppiceEndpoint.open(epCfg, epKs, transport).use(block)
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
