package chat.haydn.shared

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Pure-KMP models, Merkle membership verifier, and Zero-SPOF multi-hub failover policy
 * for Haydn Spaces (matching `services/haydn-space-node` byte-for-byte).
 */
@Serializable(SpaceChannelPrivacyTier.Reader::class)
enum class SpaceChannelPrivacyTier {
    @SerialName("public_signed")
    PUBLIC_SIGNED,

    @SerialName("members_only")
    MEMBERS_ONLY,

    @SerialName("private_vault")
    PRIVATE_VAULT,

    /** From a newer app. Nobody here can tell who reads such a channel, so it stays closed. */
    @SerialName("unknown")
    UNKNOWN;

    internal object Reader : KSerializer<SpaceChannelPrivacyTier> by orUnknown(
        "chat.haydn.SpaceChannelPrivacyTier", UNKNOWN,
        mapOf("public_signed" to PUBLIC_SIGNED, "members_only" to MEMBERS_ONLY, "private_vault" to PRIVATE_VAULT),
    )

}

/** For a channel of a kind that came after this version of the app. */
const val NEWER_CHANNEL: String = "This version can’t show this channel. Update Haydn to use it."

/** The same settings are read again after an update of the app, which may now understand more channels. */
internal fun SpaceManifestInfo.isNewsFor(known: SpaceManifestInfo): Boolean =
    manifestRevision > known.manifestRevision ||
        manifestRevision == known.manifestRevision && channels.count { it.needsUpdate } < known.channels.count { it.needsUpdate }

/** One new value must not make a whole list of Spaces unreadable. */
private fun <T : Enum<T>> orUnknown(name: String, unknown: T, values: Map<String, T>) = object : KSerializer<T> {
    override val descriptor = PrimitiveSerialDescriptor(name, PrimitiveKind.STRING)
    override fun deserialize(decoder: Decoder): T = values[decoder.decodeString()] ?: unknown
    override fun serialize(encoder: Encoder, value: T) =
        encoder.encodeString(values.entries.firstOrNull { it.value == value }?.key ?: "unknown")
}

@Serializable(SpaceChannelKind.Reader::class)
enum class SpaceChannelKind {
    @SerialName("text")
    TEXT,

    /** Hosted Spaces support Audio-Only Stage channels (video is excluded on hosted Spaces). */
    @SerialName("audio_stage")
    AUDIO_STAGE,

    /** From a newer app. */
    @SerialName("unknown")
    UNKNOWN;

    internal object Reader : KSerializer<SpaceChannelKind> by orUnknown(
        "chat.haydn.SpaceChannelKind", UNKNOWN, mapOf("text" to TEXT, "audio_stage" to AUDIO_STAGE),
    )
}

@Serializable
data class SpaceRoleInfo(
    @SerialName("role_id") val roleId: String,
    val name: String,
    val permissions: Long,
    val position: Int = 0,
)

/** Files of such a channel don't make room for newer ones. */
const val FILES_FOREVER = 36_500

/** Whether files stay for a shorter time with [to] than with [from]. 0 is as long as there is room, which comes right after forever. */
fun isShorterForFiles(from: Int, to: Int): Boolean {
    fun rank(days: Int) = when (days) { FILES_FOREVER -> Int.MAX_VALUE; 0 -> Int.MAX_VALUE - 1; else -> days }
    return rank(to) < rank(from)
}

/** What counts at this moment. */
fun SpaceChannelInfo.keptDays(nowMs: Long): Int =
    if (keepFilesFromMs > nowMs && isShorterForFiles(keepFilesBefore, keepFilesDays)) keepFilesBefore else keepFilesDays

@Serializable
data class SpaceChannelInfo(
    @SerialName("channel_id") val channelId: String,
    val name: String,
    val topic: String = "",
    val kind: SpaceChannelKind = SpaceChannelKind.TEXT,
    @SerialName("privacy_tier") val privacyTier: SpaceChannelPrivacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED,
    @SerialName("min_read_perm") val minReadPerm: Long = 1L,
    @SerialName("min_send_perm") val minSendPerm: Long = 2L,
    @SerialName("coppice_group_id_hex") val coppiceGroupIdHex: String? = null,
    @SerialName("slow_mode_secs") val slowModeSecs: Int = 0,
    /** Channels with the same one are shown together under it. */
    val category: String = "",
    /** The hub sends the channels in order. This only counts for the anchor. */
    val position: Int = 0,
    /** Only people with one of these roles, and admins, get in. Empty means everybody. */
    @SerialName("only_roles") val onlyRoles: List<String> = emptyList(),
    /** For how many days its photos and files stay, or [FILES_FOREVER]. 0 means as long as the Space has room. */
    @SerialName("keep_files_days") val keepFilesDays: Int = 0,
    /** Until then [keepFilesBefore] counts, because the new time is shorter. */
    @SerialName("keep_files_from_ms") val keepFilesFromMs: Long = 0,
    @SerialName("keep_files_before") val keepFilesBefore: Int = 0,
    val unreadCount: Int = 0,
    /** How many of those are for this account. */
    val unreadMentions: Int = 0,
    val lastPreview: String = "",
    val lastSeq: Long = 0L,
) {
    val hostedText: Boolean
        get() = kind == SpaceChannelKind.TEXT && privacyTier != SpaceChannelPrivacyTier.PRIVATE_VAULT && !needsUpdate

    /** Something about it came after this version of the app. */
    val needsUpdate: Boolean
        get() = kind == SpaceChannelKind.UNKNOWN || privacyTier == SpaceChannelPrivacyTier.UNKNOWN
}

/** A channel and the category it goes under, if any. */
@Serializable
data class PlacedChannel(@SerialName("channel_id") val channelId: String, val category: String = "")

@Serializable
data class SpaceMemberInfo(
    @SerialName("account_id_hex") val accountIdHex: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("role_ids") val roleIds: List<String> = emptyList(),
    @SerialName("joined_at_ms") val joinedAtMs: Long = 0L,
    val banned: Boolean = false,
)

@Serializable
data class SpaceMembersPage(
    val members: List<SpaceMemberInfo>,
    @SerialName("next_cursor") val nextCursor: Int? = null,
    /** This account, on every page. */
    val me: SpaceMemberInfo,
    /** On the first page, for those who can lift a ban. */
    val banned: List<SpaceMemberInfo>,
    /** Until when this account can only read here. 0 if it can write. */
    @SerialName("my_timeout_ms") val myTimeoutMs: Long = 0,
)

/** What moderators see: who can only read for a while, what was done, what was reported, and invites that end. */
@Serializable
data class SpaceDesk(
    /** Until when, by account. */
    val timeouts: Map<String, Long> = emptyMap(),
    /** The newest is the first. */
    val log: List<Entry> = emptyList(),
    val reports: List<Report> = emptyList(),
    val invites: List<Invite> = emptyList(),
    /** Of the people in it who are still in the Space or banned from it. */
    val names: Map<String, String> = emptyMap(),
) {
    /** Whom [entry] is about. Newer hubs write down the name of somebody who was removed. */
    fun nameOf(entry: Entry): String? = names[entry.whom] ?: entry.detail.takeIf { entry.what == "kick" && it.isNotBlank() }

    @Serializable
    data class Entry(
        @SerialName("at_ms") val atMs: Long,
        val by: String,
        /** Newer hubs may know more words than this app. */
        val what: String,
        val whom: String = "",
        @SerialName("channel_id") val channelId: String = "",
        val detail: String = "",
    )

    @Serializable
    data class Report(
        val id: String,
        @SerialName("at_ms") val atMs: Long,
        @SerialName("channel_id") val channelId: String,
        @SerialName("event_id") val eventId: String,
        val from: String,
        val author: String,
        val reason: String = "",
        val body: String = "",
        val deleted: Boolean = false,
    )

    @Serializable
    data class Invite(
        val code: String,
        val by: String,
        @SerialName("ends_ms") val endsMs: Long,
        /** How many more people can use it. Null means as many as want to. */
        val left: Int? = null,
        /** The hub that knows it. Backups don't. */
        val hub: String = "",
    )
}

@Serializable
data class SpaceManifestInfo(
    @SerialName("space_id") val spaceId: String,
    val name: String,
    val description: String = "",
    @SerialName("invite_code") val inviteCode: String = "",
    @SerialName("manifest_revision") val manifestRevision: Long = 1L,
    @SerialName("previous_manifest_hash") val previousManifestHash: String = "",
    @SerialName("founder_account_hex") val founderAccountHex: String = "",
    @SerialName("admin_accounts") val adminAccounts: List<String> = emptyList(),
    @SerialName("approval_threshold") val approvalThreshold: Int = 1,
    @SerialName("active_hubs") val activeHubs: List<String> = emptyList(),
    val roles: List<SpaceRoleInfo> = emptyList(),
    val channels: List<SpaceChannelInfo> = emptyList(),
    @SerialName("membership_root_hex") val membershipRootHex: String = "",
    @SerialName("revocation_root_hex") val revocationRootHex: String = "",
    @SerialName("member_count") val memberCount: Long = 1L,
    @SerialName("updated_at_ms") val updatedAtMs: Long = 0L,
    /** The hash of a picture that the hub has. */
    val icon: String = "",
    /** How long somebody who just joined can't send files. Moderators can. */
    @SerialName("new_members_wait_hours") val newMembersWaitHours: Int = 0,
) {
    /** Hubs leave both out for anybody who isn't in the Space. */
    val isForMember get() = inviteCode.isNotEmpty() || adminAccounts.isNotEmpty()
}

