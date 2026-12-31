package chat.haydn.app

import androidx.compose.ui.graphics.ImageBitmap
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.*
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun ActiveSpaceVoiceState.toVoiceSession() = VoiceSession(
    spaceId, channelId, channelName, muted, localOnly = !transportLive,
    speakerOn = speakerOn, statusLabel = stageStatus(), silent = silent,
)

/** Only speakers are connected to each other. Nothing carries sound to an audience or a large stage yet. */
private val ActiveSpaceVoiceState.silent get() =
    sfuMode || (transportLive && myRole == VoiceStageRole.LISTENER) || statusLabel in listOf(VOICE_ROOM_FULL, VOICE_NOT_LET_IN)

internal fun ActiveSpaceVoiceState.stageStatus() = buildList {
    val label = when (statusLabel) {
        "Reconnecting audio...", "Removed from stage", "SFU grant invalid", "Paused: IP hiding turned on",
        VOICE_ROOM_FULL, VOICE_NOT_LET_IN -> statusLabel
        else -> when {
            sfuMode -> "Large stages have no sound yet"
            listenerCount > 0 -> "Large stage · Audio only"
            statusLabel.endsWith(" peer connected") || statusLabel.endsWith(" peers connected") ->
                statusLabel.removeSuffix(" connected")
            else -> statusLabel.ifBlank { "Audio only" }
        }
    }
    add(label)
    if (speakerCount > 0) add(if (speakerCount == 1) "1 speaker" else "$speakerCount speakers")
    if (listenerCount > 0) add("$listenerCount in the audience")
    if (handRaised) add("Hand raised")
    if (mutedByMod) add("Muted by moderator")
    if (transportLive && myRole == VoiceStageRole.LISTENER && !sfuMode) add("You can hear the others once a moderator invites you to speak")
}.joinToString(" · ")

internal fun SpaceVoiceParticipant.stageName(showAudience: Boolean = false): String {
    val note = when {
        handRaised && mutedByMod -> "hand raised, mod muted"
        handRaised -> "hand raised"
        mutedByMod -> "mod muted"
        showAudience && role == VoiceStageRole.LISTENER -> "audience"
        else -> return displayName
    }
    return "$displayName ($note)"
}

internal fun BetaSpace.vaultConversation(channelId: String, conversations: List<BetaConversation>) =
    vaultConversationIdByChannel[channelId]?.takeIf { channelId !in offeredVaultByChannel }?.let { id ->
        conversations.firstOrNull { it.id == id && it.isLocalCoppiceBacked }
    }

/** The first few, because a vault can have a few hundred. */
internal fun List<String>.shortList(): String = if (size <= 6) joinToString() else "${take(5).joinToString()} and ${size - 5} more"

/** A vault's messages are in its group. Its hub knows nothing about them. */
private fun BetaSpace.unread(channel: SpaceChannelInfo, conversations: List<BetaConversation>) =
    if (channel.privacyTier != SpaceChannelPrivacyTier.PRIVATE_VAULT) channel.unreadCount
    else vaultConversation(channel.channelId, conversations)?.unreadCount ?: 0

internal fun HaydnAppState.unreadInSpaces() =
    spaces.sumOf { space -> space.manifest.channels.distinctBy { it.channelId }.sumOf { space.unread(it, conversations) } }

