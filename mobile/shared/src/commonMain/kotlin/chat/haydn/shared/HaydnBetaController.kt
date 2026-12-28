package chat.haydn.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/** What a message backup did. [serversNotReached] don't have it as it is now. */
data class MessageBackupResult(
    val newMessages: Int,
    val serversNotReached: Int = 0,
    /** Some older messages on this phone couldn't be read. */
    val unreadHistory: Boolean = false,
    /** Something has to go into the backup or change there, but a part of it couldn't be read. */
    val changesWait: Boolean = false,
)

/**
 * Shared KMP controller interface for all Haydn Beta user actions:
 * - Invitation-first onboarding, single-use invites, optional exact-match public handles
 * - Post-quantum 1:1 DMs & small managed groups
 * - Voice notes, encrypted file attachments (with EXIF strip & SHA-256 verification), reactions, replies
 * - End-to-end encrypted WebRTC + TURN voice/video calls (strict RELAY_ONLY when IP hiding is on)
 * - Progressive recovery (isolated Keystore slot wiped on confirm), safety-code verification, local search
 */
interface HaydnBetaController {
    val state: StateFlow<HaydnAppState>
    val activeCall: StateFlow<ActiveCallState>

    /** A call ended because it had to go through a server for calls, and none answered. */
    val noCallServer: Flow<Unit> get() = emptyFlow()

    suspend fun initialize()

    suspend fun completeOnboarding(
        displayName: String,
        restoreWords: List<String>? = null,
        inviteToken: String? = null,
        introText: String? = null,
        relayUrls: List<String>? = null,
        revokeOtherDevicesOnRestore: Boolean = false,
        forceResetCorruptedStorage: Boolean = false,
        publicUsername: String? = null,
        /** Link to a Space that the new account joins as soon as its server answers. */
        spaceToJoin: String? = null,
    ): Result<Unit>

    /** Changes the name for future invites and requests. Public username updates remain explicit. */
    suspend fun updateDisplayName(newName: String): Result<Unit>
    suspend fun updateRelayUrls(urls: List<String>): Result<Unit>
    suspend fun updateNetworkPrivacyConfig(
        socks5ProxyAddress: String? = null,
        ohttpGatewayUrl: String? = null,
        pinnedTeeMeasurements: List<String>? = null,
    ): Result<Unit> = Result.success(Unit)
    suspend fun updatePrivacySettings(
        hideIpFromContacts: Boolean? = null,
        genericLockscreenAlerts: Boolean? = null,
        readReceiptsEnabled: Boolean? = null,
        showChatPrivacyBanner: Boolean? = null,
        stayConnected: Boolean? = null,
        keepChatsOnTwoServers: Boolean? = null,
        tellAboutPhotoPlaces: Boolean? = null,
        askBeforeFiles: Boolean? = null,
        messagesOverQuilibrium: Boolean? = null,
        hideFromSia: Boolean? = null,
        typingIndicatorEnabled: Boolean? = null,
        messagesInAlerts: Boolean? = null,
    )
    /** Asks what to do while the servers don't send a file and "Hide from Sia nodes" is on. */
    val siaQuestion: SiaQuestion? get() = null
    /** Whether this app knows any nodes. */
    val canUseQuilibrium: Boolean get() = false
    /** Whether a chat still looks on its nodes, also for a while after it was turned off. */
    val readsQuilibrium: Boolean get() = false
    suspend fun setAppLockEnabled(enabled: Boolean): Result<Unit> = Result.success(Unit)
    /** For a passkey that the phone destroyed. Only works with the words of this account. */
    suspend fun turnOffLostPasskey(words: List<String>): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun setPasskeyAuthConfig(
        enabled: Boolean,
        label: String = "",
        publicKeyHex: String = "",
    ): Result<Unit> = Result.success(Unit)

    // Single-use private invitations
    suspend fun generateSingleUseInvite(): Result<Pair<String, String>>
    suspend fun previewInvite(token: String): Result<InvitePreview?>
    /** Fails with [OtherServerException] when the invite's server is unknown and isn't [allowServer]. */
    suspend fun reserveInvite(token: String, introText: String, allowServer: String? = null): Result<Boolean>
    suspend fun acceptContactRequest(request: PendingInviteRequest): Result<String>
    suspend fun declineContactRequest(token: String): Result<Unit>

