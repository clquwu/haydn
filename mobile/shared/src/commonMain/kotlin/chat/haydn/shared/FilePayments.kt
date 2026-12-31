package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Room for up to [unit] bytes of a file on the server that signed it. */
@Serializable
data class Voucher(val week: Long, val unit: Int, val untilMs: Long, val text: String)

/** Why a server has no room for a file or gives no vouchers. */
@Serializable
enum class NoRoom(internal val message: String) {
    @SerialName("server_full") SERVER_FULL(HaydnErrorCopy.NO_ROOM_ON_SERVERS),
    @SerialName("account_full") ACCOUNT_FULL(HaydnErrorCopy.NO_ROOM_FOR_ME),
    @SerialName("too_many_files") TOO_MANY_FILES(HaydnErrorCopy.NO_ROOM_FOR_ME),
    /** The little room that each chat has by itself. Everything else needs vouchers. */
    @SerialName("chat_full") CHAT_FULL(HaydnErrorCopy.NO_ROOM_ON_SERVERS),
    /** This phone's own reason: the server showed it two different keys for vouchers. */
    @SerialName("other_key") OTHER_KEY(HaydnErrorCopy.SERVER_SHOWED_OTHER_KEY),
}

/** What a server answers then. [leftBytes] is there if it is a limit of this account. */
@Serializable
internal data class NoRoomAnswer(val why: NoRoom = NoRoom.SERVER_FULL, @SerialName("left_bytes") val leftBytes: Long? = null) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

        /** One that this app doesn't know is like a full server. */
        fun from(body: String): NoRoomAnswer = runCatching { json.decodeFromString<NoRoomAnswer>(body) }.getOrElse { NoRoomAnswer() }
    }
}

class Payment(val header: String, val vouchers: List<Voucher>)

/** Pays for the files of one chat. */
interface FilePayments {
    /** Null if there is nothing to pay with. */
    suspend fun take(server: String, bytes: Int): Payment?

    /** Why [take] had nothing, if the server said so. */
    suspend fun whyNone(server: String): NoRoom? = null

    /** The chat's own room was full a short time ago. */
    fun isChatFull(server: String): Boolean = false
    fun noteChatFull(server: String) {}

    /** The server didn't take it. */
    suspend fun giveBack(server: String, payment: Payment)
}