/** A Space its owner deleted, until the user has seen that and every hub has done it. */
@Serializable
data class DeletedSpace(
    val id: String,
    val name: String,
    val byMe: Boolean = false,
    /** Hubs that haven't confirmed it. Only the owner's phone can ask them again. */
    val waitingFor: List<String> = emptyList(),
    val seen: Boolean = false,
    /** For a hub that missed that this account became the owner. The hubs that knew it have deleted the Space. */
    val ownerProof: String = "",
)

/** Nobody confirmed that this account left a Space or deleted it. The user can still take it off this phone. */
class SpaceHubSilentException(userMessage: String) : NotDoneException(userMessage)

/** Moves to another Space if the open one is gone. */
internal fun HaydnAppState.withActiveSpaceIn(spaces: List<BetaSpace>): HaydnAppState =
    if (spaces.any { it.id == activeSpaceId }) this else copy(activeSpaceId = spaces.firstOrNull()?.id)

/** If it isn't known which hubs still have to do it, those are asked that this user wanted it from. */
internal fun HaydnAppState.withoutDeletedSpace(spaceId: String, waitingFor: List<String>? = null): HaydnAppState {
    val space = spaces.firstOrNull { it.id == spaceId } ?: return this
    val left = spaces.filterNot { it.id == spaceId }
    val byMe = space.isMine
    val waiting = waitingFor ?: if (byMe && space.deletionAsked) space.hubsWithCopy else emptyList()
    val note = DeletedSpace(spaceId, space.name, byMe, waiting, ownerProof = if (waiting.isEmpty()) "" else space.ownerProof)
    return copy(spaces = left, deletedSpaces = deletedSpaces.filterNot { it.id == spaceId } + note).withActiveSpaceIn(left)
}

/** How often Spaces are asked for news that aren't on the screen. */
internal const val OTHER_SPACES_MS = 60_000L

/** Which Spaces to ask now. The [open] one each time, or all of them if it is null. A new one never waits. */
internal fun List<BetaSpace>.toAsk(open: String?, askedAtMs: Map<String, Long>, nowMs: Long): List<BetaSpace> = filter { space ->
    if (open == null || space.id == open) return@filter true
    // The Haydn Space from the setup isn't asked by itself. PRIVACY.md says so.
    if (space.isQuietFromSetup && space.alertsNow == SpaceAlerts.NONE) return@filter false
    val asked = askedAtMs[space.id]
    asked == null || nowMs - asked !in 0 until OTHER_SPACES_MS
}

/** Seven days. Without this, members never learn of a move once the main hub is gone for good. */
private const val MAIN_GONE_MS = 7 * 24 * 3_600_000L

/** What the hubs said about the Spaces that were here when they were [asked]. */
internal class SpacesRefresh(asked: List<BetaSpace>) {
    private val asked = asked.associateBy { it.id }
    val newer = mutableMapOf<String, Pair<String, SpaceManifestInfo>>()
    /** By Space, then by channel. */
    val digests = mutableMapOf<String, MutableMap<String, SpaceDigestInfo>>()
    /** This account isn't in them any more. */
    val removed = mutableSetOf<String>()
    /** Those of them that their owner deleted. */
    val deleted = mutableSetOf<String>()
    /** Whether their main hub said that they are over for this account, whatever the others say. */
    val overOnMain = mutableMapOf<String, Boolean>()
    /** Their hub doesn't know them any more, but this one has a copy with this account in it. */
    val movedTo = mutableMapOf<String, String>()

    /** Much can have happened [now]. */
    fun takenInto(now: HaydnAppState): HaydnAppState {
        val gone = mutableListOf<String>()
        val spaces = now.spaces.mapNotNull { sp ->
            // Moved to another hub, joined or left meanwhile: these answers are not about it.
            val before = asked[sp.id]?.takeIf { it.activeHubUrl == sp.activeHubUrl } ?: return@mapNotNull sp
            if (sp.id in removed) {
                // Joining again changes the settings. If something else did, the next refresh finds out.
                if (sp.manifest.manifestRevision != before.manifest.manifestRevision) return@mapNotNull sp
                gone += sp.id
                return@mapNotNull null
            }
            movedTo[sp.id]?.let { return@mapNotNull sp.onHub(it) }
            val next = newer[sp.id]?.takeIf { (hub, manifest) -> sp.hasNews(hub, manifest) }
                ?.let { (hub, manifest) -> sp.takingSettings(hub, manifest) } ?: sp
            // The count of a channel that was read meanwhile is out of date.
            next.copy(isOverOnMain = overOnMain[sp.id] ?: next.isOverOnMain).withDigests(digests[sp.id].orEmpty().filterKeys { sp.seenSeqByChannel[it] == before.seenSeqByChannel[it] })
        }
        val noted = gone.filter { it in deleted }.fold(now) { app, id -> app.withoutDeletedSpace(id) }
        return noted.copy(spaces = spaces).withActiveSpaceIn(spaces)
    }
}

/** Changes a note, and drops it once nothing is left to do or to say. */
internal fun HaydnAppState.updateDeletedSpace(spaceId: String, change: (DeletedSpace) -> DeletedSpace): HaydnAppState =
    copy(deletedSpaces = deletedSpaces.map { if (it.id == spaceId) change(it) else it }.filterNot { it.seen && it.waitingFor.isEmpty() })

/** Its owner can move a Space, but can't make this phone contact a hub that its user never agreed to. */
internal fun HaydnAppState.followingSpaceOwners(before: HaydnAppState): HaydnAppState {
    if (spaces.isEmpty()) return this
    val known = SpaceHubFailoverPolicy.orderedCandidateHubs(spaceHubUrls + relayUrls + spaces.flatMap { it.agreedHubs.orEmpty() }, emptyList())
    val saved = before.spaces.associateBy { it.id }
    return copy(spaces = spaces.map { space -> space.followingOwner(saved[space.id]) { it in known || socks5ProxyAddress.isNotBlank() }.withoutReplacedChannels(saved[space.id]) })
}

const val MAX_SPACE_HUBS = 5

/** A photo, video or file in a channel. It goes straight to the hub, so it can be larger than in a chat. `files.rs` on the hub has the same limit. */
const val MAX_SPACE_FILE_BYTES = 20 * 1024 * 1024

/** Notes stay on this phone, so only its memory sets a limit: a file is encrypted there as a whole. */
const val MAX_NOTE_FILE_BYTES = MAX_SPACE_FILE_BYTES

private const val SPACE_CHANNEL_ROOM = 4_000_000
private const val ALL_CHANNELS_ROOM = 12_000_000

private val SpaceMessageInfo.room: Long
    get() = 500 + body.savedLength + authorName.savedLength + authorRoleIds.sumOf { it.length } + authorSignatureHex.length +
        mentions.sumOf { it.account.length + it.name.savedLength } + files.sumOf { 100 + it.id.length + it.info.savedLength } + reactions.entries.sumOf { (emoji, who) -> emoji.savedLength + who.sumOf { it.length } }

private fun List<SpaceMessageInfo>.newestIn(room: Int): List<SpaceMessageInfo> {
    var left = room.toLong()
    val fit = size - 1 - indexOfLast { left -= it.room; left < 0 }
    return if (fit == size) this else takeLast(fit)
}

/** Everything is read at each start, so a hub that sends huge messages must not fill the phone. The hub still has the older ones. */
internal fun HaydnAppState.withSpaceMessagesInRoom(before: HaydnAppState): HaydnAppState {
    val known = before.spaces.associateBy { it.id }
    if (spaces.all { it.messagesByChannel === known[it.id]?.messagesByChannel }) return this
    val channels = spaces.sumOf { it.messagesByChannel.size }
    val used = spaces.sumOf { it.roomByChannel.values.sum() }
    val room = if (used <= ALL_CHANNELS_ROOM) SPACE_CHANNEL_ROOM else minOf(SPACE_CHANNEL_ROOM, (ALL_CHANNELS_ROOM - SPACE_CHANNEL_ROOM) / channels)
    return copy(spaces = spaces.map { space ->
        val fitted = space.messagesByChannel.mapValues { (id, list) ->
            // With many channels, little is left for each. The one on the screen still has to scroll.
            val most = if (space.id == activeSpaceId && id == activeSpaceChannelId) SPACE_CHANNEL_ROOM else room
            if (space.roomByChannel.getValue(id) <= most) list else list.newestIn(most)
        }
        if (fitted.all { (id, list) -> list === space.messagesByChannel[id] }) space else space.copy(messagesByChannel = fitted)
    })
}

