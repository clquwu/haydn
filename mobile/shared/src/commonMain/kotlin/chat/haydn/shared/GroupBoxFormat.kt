package chat.haydn.shared

import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * How the messages of a group are encrypted. See haydn-nodes/docs/GROUPS.md.
 *
 * - The whole group shares one key. A message is encrypted and sent once, into a box on a server that everybody reads.
 * - The key comes from the owner, through the encrypted chat that the owner has with each member.
 * - Everybody has the key, so it doesn't say who wrote something. Each member signs with a key of their own, and proves
 *   with the first message that it is theirs, see [GroupIntro]. Not even the owner can write as somebody else.
 * - A new key goes out in one message: it holds the key once for each member, encrypted with a secret that only this
 *   member and the owner have (their slot). Whoever was removed has no slot in it.
 */

/** Where a group's messages are. */
@Serializable
data class GroupBox(val server: String, val id: String, val token: String)

/** The group as its owner describes it. */
@Serializable
data class GroupRoster(
    val title: String,
    val members: List<Member>,
    val vault: String = "",
    /** Goes up with each one, so that no member can send an older one again. */
    val number: Long = 0,
) {
    @Serializable
    data class Member(@SerialName("a") val account: String, @SerialName("n") val name: String)
}

/** Shows once that a member's key belongs to their account. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GroupIntro(
    /** The account's record, signed by itself. */
    val statement: String,
    /** One of its devices signs [GroupBoxFormat.introTranscript]. */
    val proof: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val name: String? = null,
)

/** What a message in a box can be. */
sealed interface GroupLetter {
    /** Like in any other chat. */
    class Event(val bytes: ByteArray) : GroupLetter
    /** An event only for one member, such as how to connect a call. */
    class Private(val to: String, val sealed: ByteArray) : GroupLetter
    /** From the owner. If somebody [joined], everybody shows again whose key theirs is. */
    class NewKey(val number: Long, val joined: Boolean, val slots: Map<String, ByteArray>, val sealedBoxes: ByteArray) : GroupLetter
    class Roster(val roster: GroupRoster) : GroupLetter
    data object Leave : GroupLetter
    /** Asks one member to show whose key theirs is, because the message that did is gone. */
    class AskKey(val of: String) : GroupLetter
    /** Nothing but whose key the sender's is. Also stands for a message that was deleted before it was sent, so nobody misses it. */
    data object MyKey : GroupLetter
    /** From a newer version of the app. */
    data object Unknown : GroupLetter
}

/** A message that was opened. Its signature isn't checked yet. */
class SignedLetter(
    val sender: String,
    /** The member's signing key, if this message brings it. */
    val publicKey: ByteArray?,
    val intro: GroupIntro?,
    val letter: GroupLetter,
    /** How many letters its sender had numbered, with this one if it [isNumbered]. */
    val count: Long,
    val isNumbered: Boolean,
    private val signature: ByteArray,
    private val signed: ByteArray,
) {
    fun isSignedWith(key: ByteArray): Boolean = PlatformCrypto.verifies(key, signed, signature)
}

@OptIn(ExperimentalEncodingApi::class)
object GroupBoxFormat {
    const val INTRO_SCOPE = "haydn.group.intro.v1"
    const val MAX_MEMBERS = 250
    /** What a phone that was away gets besides the current key. */
    const val MOST_OLDER_KEYS = 20
    /** A member can have two for a while, see [GroupSecrets.withFreshSlot]. */
    private const val MOST_SLOTS = 2 * MAX_MEMBERS
    /** What servers take. */
    const val MAX_BYTES = 256 * 1024
    private const val VERSION: Byte = 1
    private const val TAG = 8
    private const val ID = 32
    private const val SEALED = 12 + 16
    private const val HAS_INTRO = 1
    private const val IS_NUMBERED = 2
    private const val MOST_LETTERS = 1L shl 48
    private const val EVENT = 1
    private const val PRIVATE = 2
    private const val NEW_KEY = 3
    private const val ROSTER = 4
    private const val LEAVE = 5
    private const val ASK_KEY = 6
    private const val MY_KEY = 7
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val json = Json { ignoreUnknownKeys = true }

    /** Tells phones which key a message needs. Servers learn nothing from it but when the key changed. */
    fun tag(key: ByteArray): ByteArray = derive(key, "tag").copyOf(TAG)