    // Optional exact-match public handles (opt-in, Falcon RequestProof authenticated)
    suspend fun publishExactHandle(rawHandle: String): Result<String>
    suspend fun unpublishExactHandle(): Result<Unit>
    suspend fun lookupExactHandle(rawHandle: String): Result<ExactHandleLookup?>
    /** Agrees to [BetaConversation.offeredServer]. */
    suspend fun useOfferedServer(conversationId: String): Result<Unit> = Result.failure(UnsupportedOperationException())

    /** [rawHandle] can be on another server. Fails with [OtherServerException] when that is unknown and isn't [allowServer]. */
    suspend fun sendHandleContactRequest(rawHandle: String, introText: String, allowServer: String? = null): Result<Boolean>
    suspend fun decideHandleRequest(
        request: PendingHandleRequest,
        accept: Boolean,
        blockSender: Boolean = false,
    ): Result<String?>

    // Conversations, small groups & messaging
    suspend fun selectConversation(conversationId: String)
    /** For a chat that is shown somewhere else than in [setForegroundThread], like a vault. */
    suspend fun markRead(conversationId: String) = Unit
    /** Audit R7-M19: track whether a thread screen is actually visible in foreground (separate from activeConversationId). */
    fun setForegroundThread(conversationId: String?)
    /** When the user leaves the app. Android can end it then, and comes back to the chat that was open. */
    fun saveOpenChat() = Unit
    /** Opens the chat for notes, and makes it the first time. */
    suspend fun openNotes(): Result<Unit>
    suspend fun createSmallGroup(title: String, memberConversationIds: List<String>): Result<String>
    suspend fun sendText(conversationId: String, body: String, replyToEventIdHex: String? = null): Result<Unit>
    suspend fun sendReaction(conversationId: String, targetEventIdHex: String, emoji: String?): Result<Unit>
    suspend fun sendVoiceNote(
        conversationId: String,
        audioBytes: ByteArray,
        durationMs: Int,
        waveform: List<Int>,
        caption: String? = null,
    ): Result<Unit>
    suspend fun sendFile(
        conversationId: String,
        displayName: String,
        mimeType: String,
        rawBytes: ByteArray,
        /** Shown with it. Not in a Space, where text is a post of its own. */
        caption: String = "",
        viewOnce: Boolean = false,
    ): Result<Unit>

    /** The content of a photo that can be viewed once. From then on it is gone, on both phones. */
    suspend fun openOnce(conversationId: String, eventIdHex: String): Result<ByteArray>

    /** A photo to show in the chat: its small preview, or the whole photo if there is none. */
    suspend fun loadPhoto(
        groupIdHex: String,
        objectIdHex: String,
        keyHex: String,
        expectedSha256Hex: String,
        mirrorOperators: List<String>,
    ): Result<ByteArray> = downloadAndDecryptMedia(groupIdHex, objectIdHex, keyHex, expectedSha256Hex, mirrorOperators)

    /** Download, verify mandatory SHA-256 commitment, and AES-256-GCM decrypt a received encrypted media blob. */
    suspend fun downloadAndDecryptMedia(
        groupIdHex: String,
        objectIdHex: String,
        keyHex: String,
        expectedSha256Hex: String,
        mirrorOperators: List<String> = emptyList(),
    ): Result<ByteArray>

    /** Search or fetch trending GIFs strictly via the configured Haydn relay (zero direct third-party calls). */
    suspend fun searchGifs(query: String, limit: Int = 20): Result<List<GifSearchItem>> =
        Result.success(emptyList())

    /** The same with relay provider metadata (e.g. `"local"` offline test mode). [pos] is where an earlier answer says that more follow. */
    suspend fun searchGifsPage(query: String, limit: Int = 20, pos: String? = null): Result<GifSearchResponse> =
        searchGifs(query, limit).map { GifSearchResponse(items = it) }

    /** Fetch a relay-proxied GIF binary strictly from `/v1/gifs/...` on the configured relay origin. [again]: the copy on this phone is broken. */
    suspend fun downloadRelayGif(pathOrUrl: String, again: Boolean = false): Result<ByteArray> =
        Result.failure(UnsupportedOperationException("GIF proxy unavailable"))