/** Of one channel, for somebody who scrolls up. */
const val MAX_LOADED_SPACE_MESSAGES = 5_000

/** Puts a page before what is here of a channel. Null if there is no room for any of it. */
internal fun HaydnAppState.withOlderMessages(spaceId: String, channelId: String, older: List<SpaceMessageInfo>): HaydnAppState? {
    fun HaydnAppState.held() = spaces.firstOrNull { it.id == spaceId }?.messagesByChannel?.get(channelId).orEmpty()
    val merged = (older + held()).distinctBy { it.seq }.sortedBy { it.seq }.takeLast(MAX_LOADED_SPACE_MESSAGES)
    return copy(spaces = spaces.map { if (it.id == spaceId) it.copy(messagesByChannel = it.messagesByChannel + (channelId to merged)) else it })
        .withSpaceMessagesInRoom(this).takeIf { it.held().size > held().size }
}

/** The account's name, as far as a hub takes it. */
val HaydnAppState.nameInSpaces: String get() = DisplayNamePolicy.clean(meName) ?: "Member"

/** Never the usual name where the user chose another one. */
fun HaydnAppState.nameIn(space: BetaSpace?): String = space?.myName?.ifEmpty { null } ?: nameInSpaces

/** Newest matches first. When not [complete], there may be older matches than these. */
@Serializable
data class SpaceSearchPage(
    val events: List<SpaceMessageInfo> = emptyList(),
    val complete: Boolean = true,
)

@Serializable
data class SpaceMessageInfo(
    val seq: Long,
    @SerialName("space_id") val spaceId: String,
    @SerialName("channel_id") val channelId: String,
    @SerialName("event_id") val eventId: String,
    @SerialName("author_account_hex") val authorAccountHex: String,
    @SerialName("author_name") val authorName: String,
    @SerialName("author_role_ids") val authorRoleIds: List<String> = emptyList(),
    @SerialName("created_at_ms") val createdAtMs: Long = 0L,
    val body: String,
    @SerialName("privacy_tier") val privacyTier: SpaceChannelPrivacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED,
    @SerialName("author_signature_hex") val authorSignatureHex: String = "",
    @SerialName("reply_to_event_id") val replyToEventId: String? = null,
    @SerialName("edited_at_ms") val editedAtMs: Long? = null,
    val deleted: Boolean = false,
    val pinned: Boolean = false,
    val reactions: Map<String, List<String>> = emptyMap(),
    /** Whether the hub found the author's signature under this text. */
    @SerialName("signature_verified") val signatureVerified: Boolean = false,
    val mentions: List<SpaceMention> = emptyList(),
    val files: List<SpacePostFile> = emptyList(),
) {
    /** In a channel where people sign what they write, this one only has the word of whoever copied it to the hub. */
    val lacksSignature: Boolean get() = !signatureVerified && privacyTier == SpaceChannelPrivacyTier.PUBLIC_SIGNED && !deleted
}

/** New messages of a channel, and changes to older ones. A hub counts the two apart. */
@Serializable
data class SpaceEventsPage(
    val events: List<SpaceMessageInfo>,
    val changes: List<SpaceMessageInfo>,
    @SerialName("changes_until") val changesUntil: Long,
    @SerialName("latest_change") val latestChange: Long,
    @SerialName("latest_seq") val latestSeq: Long,
)

/** Brings what the phone has of a channel up to date, page by page. */
internal class SpaceCatchUp(held: List<SpaceMessageInfo>, private val heldSeq: Long, private val heldChange: Long?) {
    private val messages = held.associateByTo(LinkedHashMap()) { it.eventId }
    private val bySeq = held.associateBy { it.seq }
    private var pages = 0
    var seq = heldSeq
        private set

    /** Where the next page starts. The last message is asked for again, which shows whether the channel is still the same. */
    val after: Long get() = if (pages == 0 && heldSeq in bySeq) heldSeq - 1 else seq
    var change = heldChange ?: 0L
        private set

    /** Whether [next] has to be asked for more. */
    var isDone = false
        private set

    /**
     * Adds an answer. False means that the newest page is needed instead: the hub lost something, too much is
     * missing or can't be read there, this phone doesn't know yet which changes it has seen, or somebody made the
     * channel anew.
     */
    fun add(page: SpaceEventsPage): Boolean {
        if (page.events.any { new -> bySeq[new.seq].let { it != null && it.eventId != new.eventId } }) return false
        val latestSeq = page.latestSeq
        if (heldChange == null || latestSeq < heldSeq || page.latestChange < heldChange || latestSeq - seq > MOST) {
            return false
        }
        val before = seq to change
        for (message in page.events) {
            // Something from before the messages that are here would leave a gap behind it.
            if (message.seq > heldSeq || message.eventId in messages) messages[message.eventId] = message
            seq = maxOf(seq, message.seq)
        }
        for (message in page.changes) if (message.eventId in messages) messages[message.eventId] = message
        change = maxOf(change, page.changesUntil)
        val isLast = seq >= latestSeq && change >= page.latestChange
        if (!isLast && before == seq to change) {
            // The hub may not be able to read the messages in between. The newest page goes past them.
            if (seq < latestSeq) return false
            isDone = true
        } else isDone = isLast
        return isDone || ++pages < MOST_PAGES
    }

    fun messages(most: Int): List<SpaceMessageInfo> =
        messages.values.distinctBy { it.seq }.sortedBy { it.seq }.takeLast(most)

    companion object {
        const val PAGE = 50
        /** With more than this missing, the newest page is quicker, and older ones load when somebody scrolls up. */
        const val MOST = 200L
        const val MOST_PAGES = 8
    }
}

@Serializable
enum class VoiceStageRole {
    @SerialName("speaker")
    SPEAKER,

    @SerialName("listener")
    LISTENER,
}

@Serializable
data class SpaceVoiceParticipant(
    @SerialName("account_id_hex") val accountIdHex: String,
    @SerialName("display_name") val displayName: String,
    val muted: Boolean = false,
    val speaking: Boolean = false,
    @SerialName("joined_at_ms") val joinedAtMs: Long = 0L,
    val role: VoiceStageRole = VoiceStageRole.SPEAKER,
    @SerialName("hand_raised") val handRaised: Boolean = false,
    @SerialName("muted_by_mod") val mutedByMod: Boolean = false,
    /** Also by a role. */
    val admin: Boolean = false,
)

@Serializable
data class SpaceVoiceSnapshot(
    @SerialName("space_id") val spaceId: String,
    val channels: Map<String, List<SpaceVoiceParticipant>> = emptyMap(),
)

data class ActiveSpaceVoiceState(
    val spaceId: String,
    val channelId: String,
    val channelName: String,
    val muted: Boolean = false,
    val speakerOn: Boolean = true,
    val connectedPeers: Int = 0,
    val relayOnlyEnforced: Boolean = true,
    val transportLive: Boolean = false,
    val statusLabel: String = "Connecting...",
    val myRole: VoiceStageRole = VoiceStageRole.SPEAKER,
    val handRaised: Boolean = false,
    val mutedByMod: Boolean = false,
    val sfuMode: Boolean = false,
    val speakerCount: Int = 0,
    val listenerCount: Int = 0,
)

/** Why there is no connection to a voice channel, and none will be tried again. */
const val VOICE_ROOM_FULL = "This room is full"
const val VOICE_NOT_LET_IN = "Couldn’t join this room"

/** Whether somebody is in a voice channel of a Space, and not turned away, removed or paused. */
val ActiveSpaceVoiceState?.isIn: Boolean get() = this != null &&
    statusLabel !in listOf(VOICE_ROOM_FULL, VOICE_NOT_LET_IN, "Removed from stage", "Paused: IP hiding turned on")

@Serializable
data class SpaceSfuGrantInfo(
    val mode: String,
    @SerialName("sfu_url") val sfuUrl: String? = null,
    val token: String? = null,
    @SerialName("room_name") val roomName: String,
    val role: VoiceStageRole = VoiceStageRole.LISTENER,
    @SerialName("can_publish_audio") val canPublishAudio: Boolean = false,
    @SerialName("can_publish_video") val canPublishVideo: Boolean = false,
    @SerialName("speaker_limit") val speakerLimit: Int = 8,
    @SerialName("listener_limit") val listenerLimit: Int = 1000,
    @SerialName("expires_at_ms") val expiresAtMs: Long = 0L,
)

@Serializable
data class SpaceManifestAnchorInfo(
    @SerialName("space_id") val spaceId: String,
    @SerialName("manifest_revision") val manifestRevision: Long,
    @SerialName("anchor_digest_hex") val anchorDigestHex: String,
    @SerialName("previous_manifest_hash") val previousManifestHash: String = "",
    @SerialName("membership_root_hex") val membershipRootHex: String = "",
    @SerialName("revocation_root_hex") val revocationRootHex: String = "",
    @SerialName("active_hubs") val activeHubs: List<String> = emptyList(),
    @SerialName("quil_topic_hex") val quilTopicHex: String = "",
    @SerialName("quil_bloom_filter_hex") val quilBloomFilterHex: String = "",
    @SerialName("signer_account_hex") val signerAccountHex: String = "",
    @SerialName("signer_device_id_hex") val signerDeviceIdHex: String = "",
    @SerialName("signed_origin") val signedOrigin: String = "",
    @SerialName("signer_statement_revision") val signerStatementRevision: Long = 0L,
    @SerialName("anchored_at_ms") val anchoredAtMs: Long = 0L,
    @SerialName("proof_base64") val proofBase64: String = "",
    @SerialName("quil_dispatch_status") val quilDispatchStatus: String = "",
)