internal fun BetaSpace.toSpace(
    voice: VoiceSession?,
    conversations: List<BetaConversation> = emptyList(),
    access: SpaceAccess = defaultMemberAccess,
    icon: ImageBitmap? = null,
): Space {
    val hubs = (listOf(activeHubUrl) + manifest.activeHubs).filter(String::isNotBlank).distinct()
    val regions = hubs.mapNotNull { url ->
        runCatching { URI(url).host.substringBefore('.').takeIf { it.matches(Regex("[a-zA-Z]{2}")) } }.getOrNull()
    }
    val hubLabel = if (hubs.size == 1) "1 hub" else "${hubs.size} hubs"
    val count = manifest.memberCount
    return Space(
        name = name, shortName = name.substringBefore(' '), id = id, icon = icon,
        members = if (count == 1L) "1 member" else "$count members",
        hubs = if (regions.isNotEmpty() && regions.size == hubs.size)
            "$hubLabel · ${regions.joinToString("/").uppercase()}" else hubLabel,
        channels = manifest.channels.distinctBy { it.channelId }.filter(access::lists).map { ch ->
            val kind = when {
                ch.needsUpdate -> ChannelKind.Newer
                ch.kind == SpaceChannelKind.AUDIO_STAGE -> ChannelKind.Stage
                ch.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT -> ChannelKind.Vault
                ch.privacyTier == SpaceChannelPrivacyTier.MEMBERS_ONLY -> ChannelKind.Members
                else -> ChannelKind.Public
            }
            val joined = kind == ChannelKind.Stage && voice?.spaceId == id && voice.channelId == ch.channelId
            val vault = if (kind == ChannelKind.Vault) vaultConversation(ch.channelId, conversations) else null
            val participants = voiceParticipantsByChannel[ch.channelId]
            SpaceChannel(
                name = ch.name, topic = ch.topic, limited = ch.onlyRoles.isNotEmpty(), id = ch.channelId, kind = kind, unread = unread(ch, conversations), mentions = ch.unreadMentions, category = ch.category,
                listeners = when {
                    kind != ChannelKind.Stage -> emptyList()
                    participants != null -> {
                        val hasSpeakers = participants.any { it.role == VoiceStageRole.SPEAKER }
                        participants.take(12).map { Listener(it.stageName(hasSpeakers), it.muted, it.accountIdHex) }
                    }
                    joined && voice?.localOnly == true && voice.statusLabel == null -> listOf(Listener("You", voice.muted))
                    else -> emptyList()
                },
                offeredGroup = offeredVaultByChannel[ch.channelId]?.let { id -> conversations.firstOrNull { it.id == id } }
                    ?.let { "The encrypted group “${it.title}” is meant for this vault. In it: ${it.memberNames.shortList()}." },
                privacyClaims = vault != null && vault.trustStatus != BetaTrustStatus.KEY_CHANGED,
                canReadHosted = ch.hostedText && access.canRead(ch),
                readOnly = when (kind) {
                    ChannelKind.Vault -> vault?.isReadOnlyArchive == true || vault?.isLocked == true ||
                        vault?.trustStatus == BetaTrustStatus.KEY_CHANGED
                    ChannelKind.Public, ChannelKind.Members -> !access.canSend(ch)
                    ChannelKind.Stage -> false
                    ChannelKind.Newer -> true
                },
            )
        },
    )
}

internal fun SpaceMessageInfo.toMessage(manifest: SpaceManifestInfo, byId: Map<String, SpaceMessageInfo> = emptyMap()): SpaceMessage {
    val role = manifest.roles.filter { it.roleId in authorRoleIds && it.roleId != "member" }
        .maxByOrNull { it.position }
    val tag = when {
        authorAccountHex == manifest.founderAccountHex -> "Owner"
        role?.roleId == "moderator" && role.name == "Moderator" -> "Mod"
        role != null -> role.name
        authorAccountHex in manifest.adminAccounts -> "Admin"
        else -> null
    }
    val time = Instant.ofEpochMilli(createdAtMs).atZone(ZoneId.systemDefault()).format(messageTime)
    val preview = replyToEventId?.let { id ->
        val original = byId[id]
        when {
            original == null -> "Reply to an earlier message"
            original.deleted -> "Message deleted"
            else -> "${original.authorName} · ${original.summary.take(120)}"
        }
    }
    val attached = attached()?.message
    return SpaceMessage(authorName, time, if (deleted) "" else body, tag, authorAccountHex, createdAtMs, eventId,
        file = attached?.toAttachment(), voiceSecs = attached?.voiceDurationMs?.let(::voiceSeconds),
        replyPreview = preview.takeUnless { deleted },
        mentions = if (deleted) emptyList() else mentions.map { it.name }.filter { it.isNotBlank() },
        edited = editedAtMs != null, deleted = deleted, pinned = pinned, unsigned = lacksSignature,
        reactions = if (deleted) emptyList() else reactions.mapNotNull { (emoji, accounts) ->
            if (accounts.isEmpty()) null else emoji to accounts.size
        })
}