    /** Add or remove a GIF from local favorites. Returns true when now favorited. */
    suspend fun toggleFavoriteGif(gif: GifSearchItem): Result<Boolean> =
        Result.success(false)

    // WebRTC + TURN encrypted voice/video calls (1:1 audio+video; group audio-only)
    val webRtcEglContext: Any? get() = null
    fun attachLocalVideoSink(sink: Any?) = Unit
    /** The same for one of the others in a group call. */
    fun attachPeerVideoSink(account: String, sink: Any?)
    fun attachRemoteVideoSink(sink: Any?) = Unit
    suspend fun startCall(conversationId: String, video: Boolean): Result<ActiveCallState>
    /** Fails if [callIdHex] is over by the time this gets its turn, also when another call rings by then. */
    suspend fun answerIncomingCall(callIdHex: String, withVideo: Boolean): Result<ActiveCallState>
    /** Ends [callIdHex] and leaves any other call alone. Without it, ends whatever call there is. */
    suspend fun endActiveCall(reason: String = "hangup", callIdHex: String? = null)
    fun toggleCallMute()
    fun toggleCallSpeaker()
    fun toggleCallVideo()
    fun toggleCallCamera()

    // Trust, recovery, history & lifecycle
    suspend fun readPendingRecoveryWords(): List<String>
    suspend fun confirmRecoveryWordsSaved()
    /** Another text for a message of my own, also on the phones of the others. */
    suspend fun editMessage(conversationId: String, eventIdHex: String, text: String): Result<Unit>

    /** Takes a message of my own away from everyone in the chat. */
    suspend fun deleteForEveryone(conversationId: String, eventIdHex: String): Result<Unit>

    suspend fun hideMessageLocally(conversationId: String, eventIdHex: String)
    /** Sets the timer for new messages for everyone in the chat. 0 turns it off. */
    suspend fun muteChat(conversationId: String, muted: Boolean): Result<Unit> = Result.success(Unit)
    suspend fun pinChat(conversationId: String, pinned: Boolean): Result<Unit> = Result.success(Unit)
    suspend fun markUnread(conversationId: String): Result<Unit> = Result.success(Unit)
    /** Only a chat with one person. It is archived, and nothing from them arrives until they are unblocked. */
    suspend fun blockContact(conversationId: String, blocked: Boolean): Result<Unit> = Result.success(Unit)

    /** Also those who only asked by username, and never had a chat with this account. */
    fun blockedPeople(): List<BlockedPerson> = emptyList()

    suspend fun unblockPerson(accountIdHex: String): Result<Unit> = Result.success(Unit)
    suspend fun setDisappearingTimer(conversationId: String, seconds: Int): Result<Unit>
    /** Audit Codex R9-M12: bounded older-history paging from canonical native Coppice SQLite (respecting local hiding). */
    suspend fun loadOlderMessages(conversationId: String, pageLimit: Int = 32): Result<Int> = Result.success(0)
    /** Audit Codex R9-M12: bounded local search hydrated across canonical native history when compacted. */
    suspend fun searchLocalHistory(query: String): List<LocalSearchHit> = state.value.searchVisibleMessages(query)
    /** Audit Codex R11-M10: resumable canonical history search reporting exact truncation status & resume cursors. */
    suspend fun searchLocalHistoryPaged(
        query: String,
        resumeCursors: Map<String, Long> = emptyMap(),
        maxPagesPerConversation: Int = 64,
    ): LocalSearchResult = LocalSearchResult(hits = searchLocalHistory(query), truncated = false)
    /** Audit Codex R11-M10: hydrate older canonical history until [eventIdHex] is loaded in [conversationId] (for search jump). */
    suspend fun ensureMessageLoadedInThread(conversationId: String, eventIdHex: String): Result<Boolean> = Result.success(true)
    /** Audit Codex R11-M06: cold-reload protected state and report whether an uncertain send eventId was committed. */
    suspend fun reconcileUncertainSendEvent(conversationId: String, eventIdHex: String): Result<Boolean> = Result.success(false)
    suspend fun markContactVerified(conversationId: String)
    suspend fun startReplacementChat(oldConversationId: String): Result<String>
    suspend fun syncNow(): Result<Unit>
    suspend fun runP0DeviceSelfTest(): P0SelfTestReport