    /** Where members leave letters while no server of the group answers, see `GroupsOnNodes.kt`. */
    fun nodeSecret(key: ByteArray): String = derive(key, "quilibrium").toHexLower()

    fun tagOf(message: ByteArray): ByteArray? = if (message.size > 1 + TAG + SEALED && message[0] == VERSION) message.copyOfRange(1, 1 + TAG) else null

    /** What a device of [account] signs for the key that it uses in this group. */
    fun introTranscript(group: String, account: String, publicKey: ByteArray): ByteArray =
        "$INTRO_SCOPE|$group|$account|${publicKey.toHexLower()}".encodeToByteArray()

    fun seal(
        group: String, key: ByteArray, number: Long, sender: String, privateKey: ByteArray, letter: GroupLetter,
        publicKey: ByteArray? = null, intro: GroupIntro? = null,
        /** See [MessageCounts]. What servers only keep for a moment has no number of its own. */
        count: Long = 0, isNumbered: Boolean = false,
    ): ByteArray {
        require((publicKey == null) == (intro == null)) { "A key needs its proof" }
        val body = Writer().apply {
            bytes(sender.hexToBytes().also { require(it.size == ID) })
            byte((if (intro == null) 0 else HAS_INTRO) or (if (isNumbered) IS_NUMBERED else 0))
            long(count)
            if (publicKey != null && intro != null) {
                part(publicKey)
                part(json.encodeToString(intro).encodeToByteArray())
            }
            write(letter)
        }.done()
        val signature = PlatformCrypto.sign(privateKey, signedPart(group, number, body))
        val plain = Writer().apply {
            byte(signature.size)
            bytes(signature)
            part(body)
        }.done().let { it.copyOf(paddedSize(it.size)) }
        val sealed = PlatformCrypto.aes256GcmEncrypt(derive(key, "messages"), plain, about(group, number))
        return (byteArrayOf(VERSION) + tag(key) + sealed).also { require(it.size <= MAX_BYTES) { "Too long for a group" } }
    }

    /** Null if [message] wasn't made with this key for this group. */
    fun open(group: String, key: ByteArray, number: Long, message: ByteArray): SignedLetter? = runCatching {
        require(tagOf(message).contentEquals(tag(key)))
        val plain = Reader(PlatformCrypto.aes256GcmDecrypt(derive(key, "messages"), message.copyOfRange(1 + TAG, message.size), about(group, number)))
        val signature = plain.bytes(plain.byte())
        val body = plain.part()
        val read = Reader(body)
        val sender = read.bytes(ID).toHexLower()
        val flags = read.byte()
        val hasIntro = flags and HAS_INTRO != 0
        val isNumbered = flags and IS_NUMBERED != 0
        val count = read.long().also { require(it in (if (isNumbered) 1L else 0L)..MOST_LETTERS) }
        val publicKey = if (hasIntro) read.part() else null
        val intro = if (hasIntro) json.decodeFromString<GroupIntro>(read.part().decodeToString(throwOnInvalidSequence = true)) else null
        SignedLetter(sender, publicKey, intro, read.letter(), count, isNumbered, signature, signedPart(group, number, body))
    }.getOrNull()

    /** The same key can't be used for another group, another key's number or something else. */
    private fun signedPart(group: String, number: Long, body: ByteArray): ByteArray =
        "haydn.group.message.v1|$group|$number|".encodeToByteArray() + PlatformCrypto.sha256(body)

    private fun about(group: String, number: Long) = "haydn.group.v1|$group|$number".encodeToByteArray()

    private fun Writer.write(letter: GroupLetter) = when (letter) {
        is GroupLetter.Event -> { byte(EVENT); part(letter.bytes) }
        is GroupLetter.Private -> { byte(PRIVATE); bytes(letter.to.hexToBytes().also { require(it.size == ID) }); part(letter.sealed) }
        is GroupLetter.NewKey -> {
            byte(NEW_KEY)
            long(letter.number)
            byte(if (letter.joined) 1 else 0)
            int(letter.slots.size)
            // In the order of their tags, which says nothing about the members.
            for ((tag, sealed) in letter.slots.entries.sortedBy { it.key }) {
                bytes(tag.hexToBytes().also { require(it.size == TAG) })
                bytes(sealed.also { require(it.size == ID + SEALED) })
            }
            part(letter.sealedBoxes)
        }
        is GroupLetter.Roster -> { byte(ROSTER); part(json.encodeToString(letter.roster).encodeToByteArray()) }
        GroupLetter.Leave -> byte(LEAVE)
        is GroupLetter.AskKey -> { byte(ASK_KEY); bytes(letter.of.hexToBytes().also { require(it.size == ID) }) }
        GroupLetter.MyKey -> byte(MY_KEY)
        GroupLetter.Unknown -> error("Nothing to send")
    }