@Serializable
data class SpaceAnchorStatusInfo(
    @SerialName("space_id") val spaceId: String,
    @SerialName("quil_topic_hex") val quilTopicHex: String = "",
    @SerialName("quil_bloom_filter_hex") val quilBloomFilterHex: String = "",
    @SerialName("current_manifest_revision") val currentManifestRevision: Long = 0L,
    @SerialName("current_anchor_digest_hex") val currentAnchorDigestHex: String = "",
    @SerialName("matches_current_manifest") val matchesCurrentManifest: Boolean = false,
    val anchor: SpaceManifestAnchorInfo? = null,
)

@Serializable
data class SpaceDigestInfo(
    @SerialName("space_id") val spaceId: String,
    @SerialName("channel_id") val channelId: String,
    @SerialName("latest_seq") val latestSeq: Long,
    @SerialName("unread_count") val unreadCount: Long,
    @SerialName("latest_preview") val latestPreview: String = "",
    @SerialName("latest_at_ms") val latestAtMs: Long = 0L,
    @SerialName("unread_mentions") val unreadMentions: Long = 0L,
)

/** Written here and not confirmed by a hub yet. It may be there all the same, so it is always sent with the same ID. */
@Serializable
data class WaitingPost(
    val channelId: String,
    val body: String,
    val replyToEventId: String? = null,
    val eventId: String,
    val atMs: Long,
    /** Why the hub turned it down, for the user. Then only the user sends it again. */
    val problem: String? = null,
    val mentions: List<SpaceMention> = emptyList(),
    /** The phone keeps them until a hub has them. */
    val files: List<SpacePostFile> = emptyList(),
)

/** The user gave the Space to [to]. The hubs in [waitingFor] haven't heard it yet. */
@Serializable
data class SpaceHandover(val to: String, val waitingFor: List<String>, val step: Int = 0)

/** Not if the user gave it to somebody else meanwhile. */
internal fun BetaSpace.withHandoverDone(to: String, hubs: List<String>): BetaSpace {
    val now = handover?.takeIf { it.to == to } ?: return this
    val left = now.waitingFor - hubs.toSet()
    return copy(handover = if (left.isEmpty()) null else now.copy(waitingFor = left))
}

