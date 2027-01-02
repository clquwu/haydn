package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.Serializable

/*
 * What a phone keeps of a group, and the rules for it. The encryption is in `GroupBoxFormat.kt`, and
 * everything that needs a server in `BetaControllerGroupBoxes.kt`.
 */

/** Messages stay on a server for 14 days. After that nobody needs what was replaced before. */
internal const val GROUP_LEFTOVERS_MS = 15L * 24 * 3_600_000

/** The owner's phone makes a new key after this long, so that a stolen one doesn't open everything. */
internal const val GROUP_KEY_LIFE_MS = 7L * 24 * 3_600_000

/** Nobody has to look further back than this for whose a key is. */
private const val SHOW_KEY_AGAIN_MS = 7L * 24 * 3_600_000

/**
 * Each member's own secret is replaced after this long, at a random time for each. Until they have the next one, both work.
 * The owner has another chat with each member, and a server must not see that all of those get something at the same time.
 */
internal const val GROUP_SLOT_LEAST_MS = 5L * 24 * 3_600_000
internal const val GROUP_SLOT_MOST_MS = 9L * 24 * 3_600_000

private fun nextSlotAt(nowMs: Long): Long = nowMs + kotlin.random.Random.nextLong(GROUP_SLOT_LEAST_MS, GROUP_SLOT_MOST_MS)

/** Whoever hasn't read a new key yet still listens at the box before it. */
private const val WAKE_OLD_BOXES_MS = 2L * 24 * 3_600_000

private const val HASH_CHARS = 8
private const val HELD_MS = 3L * 24 * 3_600_000
private const val MOST_SEEN = 1_500
private const val MOST_HELD_POSTS = 200
private const val MOST_HELD_CHARS = 500_000

@Serializable
data class GroupKey(val number: Long, val keyHex: String, val replacedAtMs: Long = 0, val madeAtMs: Long = 0)

@Serializable
data class KnownBox(
    val box: GroupBox,
    /** The number of the last message that this phone read. */
    val read: Long = 0,
    val replacedAtMs: Long = 0,
    /** The number of the newest list of members. New members begin there. */
    val rosterAt: Long = 0,
    /** The server doesn't know it any more. */
    val gone: Boolean = false,
    /** With which key the group began to use it. 0 if that isn't known. */
    val madeWith: Long = 0,
    /** Messages were deleted there before this phone read them. Another box may still have them. */
    val skipped: Boolean = false,
    /** The owner told the server that it was replaced. */
    val closed: Boolean = false,
)

/** An encrypted message on its way to the group's servers. */
@Serializable
data class BoxPost(
    val message: String = "",
    /** An event that isn't encrypted yet, because the key or the box for it is still being made. */
    val plain: String = "",
    /** The IDs of the boxes that still get it. Null until somebody tried: then it is for all of them. */
    val left: List<String>? = null,
    /** The message in the chat, if there is one. */
    val eventIdHex: String = "",
    val createdAtMs: Long = 0,
    /** At least one server has it. */
    val sent: Boolean = false,
    /** Servers delete it after this long. 0: as late as they can. */
    val keepSeconds: Int = 0,
    val isRoster: Boolean = false,
    /** Its number among the letters of this phone, see [MessageCounts]. 0 while it isn't encrypted, and for calls. */
    val number: Long = 0,
    /** Whether locked phones tell about it, as a [WakeKind]. */
    val wakes: String = "",
    /** 0, [HANDED_TO_NODES], or [ON_NODES] once at least one of them has it, see `GroupsOnNodes.kt`. */
    val nodes: Int = 0,
) {
    /** Nobody can have it yet. */
    val isUnsent: Boolean get() = !sent && nodes == 0

    companion object {
        /** It may be on one of them. */
        const val HANDED_TO_NODES = 1
        const val ON_NODES = 2
    }
}

/** A message that this phone can't open or check yet. */
@Serializable
data class HeldPost(
    val message: String,
    val atMs: Long,
    val heldAtMs: Long,
    val needsKeyOf: String = "",
    val fromNodes: Boolean = false,
    /** Saved random time (1 to 6 hours after [heldAtMs]) before asking owner for an unknown-tag letter seen on only one box. */
    val askAtMs: Long = 0L,
    /** First box ID that delivered this letter, so delivery from a second box confirms it is real. */
    val boxId: String = "",
    /** True once two distinct boxes delivered this same held letter. */
    val onTwoBoxes: Boolean = false,
)