    private fun Reader.letter(): GroupLetter = when (byte()) {
        EVENT -> GroupLetter.Event(part())
        PRIVATE -> GroupLetter.Private(bytes(ID).toHexLower(), part())
        NEW_KEY -> {
            val number = long()
            val joined = byte() == 1
            val count = int()
            require(count in 0..MOST_SLOTS)
            val slots = (0 until count).associate { bytes(TAG).toHexLower() to bytes(ID + SEALED) }
            GroupLetter.NewKey(number, joined, slots, part())
        }
        ROSTER -> GroupLetter.Roster(json.decodeFromString<GroupRoster>(part().decodeToString(throwOnInvalidSequence = true)).also { require(isValid(it)) })
        LEAVE -> GroupLetter.Leave
        ASK_KEY -> GroupLetter.AskKey(bytes(ID).toHexLower())
        MY_KEY -> GroupLetter.MyKey
        else -> GroupLetter.Unknown
    }

    fun isValid(roster: GroupRoster): Boolean =
        roster.members.size in 1..MAX_MEMBERS && roster.members.all { HEX64.matches(it.account) && it.name.length <= 64 } &&
            roster.members.distinctBy { it.account }.size == roster.members.size && roster.title.length in 1..64 && roster.vault.length <= 129

    fun isValid(boxes: List<GroupBox>): Boolean =
        boxes.size in 1..MAX_BOXES && boxes.all { HEX64.matches(it.id) && HEX64.matches(it.token) && it.server.length in 8..300 }

    // --- A new key ---

    /** [slots] has the secrets of everybody who gets [newKey]. */
    fun newKey(
        group: String, number: Long, newKey: ByteArray, slots: Map<String, ByteArray>, boxes: List<GroupBox>, joined: Boolean = false,
    ): GroupLetter.NewKey {
        require(slots.size <= MOST_SLOTS && isValid(boxes))
        val sealed = slots.values.associate { slot ->
            slotTag(slot, group, number) to PlatformCrypto.aes256GcmEncrypt(derive(slot, "slot"), newKey, about(group, number))
        }
        require(sealed.size == slots.size)
        return GroupLetter.NewKey(number, joined, sealed, PlatformCrypto.aes256GcmEncrypt(derive(newKey, "boxes"), padded(json.encodeToString(boxes)), about(group, number)))
    }

    class Opened(val key: ByteArray, val boxes: List<GroupBox>)

    /** The key and its boxes. Null if there is none for whoever has [slot], who is no longer in the group then. */
    fun openNewKey(group: String, letter: GroupLetter.NewKey, slot: ByteArray): Opened? {
        val sealed = letter.slots[slotTag(slot, group, letter.number)] ?: return null
        val key = PlatformCrypto.aes256GcmDecrypt(derive(slot, "slot"), sealed, about(group, letter.number))
        val boxes = json.decodeFromString<List<GroupBox>>(unpadded(PlatformCrypto.aes256GcmDecrypt(derive(key, "boxes"), letter.sealedBoxes, about(group, letter.number))))
        require(key.size == ID && isValid(boxes)) { "Not a key for a group" }
        return Opened(key, boxes)
    }

    private fun slotTag(slot: ByteArray, group: String, number: Long): String =
        RecoveryBackupCrypto.hkdfSha256(slot, "$group|$number".encodeToByteArray(), "haydn.group.slot-tag.v1".encodeToByteArray(), TAG).toHexLower()

    /** So that a member can say which one they have, without sending it. */
    fun slotName(slot: ByteArray): String = derive(slot, "slot-name").toHexLower()

    // --- For one member only ---