@Serializable
data class BetaSpace(
    val manifest: SpaceManifestInfo,
    val activeHubUrl: String = "",
    val activeChannelId: String = "general",
    val messagesByChannel: Map<String, List<SpaceMessageInfo>> = emptyMap(),
    val seenSeqByChannel: Map<String, Long> = emptyMap(),
    /** The last change (edit, deletion, pin, reaction) this phone knows, as [activeHubUrl] numbers them. */
    val seenChangeByChannel: Map<String, Long> = emptyMap(),
    val membershipVerified: Boolean = false,
    /** The main hub says that the Space was deleted or that this account isn't in it, but another one hasn't confirmed that. */
    val isOverOnMain: Boolean = false,
    val voiceParticipantsByChannel: Map<String, List<SpaceVoiceParticipant>> = emptyMap(),
    /** Maps PrivateVault channelId -> local real Coppice PQ E2EE conversation ID (`AGENTS.md §2.3`). */
    val vaultConversationIdByChannel: Map<String, String> = emptyMap(),
    /** Groups that look made for a PrivateVault channel. The user decides whether to use them. */
    val offeredVaultByChannel: Map<String, String> = emptyMap(),
    /** The last checkpoint of these settings that a hub showed. The phone doesn't check who signed it. */
    val latestAnchor: SpaceManifestAnchorInfo? = null,
    /** When the last message was sent that this phone saw in a channel, before the Space went to another hub. */
    val readUntilMsByChannel: Map<String, Long> = emptyMap(),
    /** When this phone last brought all of the Space's hubs up to date. */
    val hubsCopiedAtMs: Long = 0L,
    /** Only the owner's copy has everything. From others, hubs take no messages that aren't signed. */
    val hubsCopiedByOwner: Boolean = false,
    /** Older files are missing there, because these hubs give the Space less room. */
    val hubsWithoutRoom: Set<String> = emptySet(),
    /** Hubs this phone may contact for this Space. Null until it was saved for the first time, which allows all of them. */
    val agreedHubs: List<String>? = null,
    /**
     * Hubs its owner took off that haven't deleted their copy yet, and since when their messages may be missing elsewhere.
     * Saved before the first hub is asked, so one that is still listed shows a change that was interrupted. New hubs are
     * here too, from before they get their copy until they are in the list.
     */
    val leavingHubs: Map<String, Long> = emptyMap(),
    /** The oldest first. */
    val waitingPosts: List<WaitingPost> = emptyList(),
    /** The user asked for its deletion. A hub may have done that although its answer got lost. */
    val deletionAsked: Boolean = false,
    /** See [DeletedSpace.ownerProof]. */
    val ownerProof: String = "",
    /** See [SpaceHandover]. */
    val handover: SpaceHandover? = null,
    /** When the main hub was first seen to answer again without the posts from the meantime. 0 if it wasn't. */
    val mainBackSinceMs: Long = 0L,
    /** When the main hub was last seen to list this Space. Used so a hostile backup cannot bypass the 7-day takeover guard. */
    val mainSeenAtMs: Long = 0L,
    /** Since when this phone uses other hubs than the main one. 0 if it does, or if nobody noted it. */
    val leftMainAtMs: Long = 0L,
    /** SHA-256 hashes of channel, body, and reply ID for posts and edits this account sent while away from the main hub. */
    val sentAwayHashes: Map<String, String> = emptyMap(),
    /** Resumable replication cursors keyed by `"$from|$to"`, `"leave|$hub|$main"`, or `"add|$source|$hub"`. */
    val copyCursors: Map<String, CopyCursor> = emptyMap(),
    /** The invite code this account joined with while the main hub was away, until that one knows the account too. */
    val joinMainWith: String = "",
    val alerts: SpaceAlerts = SpaceAlerts.MENTIONS,
    /**
     * The app joined it because of the switch in the setup, and the user hasn't chosen [alerts] yet. Then this phone doesn't
     * stay connected to it, because so many are in it who never look there.
     */
    val isQuietFromSetup: Boolean = false,
    /** Its servers and members see the profile picture of the user. */
    val showsMyPicture: Boolean = false,
    /** Whose numbers [manifest] counts with. Each hub counts its own changes. */
    val manifestHub: String = "",
    /** The user's account here, which is only for this Space. Nobody here learns the real one. */
    val me: String = "",
    /** The user's name here, as its members see it. */
    val myName: String = "",
) {
    val id: String get() = manifest.spaceId
    /** What really alerts. The owner and admins of a Space should hear of it. */
    val alertsNow: SpaceAlerts get() = if (isQuietFromSetup && !isAdmin()) SpaceAlerts.NONE else alerts
    /** The user owns it. */
    val isMine: Boolean get() = me.isNotEmpty() && me == manifest.founderAccountHex
    /** All hubs in the Space's settings, the one everyone should use first. */
    val listedHubs: List<String> get() = SpaceHubFailoverPolicy.orderedCandidateHubs(manifest.activeHubs, emptyList())
    /** All that may still have it, the main one first. */
    internal val hubsWithCopy: List<String> get() = SpaceHubFailoverPolicy.orderedCandidateHubs(listedHubs + activeHubUrl + leavingHubs.keys, emptyList())
    /** Those this phone uses. */
    val hubs: List<String> get() = listedHubs.filter { agreedHubs == null || it in agreedHubs }
    /** The owner added them. Contacting them shows them this phone, so the user decides. */
    val offeredHubs: List<String> get() = listedHubs - hubs.toSet()

    /** Follows the owner to the hubs this phone already [mayContact], and to no other. [before] is how it was saved last. */
    internal fun followingOwner(before: BetaSpace?, mayContact: (String) -> Boolean): BetaSpace {
        val listed = listedHubs
        val agreed = agreedHubs ?: (before ?: this).listedHubs
        val next = copy(agreedHubs = listed.filter { it in agreed || mayContact(it) })
        val leftBehind = activeHubUrl !in listed && before != null && activeHubUrl in before.listedHubs
        return if (leftBehind && next.hubs.isNotEmpty()) next.onHub(next.hubs.first()) else next
    }

    /**
     * Forgets what is here of channels that were deleted or are of another kind now. A new one can have the same ID.
     * The link to a vault's group stays, because the hub must not be able to turn a vault into a channel it can read, and
     * so that the group is never offered for another channel.
     */
    internal fun withoutReplacedChannels(before: BetaSpace?): BetaSpace {
        val now = manifest.channels.associateBy { it.channelId }
        val gone = before?.manifest?.channels.orEmpty().filter { old ->
            now[old.channelId].let { it == null || it.kind != old.kind || it.privacyTier != old.privacyTier }
        }.map { it.channelId }.toSet()
        if (gone.isEmpty()) return this
        return copy(
            activeChannelId = if (activeChannelId in now) activeChannelId else "general",
            messagesByChannel = messagesByChannel - gone,
            seenSeqByChannel = seenSeqByChannel - gone,
            seenChangeByChannel = seenChangeByChannel - gone,
            readUntilMsByChannel = readUntilMsByChannel - gone,
            voiceParticipantsByChannel = voiceParticipantsByChannel - gone,
            waitingPosts = waitingPosts.filterNot { it.channelId in gone },
        )
    }

    /** Without those that are on the hub. */
    internal fun withoutPosts(eventIds: Set<String>): BetaSpace =
        if (waitingPosts.none { it.eventId in eventIds }) this else copy(waitingPosts = waitingPosts.filterNot { it.eventId in eventIds })

    fun isAdmin(accountIdHex: String = me): Boolean =
        accountIdHex == manifest.founderAccountHex || accountIdHex in manifest.adminAccounts

    /** Changes when a message arrives or the settings change. */
    internal val copyVersion: Long get() = manifest.channels.sumOf { it.lastSeq } * 100_003 + manifest.manifestRevision

    /** From when on messages may be missing on some of its hubs. */
    internal fun notCopiedSinceMs(): Long =
        if (isMine && !hubsCopiedByOwner) 0L else (hubsCopiedAtMs - SpaceCopy.OVERLAP_MS).coerceAtLeast(0L)

    /** Before a hub gets all of it again. If that stops halfway, nobody could tell later that the hub lacks the older messages. */
    internal fun withNothingCopied(): BetaSpace = copy(hubsCopiedAtMs = 0L, leavingHubs = leavingHubs.mapValues { 0L })

    /** Remembers a post or edit this account actually sent while away from the main hub so a hostile backup cannot forge one. */
    internal fun notingSentAway(hub: String, channelId: String, eventId: String, body: String, replyToEventId: String?): BetaSpace {
        if (hub == listedHubs.firstOrNull()) return this
        val hash = awayPostHash(channelId, body, replyToEventId)
        val next = LinkedHashMap(sentAwayHashes)
        next.remove(eventId)
        next[eventId] = hash
        while (next.size > MAX_SENT_AWAY_HASHES) {
            val firstKey = next.keys.firstOrNull() ?: break
            next.remove(firstKey)
        }
        return copy(sentAwayHashes = next)
    }

    /** Forgets a deleted post so a hostile backup cannot make this phone resurrect it. */
    internal fun forgettingSentAway(eventId: String): BetaSpace =
        if (eventId !in sentAwayHashes) this else copy(sentAwayHashes = sentAwayHashes - eventId)

    /** Persists that [fromHub] delivered messages from [usedSinceMs] onto [main], lowering every other backup's push cursor so no late-arriving posts are skipped across rounds. */
    internal fun notingCollectedFrom(main: String, fromHub: String, usedSinceMs: Long): BetaSpace {
        var changed = false
        val updated = copyCursors.toMutableMap()
        for (other in hubs) {
            if (other == main || other == fromHub) continue
            val key = "$main|$other"
            val cur = updated[key] ?: continue
            val next = if (cur.done) {
                val lowered = minOf(cur.startedAtMs, (usedSinceMs + SpaceCopy.OVERLAP_MS).coerceAtLeast(0L))
                if (lowered != cur.startedAtMs) cur.copy(startedAtMs = lowered) else cur
            } else {
                val lowered = minOf(cur.recopySinceMs, usedSinceMs)
                if (lowered != cur.recopySinceMs) cur.copy(recopySinceMs = lowered) else cur
            }
            if (next != cur) {
                updated[key] = next
                changed = true
            }
        }
        return if (changed) copy(copyCursors = updated) else this
    }

    /** How much its messages take, by channel. Most Spaces stay as they are when a message arrives. */
    internal val roomByChannel: Map<String, Long> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        messagesByChannel.mapValues { (_, list) -> list.sumOf { it.room } }
    }

    /** An admin's phone brings the posts sooner. If none does, a Space must not stay on two hubs for good. */
    internal fun waitsForMain(nowMs: Long): Boolean = mainBackSinceMs == 0L || nowMs - mainBackSinceMs in 0..<SpaceCopy.WAIT_FOR_MAIN_MS

    /** The longer nobody brings the posts of others there, the less often this phone looks. */
    internal fun pauseForMainMs(nowMs: Long): Long =
        if (mainBackSinceMs == 0L) SpaceCopy.UNCHANGED_MS else (nowMs - mainBackSinceMs).coerceIn(SpaceCopy.UNCHANGED_MS, SpaceCopy.LONGEST_PAUSE_MS)

    /**
     * On the [main] hub, which got everything that was missing there since this Space was as [compared]. Stays if the user has
     * posted something since, because that may be missing too, or if the Space has moved.
     */
    internal fun backOn(main: String, compared: BetaSpace): BetaSpace {
        fun BetaSpace.own() = messagesByChannel.values.flatten().filter { it.authorAccountHex == me }.mapTo(HashSet()) { it.eventId }
        return if (activeHubUrl == compared.activeHubUrl && compared.own().containsAll(own())) onHub(main) else this
    }

    /** Right after joining on [hub]. The others don't know this account yet. */
    internal fun joinedOn(hub: String): BetaSpace =
        copy(joinMainWith = if (hubs.firstOrNull().let { it == null || it == hub }) "" else manifest.inviteCode)

    /** Each hub numbers messages itself, so after moving to another one the messages have to be loaded again. */
    internal fun onHub(hubUrl: String, nowMs: Long = PlatformCrypto.nowEpochMillis()): BetaSpace =
        if (activeHubUrl.isBlank() || activeHubUrl == hubUrl) copy(activeHubUrl = hubUrl)
        else copy(
            activeHubUrl = hubUrl,
            messagesByChannel = emptyMap(),
            seenSeqByChannel = emptyMap(),
            seenChangeByChannel = emptyMap(),
            mainBackSinceMs = 0L,
            mainSeenAtMs = if (listedHubs.firstOrNull() == hubUrl) 0L else mainSeenAtMs,
            sentAwayHashes = if (listedHubs.firstOrNull() == hubUrl) emptyMap() else sentAwayHashes,
            leftMainAtMs = when (listedHubs.firstOrNull()) {
                hubUrl -> 0L
                activeHubUrl -> nowMs
                else -> leftMainAtMs
            },
            readUntilMsByChannel = readUntilMsByChannel + messagesByChannel.mapNotNull { (id, list) ->
                val seen = seenSeqByChannel[id] ?: 0L
                list.filter { it.seq <= seen }.maxOfOrNull { it.createdAtMs }?.let { id to it }
            },
        )

    /** Taken off, but still in the settings this phone knows: the change of the list was interrupted. */
    internal val interruptedHubs: Set<String> get() = leavingHubs.keys.intersect(listedHubs.toSet())

    /** Goes on with an interrupted change if one of the [answers] of its hubs shows it, and forgets it if none of them [all] does. */
    internal fun afterInterruptedChange(answers: List<SpaceManifestInfo>, all: Boolean): BetaSpace {
        val allowedHubs = listedHubs.toSet() + leavingHubs.keys
        val changed = answers.filter { answer ->
            answer.spaceId == id && answer.manifestRevision > manifest.manifestRevision &&
                BetaSpace(answer).listedHubs.all { it in allowedHubs }
        }.maxByOrNull { it.manifestRevision }
            ?.let { copy(manifest = it, manifestHub = "") }
            // Hubs that were being added are in the list now. They may still lack something.
            ?.let { next ->
                val added = leavingHubs.keys.intersect((next.listedHubs - listedHubs.toSet()).toSet())
                if (added.isEmpty()) next else next.copy(leavingHubs = leavingHubs - added, hubsCopiedAtMs = 0L)
            }
            ?.takeIf { it.leavingHubs != leavingHubs || it.interruptedHubs.size < interruptedHubs.size }
        if (changed == null) return if (all) copy(leavingHubs = leavingHubs - interruptedHubs) else this
        val hubs = changed.listedHubs
        return changed.copy(agreedHubs = hubs).let { if (activeHubUrl in hubs) it else it.onHub(hubs.first()) }
    }

    /** Takes in what the hub says about its channels, by their ID. */
    internal fun withDigests(digests: Map<String, SpaceDigestInfo>): BetaSpace {
        val seen = seenSeqByChannel.toMutableMap()
        val channels = manifest.channels.map { ch ->
            val id = ch.channelId
            val digest = digests[id] ?: return@map ch
            val readUntil = readUntilMsByChannel[id].takeIf { id !in seenSeqByChannel }
            // Read on another hub. The time says whether anything is new, but not how much.
            val unread = if (readUntil == null) digest.unreadCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                else if (digest.latestAtMs > readUntil) 1 else 0
            if (readUntil != null) seen[id] = (digest.latestSeq - unread).coerceAtLeast(0L)
            ch.copy(unreadCount = unread, unreadMentions = digest.unreadMentions.coerceIn(0L, unread.toLong()).toInt(), lastSeq = digest.latestSeq, lastPreview = digest.latestPreview.ifEmpty { ch.lastPreview })
        }
        return copy(manifest = manifest.copy(channels = channels), seenSeqByChannel = seen)
    }

    /** Adds a new message, or shows what changed in one that is here. */
    internal fun withEvent(event: SpaceMessageInfo, onScreen: Boolean = true): BetaSpace =
        withoutPosts(setOf(event.eventId)).withConfirmed(event, onScreen)

    private fun withConfirmed(event: SpaceMessageInfo, onScreen: Boolean): BetaSpace {
        val id = event.channelId
        val held = messagesByChannel[id].orEmpty()
        // Something happened to one from before those that are here. Adding it would hide the gap in between.
        if (held.isNotEmpty() && event.seq < held.first().seq && held.none { it.eventId == event.eventId }) return this
        // Somebody may have scrolled up in it.
        val most = if (held.size <= 200) 200 else minOf(held.size + 1, MAX_LOADED_SPACE_MESSAGES)
        val merged = (held.filterNot { it.eventId == event.eventId } + event).distinctBy { it.seq }.sortedBy { it.seq }.takeLast(most)
        return copy(
            manifest = manifest.copy(channels = manifest.channels.map { ch ->
                if (ch.channelId != id) ch
                else ch.copy(
                    unreadCount = if (onScreen) 0 else ch.unreadCount,
                    unreadMentions = if (onScreen) 0 else ch.unreadMentions,
                    lastSeq = maxOf(ch.lastSeq, event.seq),
                    lastPreview = when {
                        // Something happened to an older one.
                        event.seq < merged.last().seq -> ch.lastPreview
                        ch.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT -> "Encrypted message"
                        event.deleted -> "Message deleted"
                        else -> event.body.take(80)
                    },
                )
            }),
            messagesByChannel = messagesByChannel + (id to merged),
            seenSeqByChannel = cursorAfterSend(id, event.seq).let { if (it > 0L) seenSeqByChannel + (id to it) else seenSeqByChannel },
        )
    }

    /**
     * With what [hub] answered to a change, although others may have changed something since this Space was [asked] about.
     * If that isn't the hub its messages are from, they have to be loaded again.
     */
    internal fun withAnswer(asked: BetaSpace, hub: String, event: SpaceMessageInfo, onScreen: Boolean): BetaSpace {
        fun BetaSpace.held() = messagesByChannel[event.channelId].orEmpty().firstOrNull { it.eventId == event.eventId }
        val held = held()
        val next = when {
            activeHubUrl.isNotBlank() && activeHubUrl != hub -> if (activeHubUrl == asked.activeHubUrl) onHub(hub) else this
            // The hub sends every change to the open channel, so what came meanwhile is newer or followed by this one.
            held == asked.held() || event.deleted && held != null -> onHub(hub).withEvent(event, onScreen)
            else -> this
        }
        // A post that another hub took goes on waiting. The hub this Space moved to meanwhile gets it too, with the same ID.
        return if (next.activeHubUrl == hub) next.withoutPosts(setOf(event.eventId)) else next
    }

    /**
     * With the settings that [hub] answered. The main hub is believed whatever its number is. From a backup, the owner, the
     * admins and the list of hubs stay as they were, unless the main hub has been gone for a week.
     */
    internal fun takingSettings(hub: String, answer: SpaceManifestInfo, isOwnChange: Boolean = false, nowMs: Long = PlatformCrypto.nowEpochMillis()): BetaSpace {
        if (answer.spaceId != id) return this
        val isBehind = answer.manifestRevision < manifest.manifestRevision
        if (isOwnChange || hub == (hubs.firstOrNull() ?: hub)) {
            if (isBehind && (isOwnChange || manifestHub == hub)) return this
            // A new main hub may need a moment until it has these, so it isn't believed with a lower number.
            return copy(manifest = answer, manifestHub = BetaSpace(answer).listedHubs.firstOrNull() ?: hub)
        }
        if (isBehind) return this
        val mainIsGone = leftMainAtMs > 0 && nowMs - maxOf(leftMainAtMs, mainBackSinceMs, mainSeenAtMs) > MAIN_GONE_MS
        return copy(
            manifest = if (mainIsGone) answer else answer.copy(
                founderAccountHex = manifest.founderAccountHex, adminAccounts = manifest.adminAccounts, activeHubs = manifest.activeHubs,
            ),
            manifestHub = hub,
        )
    }

    internal fun hasNews(hub: String, answer: SpaceManifestInfo): Boolean =
        if (manifestHub == hub) answer.isNewsFor(manifest)
        else hub == hubs.firstOrNull() || answer.manifestRevision >= manifest.manifestRevision

    /** With the settings that [hub] answered, unless newer ones came since this Space was [asked] about. */
    internal fun withAnswer(asked: BetaSpace, hub: String, manifest: SpaceManifestInfo, isOwnChange: Boolean = false): BetaSpace {
        if (manifest.spaceId != id) return this
        if (activeHubUrl != hub && activeHubUrl != asked.activeHubUrl) return this
        return takingSettings(hub, manifest, isOwnChange).onHub(hub)
    }

    val name: String get() = manifest.name

    /** A hub gives the same answer when messages come too fast for the channel and when somebody changes too much. */
    internal fun tooFast(channelId: String): String =
        if (manifest.channels.any { it.channelId == channelId && it.slowModeSecs > 0 }) HaydnErrorCopy.SLOW_MODE else HaydnErrorCopy.TOO_FAST

    // A send acknowledgement can arrive ahead of posts we have not fetched yet.
    // Only advance past our own message if the previous sequence is already known.
    internal fun cursorAfterSend(channelId: String, sentSeq: Long): Long {
        val seen = seenSeqByChannel[channelId] ?: 0L
        return if (sentSeq == seen + 1L) sentSeq else seen
    }

    fun supportsHostedText(channelId: String): Boolean {
        // The server must not be able to turn a private vault into a channel it can read.
        if (channelId in vaultConversationIdByChannel) return false
        val channel = manifest.channels.singleOrNull { it.channelId == channelId } ?: return false
        return channel.hostedText
    }
}

