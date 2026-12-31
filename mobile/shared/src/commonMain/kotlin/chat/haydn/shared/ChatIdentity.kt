package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * Servers know each side of a chat by an account that is only for this chat, see `ChatAccounts.kt` and
 * haydn-nodes/docs/SEPARATE-KEYS.md. Who somebody really is only travels sealed: with the hello of the one who asks, and
 * with the answer. Both sign with their real account, for this one chat and for the other person, so nobody can pass it on
 * as their own. The signed record of the real account is in there too, so no server has to be asked for it just then. Whether
 * it is still the newest one is checked later, see `RecordsLater.kt`.
 */

/** Who the other person is in a chat, as checked by this phone. */
@Serializable
data class ChatPeer(
    /** Their account in the chat. */
    val side: String,
    /** Which device of their real account signed that. */
    val device: String,
    /** The record of their real account that came with it. */
    val record: String = "",
    /** What the answer to them is sealed with. */
    val replyKeyHex: String = "",
)

/** What travels sealed. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WhoIAm(
    val account: String,
    /** The account for the chat, where the one that asks is another. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val chat: String? = null,
    @SerialName("reply_key") @EncodeDefault(EncodeDefault.Mode.NEVER) val replyKey: String? = null,
    val proof: JsonElement,
    /** The signed record of [account], with its devices. */
    val record: JsonElement,
)

/** An answer as the server sees it. */
@Serializable
data class HiddenAnswer(
    /** Stays the same when it is sent again. Tells nothing without the key. */
    val mark: String,
    val sealed: String,
)

@OptIn(ExperimentalEncodingApi::class)
object ChatIdentity {
    const val ASK_SCOPE = "haydn.who.ask.v1"
    const val ANSWER_SCOPE = "haydn.who.answer.v1"
    const val VAULT_SCOPE = "haydn.who.vault.v1"
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val json = Json { ignoreUnknownKeys = true }

    /** What the one who asks signs. [about] is the invite's code or the number of the request. */
    fun askTranscript(about: String, asker: String, askerSide: String, asked: String, askedSide: String, replyKeyHex: String): ByteArray =
        "$ASK_SCOPE|$about|$asker|$askerSide|$asked|$askedSide|$replyKeyHex".encodeToByteArray()

    /** Documents need the number of something they are about. */
    fun askSubject(about: String): String = PlatformCrypto.sha256("haydn.who.about.v1|$about".encodeToByteArray()).toHexLower()

    fun answerTranscript(group: String, ownerKey: String, owner: String, ownerSide: String, asker: String, askerSide: String): ByteArray =
        "$ANSWER_SCOPE|$group|$ownerKey|$owner|$ownerSide|$asker|$askerSide".encodeToByteArray()

    /**
     * What an admin's account in a Space signs, so that those invited to a vault know that its group comes from this admin.
     * No server gets it, because it names the real account next to the one in the Space. Whoever is invited could show it to
     * others.
     */
    fun vaultTranscript(vault: String, group: String, owner: String, admin: String): ByteArray =
        "$VAULT_SCOPE|$vault|$group|$owner|$admin".encodeToByteArray()

    fun isValid(who: WhoIAm): Boolean =
        isFlat(who.proof, DEEPEST) && isFlat(who.record, DEEPEST) && HEX64.matches(who.account) && (who.chat == null || HEX64.matches(who.chat)) && (who.replyKey == null || HEX64.matches(who.replyKey))

    /** Whatever goes deeper isn't from this app, and could make the phone run out of memory. */
    private fun isFlat(value: JsonElement, levels: Int): Boolean = when (value) {
        is JsonObject -> levels > 0 && value.values.all { isFlat(it, levels - 1) }
        is JsonArray -> levels > 0 && value.all { isFlat(it, levels - 1) }
        else -> true
    }

    /** Whether a record of an account has room in every hello and answer. */
    fun fits(record: String): Boolean = record.encodeToByteArray().size <= MAX_RECORD_BYTES

    fun write(who: WhoIAm): String = json.encodeToString(who)

    fun read(text: String): WhoIAm? = runCatching { json.decodeFromString<WhoIAm>(text) }.getOrNull()?.takeIf(::isValid)

    fun newReplyKey(): String = PlatformCrypto.randomBytes(32).toHexLower()

    /** The whole answer, for a server that must not see which chat it opens. */
    fun hide(answer: String, replyKeyHex: String, about: String, group: String): String =
        json.encodeToString(HiddenAnswer(key(replyKeyHex, "mark", "$about|$group").toHexLower(), seal(answer, replyKeyHex, about)))

    /** What is in a [hidden][hide] answer, or null when it isn't one for this phone. */
    fun reveal(answer: String, replyKeyHex: String, about: String): String? {
        val hidden = runCatching { json.decodeFromString<HiddenAnswer>(answer) }.getOrNull() ?: return null
        return open(hidden.sealed, replyKeyHex, about)
    }

    private fun key(replyKeyHex: String, use: String, about: String): ByteArray {
        val secret = replyKeyHex.hexToBytes()
        require(secret.size == 32) { "Not a key for an answer" }
        return RecoveryBackupCrypto.hkdfSha256(secret, about.encodeToByteArray(), "haydn.who.$use.v1".encodeToByteArray(), 32).also { secret.fill(0) }
    }

    /** All have the same size, so it tells nothing about names, devices or the way that the chat goes. */
    private fun seal(text: String, replyKeyHex: String, about: String): String {
        val bytes = text.encodeToByteArray()
        require(4 + bytes.size <= ANSWER_BYTES) { "The answer is too large: ${bytes.size}" }
        val padded = ByteArray(ANSWER_BYTES)
        repeat(4) { padded[it] = (bytes.size ushr (24 - 8 * it)).toByte() }
        bytes.copyInto(padded, 4)
        val key = key(replyKeyHex, "answer", about)
        try {
            return Base64.encode(PlatformCrypto.aes256GcmEncrypt(key, padded, "$ANSWER_BOX|$about".encodeToByteArray()))
        } finally {
            key.fill(0)
            padded.fill(0)
        }
    }

    private fun open(sealed: String, replyKeyHex: String, about: String): String? = runCatching {
        val key = key(replyKeyHex, "answer", about)
        val padded = try {
            PlatformCrypto.aes256GcmDecrypt(key, Base64.decode(sealed), "$ANSWER_BOX|$about".encodeToByteArray())
        } finally {
            key.fill(0)
        }
        require(padded.size == ANSWER_BYTES)
        val size = (0 until 4).fold(0) { sum, at -> (sum shl 8) or (padded[at].toInt() and 0xff) }
        require(size in 0..padded.size - 4)
        padded.copyOfRange(4, 4 + size).decodeToString(throwOnInvalidSequence = true)
    }.getOrNull()

    private const val ANSWER_BOX = "haydn.who.answer.v1"
    /** An answer has about 15 KB without the record. Servers take 48 KB, and it grows by a third on the way. */
    private const val ANSWER_BYTES = 35 * 1024
    /** With as many devices as an account may have, it has about 12.5 KB. */
    const val MAX_RECORD_BYTES = 13 * 1024
    private const val DEEPEST = 4
}