    // Layer 1: Password-encrypted & Passkey-PRF `.haydn-backup` identity key export/import
    suspend fun exportEncryptedKeyBackup(
        passphrase: CharArray,
        explicitWords: List<String>? = null,
    ): Result<String> = Result.failure(UnsupportedOperationException())

    suspend fun exportEncryptedKeyBackupWithPasskey(
        prfDeriver: HaydnKeyBackup.PasskeyPrfKeyDeriver,
        explicitWords: List<String>? = null,
    ): Result<String> = Result.failure(UnsupportedOperationException())

    suspend fun importEncryptedKeyBackup(
        rawBackupJson: String,
        passphrase: CharArray,
    ): Result<HaydnKeyBackup.DecryptedKeyBackup> = Result.failure(UnsupportedOperationException())

    suspend fun importEncryptedKeyBackupWithPasskey(
        rawBackupJson: String,
        prfDeriver: HaydnKeyBackup.PasskeyPrfKeyDeriver,
    ): Result<HaydnKeyBackup.DecryptedKeyBackup> = Result.failure(UnsupportedOperationException())

    // Layer 2: Zero-knowledge encrypted recovery directory
    suspend fun syncRecoveryDirectoryNow(): Result<Unit> = Result.success(Unit)

    // Layer 3: Encrypted message archive (on unless the user turns it off)
    suspend fun setMessageBackupEnabled(enabled: Boolean): Result<Unit> = Result.success(Unit)
    /** Fails when no server could be checked. */
    suspend fun backupMessageArchiveNow(): Result<MessageBackupResult> = Result.success(MessageBackupResult(0))
    /** The user no longer waits for messages that a restore couldn't get. */
    suspend fun stopRestoringMessages(): Result<Unit> = Result.success(Unit)