/**
 * One member in the hash over all of them that hubs compare, see `ownerProof`. Matches `services/haydn-space-node/src/model.rs`
 * byte for byte. With the length before each field, no two members look the same.
 */
internal fun memberLeafHash(member: SpaceMemberInfo): ByteArray {
    val sortedRoles = member.roleIds.sorted().joinToString(",")
    val bannedBit = if (member.banned) "1" else "0"
    val prefix = "haydn.space.member.v2|".encodeToByteArray()
    val fields = listOf(
        member.accountIdHex.encodeToByteArray(),
        member.displayName.encodeToByteArray(),
        sortedRoles.encodeToByteArray(),
        bannedBit.encodeToByteArray(),
    )
    val totalLen = prefix.size + fields.sumOf { 4 + it.size }
    val buf = ByteArray(totalLen)
    prefix.copyInto(buf, 0)
    var off = prefix.size
    for (f in fields) {
        val len = f.size
        buf[off++] = ((len ushr 24) and 0xFF).toByte()
        buf[off++] = ((len ushr 16) and 0xFF).toByte()
        buf[off++] = ((len ushr 8) and 0xFF).toByte()
        buf[off++] = (len and 0xFF).toByte()
        f.copyInto(buf, off)
        off += len
    }
    return PlatformCrypto.sha256(buf)
}

/** Saved progress for a paused Space copy between two hubs. */
@Serializable
data class CopyCursor(
    val sinceMs: Long = 0L,
    val startedAtMs: Long = 0L,
    val page: String = "",
    val readable: Boolean = true,
    val tookAll: Boolean = true,
    val totalBytes: Long = 0L,
    val done: Boolean = false,
    val sameSettings: Boolean = false,
    val resumeSinceMs: Long = 0L,
    /** Earliest timestamp delivered by another backup while this push cursor was paused; triggers a sweep before marking in step. */
    val recopySinceMs: Long = Long.MAX_VALUE,
)

private const val MAX_SENT_AWAY_HASHES = 500

/** SHA-256 hex digest of length-prefixed channel, body, and reply ID for verifying posts echoed by a backup hub. */
internal fun awayPostHash(channelId: String, body: String, replyToEventId: String?): String {
    val fields = listOf(
        channelId.encodeToByteArray(),
        body.encodeToByteArray(),
        (replyToEventId ?: "").encodeToByteArray(),
    )
    val buf = ByteArray(fields.sumOf { 4 + it.size })
    var off = 0
    for (f in fields) {
        val len = f.size
        buf[off++] = ((len ushr 24) and 0xFF).toByte()
        buf[off++] = ((len ushr 16) and 0xFF).toByte()
        buf[off++] = ((len ushr 8) and 0xFF).toByte()
        buf[off++] = (len and 0xFF).toByte()
        f.copyInto(buf, off)
        off += len
    }
    return PlatformCrypto.sha256(buf).toHexLower()
}

