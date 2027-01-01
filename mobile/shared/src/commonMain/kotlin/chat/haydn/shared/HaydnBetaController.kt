package chat.haydn.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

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
    val noCallServer: Flow<Unit>

    suspend fun initialize()

    /** While somebody still chooses a name: computes what servers want for a new account, so that nobody waits for it later. */
    suspend fun prepareAccount()
    /** They went back or left the setup. */
    fun forgetPreparedAccount()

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
    ): Result<Unit>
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
        typingIndicatorEnabled: Boolean? = null,
        messagesInAlerts: Boolean? = null,
    )
    /** Whether this app knows any nodes. */
    val canUseQuilibrium: Boolean
    /** Whether a chat still looks on its nodes, also for a while after it was turned off. */
    val readsQuilibrium: Boolean
    suspend fun setAppLockEnabled(enabled: Boolean): Result<Unit>
    /** For a passkey that the phone destroyed. Only works with the words of this account. */
    suspend fun turnOffLostPasskey(words: List<String>): Result<Unit>
    /** Opens restored chats that waited for the 24 recovery words. */
    suspend fun openChatsWithWords(words: List<String>): Result<Unit>
    suspend fun setPasskeyAuthConfig(
        enabled: Boolean,
        label: String = "",
        publicKeyHex: String = "",
    ): Result<Unit>

    // Single-use private invitations
    suspend fun generateSingleUseInvite(): Result<Pair<String, String>>
    /** One of [HaydnAppState.openInvites]. Nobody can use it from then on. */
    suspend fun takeBackInvite(token: String): Result<Unit>
    suspend fun previewInvite(token: String): Result<InvitePreview?>
    /** Fails with [OtherServerException] when the invite's server is unknown and isn't [allowServer]. */
    suspend fun reserveInvite(token: String, introText: String, allowServer: String? = null): Result<Boolean>
    suspend fun acceptContactRequest(request: PendingInviteRequest): Result<String>
    suspend fun declineContactRequest(token: String): Result<Unit>

    // Optional exact-match public handles (opt-in, Falcon RequestProof authenticated)
    suspend fun publishExactHandle(rawHandle: String): Result<String>
    suspend fun unpublishExactHandle(): Result<Unit>
    /** Agrees to [BetaConversation.offeredServer]. */
    suspend fun useOfferedServer(conversationId: String): Result<Unit>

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
    suspend fun markRead(conversationId: String)
    /** Audit R7-M19: track whether a thread screen is actually visible in foreground (separate from activeConversationId). */
    fun setForegroundThread(conversationId: String?)
    /** When the user leaves the app. Android can end it then, and comes back to the chat that was open. */
    fun saveOpenChat()
    /** Opens the chat for notes, and makes it the first time. */
    suspend fun openNotes(): Result<Unit>
    suspend fun createSmallGroup(title: String, memberConversationIds: List<String>): Result<String>
    /** Only for whoever made the group. */
    suspend fun renameGroup(groupId: String, title: String): Result<Unit>
    suspend fun addToGroup(groupId: String, conversationIds: List<String>): Result<Unit>
    suspend fun removeFromGroup(groupId: String, account: String): Result<Unit>
    /** Closes it for everybody if this account made it. */
    suspend fun leaveGroup(groupId: String): Result<Unit>
    /** Here, in the backup and this side of it on servers. A group is left first, and if that isn't possible, nothing is deleted. */
    suspend fun deleteChat(conversationId: String): Result<Unit>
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

    /**
     * A photo to show, at first blurry and then sharper. On mobile data only its beginning comes, unless [isOpened]: then
     * nothing that [PhotoNow.isWhole] follows.
     */
    fun loadPhoto(conversationId: String, photo: ChatFile, isOpened: Boolean = false): Flow<PhotoNow>

    /** By message, how many percent of a large file are through, while it moves. */
    val largeFileProgress: StateFlow<Map<String, Int>>

    /** A file over 7 MB. [read] fills the given part of the array, and says how much it got. Returns once this phone has its own encrypted copy. */
    suspend fun sendLargeFile(
        conversationId: String, displayName: String, mimeType: String, sizeBytes: Long, caption: String = "", video: VideoLook? = null,
        read: suspend (ByteArray, Int, Int) -> Int,
    ): Result<Unit>

    /** Gets it now, or as soon as the other phone is there. */
    suspend fun getLargeFile(eventIdHex: String): Result<Unit>

    /** Gives a file that is [LargeFileState.HERE] to [write], part by part. */
    suspend fun readLargeFile(eventIdHex: String, write: (ByteArray) -> Unit): Result<Unit>

    /** The same for a player, which jumps around in it. Whoever called this closes it. */
    suspend fun openLargeFile(eventIdHex: String): Result<PieceReader>

    /** The whole content. Each part is checked against the list of the file before it is decrypted. */
    suspend fun loadFile(conversationId: String, file: ChatFile): Result<ByteArray>

    /**
     * Search or fetch trending GIFs strictly via the configured Haydn relay (zero direct third-party calls), with relay provider
     * metadata (e.g. `"local"` offline test mode). [pos] is where an earlier answer says that more follow.
     */
    suspend fun searchGifsPage(query: String, limit: Int = 20, pos: String? = null): Result<GifSearchResponse>

    /** Fetch a relay-proxied GIF binary strictly from `/v1/gifs/...` on the configured relay origin. [again]: the copy on this phone is broken. */
    suspend fun downloadRelayGif(pathOrUrl: String, again: Boolean = false): Result<ByteArray>

    /** Add or remove a GIF from local favorites. Returns true when now favorited. */
    suspend fun toggleFavoriteGif(gif: GifSearchItem): Result<Boolean>

    // WebRTC + TURN encrypted voice/video calls (1:1 audio+video; group audio-only)
    val webRtcEglContext: Any?
    fun attachLocalVideoSink(sink: Any?)
    /** The same for one of the others in a group call. */
    fun attachPeerVideoSink(account: String, sink: Any?)
    fun attachRemoteVideoSink(sink: Any?)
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
    suspend fun muteChat(conversationId: String, muted: Boolean): Result<Unit>
    suspend fun pinChat(conversationId: String, pinned: Boolean): Result<Unit>
    suspend fun markUnread(conversationId: String): Result<Unit>
    /** Only a chat with one person. It is archived, and nothing from them arrives until they are unblocked. */
    suspend fun blockContact(conversationId: String, blocked: Boolean): Result<Unit>

    /** Also those who only asked by username, and never had a chat with this account. */
    fun blockedPeople(): List<BlockedPerson>

    suspend fun unblockPerson(accountIdHex: String): Result<Unit>
    suspend fun setDisappearingTimer(conversationId: String, seconds: Int): Result<Unit>
    /** Audit Codex R9-M12: bounded older-history paging from canonical native Coppice SQLite (respecting local hiding). */
    suspend fun loadOlderMessages(conversationId: String, pageLimit: Int = 32): Result<Int>
    /** Audit Codex R11-M10: resumable canonical history search reporting exact truncation status & resume cursors. */
    suspend fun searchLocalHistoryPaged(
        query: String,
        resumeCursors: Map<String, Long> = emptyMap(),
        maxPagesPerConversation: Int = 64,
    ): LocalSearchResult
    /** Audit Codex R11-M10: hydrate older canonical history until [eventIdHex] is loaded in [conversationId] (for search jump). */
    suspend fun ensureMessageLoadedInThread(conversationId: String, eventIdHex: String): Result<Boolean>
    /** Audit Codex R11-M06: cold-reload protected state and report whether an uncertain send eventId was committed. */
    suspend fun reconcileUncertainSendEvent(conversationId: String, eventIdHex: String): Result<Boolean>
    suspend fun markContactVerified(conversationId: String)
    suspend fun startReplacementChat(oldConversationId: String): Result<String>
    suspend fun syncNow(): Result<Unit>

    // Layer 1: Password-encrypted `.haydn-backup` identity key export/import
    suspend fun exportEncryptedKeyBackup(
        passphrase: CharArray,
        explicitWords: List<String>? = null,
    ): Result<String>

    suspend fun importEncryptedKeyBackup(
        rawBackupJson: String,
        passphrase: CharArray,
    ): Result<HaydnKeyBackup.DecryptedKeyBackup>

    // Layer 2: Zero-knowledge encrypted recovery directory
    suspend fun syncRecoveryDirectoryNow(): Result<Unit>

    // Layer 3: Encrypted message archive (on unless the user turns it off)
    suspend fun setMessageBackupEnabled(enabled: Boolean): Result<Unit>
    /** Fails when no server could be checked. */
    suspend fun backupMessageArchiveNow(): Result<MessageBackupResult>
    /** The user no longer waits for messages that a restore couldn't get. */
    suspend fun stopRestoringMessages(): Result<Unit>

    // Seed-free multi-device & browser linking (AGENTS.md §2.6 — 24-word seed NEVER leaves the phone!)
    suspend fun startDeviceLinkSession(): Result<DeviceLinkSession>
    suspend fun pollDeviceLinkSession(): Result<CompanionLinkRequest?>
    suspend fun approveDeviceLinkRequest(recoveryWords: List<String>? = null): Result<LinkedDeviceInfo>
    suspend fun cancelDeviceLinkSession()
    suspend fun revokeLinkedDevice(deviceIdHex: String, recoveryWords: List<String>? = null): Result<Unit>

    /**
     * Deletes the account on every server, with the Spaces it owns, and then everything on this phone. If a server
     * doesn't confirm it, the phone keeps everything and [HaydnAppState.accountDeletion] names it. It deletes nothing if
     * the account owns a Space that isn't in [agreedSpaces]. That is null when trying again.
     */
    suspend fun deleteAccount(agreedSpaces: Set<String>?): Result<Unit>
    /** Erases an account on this phone that can't be opened any more, for somebody who has no recovery words. */
    suspend fun startOver(): Result<Unit>
    /** True while [deleteAccount] asks the servers. */
    val deletingAccount: StateFlow<Boolean>
    /** Erases this phone although some servers didn't confirm the deletion. */
    suspend fun eraseThisPhone(): Result<Unit>
    /** Only while no server has deleted it. Asks those again that gave no clear answer, and fails if they don't say. */
    suspend fun keepAccount()

    // Zero-SPOF Multi-Hub Spaces (Quilibrium control plane + federated haydn-space-node hubs)
    val activeSpaceVoice: StateFlow<ActiveSpaceVoiceState?>
    suspend fun setSpaceHubUrls(urls: List<String>): Result<Unit>
    /** Who may create Spaces on the server at [hub], or bring one there. Null if it needn't be said, or the server doesn't say it. */
    suspend fun whoCreatesSpaces(hub: String): SpaceCreators?
    /**
     * [myName] is the user's name in the Space. Without it, the usual one. [code] is for a server that only takes new Spaces
     * with one. Without the right one this fails with a [SpaceCodeException].
     */
    suspend fun createSpace(name: String, description: String = "", myName: String? = null, code: String = ""): Result<BetaSpace>
    /** [backupHubUrls] are only asked when the hub at [hubUrl] doesn't answer. */
    suspend fun joinSpace(
        spaceId: String, inviteCode: String, hubUrl: String? = null, backupHubUrls: List<String> = emptyList(), myName: String? = null,
    ): Result<BetaSpace>
    /** Done as soon as the post is saved. It is among the Space's `waitingPosts` until its hub has it. */
    suspend fun sendSpaceMessage(
        spaceId: String,
        channelId: String,
        body: String,
        replyToEventId: String? = null,
        mentions: List<SpaceMention> = emptyList(),
    ): Result<Unit>
    suspend fun setSpaceAlerts(spaceId: String, alerts: SpaceAlerts): Result<Unit>
    /** Members with a name that starts like [typed]. */
    suspend fun findSpaceMembers(spaceId: String, typed: String): Result<List<SpaceMemberInfo>>
    /** Sends a post again that the hub turned down. */
    suspend fun retrySpacePost(spaceId: String, eventId: String): Result<Unit>
    suspend fun discardSpacePost(spaceId: String, eventId: String): Result<Unit>
    suspend fun loadOlderSpaceMessages(spaceId: String, channelId: String, beforeSeq: Long, limit: Int = 50): Result<Int>
    /** [found] is the message as a search shows it, which may not be loaded. */
    suspend fun editSpaceMessage(
        spaceId: String, channelId: String, eventId: String, newBody: String, found: SpaceMessageInfo? = null,
    ): Result<SpaceMessageInfo>
    suspend fun deleteSpaceMessage(spaceId: String, channelId: String, eventId: String): Result<SpaceMessageInfo>
    suspend fun toggleSpaceMessagePin(spaceId: String, channelId: String, eventId: String, pinned: Boolean): Result<SpaceMessageInfo>
    suspend fun fetchSpacePinnedMessages(spaceId: String, channelId: String): Result<List<SpaceMessageInfo>>
    /** [found] is the message as a search shows it, which may not be loaded. */
    suspend fun toggleSpaceMessageReaction(
        spaceId: String, channelId: String, eventId: String, emoji: String, found: SpaceMessageInfo? = null,
    ): Result<SpaceMessageInfo>
    suspend fun createSpaceChannel(
        spaceId: String,
        channelId: String,
        name: String,
        topic: String,
        kind: SpaceChannelKind,
        privacyTier: SpaceChannelPrivacyTier,
        /** Who gets in. Empty means everybody. */
        onlyRoles: List<String> = emptyList(),
    ): Result<SpaceManifestInfo>
    /** A small picture from `profilePicture`, or null for none any more. Everybody this account chats with gets it. */
    suspend fun setProfilePicture(picture: ByteArray?): Result<Unit>

    /** One of [HaydnAppState.pictures], or null if it is lost. */
    suspend fun profilePicture(id: String): ByteArray?

    /** Whether the members of a Space, and its servers, see the profile picture of this account. */
    suspend fun showPictureInSpace(spaceId: String, show: Boolean): Result<Unit>

    /** The pictures that these members chose to show in a Space. Without a connection, those that this phone has seen. */
    suspend fun spacePictures(spaceId: String, accounts: Set<String>): SpacePictures

    /** Another name, description or icon for a Space, or how long new members wait before they can send files. Null leaves it as it is, and an empty [icon] takes it away. */
    suspend fun updateSpace(
        spaceId: String, name: String? = null, description: String? = null, icon: ByteArray? = null, newMembersWaitHours: Int? = null,
    ): Result<SpaceManifestInfo>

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
        keepFilesDays: Int? = null,
    ): Result<SpaceManifestInfo>
    suspend fun deleteSpaceChannel(spaceId: String, channelId: String): Result<SpaceManifestInfo>
    /** Searches text and author names in one channel, or in every channel the member can read when [channelId] is null. */
    suspend fun searchSpace(spaceId: String, channelId: String?, query: String): Result<SpaceSearchPage>
    /** Asks for news of the [open] Space, and of the others once a minute. Without one, it asks for all. */
    suspend fun refreshSpacesAndDigests(open: String? = null): Result<Unit>
    /** A new link, and the end of all invites that would have ended by themselves. */
    suspend fun replaceSpaceInvites(spaceId: String): Result<Unit>
    suspend fun rotateSpaceInviteCode(spaceId: String): Result<SpaceManifestInfo>
    suspend fun streamForegroundSpaceChannel(spaceId: String, channelId: String)
    suspend fun spaceMembers(spaceId: String, cursor: Int): Result<SpaceMembersPage>
    suspend fun upsertSpaceRole(spaceId: String, role: SpaceRoleInfo): Result<SpaceManifestInfo>
    /** Also takes it from everybody who has it. */
    suspend fun deleteSpaceRole(spaceId: String, roleId: String): Result<SpaceManifestInfo>
    suspend fun assignSpaceMemberRoles(spaceId: String, targetAccountIdHex: String, roleIds: List<String>): Result<SpaceManifestInfo>
    suspend fun kickSpaceMember(spaceId: String, accountIdHex: String): Result<Unit>
    /** [deleteFiles]: also their photos and files, but not those of pinned messages. */
    suspend fun banSpaceMember(spaceId: String, accountIdHex: String, deleteFiles: Boolean = false): Result<Unit>
    suspend fun unbanSpaceMember(spaceId: String, accountIdHex: String): Result<Unit>
    /** For moderators, and the invites for those who can invite. */
    suspend fun spaceDesk(spaceId: String): Result<SpaceDesk>
    /** They can only read for so long. 0 ends it. */
    suspend fun setSpaceTimeout(spaceId: String, accountIdHex: String, seconds: Long): Result<Unit>
    suspend fun reportSpaceMessage(spaceId: String, channelId: String, eventId: String, reason: String): Result<Unit>
    suspend fun closeSpaceReport(spaceId: String, reportId: String): Result<Unit>
    /** An invite that ends by itself, and for only so many people if [uses] says so. */
    suspend fun createSpaceInvite(spaceId: String, hours: Int, uses: Int?): Result<Unit>
    suspend fun endSpaceInvite(spaceId: String, code: String): Result<Unit>
    suspend fun leaveSpace(spaceId: String): Result<Unit>
    suspend fun transferSpaceOwner(spaceId: String, newOwnerAccountIdHex: String): Result<SpaceManifestInfo>
    /** For its owner: deletes the Space on all of its hubs. */
    suspend fun deleteSpace(spaceId: String): Result<Unit>
    /** Only on this phone. For when leaving or deleting failed with [SpaceHubSilentException], and for [HaydnAppState.waitingSpaces]. */
    suspend fun forgetSpace(spaceId: String): Result<Unit>
    /** Joins the Space chosen while setting up the account now, instead of some hours later. */
    suspend fun joinChosenSpace(): Result<Unit>
    /** Opens all [HaydnAppState.waitingSpaces] now, instead of over some hours. */
    suspend fun openWaitingSpaces(): Result<Unit>
    /** Asks the server of one of the [HaydnAppState.waitingSpaces] now. */
    suspend fun retryWaitingSpace(spaceId: String): Result<Unit>
    /** The user has seen that a Space is gone. */
    suspend fun acknowledgeDeletedSpace(spaceId: String)
    suspend fun acknowledgeRequestNotSent()
    /** For its owner: the hubs a Space is on from now on, the main one first. [code] is for one that is new, see [createSpace]. */
    suspend fun changeSpaceHubs(spaceId: String, hubs: List<String>, code: String = ""): Result<Unit>
    /** The user agrees to the hubs that the Space's owner added. */
    suspend fun useOfferedSpaceHubs(spaceId: String, hubs: List<String>): Result<Unit>
    // Phase 2: Live Audio-Only Voice Channels (strictly zero video on hosted Spaces)
    suspend fun joinSpaceVoice(spaceId: String, channelId: String, channelName: String): Result<Unit>
    suspend fun leaveSpaceVoice()
    fun toggleSpaceVoiceMute()
    fun toggleSpaceVoiceSpeaker()
    suspend fun refreshSpaceVoice(spaceId: String): Result<SpaceVoiceSnapshot>
    // Phase 7: Large Audio Stages (Speaker/Listener, Hand-Raise, Mod Mute) & Quilibrium Manifest Anchor
    fun raiseSpaceVoiceHand(raised: Boolean)
    suspend fun setSpaceVoiceRole(
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        role: VoiceStageRole,
    ): Result<Unit>
    suspend fun modMuteSpaceVoice(
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        muted: Boolean,
    ): Result<Unit>
    suspend fun refreshSpaceAnchor(spaceId: String): Result<SpaceAnchorStatusInfo>
    suspend fun publishSpaceManifestAnchor(spaceId: String): Result<SpaceManifestAnchorInfo>
    // Phase 3: Real Coppice PQ E2EE backing for PrivateVault channels
    suspend fun activateSpacePrivateVault(
        spaceId: String,
        channelId: String,
        memberConversationIds: List<String> = emptyList(),
    ): Result<String>
    /** Links the group in [BetaSpace.offeredVaultByChannel] to its channel, once the user agreed. */
    suspend fun useOfferedVault(spaceId: String, channelId: String): Result<Unit>
}

data class BlockedPerson(val accountIdHex: String, val name: String)