/** What the owner's phone still has to do after a change. The new list of members and the title are in the group already. */
@Serializable
data class GroupPlans(
    val roster: Boolean = false, val newKey: Boolean = false, val newBoxes: Boolean = false,
    /** No server answered when somebody was removed. They don't have the new key, but still know the boxes. */
    val boxesLater: Boolean = false,
) {
    val isEmpty: Boolean get() = !roster && !newKey && !newBoxes && !boxesLater
    /** Until then, whoever was removed could read what is sent. */
    val holdsUp: Boolean get() = newKey || newBoxes
}

/** Which phone of a member showed that a signing key is theirs, and under which record of their account. Empty once that phone is gone. */
@Serializable
data class KeyPhone(val device: String, val revision: Long)

@OptIn(ExperimentalEncodingApi::class)
internal fun letterHash(message: ByteArray): String = Base64.encode(PlatformCrypto.sha256(message).copyOf(HASH_CHARS / 4 * 3))

@OptIn(ExperimentalEncodingApi::class)
@Serializable
data class GroupSecrets(
    /** The newest first. */
    val keys: List<GroupKey>,
    /** Those in use, and older ones that may still have something. */
    val boxes: List<KnownBox>,
    /** For signing. Only for this group. */
    val privateKey: String,
    val publicKey: String,
    /** What the owner encrypts new keys for this member with. */
    val slot: String = "",
    /** The same for everybody, on the owner's phone. */
    val slots: Map<String, String> = emptyMap(),
    /** What members had before, until they say that they have the one in [slots]. */
    val oldSlots: Map<String, String> = emptyMap(),
    /** By member, when the owner's phone replaces it. */
    val slotsDueMs: Map<String, Long> = emptyMap(),
    /** Boxes that the owner's phone began to make, and that may exist without being used. */
    val tried: List<GroupBox> = emptyList(),
    /** On the owner's phone: the first key of each member. */
    val since: Map<String, Long> = emptyMap(),
    /** The signing keys of the others, by account. Each was proven. */
    val memberKeys: Map<String, String> = emptyMap(),
    /** Until when each proof is good. A later one counts more, so nobody can bring back an old key. */
    val keysUntil: Map<String, Long> = emptyMap(),
    /** Whose phone it was. A key counts only as long as that phone belongs to the account. */
    val keyPhones: Map<String, KeyPhone> = emptyMap(),
    /** On the owner's phone: with which phone of each member the user made the group or added them. No other one gets a key. */
    val letIn: Map<String, KeyPhone> = emptyMap(),
    /** With which of the group's keys this phone last showed whose its signing key is, and when. */
    val shownWith: Long = 0,
    val shownAtMs: Long = 0,
    /** The first key that the newest member has. */
    val joinedWith: Long = 0,
    /** By account, when this phone last asked for a key. */
    val askedAtMs: Map<String, Long> = emptyMap(),
    /** What arrived lately, since each message comes from two servers. */
    val seen: String = "",
    val posts: List<BoxPost> = emptyList(),
    val plans: GroupPlans = GroupPlans(),
    /** Members who get the key once the new list is on a server. */
    val toInvite: Set<String> = emptySet(),
    val held: List<HeldPost> = emptyList(),
    /** False until the first list of members came. */
    val hasRoster: Boolean = false,
    /** The number of the newest one. */
    val rosterNumber: Long = 0,
    /** When this phone last asked the owner for the keys, because it missed too much. */
    val askedOwnerAtMs: Long = 0,
    /** When it last found that messages were deleted before it could read them. */
    val missedAtMs: Long = 0,
    /** How many letters this phone numbered. */
    val numbered: Long = 0,
    /** By member, which of their letters came. */
    val counts: Map<String, MessageCounts> = emptyMap(),
    /** When one of the group's servers last answered, when nodes last showed everything instead, and when this phone last used them. */
    val serversSaidAtMs: Long = 0,
    val nodesSaidAtMs: Long = 0,
    val onNodesAtMs: Long = 0,
    /** On the maker's phone after a restore: members who are only here because the saved contact list named them. */
    val again: Set<String> = emptySet(),
    /** The number of the list of members that this rests on. 0 if nobody knows it. */
    val savedListNumber: Long = 0,
    /** On a member's phone: the owner's newest list as it came, how the owner's phone proved its key, and that key (kept even after the old phone is gone). */
    val listLetter: String = "",
    val ownerIntro: GroupIntro? = null,
    val ownerKey: String = "",
) {
    val key: GroupKey get() = keys.first()
    val current: List<KnownBox> get() = boxes.filter { it.replacedAtMs == 0L }

    /** Everything is read for as long as somebody could still have written there. */
    val readable: List<KnownBox> get() = boxes.filterNot { it.gone }

    private val canSeal: Boolean get() = current.isNotEmpty() && !plans.holdsUp

    /** Every box has lost something that this phone never read. */
    val hasMissed: Boolean get() = current.filterNot { it.gone }.let { boxes -> boxes.isNotEmpty() && boxes.all { it.skipped } }

    private fun showsKey(nowMs: Long) = shownWith < joinedWith || shownWith == 0L || nowMs - shownAtMs !in 0 until SHOW_KEY_AGAIN_MS

    /** Encrypts [letter] with the newest key. [intro] is only asked for when the others may not know this phone's key. */
    fun seal(group: String, me: String, letter: GroupLetter, nowMs: Long, intro: (ByteArray) -> GroupIntro, isNumbered: Boolean = true): Pair<ByteArray, GroupSecrets> {
        val public = Base64.decode(publicKey)
        val shows = showsKey(nowMs)
        val count = if (isNumbered) numbered + 1 else numbered
        val message = GroupBoxFormat.seal(
            group, key.keyHex.hexToBytes(), key.number, me, Base64.decode(privateKey), letter,
            public.takeIf { shows }, if (shows) intro(public) else null, count, isNumbered,
        )
        return message to (if (shows) copy(shownWith = key.number, shownAtMs = nowMs) else this).copy(numbered = count)
    }

    fun withPost(
        message: ByteArray, nowMs: Long, eventIdHex: String = "", keepSeconds: Int = 0, isRoster: Boolean = false, only: List<String>? = null, wakes: String = "",
    ): GroupSecrets = copy(
        posts = posts + BoxPost(Base64.encode(message), left = only, eventIdHex = eventIdHex, createdAtMs = nowMs, keepSeconds = keepSeconds, isRoster = isRoster, wakes = wakes, number = if (keepSeconds == 0) numbered else 0),
        seen = seenWith(hashOf(message)),
    )

    /** An event for everybody. It is encrypted right away, or once there is a key and a box for it. */
    fun withEvent(group: String, me: String, event: ByteArray, nowMs: Long, eventIdHex: String, wakes: String, intro: (ByteArray) -> GroupIntro): GroupSecrets {
        if (!canSeal) return copy(posts = posts + BoxPost(plain = Base64.encode(event), eventIdHex = eventIdHex, createdAtMs = nowMs, wakes = wakes))
        val (message, next) = seal(group, me, GroupLetter.Event(event), nowMs, intro)
        return next.withPost(message, nowMs, eventIdHex, wakes = wakes)
    }

    /** Something between the phones. Without a box there is nobody to tell. */
    fun withLetter(group: String, me: String, letter: GroupLetter, nowMs: Long, intro: (ByteArray) -> GroupIntro, keepSeconds: Int = 0): GroupSecrets {
        if (current.isEmpty()) return this
        val (message, next) = seal(group, me, letter, nowMs, intro, isNumbered = keepSeconds == 0)
        return next.withPost(message, nowMs, keepSeconds = keepSeconds)
    }

    /**
     * Part of a call, which servers only keep for [keepSeconds]. So it doesn't count as having shown this phone's key: a
     * message that stays does that first. [showsKey] is for whoever is in the call and has to answer right away.
     */
    fun withCall(
        group: String, me: String, letter: GroupLetter, nowMs: Long, keepSeconds: Int, wakes: String, showsKey: Boolean, intro: (ByteArray) -> GroupIntro,
    ): GroupSecrets {
        val shown = if (keepSeconds > 0 && showsKey(nowMs)) withLetter(group, me, GroupLetter.MyKey, nowMs, intro) else this
        val (message, next) = (if (showsKey && shown === this) copy(shownWith = 0) else shown).seal(group, me, letter, nowMs, intro, isNumbered = keepSeconds == 0)
        val after = if (keepSeconds > 0) next.copy(shownWith = shown.shownWith, shownAtMs = shown.shownAtMs) else next
        return after.withPost(message, nowMs, keepSeconds = keepSeconds, wakes = wakes)
    }

    private fun withEventsSealed(group: String, me: String, nowMs: Long, intro: (ByteArray) -> GroupIntro): GroupSecrets {
        val (waiting, others) = posts.partition { it.plain.isNotEmpty() }
        return waiting.fold(copy(posts = others)) { next, post ->
            val (message, after) = next.seal(group, me, GroupLetter.Event(Base64.decode(post.plain)), nowMs, intro)
            val sealed = after.withPost(message, nowMs, post.eventIdHex, wakes = post.wakes)
            sealed.copy(posts = sealed.posts.dropLast(1) + sealed.posts.last().copy(createdAtMs = post.createdAtMs))
        }
    }

    /** The key that opens [message], and what is in it. Null if this phone doesn't have that key. */
    fun open(group: String, message: ByteArray): Pair<GroupKey, SignedLetter>? {
        val tag = GroupBoxFormat.tagOf(message) ?: return null
        return keys.firstNotNullOfOrNull { known ->
            val key = known.keyHex.hexToBytes()
            if (!GroupBoxFormat.tag(key).contentEquals(tag)) null else GroupBoxFormat.open(group, key, known.number, message)?.let { known to it }
        }
    }

    /** The key that a waiting [post] was encrypted with. */
    fun keyOf(post: BoxPost): GroupKey? = GroupBoxFormat.tagOf(Base64.decode(post.message))?.let { tag -> keys.firstOrNull { GroupBoxFormat.tag(it.keyHex.hexToBytes()).contentEquals(tag) } }

    fun signingKeyOf(account: String): ByteArray? = memberKeys[account]?.let { Base64.decode(it) }

    fun withKeyOf(account: String, key: ByteArray, until: Long, phone: KeyPhone): GroupSecrets = copy(
        memberKeys = memberKeys + (account to Base64.encode(key)), keysUntil = keysUntil + (account to until), keyPhones = keyPhones + (account to phone),
        askedAtMs = askedAtMs - account,
    )

    /**
     * Whether a key that is proven [until] then can take the place of the one that is known. A proof under a newer record of the
     * account always does, and one under an older record never: a phone that was removed still has that one.
     */
    fun isNewer(account: String, until: Long, revision: Long): Boolean {
        val known = keyPhones[account]?.revision ?: 0
        return revision > known || revision == known && until > (keysUntil[account] ?: 0)
    }

    /** Whether [account] can sign with the key that [phone] showed from now on. For the owner, only the phone that made the group counts. */
    fun mayBeKeyOf(account: String, until: Long, phone: KeyPhone, isOwner: Boolean): Boolean =
        isNewer(account, until, phone.revision) && (!isOwner || isFromOneOf(account, setOf(phone.device)))

    /**
     * Whether the signing key of [account], or the phone that was let in, isn't among their [devices] any more, by their record [revision].
     * An older record than the one that the phone belongs to says nothing about it.
     */
    fun isFromGonePhone(account: String, devices: Set<String>, revision: Long): Boolean =
        listOfNotNull(keyPhones[account], letIn[account]).any { phone -> phone.device.isNotEmpty() && revision >= phone.revision && devices.none { it.equals(phone.device, ignoreCase = true) } }

    /** Whether [account] signs here with a phone that is among their [devices]. */
    fun isFromOneOf(account: String, devices: Set<String>): Boolean = keyPhones[account]?.device?.takeIf { it.isNotEmpty() }?.let { phone -> devices.any { it.equals(phone, ignoreCase = true) } } == true

    /** Nothing that was signed with it counts any more. [revision] is the record without that phone, so no older one brings it back. */
    fun withoutKeyOfGonePhone(account: String, revision: Long): GroupSecrets =
        copy(memberKeys = memberKeys - account, keyPhones = keyPhones + (account to KeyPhone("", revision)), letIn = letIn - account)

    /**
     * Only for those in [accounts]. The end of each proof stays until it is over, or somebody could show an old one again
     * once its member is back.
     */
    fun withKeysOnlyOf(accounts: Set<String>, nowMs: Long): GroupSecrets =
        copy(memberKeys = memberKeys.filterKeys { it in accounts }, keysUntil = keysUntil.filter { (account, until) -> account in accounts || until * 1000 > nowMs },
            keyPhones = keyPhones.filterKeys { it in accounts || (keysUntil[it] ?: 0) * 1000 > nowMs }, counts = counts.filterKeys { it in accounts }, letIn = letIn.filterKeys { it in accounts },
            again = again.intersect(accounts))

    // --- What got lost ---

    /** What a letter from [sender] says about those before it. The first one is where this phone begins to count. */
    fun withCount(sender: String, letter: SignedLetter, atMs: Long, nowMs: Long, fromNodes: Boolean = false): GroupSecrets {
        val before = counts[sender] ?: MessageCounts(came = null)
        // Some of those before it may only be in the boxes later. The next letter from there says whether one is missing.
        val next = if (fromNodes) (if (letter.isNumbered) before.withNumberAhead(letter.count) else before)
        else if (letter.isNumbered) before.withNumber(letter.count, atMs, nowMs) else before.upTo(letter.count, atMs, nowMs)
        return copy(counts = counts + (sender to next.copy(unconfirmedSinceMs = 0, heardAtMs = 0)))
    }

    /** Every box was read to the end, beginning at [startedAtMs]. */
    fun withLooked(startedAtMs: Long): GroupSecrets = copy(counts = counts.mapValues { it.value.lookedInGroup(startedAtMs) })

    fun wantsLook(nowMs: Long): Boolean = counts.values.any { it.wantsLookInGroup(nowMs) }

    /** What this phone can't open yet may be what seems to be missing, or what somebody wrote while the servers were down. */
    fun mayFindMore(nowMs: Long): Boolean = held.any { nowMs - it.heldAtMs < HELD_MS } || (onNodesAtMs != 0L && nowMs - onNodesAtMs < AFTER_OUTAGE_MS)

    // --- What can't be read yet ---

    fun withHeld(
        message: ByteArray,
        atMs: Long,
        nowMs: Long,
        needsKeyOf: String = "",
        fromNodes: Boolean = false,
        boxId: String = "",
        askAtMs: Long = 0L,
    ): GroupSecrets {
        val text = Base64.encode(message)
        if (held.any { it.message == text }) {
            return copy(
                held = held.map {
                    if (it.message != text) it
                    else {
                        val twoBoxes = it.onTwoBoxes || (boxId.isNotEmpty() && it.boxId.isNotEmpty() && it.boxId != boxId)
                        it.copy(needsKeyOf = needsKeyOf, boxId = it.boxId.ifEmpty { boxId }, onTwoBoxes = twoBoxes)
                    }
                },
            )
        }
        var chars = 0
        return copy(
            held = (held + HeldPost(text, atMs, nowMs, needsKeyOf, fromNodes, askAtMs = askAtMs, boxId = boxId))
                .takeLast(MOST_HELD_POSTS)
                .takeLastWhile { chars += it.message.length; chars <= MOST_HELD_CHARS },
        )
    }

    /** Marks an already-held letter as delivered by a second distinct box. Returns [this] if unchanged. */
    fun withHeldSeenOnBox(message: ByteArray, boxId: String): GroupSecrets {
        if (boxId.isEmpty() || held.isEmpty()) return this
        val text = Base64.encode(message)
        val match = held.firstOrNull { it.message == text } ?: return this
        if (match.onTwoBoxes || match.boxId.isEmpty() || match.boxId == boxId) return this
        return copy(held = held.map { if (it.message == text) it.copy(onTwoBoxes = true) else it })
    }

    // --- Each message comes from two servers ---

    fun hashOf(message: ByteArray): String = letterHash(message)

    fun hasSeen(hash: String): Boolean {
        var at = seen.indexOf(hash)
        while (at >= 0 && at % HASH_CHARS != 0) at = seen.indexOf(hash, at + 1)
        return at >= 0
    }

    fun withSeen(hash: String): GroupSecrets = copy(seen = seenWith(hash))

    private fun seenWith(hash: String) = (seen + hash).takeLast(MOST_SEEN * HASH_CHARS)

    fun withRead(boxId: String, number: Long): GroupSecrets = mapBox(boxId) { if (number > it.read) it.copy(read = number) else it }

    /** What the last page of a box says about the messages before it. One box that has everything is enough. */
    fun withPageRead(boxId: String, isLost: Boolean): GroupSecrets = when {
        isLost -> mapBox(boxId) { it.copy(skipped = true) }
        boxes.none { it.skipped } || boxes.any { it.box.id == boxId && it.skipped } -> this
        else -> copy(boxes = boxes.map { it.copy(skipped = false) })
    }

    fun mapBox(id: String, change: (KnownBox) -> KnownBox): GroupSecrets = copy(boxes = boxes.map { if (it.box.id == id) change(it) else it })

    // --- New keys ---

    /**
     * What a [letter] from the owner brings. Null if there is nothing in it for this phone, which is no longer in the group
     * then. The same key again, or an older one, changes nothing.
     */
    fun withNewKey(group: String, letter: GroupLetter.NewKey, nowMs: Long): GroupSecrets? {
        if (letter.number <= key.number) return this
        val opened = GroupBoxFormat.openNewKey(group, letter, slot.hexToBytes()) ?: return null
        return replaced(GroupKey(letter.number, opened.key.toHexLower(), madeAtMs = nowMs), opened.boxes, nowMs, letter.joined)
    }

    private fun replaced(new: GroupKey, newBoxes: List<GroupBox>, nowMs: Long, joined: Boolean): GroupSecrets {
        val known = boxes.associateBy { it.box.id }
        val ids = newBoxes.mapTo(HashSet()) { it.id }
        return copy(
            keys = listOf(new) + keys.map { if (it.replacedAtMs == 0L) it.copy(replacedAtMs = nowMs) else it },
            boxes = newBoxes.map { known[it.id]?.copy(box = it, replacedAtMs = 0) ?: KnownBox(it, madeWith = new.number) } +
                boxes.filter { it.box.id !in ids }.map { if (it.replacedAtMs == 0L) it.copy(replacedAtMs = nowMs) else it },
            joinedWith = if (joined) new.number else joinedWith,
        )
    }

    /** What nobody can need any more. */
    fun withoutLeftovers(nowMs: Long): GroupSecrets {
        fun isOld(replacedAtMs: Long) = replacedAtMs != 0L && nowMs - replacedAtMs > GROUP_LEFTOVERS_MS
        val left = posts.filter { nowMs - it.createdAtMs <= if (it.sent) SECOND_COPY_MS else GROUP_LEFTOVERS_MS }
        return withPostsLeft(left).copy(
            keys = keys.filterNot { isOld(it.replacedAtMs) },
            boxes = boxes.filterNot { isOld(it.replacedAtMs) },
            held = held.filter { nowMs - it.heldAtMs <= GROUP_LEFTOVERS_MS },
        )
    }

    // --- On the owner's phone ---

    /**
     * The next key, for [members]. [newBoxes] replace the current ones when somebody was removed, who could go on reading
     * along there, although not understand anything. The old boxes get the key, the new ones the list of members.
     * [boxesLater]: they are needed, but no server answers.
     */
    fun changed(
        group: String, me: String, roster: GroupRoster, newBoxes: List<GroupBox>?, nowMs: Long, intro: (ByteArray) -> GroupIntro, boxesLater: Boolean = false,
    ): GroupSecrets {
        val others = roster.members.map { it.account } - me
        val nextSlots = others.associateWith { slots[it] ?: PlatformCrypto.randomBytes(32).toHexLower() }
        val joined = others.any { it !in slots }
        val to = newBoxes ?: current.map { it.box }
        val new = GroupKey(key.number + 1, PlatformCrypto.randomBytes(32).toHexLower(), madeAtMs = nowMs)
        // Everybody who was in it learns the new one, or that there is none for them.
        val told = if (slots.isEmpty()) this else {
            val letter = GroupBoxFormat.newKey(group, new.number, new.keyHex.hexToBytes(), withSlotsBefore(nextSlots), to, joined)
            val (message, next) = seal(group, me, letter, nowMs, intro)
            next.withPost(message, nowMs, only = current.map { it.box.id })
        }
        val next = told.replaced(new, to, nowMs, joined)
        return next.copy(
            tried = tried - to.toSet(),
            slots = nextSlots, slotsDueMs = nextSlots.keys.associateWith { slotsDueMs[it] ?: nextSlotAt(nowMs) }, oldSlots = oldSlots.filterKeys { it in slots && it in nextSlots }, since = others.associateWith { since[it] ?: new.number },
            toInvite = (toInvite + others.filter { it !in slots }).filterTo(HashSet()) { it in nextSlots }, plans = GroupPlans(boxesLater = boxesLater), hasRoster = true,
        ).withKeysOnlyOf(nextSlots.keys, nowMs).withRoster(group, me, roster, nowMs, intro).withEventsSealed(group, me, nowMs, intro)
    }

    /** Whoever hasn't got the next secret yet can still open a key with the one before. */
    private fun withSlotsBefore(next: Map<String, String>): Map<String, ByteArray> =
        (next + oldSlots.filterKeys { it in slots && it in next }.map { (account, slot) -> "$account before" to slot }).mapValues { it.value.hexToBytes() }

    /** The current key, for those who have the one [before]. */
    internal fun sealedKeyAgain(group: String, me: String, before: GroupKey): ByteArray {
        val letter = GroupBoxFormat.newKey(group, key.number, key.keyHex.hexToBytes(), withSlotsBefore(slots), current.map { it.box })
        return GroupBoxFormat.seal(group, before.keyHex.hexToBytes(), before.number, me, Base64.decode(privateKey), letter, count = numbered)
    }

    /** Tells everybody the title and who is in the group. */
    fun withRoster(group: String, me: String, roster: GroupRoster, nowMs: Long, intro: (ByteArray) -> GroupIntro): GroupSecrets {
        val number = rosterNumber + 1
        val (message, next) = seal(group, me, GroupLetter.Roster(roster.copy(number = number)), nowMs, intro)
        return next.withPost(message, nowMs, isRoster = true).copy(plans = plans.copy(roster = false), rosterNumber = number)
    }

    /**
     * Gives [account] a new secret, through the chat with them. Somebody who copied a phone has the old one, and with it could
     * open each new key. Whoever didn't say that they have their last one gets that again.
     */
    fun withFreshSlot(account: String, nowMs: Long): GroupSecrets {
        val slot = slots[account] ?: return this
        val next = copy(toInvite = toInvite + account, slotsDueMs = slotsDueMs + (account to nextSlotAt(nowMs)))
        return if (account in oldSlots) next
        else next.copy(slots = slots + (account to PlatformCrypto.randomBytes(32).toHexLower()), oldSlots = oldSlots + (account to slot))
    }

    /** For everybody at once. Only when they can't hear anything in another way. */
    fun withFreshSlots(nowMs: Long): GroupSecrets = slots.keys.fold(this) { next, account -> next.withFreshSlot(account, nowMs) }

    /** Whose secret is to be replaced, and since when. Also if the clock was wrong when that was planned. */
    fun overdueSlots(nowMs: Long): List<Pair<String, Long>> =
        slots.keys.map { it to (slotsDueMs[it] ?: 0L) }.filter { (_, dueMs) -> dueMs <= nowMs || dueMs - nowMs > GROUP_SLOT_MOST_MS }

    /** [account] has the secret that is called [name]. Null if that isn't the newest one. */
    fun withSlotThere(account: String, name: String): GroupSecrets? =
        takeIf { slots[account]?.let { GroupBoxFormat.slotName(it.hexToBytes()) } == name }?.copy(oldSlots = oldSlots - account)

    fun withoutSlot(account: String): GroupSecrets = copy(slots = slots - account, oldSlots = oldSlots - account, since = since - account, toInvite = toInvite - account, slotsDueMs = slotsDueMs - account, again = again - account)

    /** The keys before the current one that [account] was there for, and that somebody may still have used. */
    fun olderKeysFor(account: String): List<GroupKey> {
        val first = since[account] ?: return emptyList()
        return keys.drop(1).filter { it.number >= first }.take(GroupBoxFormat.MOST_OLDER_KEYS)
    }

    /** Where [account] begins to read a box that it doesn't know. */
    fun startFor(account: String, box: KnownBox): Long {
        val first = since[account]
        return if (first != null && first <= box.madeWith) 0 else maxOf(0, box.rosterAt - 1)
    }

    /** Boxes that nobody needs any more, once they got the new key: a closed one takes little more. */
    fun toClose(): List<GroupBox> = tried + boxes.filter { it.replacedAtMs != 0L && !it.gone && !it.closed && nextFor(it.box.id) == null }.map { it.box }

    fun withClosed(boxId: String): GroupSecrets = mapBox(boxId) { it.copy(closed = true) }.copy(tried = tried.filterNot { it.id == boxId })

    // --- Sending ---

    /** The boxes where phones may listen, each time all that were used together. */
    fun boxesToWake(nowMs: Long): List<List<GroupBox>> =
        boxes.filter { it.replacedAtMs == 0L || nowMs - it.replacedAtMs in 0 until WAKE_OLD_BOXES_MS }.groupBy { it.replacedAtMs }.values.map { group -> group.map { it.box } }

    /** The next message for each box, in their order: a new key has to arrive before what needs it. */
    fun nextPosts(): Map<KnownBox, BoxPost> = boxes.mapNotNull { box -> nextFor(box.box.id)?.let { box to it } }.toMap()

    fun nextFor(boxId: String): BoxPost? {
        val box = boxes.firstOrNull { it.box.id == boxId && !it.gone } ?: return null
        return posts.firstOrNull { it.message.isNotEmpty() && (it.left?.contains(boxId) ?: (box.replacedAtMs == 0L)) }
    }

    /** The box has [post] as its message [number]. Null: it can't get it at all. */
    fun withPosted(boxId: String, post: BoxPost, number: Long?): GroupSecrets {
        val now = posts.map {
            if (it.message != post.message) return@map it
            val left = (it.left ?: current.map { each -> each.box.id }) - boxId
            it.copy(left = left, sent = it.sent || number != null)
        }.filterNot { it.left?.isEmpty() == true }
        val next = copy(posts = now)
        return if (number == null || !post.isRoster) next else next.mapBox(boxId) { it.copy(rosterAt = maxOf(it.rosterAt, number)) }
    }

    /** A box that is full takes nothing more after it was replaced. The one in use has room again later. */
    fun withFullBox(boxId: String, post: BoxPost): GroupSecrets = if (boxes.any { it.box.id == boxId && it.replacedAtMs != 0L }) withPosted(boxId, post, number = null) else this

    /** A message that wasn't sent yet, because it was deleted before. */
    fun withoutPost(group: String, me: String, eventIdHex: String): GroupSecrets {
        val gone = posts.filter { it.eventIdHex == eventIdHex && it.isUnsent }
        if (gone.isEmpty()) return this
        val next = withPostsLeft(posts - gone.toSet())
        // The others would miss its number, so an empty letter goes out with it.
        val empty = gone.filter { it.number > 0 }.map { post ->
            val message = GroupBoxFormat.seal(group, key.keyHex.hexToBytes(), key.number, me, Base64.decode(privateKey), GroupLetter.MyKey, count = post.number, isNumbered = true)
            BoxPost(Base64.encode(message), left = post.left, createdAtMs = post.createdAtMs, number = post.number) to hashOf(message)
        }
        return next.copy(posts = next.posts + empty.map { it.first }, seen = empty.fold(next.seen) { all, (_, hash) -> (all + hash).takeLast(MOST_SEEN * HASH_CHARS) })
    }

    /** One that never went out may have been the one that showed this phone's key. */
    private fun withPostsLeft(left: List<BoxPost>): GroupSecrets =
        if (left.size == posts.size) this else copy(posts = left, shownWith = if (posts.any { it.isUnsent && it !in left }) 0 else shownWith)

    companion object {
        /** The second server only gets this long to come back, once the first one has a message. */
        private const val SECOND_COPY_MS = 3L * 24 * 3_600_000

        private fun signing(): Pair<String, String> = PlatformCrypto.newSigningKey().let { Base64.encode(it.privateKey) to Base64.encode(it.publicKey) }

        /** For the owner. The first key goes out with [changed]. */
        fun new(nowMs: Long): GroupSecrets {
            val (private, public) = signing()
            return GroupSecrets(
                listOf(GroupKey(0, PlatformCrypto.randomBytes(32).toHexLower(), replacedAtMs = nowMs)), emptyList(), private, public,
                plans = GroupPlans(roster = true, newKey = true, newBoxes = true), hasRoster = true,
            )
        }

        /** For somebody whom the [owner] just added. [from] is what they don't have to read, by box. */
        fun joining(number: Long, keyHex: String, slot: String, boxes: List<GroupBox>, from: Map<String, Long>, owner: String, ownerKey: String, nowMs: Long = 0, ownerPhone: KeyPhone? = null): GroupSecrets {
            val (private, public) = signing()
            return GroupSecrets(
                keys = listOf(GroupKey(number, keyHex, madeAtMs = nowMs)), boxes = boxes.map { KnownBox(it, read = from[it.id] ?: 0) },
                privateKey = private, publicKey = public, slot = slot, memberKeys = mapOf(owner to ownerKey), joinedWith = number,
                keyPhones = ownerPhone?.let { mapOf(owner to it) }.orEmpty(),
            )
        }
    }
}