/**
 * Phase 7 (Audit H-A1/H-K1): Deterministic, length-prefixed SHA-256 manifest anchor verifier matching
 * `services/haydn-space-node/src/model.rs` (`haydn.space.anchor.v2|`) byte-for-byte.
 */
object SpaceManifestVerifier {
    private val HEX_6_RE = Regex("^[0-9a-fA-F]{6}$")
    private val B64_RE = Regex("^[A-Za-z0-9+/]+={0,2}$")

    private fun appendLengthPrefixed(out: MutableList<Byte>, bytes: ByteArray) {
        val len = bytes.size
        out.add(((len ushr 24) and 0xFF).toByte())
        out.add(((len ushr 16) and 0xFF).toByte())
        out.add(((len ushr 8) and 0xFF).toByte())
        out.add((len and 0xFF).toByte())
        for (b in bytes) out.add(b)
    }

    fun deriveQuilTopicHex(spaceId: String): String {
        val prefix = "haydn.quil.space.manifest.v1|".encodeToByteArray()
        val idBytes = spaceId.encodeToByteArray()
        val input = ByteArray(prefix.size + idBytes.size)
        prefix.copyInto(input, 0)
        idBytes.copyInto(input, prefix.size)
        val topic = PlatformCrypto.sha256(input)
        topic[0] = (topic[0].toInt() and 0x3F).toByte()
        if (topic.all { it == 0.toByte() }) {
            topic[31] = 1
        }
        return topic.toHexLower()
    }

    private fun isValidProofBase64(raw: String): Boolean {
        val s = raw.trim()
        if (s.length < 88 || s.length % 4 != 0 || !B64_RE.matches(s)) return false
        val pad = when {
            s.endsWith("==") -> 2
            s.endsWith("=") -> 1
            else -> 0
        }
        val decodedLen = (s.length / 4) * 3 - pad
        return decodedLen >= 64
    }

    fun anchorDigestHex(manifest: SpaceManifestInfo): String {
        val buf = ArrayList<Byte>(512)
        for (b in "haydn.space.anchor.v2|".encodeToByteArray()) buf.add(b)
        val admins = manifest.adminAccounts.sorted()
        val roles = manifest.roles.sortedBy { it.roleId }
        val channels = manifest.channels.sortedBy { it.channelId }

        appendLengthPrefixed(buf, manifest.spaceId.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.name.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.description.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.manifestRevision.toString().encodeToByteArray())
        appendLengthPrefixed(buf, manifest.previousManifestHash.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.founderAccountHex.encodeToByteArray())
        appendLengthPrefixed(buf, admins.size.toString().encodeToByteArray())
        for (a in admins) appendLengthPrefixed(buf, a.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.approvalThreshold.toString().encodeToByteArray())
        // Preserve failover priority order of activeHubs!
        appendLengthPrefixed(buf, manifest.activeHubs.size.toString().encodeToByteArray())
        for (hub in manifest.activeHubs) appendLengthPrefixed(buf, hub.encodeToByteArray())
        appendLengthPrefixed(buf, roles.size.toString().encodeToByteArray())
        for (r in roles) {
            appendLengthPrefixed(buf, r.roleId.encodeToByteArray())
            appendLengthPrefixed(buf, r.name.encodeToByteArray())
            appendLengthPrefixed(buf, r.permissions.toString().encodeToByteArray())
            appendLengthPrefixed(buf, r.position.toString().encodeToByteArray())
        }
        appendLengthPrefixed(buf, channels.size.toString().encodeToByteArray())
        for (ch in channels) {
            val kind = if (ch.kind == SpaceChannelKind.AUDIO_STAGE) "audio_stage" else "text"
            val tier = when (ch.privacyTier) {
                SpaceChannelPrivacyTier.PUBLIC_SIGNED -> "public_signed"
                SpaceChannelPrivacyTier.MEMBERS_ONLY -> "members_only"
                SpaceChannelPrivacyTier.PRIVATE_VAULT -> "private_vault"
                SpaceChannelPrivacyTier.UNKNOWN -> "unknown"
            }
            appendLengthPrefixed(buf, ch.channelId.encodeToByteArray())
            appendLengthPrefixed(buf, ch.name.encodeToByteArray())
            appendLengthPrefixed(buf, ch.topic.encodeToByteArray())
            appendLengthPrefixed(buf, kind.encodeToByteArray())
            appendLengthPrefixed(buf, tier.encodeToByteArray())
            appendLengthPrefixed(buf, ch.minReadPerm.toString().encodeToByteArray())
            appendLengthPrefixed(buf, ch.minSendPerm.toString().encodeToByteArray())
            appendLengthPrefixed(buf, (ch.coppiceGroupIdHex ?: "").encodeToByteArray())
            appendLengthPrefixed(buf, ch.slowModeSecs.toString().encodeToByteArray())
            if (ch.category.isNotEmpty() || ch.position != 0) {
                for (field in listOf("place", ch.category, ch.position.toString())) appendLengthPrefixed(buf, field.encodeToByteArray())
            }
            if (ch.onlyRoles.isNotEmpty()) {
                for (field in listOf("only", ch.onlyRoles.size.toString()) + ch.onlyRoles) appendLengthPrefixed(buf, field.encodeToByteArray())
            }
            if (ch.keepFilesDays != 0) {
                for (field in listOf("keep", ch.keepFilesDays.toString())) appendLengthPrefixed(buf, field.encodeToByteArray())
            }
            if (ch.keepFilesFromMs != 0L) {
                for (field in listOf("keep-before", ch.keepFilesBefore.toString(), ch.keepFilesFromMs.toString())) appendLengthPrefixed(buf, field.encodeToByteArray())
            }
        }
        appendLengthPrefixed(buf, manifest.membershipRootHex.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.revocationRootHex.encodeToByteArray())
        appendLengthPrefixed(buf, manifest.memberCount.toString().encodeToByteArray())
        if (manifest.icon.isNotEmpty()) for (field in listOf("icon", manifest.icon)) appendLengthPrefixed(buf, field.encodeToByteArray())
        if (manifest.newMembersWaitHours != 0) {
            for (field in listOf("new-members-wait", manifest.newMembersWaitHours.toString())) appendLengthPrefixed(buf, field.encodeToByteArray())
        }
        return PlatformCrypto.sha256(buf.toByteArray()).toHexLower()
    }

    fun verifyAnchor(anchor: SpaceManifestAnchorInfo, manifest: SpaceManifestInfo): Boolean {
        val isAuthorizedSigner = anchor.signerAccountHex.isNotBlank() && (
            anchor.signerAccountHex == manifest.founderAccountHex ||
                anchor.signerAccountHex in manifest.adminAccounts
            )
        return anchor.spaceId == manifest.spaceId &&
            anchor.manifestRevision == manifest.manifestRevision &&
            isAuthorizedSigner &&
            anchor.anchorDigestHex.equals(anchorDigestHex(manifest), ignoreCase = true) &&
            anchor.previousManifestHash == manifest.previousManifestHash &&
            anchor.membershipRootHex.equals(manifest.membershipRootHex, ignoreCase = true) &&
            anchor.revocationRootHex.equals(manifest.revocationRootHex, ignoreCase = true) &&
            anchor.activeHubs == manifest.activeHubs &&
            anchor.quilTopicHex.equals(deriveQuilTopicHex(manifest.spaceId), ignoreCase = true) &&
            HEX_6_RE.matches(anchor.quilBloomFilterHex) &&
            isValidProofBase64(anchor.proofBase64)
    }
}

/** The last time one Space was copied to its other hubs. */
internal data class SpaceCopy(val version: Long, val atMs: Long, val complete: Boolean, val pauseMs: Long = UNCHANGED_MS) {
    /** Changes go out after a minute. Edits and reactions have no number of their own, so also copy now and then. */
    fun isDue(currentVersion: Long, nowMs: Long): Boolean =
        // The clock may have been set back.
        nowMs - atMs !in 0..<if (complete && currentVersion != version) CHANGED_MS else pauseMs

    companion object {
        const val CHECK_EVERY_MS = 15_000L
        const val CHANGED_MS = 60_000L
        const val UNCHANGED_MS = 600_000L
        const val LONGEST_PAUSE_MS = 3_600_000L
        const val WAIT_FOR_MAIN_MS = 24 * 3_600_000L
        /** Copied again each time, because hubs and phones disagree about the time. */
        const val OVERLAP_MS = 3_600_000L
    }
}

object SpaceHubFailoverPolicy {
    /**
     * Audit C-05: validate every candidate hub URL through [canonicalizeOperatorOriginUrl]
     * (rejects cleartext non-loopback HTTP, SSRF metadata hosts, embedded credentials, paths, and queries).
     */
    fun orderedCandidateHubs(manifestHubs: List<String>, fallbackHubs: List<String>): List<String> =
        (manifestHubs + fallbackHubs)
            .mapNotNull { canonicalizeOperatorOriginUrl(it, allowLanHttp = false) }
            .distinct()
}