    /**
     * Two members share a secret that nobody else in the group can work out, and that also needs the group's key. So it
     * holds against a quantum computer as far as the group's key does.
     */
    private fun pairKey(group: String, key: ByteArray, number: Long, from: String, to: String, mine: ByteArray, theirs: ByteArray): ByteArray {
        val shared = PlatformCrypto.agree(mine, theirs)
        try {
            return RecoveryBackupCrypto.hkdfSha256(shared + derive(key, "pairs"), "$group|$number|$from|$to".encodeToByteArray(), "haydn.group.pair.v1".encodeToByteArray(), ID)
        } finally {
            shared.fill(0)
        }
    }

    fun sealFor(group: String, key: ByteArray, number: Long, me: String, myPrivateKey: ByteArray, to: String, theirKey: ByteArray, event: ByteArray): GroupLetter.Private {
        val pair = pairKey(group, key, number, from = me, to = to, myPrivateKey, theirKey)
        return GroupLetter.Private(to, PlatformCrypto.aes256GcmEncrypt(pair, event, about(group, number)))
    }

    fun openFrom(group: String, key: ByteArray, number: Long, from: String, theirKey: ByteArray, me: String, myPrivateKey: ByteArray, letter: GroupLetter.Private): ByteArray? =
        runCatching {
            require(letter.to == me)
            PlatformCrypto.aes256GcmDecrypt(pairKey(group, key, number, from = from, to = me, myPrivateKey, theirKey), letter.sealed, about(group, number))
        }.getOrNull()

    // --- What servers answer ---

    class Arrived(val number: Long, val atMs: Long, val message: ByteArray)

    class Page(val lost: Long, val more: Boolean, val messages: List<Arrived>)

    /** Throws if this isn't what a box answers. */
    fun page(bytes: ByteArray): Page {
        val read = Reader(bytes)
        require(read.byte() == 1) { "Not an answer from a box" }
        val more = read.byte() == 1
        val lost = read.long()
        val messages = ArrayList<Arrived>()
        while (!read.isAtEnd()) {
            val number = read.long()
            require(number > (messages.lastOrNull()?.number ?: 0)) { "Not in order" }
            messages += Arrived(number, read.long(), read.part())
        }
        return Page(lost, more, messages)
    }

    private fun derive(key: ByteArray, use: String): ByteArray {
        require(key.size == ID) { "Not a key for a group" }
        return RecoveryBackupCrypto.hkdfSha256(key, ByteArray(ID), "haydn.group.$use.v1".encodeToByteArray(), ID)
    }

    /** In steps of about an eighth, so the length says little about how many are in the group. */
    private fun paddedSize(size: Int): Int {
        var step = 256
        while (step * 16 <= size) step *= 2
        return (size + step - 1) / step * step
    }

    private fun padded(text: String): ByteArray = Writer().apply { part(text.encodeToByteArray()) }.done().let { it.copyOf((it.size + 1023) / 1024 * 1024) }

    private fun unpadded(bytes: ByteArray): String = Reader(bytes).part().decodeToString(throwOnInvalidSequence = true)

    private const val MAX_BOXES = 4

    private class Writer {
        private var out = ByteArray(1024)
        private var size = 0

        fun bytes(add: ByteArray) {
            if (size + add.size > out.size) out = out.copyOf(maxOf(out.size * 2, size + add.size))
            add.copyInto(out, size)
            size += add.size
        }

        fun byte(value: Int) = bytes(byteArrayOf(value.toByte()))
        fun int(value: Int) = bytes(ByteArray(4) { (value ushr (24 - 8 * it)).toByte() })
        fun long(value: Long) = bytes(ByteArray(8) { (value ushr (56 - 8 * it)).toByte() })
        fun part(add: ByteArray) { int(add.size); bytes(add) }
        fun done(): ByteArray = out.copyOf(size)
    }

    private class Reader(private val from: ByteArray) {
        private var at = 0

        fun bytes(count: Int): ByteArray {
            require(count >= 0 && count <= from.size - at) { "Cut off" }
            return from.copyOfRange(at, at + count).also { at += count }
        }

        fun byte(): Int = bytes(1)[0].toInt() and 0xff
        fun int(): Int = bytes(4).fold(0) { sum, byte -> (sum shl 8) or (byte.toInt() and 0xff) }
        fun long(): Long = bytes(8).fold(0L) { sum, byte -> (sum shl 8) or (byte.toLong() and 0xff) }
        fun part(): ByteArray = bytes(int())
        fun isAtEnd(): Boolean = at == from.size
    }
}