    // Seed-free multi-device & browser linking (AGENTS.md §2.6 — 24-word seed NEVER leaves the phone!)
    suspend fun startDeviceLinkSession(): Result<DeviceLinkSession> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun pollDeviceLinkSession(): Result<CompanionLinkRequest?> = Result.success(null)
    suspend fun approveDeviceLinkRequest(recoveryWords: List<String>? = null): Result<LinkedDeviceInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun cancelDeviceLinkSession() = Unit
    suspend fun revokeLinkedDevice(deviceIdHex: String, recoveryWords: List<String>? = null): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))

    /**
     * Deletes the account on every server, with the Spaces it owns, and then everything on this phone. If a server
     * doesn't confirm it, the phone keeps everything and [HaydnAppState.accountDeletion] names it. It deletes nothing if
     * the account owns a Space that isn't in [agreedSpaces]. That is null when trying again.
     */
    suspend fun deleteAccount(agreedSpaces: Set<String>?): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Erases an account on this phone that can't be opened any more, for somebody who has no recovery words. */
    suspend fun startOver(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** True while [deleteAccount] asks the servers. */
    val deletingAccount: StateFlow<Boolean> get() = MutableStateFlow(false)
    /** Erases this phone although some servers didn't confirm the deletion. */
    suspend fun eraseThisPhone(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Only while no server has deleted it. Asks those again that gave no clear answer, and fails if they don't say. */
    suspend fun keepAccount() = Unit

    // Zero-SPOF Multi-Hub Spaces (Quilibrium control plane + federated haydn-space-node hubs)
    val activeSpaceVoice: StateFlow<ActiveSpaceVoiceState?> get() = MutableStateFlow(null)
    suspend fun setSpaceHubUrls(urls: List<String>): Result<Unit> = Result.success(Unit)
    suspend fun createSpace(name: String, description: String = ""): Result<BetaSpace> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** [backupHubUrls] are only asked when the hub at [hubUrl] doesn't answer. */
    suspend fun joinSpace(spaceId: String, inviteCode: String, hubUrl: String? = null, backupHubUrls: List<String> = emptyList()): Result<BetaSpace> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Done as soon as the post is saved. It is among the Space's `waitingPosts` until its hub has it. */
    suspend fun sendSpaceMessage(
        spaceId: String,
        channelId: String,
        body: String,
        replyToEventId: String? = null,
        mentions: List<SpaceMention> = emptyList(),
    ): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun setSpaceAlerts(spaceId: String, alerts: SpaceAlerts): Result<Unit> = Result.success(Unit)
    /** Members with a name that starts like [typed], but an older hub answers with the first of all members. */
    suspend fun findSpaceMembers(spaceId: String, typed: String): Result<List<SpaceMemberInfo>> = Result.success(emptyList())
    /** Sends a post again that the hub turned down. */
    suspend fun retrySpacePost(spaceId: String, eventId: String): Result<Unit> = Result.success(Unit)
    suspend fun discardSpacePost(spaceId: String, eventId: String): Result<Unit> = Result.success(Unit)
    suspend fun loadOlderSpaceMessages(spaceId: String, channelId: String, beforeSeq: Long, limit: Int = 50): Result<Int> =
        Result.success(0)
    /** [found] is the message as a search shows it, which may not be loaded. */
    suspend fun editSpaceMessage(
        spaceId: String, channelId: String, eventId: String, newBody: String, found: SpaceMessageInfo? = null,
    ): Result<SpaceMessageInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun deleteSpaceMessage(spaceId: String, channelId: String, eventId: String): Result<SpaceMessageInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun toggleSpaceMessagePin(spaceId: String, channelId: String, eventId: String, pinned: Boolean): Result<SpaceMessageInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun fetchSpacePinnedMessages(spaceId: String, channelId: String): Result<List<SpaceMessageInfo>> =
        Result.success(emptyList())
    /** [found] is the message as a search shows it, which may not be loaded. */
    suspend fun toggleSpaceMessageReaction(
        spaceId: String, channelId: String, eventId: String, emoji: String, found: SpaceMessageInfo? = null,
    ): Result<SpaceMessageInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun createSpaceChannel(
        spaceId: String,
        channelId: String,
        name: String,
        topic: String,
        kind: SpaceChannelKind,
        privacyTier: SpaceChannelPrivacyTier,
        /** Who gets in. Empty means everybody. */
        onlyRoles: List<String> = emptyList(),
    ): Result<SpaceManifestInfo> = Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** A small picture from `profilePicture`, or null for none any more. Everybody this account chats with gets it. */
    suspend fun setProfilePicture(picture: ByteArray?): Result<Unit>

    /** One of [HaydnAppState.pictures], or null if it is lost. */
    suspend fun profilePicture(id: String): ByteArray?

    /** Whether the members of a Space, and its servers, see the profile picture of this account. */
    suspend fun showPictureInSpace(spaceId: String, show: Boolean): Result<Unit>

    /** The pictures that these members chose to show in a Space. Without a connection, those that this phone has seen. */
    suspend fun spacePictures(spaceId: String, accounts: Set<String>): Map<String, ByteArray>

    /** Another name, description or icon for a Space. Null leaves it as it is, and an empty [icon] takes it away. */
    suspend fun updateSpace(spaceId: String, name: String?, description: String?, icon: ByteArray?): Result<SpaceManifestInfo>

    /** The icon of a Space, or null if it has none or no server has it. */
    suspend fun spaceIcon(spaceId: String): ByteArray?

    /** Shows the channels in this order, each under its category. */
    suspend fun sortSpaceChannels(spaceId: String, channels: List<PlacedChannel>): Result<SpaceManifestInfo>

    suspend fun updateSpaceChannel(
        spaceId: String,
        channelId: String,
        name: String? = null,
        topic: String? = null,
        slowModeSecs: Int? = null,
        /** What somebody needs to post there. */
        minSendPerm: Long? = null,
        /** Who gets in. An empty list opens it for everybody. */
        onlyRoles: List<String>? = null,
    ): Result<SpaceManifestInfo> = Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun deleteSpaceChannel(spaceId: String, channelId: String): Result<SpaceManifestInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Searches text and author names in one channel, or in every channel the member can read when [channelId] is null. */
    suspend fun searchSpace(spaceId: String, channelId: String?, query: String): Result<SpaceSearchPage> =
        Result.success(SpaceSearchPage())
    suspend fun refreshSpacesAndDigests(): Result<Unit> = Result.success(Unit)
    suspend fun rotateSpaceInviteCode(spaceId: String): Result<SpaceManifestInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun streamForegroundSpaceChannel(spaceId: String, channelId: String) = Unit
    suspend fun spaceMembers(spaceId: String, cursor: Int): Result<SpaceMembersPage> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun upsertSpaceRole(spaceId: String, role: SpaceRoleInfo): Result<SpaceManifestInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Also takes it from everybody who has it. */
    suspend fun deleteSpaceRole(spaceId: String, roleId: String): Result<SpaceManifestInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun assignSpaceMemberRoles(spaceId: String, targetAccountIdHex: String, roleIds: List<String>): Result<SpaceManifestInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun kickSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun banSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun unbanSpaceMember(spaceId: String, accountIdHex: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** For moderators, and the invites for those who can invite. */
    suspend fun spaceDesk(spaceId: String): Result<SpaceDesk> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** They can only read for so long. 0 ends it. */
    suspend fun setSpaceTimeout(spaceId: String, accountIdHex: String, seconds: Long): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun reportSpaceMessage(spaceId: String, channelId: String, eventId: String, reason: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun closeSpaceReport(spaceId: String, reportId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** An invite that ends by itself, and for only so many people if [uses] says so. */
    suspend fun createSpaceInvite(spaceId: String, hours: Int, uses: Int?): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun endSpaceInvite(spaceId: String, code: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun leaveSpace(spaceId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun transferSpaceOwner(spaceId: String, newOwnerAccountIdHex: String): Result<SpaceManifestInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** For its owner: deletes the Space on all of its hubs. */
    suspend fun deleteSpace(spaceId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Only on this phone. For when leaving or deleting failed with [SpaceHubSilentException], and for [HaydnAppState.waitingSpaces]. */
    suspend fun forgetSpace(spaceId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Asks the server of one of the [HaydnAppState.waitingSpaces] now. */
    suspend fun retryWaitingSpace(spaceId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** The user has seen that a Space is gone. */
    suspend fun acknowledgeDeletedSpace(spaceId: String) = Unit
    suspend fun acknowledgeRequestNotSent() = Unit
    /** For its owner: the hubs a Space is on from now on, the main one first. */
    suspend fun changeSpaceHubs(spaceId: String, hubs: List<String>): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** The user agrees to the hubs that the Space's owner added. */
    suspend fun useOfferedSpaceHubs(spaceId: String, hubs: List<String>): Result<Unit> = Result.success(Unit)
    // Phase 2: Live Audio-Only Voice Channels (strictly zero video on hosted Spaces)
    suspend fun joinSpaceVoice(spaceId: String, channelId: String, channelName: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun leaveSpaceVoice() = Unit
    fun toggleSpaceVoiceMute() = Unit
    fun toggleSpaceVoiceSpeaker() = Unit
    suspend fun refreshSpaceVoice(spaceId: String): Result<SpaceVoiceSnapshot> =
        Result.success(SpaceVoiceSnapshot(spaceId))
    // Phase 7: Large Audio Stages (Speaker/Listener, Hand-Raise, Mod Mute) & Quilibrium Manifest Anchor
    fun raiseSpaceVoiceHand(raised: Boolean) = Unit
    suspend fun setSpaceVoiceRole(
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        role: VoiceStageRole,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun modMuteSpaceVoice(
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        muted: Boolean,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun refreshSpaceAnchor(spaceId: String): Result<SpaceAnchorStatusInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    suspend fun publishSpaceManifestAnchor(spaceId: String): Result<SpaceManifestAnchorInfo> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    // Phase 3: Real Coppice PQ E2EE backing for PrivateVault channels
    suspend fun activateSpacePrivateVault(
        spaceId: String,
        channelId: String,
        memberConversationIds: List<String> = emptyList(),
    ): Result<String> = Result.failure(UnsupportedOperationException("Not supported on this platform"))
    /** Links the group in [BetaSpace.offeredVaultByChannel] to its channel, once the user agreed. */
    suspend fun useOfferedVault(spaceId: String, channelId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported on this platform"))
    // Phase 5: Zero-SPOF Standby Hub Replication
    suspend fun replicateSpaceToBackupHubs(spaceId: String): Result<Int> =
        Result.success(0)
}

data class BlockedPerson(val accountIdHex: String, val name: String)