/**
 * Pure-KMP `haydn://space/{spaceId}?code={inviteCode}&hub={encodedHub}` deep-link builder & parser. The Space's backup hubs
 * follow as `hub2` and `hub3`, so that a link outlives its first hub.
 */
data class ParsedSpaceInvite(
    val spaceId: String,
    val inviteCode: String,
    val hubUrl: String?,
    val backupHubs: List<String> = emptyList(),
)

object SpaceInviteLink {
    private val LINK_START = Regex("haydn://space/|https://[^/?#]+/space/?#", RegexOption.IGNORE_CASE)
    private val SPACE_ID_RE = Regex("^[a-zA-Z0-9_-]{1,64}$")
    private val INVITE_CODE_RE = Regex("^[0-9a-fA-F]{16,64}$")

    private fun percentEncode(raw: String): String {
        val bytes = raw.encodeToByteArray()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val unreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (unreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append("0123456789ABCDEF"[c ushr 4])
                sb.append("0123456789ABCDEF"[c and 0x0F])
            }
        }
        return sb.toString()
    }

    private fun percentDecode(raw: String): String? {
        val out = ByteArray(raw.length)
        var outLen = 0
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                out[outLen++] = ((hi shl 4) or lo).toByte()
                i += 3
            } else if (ch == '+') {
                out[outLen++] = ' '.code.toByte()
                i++
            } else if (ch.code <= 0x7F) {
                out[outLen++] = ch.code.toByte()
                i++
            } else {
                return null
            }
        }
        return out.copyOf(outLen).decodeToString()
    }

    fun build(spaceId: String, inviteCode: String, hubUrl: String? = null, backupHubs: List<String> = emptyList()): String {
        val sid = spaceId.trim()
        val code = inviteCode.trim().lowercase()
        require(SPACE_ID_RE.matches(sid)) { "Invalid space ID" }
        require(INVITE_CODE_RE.matches(code)) { "Invalid invite code" }
        val base = "haydn://space/$sid?code=$code"
        val cleanHub = hubUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) }
            ?: return base
        val backups = backupHubs.mapNotNull { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) }.distinct() - cleanHub
        return base + "&hub=${percentEncode(cleanHub)}" +
            backups.take(2).mapIndexed { i, hub -> "&hub${i + 2}=${percentEncode(hub)}" }.joinToString("")
    }

    fun parse(raw: String): ParsedSpaceInvite? {
        // People paste the whole message that it came in. Nothing makes web links yet, but a newer app may. In those,
        // everything about the Space has to come after the #, because a browser sends the rest to the website's host.
        val rest = raw.split(Regex("\\s+")).firstNotNullOfOrNull { part ->
            // Links that [build] makes have none of these at their ends.
            val word = part.trimStart { it in "([{<\"'“‘«" }.trimEnd { it in ")]}>\"'”’».,;:!?" }
            LINK_START.matchAt(word, 0)?.let { word.substring(it.value.length) }
        } ?: return null
        val qIdx = rest.indexOf('?')
        if (qIdx <= 0) return null
        val spaceId = rest.substring(0, qIdx).trimEnd('/')
        if (!SPACE_ID_RE.matches(spaceId)) return null
        val query = rest.substring(qIdx + 1).substringBefore('#')
        val params = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).lowercase()
            // Something from a newer app that nobody may skip.
            if (k.startsWith("!")) return null
            val v = percentDecode(pair.substring(eq + 1)) ?: return null
            params[k] = v
        }
        val code = params["code"]?.trim()?.lowercase() ?: return null
        if (!INVITE_CODE_RE.matches(code)) return null
        val hubRaw = params["hub"]?.trim()?.takeIf { it.isNotEmpty() }
        val hubUrl = if (hubRaw != null) {
            canonicalizeOperatorOriginUrl(hubRaw, allowLanHttp = true) ?: return null
        } else {
            null
        }
        val backups = listOf("hub2", "hub3").mapNotNull { params[it] }.mapNotNull { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) }
        return ParsedSpaceInvite(spaceId, code, hubUrl, if (hubUrl == null) emptyList() else backups.distinct() - hubUrl)
    }
}

/**
 * Pure-KMP RFC 6455 WebSocket frame encoder & header validator used by `SpaceWebSocketClient`.
 */
object SpaceWsFrameCodec {
    const val OPCODE_CONTINUATION: Int = 0x0
    const val OPCODE_TEXT: Int = 0x1
    const val OPCODE_BINARY: Int = 0x2
    const val OPCODE_CLOSE: Int = 0x8
    const val OPCODE_PING: Int = 0x9
    const val OPCODE_PONG: Int = 0xA
    const val MAX_FRAME_BYTES: Int = 256 * 1024
    /** The list of a thousand people in voice rooms comes in one message. */
    const val MAX_RECEIVED_BYTES: Int = 1024 * 1024

    fun encodeMaskedClientFrame(opcode: Int, payload: ByteArray, maskKey: ByteArray): ByteArray {
        require(maskKey.size == 4) { "WebSocket mask key must be 4 bytes" }
        require(payload.size <= MAX_FRAME_BYTES) { "WebSocket frame exceeds $MAX_FRAME_BYTES bytes" }
        val len = payload.size
        val headerSize = when {
            len <= 125 -> 2 + 4
            len <= 65_535 -> 2 + 2 + 4
            else -> 2 + 8 + 4
        }
        val out = ByteArray(headerSize + len)
        out[0] = (0x80 or (opcode and 0x0F)).toByte()
        var off = 2
        when {
            len <= 125 -> {
                out[1] = (0x80 or len).toByte()
            }
            len <= 65_535 -> {
                out[1] = (0x80 or 126).toByte()
                out[off++] = ((len ushr 8) and 0xFF).toByte()
                out[off++] = (len and 0xFF).toByte()
            }
            else -> {
                out[1] = (0x80 or 127).toByte()
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    out[off++] = ((l ushr shift) and 0xFF).toByte()
                }
            }
        }
        maskKey.copyInto(out, off)
        off += 4
        for (i in 0 until len) {
            out[off + i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
        }
        return out
    }
}

/**
 * Finds incoming real Coppice E2EE vault groups for their matching Space `PRIVATE_VAULT` channel. The hub names the
 * channels and admins, so a match alone proves nothing and the user is asked.
 *
 * Fail-closed rules:
 * - Only active (`!isReadOnlyArchive`), `isLocalCoppiceBacked` group conversations qualify, and none that a channel already uses.
 * - Group owner MUST be the Space founder or an explicit Space admin (`manifest.adminAccounts`).
 * - The group names this channel, and no other group does.
 * - Channels with a valid live binding get no offer.
 */
object SpaceVaultBindingPolicy {
    /** Fits into an invitation. A long Space name is shortened, so that its vaults still differ. */
    fun vaultTitle(spaceName: String, channelName: String): String {
        val channel = " · #$channelName"
        val space = DisplayNamePolicy.clean(spaceName, maxBytes = 64 - channel.encodeToByteArray().size).orEmpty()
        return DisplayNamePolicy.clean(space + channel).orEmpty()
    }

    /** Names a vault in the invitation to its group. The title doesn't after somebody renamed the channel or made it again. */
    fun vaultId(spaceId: String, channelId: String): String = "$spaceId/$channelId"

    fun withOffers(
        spaces: List<BetaSpace>,
        conversations: List<BetaConversation>,
        /** Who the group's owner is in the vault's Space, as that account signed it. */
        adminByGroup: Map<String, String>,
        /** The [vaultId] by group. Most groups have none. */
        vaultByGroup: Map<String, String>,
    ): List<BetaSpace> {
        val active = conversations.filter { it.isGroup && it.isLocalCoppiceBacked && !it.isReadOnlyArchive }
        val activeIds = active.mapTo(HashSet()) { it.id }
        val used = spaces.flatMapTo(HashSet()) { it.vaultConversationIdByChannel.values }
        val free = active.filter { it.id !in used && !adminByGroup[it.id].isNullOrBlank() }
        return spaces.map { space ->
            val groups = free.filter { space.isAdmin(adminByGroup.getValue(it.id).trim().lowercase()) }
            val offers = if (groups.isEmpty()) emptyMap() else space.offersAmong(groups, activeIds, vaultByGroup)
            if (offers == space.offeredVaultByChannel) space else space.copy(offeredVaultByChannel = offers)
        }
    }

    private fun BetaSpace.offersAmong(groups: List<BetaConversation>, activeIds: Set<String>, vaultByGroup: Map<String, String>): Map<String, String> {
        val byVault = groups.groupBy { vaultByGroup[it.id] }
        val vaults = manifest.channels.filter { it.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT }
        val offers = mutableMapOf<String, String>()
        for (ch in vaults) {
            if (vaultConversationIdByChannel[ch.channelId] in activeIds) continue
            byVault[vaultId(id, ch.channelId)]?.singleOrNull()?.let { offers[ch.channelId] = it.id }
        }
        return offers
    }
}