/** What was written here and isn't on the hub yet. */
internal fun BetaSpace.waitingMessages(channelId: String, me: String, myName: String, byId: Map<String, SpaceMessageInfo>): List<SpaceMessage> =
    waitingPosts.filter { it.channelId == channelId && it.eventId !in byId }.map { post ->
        SpaceMessageInfo(0, id, channelId, post.eventId, me, myName, createdAtMs = post.atMs, body = post.body, replyToEventId = post.replyToEventId, mentions = post.mentions, files = post.files)
            .toMessage(manifest, byId).copy(waiting = true, unsigned = false, problem = post.problem, fromMe = true)
    }

private val messageTime = DateTimeFormatter.ofPattern("HH:mm")

internal fun BetaSpace.hostedEvents(channelId: String, events: List<SpaceMessageInfo>): List<SpaceMessageInfo> {
    if (!supportsHostedText(channelId)) return emptyList()
    return events.filter { it.spaceId == id && it.channelId == channelId &&
        it.privacyTier != SpaceChannelPrivacyTier.PRIVATE_VAULT }.distinctBy { it.eventId }
}

/** Search results in the order they were sent, without anything from a channel this phone doesn't know as readable. */
internal fun BetaSpace.searchHits(events: List<SpaceMessageInfo>): List<SpaceMessageInfo> {
    val readable = manifest.channels.map { it.channelId }.filter(::supportsHostedText).toSet()
    return events.filter { it.spaceId == id && it.channelId in readable && it.privacyTier != SpaceChannelPrivacyTier.PRIVATE_VAULT }
        // Whoever writes a post chooses its ID, so two channels can have the same.
        .distinctBy { it.channelId to it.eventId }.sortedWith(compareBy({ it.createdAtMs }, { it.seq }))
}

/** The [hits] of a search as they are now, each with what a reply can quote: only posts of its own channel. [here] is what this phone has of [channelId]. */
internal fun quotable(
    hits: List<SpaceMessageInfo>, channelId: String, here: Map<String, SpaceMessageInfo>, asked: Map<String, SpaceMessageInfo>,
): List<Pair<SpaceMessageInfo, Map<String, SpaceMessageInfo>>> {
    val now = hits.map { if (it.channelId == channelId) newerOf(it, here[it.eventId], asked[it.eventId]) else it }
    val byChannel = now.groupBy { it.channelId }.mapValues { (channel, posts) ->
        (if (channel == channelId) here else emptyMap()) + posts.associateBy { it.eventId }
    }
    return now.map { it to byChannel.getValue(it.channelId) }
}

/**
 * Whichever knows more: the hub's answer to a search can hold a change that hasn't arrived here yet, and the other way round.
 * [asked] is what was here when the hub was asked. Pins and reactions have no time.
 */
internal fun newerOf(found: SpaceMessageInfo, here: SpaceMessageInfo?, asked: SpaceMessageInfo?): SpaceMessageInfo {
    if (here == null || (found.deleted && !here.deleted)) return found
    if (here.deleted) return here
    val later = (found.editedAtMs ?: 0L).compareTo(here.editedAtMs ?: 0L)
    return if (later > 0 || later == 0 && here == asked) found else here
}

/** Loads older messages until the one with this [id] is there. False if it is too far back, or not there any more. */
internal suspend fun loadUntilFound(id: String, held: () -> List<SpaceMessageInfo>, load: suspend (beforeSeq: Long) -> Result<Int>): Boolean {
    repeat(10) {
        val messages = held()
        if (messages.any { it.eventId == id }) return true
        if (load(messages.firstOrNull()?.seq ?: return false).getOrDefault(0) == 0) return false
    }
    return held().any { it.eventId == id }
}

/** The same rule as the hub's search: every word starts a word of the text or of the author's name. */
internal fun matchesSearch(query: String, vararg texts: String): Boolean {
    fun words(text: String) = text.lowercase().split(notAWord).filter { it.isNotEmpty() }
    val wanted = words(query)
    // Only emoji or punctuation, which are no words.
    if (wanted.isEmpty()) return texts.any { query.trim() in it }
    val found = texts.flatMap(::words)
    return wanted.all { word -> found.any { it.startsWith(word) } }
}

private val notAWord = Regex("[^\\p{L}\\p{N}]+")

/** Each hub numbers messages itself. */
internal data class HubPosition(val hub: String, val seq: Long)

/** Whether older messages may follow. The phone knows that for a vault, and a hub said it when nothing came before [firstOfAll]. */
internal fun hasOlder(vault: BetaConversation?, oldest: HubPosition?, firstOfAll: HubPosition?): Boolean =
    if (vault != null) vault.hasOlderMessages && !vault.isLocked else oldest != null && oldest != firstOfAll

/** Loads older messages of a vault until there are some to show, which in a search are those that match. */
internal suspend fun loadOlderUntilShown(
    query: String, vault: () -> BetaConversation?, goOn: () -> Boolean = { true }, load: suspend () -> Result<Int>,
): Result<Int> {
    while (true) {
        val known = vault()?.messages.orEmpty().mapTo(HashSet()) { it.eventIdHex }
        val result = load()
        val now = vault()
        if (now == null || !now.hasOlderMessages || result.getOrDefault(0) == 0 || !goOn()) return result
        val added = now.copy(messages = now.messages.filterNot { it.eventIdHex in known })
        if (added.vaultMessages(query).isNotEmpty()) return result
    }
}

internal fun BetaConversation.vaultMessages(query: String, myName: String = ""): List<SpaceMessage> {
    if (!isLocalCoppiceBacked || isLocked) return emptyList()
    val names = memberNames + myName
    val hidden = messages.filter { it.hiddenLocally }.map { it.eventIdHex }.toSet()
    return messages.asSequence().filterNot { it.hiddenLocally }
        .distinctBy { it.eventIdHex }.map { msg ->
            if (msg.isNotice) return@map SpaceMessage(
                "", clockTimeOf(msg.createdAtMs), msg.text.orEmpty(), authorId = "notice", timestamp = msg.createdAtMs, id = msg.eventIdHex, isNotice = true, opensMembers = msg.opensMembers,
            )
            val author = if (msg.fromMe) "You" else msg.senderName ?: "Member"
            SpaceMessage(
                author, clockTimeOf(msg.createdAtMs), msg.text ?: msg.voiceCaption
                    ?: if (msg.isDeleted) "" else if (msg.voiceDurationMs == null && msg.fileName == null) "Attachment" else "",
                file = msg.toAttachment(), voiceSecs = msg.voiceDurationMs?.let(::voiceSeconds),
                authorId = if (msg.fromMe) "self" else "member:${msg.senderAccount ?: author}", timestamp = msg.createdAtMs,
                id = msg.eventIdHex, replyPreview = msg.replyPreviewText.takeIf { msg.replyToEventIdHex !in hidden },
                reactions = msg.reactions.values.groupingBy { it }.eachCount().toList(),
                delivery = with(HaydnFixtureMapper) { msg.toDeliveryState() }, fromMe = msg.fromMe,
                mentions = names, forMe = !msg.fromMe && Mentions.find(msg.text.orEmpty(), listOf(myName)).isNotEmpty(),
                edited = msg.editedAtMs != null, deleted = msg.isDeleted,
            )
        }.filter { query.isBlank() || !it.deleted && !it.isNotice && matchesSearch(query, it.summary, it.author) }.toList()
}
