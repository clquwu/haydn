package chat.haydn.shared

/** Something that didn't work, in words for the user. */
open class NotDoneException(val userMessage: String) : IllegalStateException(userMessage)

/** Who may create Spaces on a server, as whoever runs it chose. */
enum class SpaceCreators { ME, INVITED, EVERYBODY }

/** Why a server didn't take a new Space with the code it got, or without one. */
enum class SpaceCode(internal val userMessage: String) {
    NEEDED("This server needs a code to create a Space."),
    WRONG("This server doesn’t know that code. Check it, or ask whoever runs the server."),
    USED("This code was used already. Each one is for one Space. Ask whoever runs the server for a new one."),
    OVER("This code has ended. Ask whoever runs the server for a new one."),
}

/** [asBackup]: the Space is somewhere else already, and should get a copy there. */
class SpaceCodeException(why: SpaceCode, asBackup: Boolean = false) : NotDoneException(
    if (asBackup && why == SpaceCode.NEEDED) "This server needs a code before it takes a Space. Nothing was changed." else why.userMessage,
)

/** For a header. Codes have only letters and digits, but people paste more. */
internal fun cleanSpaceCode(typed: String): String =
    typed.filterNot { it.isWhitespace() }.map { if (it in '!'..'~') it else '?' }.joinToString("").take(200)

/**
 * Only show known, user-facing messages. Other failures can contain server replies or local paths.
 * Android shows only two lines of a short note (Toast), which is about 80 letters.
 */
object HaydnErrorCopy {
    internal const val NOT_PRIVATE = "This Space’s server didn’t make the channel private, so Haydn removed it again."
    internal const val NOT_LIMITED = "This Space’s server didn’t change who can use the channel. Everything else was saved."
    internal const val POST_GONE = "This message is no longer loaded. Open the channel again."
    internal const val SERVER_ADDRESS = "Enter a server address starting with https://"
    internal const val SETUP_PENDING = "Waiting for the servers to confirm your account. Connect to the internet and try again."
    internal const val MANY_NEW_ACCOUNTS = "Too many new accounts came from your internet connection, so a server makes you wait. Haydn tries again by itself. On another network it may work right away."
    internal const val ACCOUNT_UNAVAILABLE = "Couldn’t open your saved account. Unlock your phone and try again, or restore with your 24 recovery words."
    const val UNLOCK_ONCE = "Unlock your phone once with your PIN or fingerprint, not with your face. Haydn then goes on by itself."
    /** The saved account is whole, but in a form that this version doesn't know. */
    const val OLD_ACCOUNT = "An early test version of Haydn saved this account, and this version can’t read it. Nothing was deleted. Restore with your 24 recovery words, or start over."
    const val OLD_BACKUP = "This backup is from an early test version of Haydn, and this version can’t open it. Your password isn’t the problem. Enter your 24 recovery words instead."
    const val NEWER_BACKUP = "This backup is from a newer version of Haydn. Update Haydn and try again."
    const val NEEDS_SCREEN_LOCK = "Set up a screen lock on this phone first. Without one, this version of Android can’t protect your account."
    const val KEY_ERASED = "Android erased Haydn’s key when this phone’s screen lock was removed. Set up a screen lock again, then restore with your 24 recovery words."
    internal const val RESTORED_ELSEWHERE = "Another device restored this account. Enter your 24 recovery words again to continue on this phone."
    internal const val DEVICE_REMOVED = "This phone lost access to your account. Restore it again with your 24 recovery words."
    internal const val ALREADY_OPEN = "A Haydn account is already open on this phone."
    internal const val STILL_OPENING = "Haydn is still opening. Wait a moment and try again."
    internal const val STILL_ERASING = "The old account isn’t fully erased yet. Close Haydn and open it again."
    internal const val CHECK_WORDS = "Check the spelling and order of all 24 recovery words."
    internal const val OTHER_ACCOUNT = "Another account is still being restored. Enter that account’s 24 recovery words."
    internal const val CONFLICTING_RECORDS = "The servers disagree about your account. Haydn stopped setup to protect your account."
    internal const val CHECK_CONNECTION = "Couldn’t verify your account. Check your connection and try again."
    internal const val ACCOUNT_NOT_ON_SERVERS = "These servers don’t know this account. Enter the servers you used before under Network settings."
    /** Every server answered, and none knows it. */
    internal const val ACCOUNT_FORGOTTEN = "Haydn’s servers don’t know this account. They delete accounts that weren’t used for a long time. If you used other servers, enter them under Network settings. Otherwise, go back and make a new account."
    internal const val ACCOUNT_NOT_FOUND_YET = "Some servers didn’t answer, and the others don’t know this account. Try again later, or enter the servers you used before under Network settings."

    const val CLOCK_WRONG = "This phone’s date and time are wrong. Set them to automatic, then try again."
    internal const val ACCOUNT_DELETED = "This account was deleted. It can’t be restored."
    const val PROXY_UNKNOWN = "Haydn doesn’t know if you used a proxy. Open Network settings at the top, check them and tap Done."
    const val PROXY_SILENT = "Haydn can’t connect through your proxy. Check that it’s running."
    const val CONTACT_DELETED = "This person deleted their account."
    const val GROUP_OWNER_LOST = "The person who made this group has a new phone. The group goes on once your chat with them is set up again."

    fun account(error: Throwable, restoring: Boolean, reason: String? = null): String {
        if (error.saysPhoneFull()) return PHONE_FULL
        val message = error.message
        return when (message) {
            CHECK_CONNECTION, SETUP_PENDING -> reason ?: message
            SERVER_ADDRESS, NEEDS_SCREEN_LOCK, ACCOUNT_UNAVAILABLE, UNLOCK_ONCE, OLD_ACCOUNT, ACCOUNT_NOT_ON_SERVERS, ACCOUNT_FORGOTTEN, ACCOUNT_NOT_FOUND_YET, RESTORED_ELSEWHERE, DEVICE_REMOVED,
            ALREADY_OPEN, STILL_OPENING, STILL_ERASING, CHECK_WORDS, ACCOUNT_DELETED, OTHER_ACCOUNT, CONFLICTING_RECORDS, PROXY_UNKNOWN,
            HandlePolicy.FORMAT_ERROR, "Enter a display name", "Enter a shorter display name" -> message
            else -> reason ?: if (restoring) {
                "Couldn’t finish restoring your account. Check your connection and try again."
            } else {
                "Couldn’t finish setting up your account. Check your connection and try again."
            }
        }
    }

    const val ALREADY_ASKED = "You already asked this person for a chat. They will see your first message."
    internal const val MANY_CODES = "Too many tries. Wait ten minutes, then try again."
    internal const val SPACE_MOVED = "This Space moved to another server. Ask for a new invite link."
    internal const val SPACE_DELETED = "The owner deleted this Space."

    internal const val SLOW_MODE = "Slow mode is on. Wait a moment before you send again."
    internal const val TOO_FAST = "Too many messages or changes at once. Try again in a minute."
    internal const val SPACE_FILES_TODAY = "Not sent. You reached today’s file limit for this Space. Try again tomorrow."
    internal const val SPACE_TEXT_TODAY = "Not sent. You reached today’s message limit for this Space. Try again tomorrow."
    internal const val SPACE_READ_TODAY = "Too much reading in this Space today. Try again tomorrow."

    internal fun spaceRateLimitMessage(why: String?): String? = when (why) {
        "files_today" -> SPACE_FILES_TODAY
        "text_today" -> SPACE_TEXT_TODAY
        "read_today" -> SPACE_READ_TODAY
        "slow_mode" -> SLOW_MODE
        "too_fast" -> TOO_FAST
        else -> null
    }
    internal const val LONG_EDIT = "This message is too long. Shorten it and save again."
    const val TIMEOUT = "A moderator put you in timeout. You can read, but not post or change anything."
    internal const val NO_POSTING = "You can’t post in this channel."

    internal const val NOT_POSTED = "Not sent. The server didn’t take this message."

    internal const val MANY_FILES_TODAY = "Not sent. Too many files came into this Space today. Try again tomorrow. Messages without files still go."
    internal const val MOST_FOREVER = "Not sent. You have no room left in channels that keep files forever. Use another channel, or delete some of your files here."
    internal const val NEW_HERE = "Not sent. This Space asks new members to wait before they send files. You can write already."
    internal const val NO_ROOM = "Not sent. This Space has no room for more files."
    internal const val SPACE_FULL = "Not sent. This Space is full. Its admins can make room."
    internal const val NO_ROOM_ON_SERVERS = "Not sent. Your servers have no room for it now. Try later or send a smaller one."
    internal const val NO_ROOM_FOR_ME = "Not sent. Your files fill all your room on the servers. The oldest go after a week."
    internal const val SERVER_SHOWED_OTHER_KEY = "Not sent. Haydn doesn’t trust a server of yours with files now. Try another server."
    internal const val NO_ROOM_FOR_BACKUP = "The servers have no room for more messages in your backup right now. Haydn tries again later."
    internal const val FILE_LOST = "Not sent. This phone no longer has the file. Delete this message and choose the file again."
    internal const val SPACE_FILE_GONE = "This file is no longer available."

    internal const val SPACE_FILE_NOT_THERE = "The servers of this Space don’t have this file now. Try again later."

    internal const val SAVE_UNKNOWN = "Couldn’t check if your message was saved. Restart Haydn and look for it before sending again."
    const val GROUP_UNKNOWN = "Couldn’t check if the group was created. Restart Haydn and look for it before you try again."

    internal const val EMPTY_RECORDING = "This voice note is empty. Record it again."
    const val TRIMMED_VIDEO = "This phone can’t leave out what you cut off. “Original quality” sends all of it."
    const val UNREADABLE_VIDEO = "Haydn can’t send this kind of video. Save it as MP4 (H.264) and try again."
    const val UNREADABLE_PHOTO = "Haydn can’t send this kind of picture. Choose a JPEG, PNG, WebP or GIF."
    internal const val LONG_RECORDING = "This voice note is too large. Try a shorter recording."
    internal const val EMPTY_FILE = "This file is empty. Choose another file."
    internal const val LARGE_FILE = "This is too large. Choose a smaller file."
    const val TOO_LARGE_FILE = "Choose a file up to 2 GB."
    const val LARGE_FILE_IN_GROUP = "In a group, choose a file up to 50 MB."
    const val LARGE_FILE_IN_SPACE = "In a Space, choose a file up to 20 MB."
    /** Somebody entered the right words, but the public half of [AccountLock] on this phone wasn't theirs. */
    const val ACCOUNT_LOCK_CHANGED = "Something other than Haydn changed on this phone how the keys of your chats are locked. Haydn repaired it. Try again. If you don’t know why this happened, use Haydn on another phone."
    /** A Space that was in a contact list which came too late for the restore. */
    const val WORDS_FOR_SPACE = "This Space needs your 24 words once more. Save a backup file in Settings and enter them there."
    const val GROUP_NOT_LEFT = "Haydn couldn’t leave the group, so nothing was deleted. Check your connection and try again."
    const val LARGE_FILE_IN_NOTES = "In your notes, choose a file up to 20 MB."
    internal const val FILE_GONE = "This file is no longer here."
    internal const val ARCHIVED = "This chat is read-only. Share a new invite to chat again."
    /** One of the two has a new phone. */
    internal const val CHAT_WAITS = "This chat is still being set up with the new phone. Text you write now is sent afterwards. Try this again then."
    internal const val SENDING_PAUSED = "Sending is paused because of a new phone. Ask if it’s theirs, then start a new chat."
    internal const val FULL_QUEUE = "Too many messages are waiting. Go online and let them send first."

    fun send(error: Throwable, fallback: String): String {
        if (error.saysPhoneFull()) return PHONE_FULL
        val message = error.message.orEmpty()
        return when {
            message == EMPTY_RECORDING || message == LONG_RECORDING || message == EMPTY_FILE ||
                message == LARGE_FILE || message == TOO_LARGE_FILE || message == LARGE_FILE_IN_GROUP || message == FILE_GONE || message == UNREADABLE_VIDEO || message == UNREADABLE_PHOTO || message == TRIMMED_VIDEO || message == ARCHIVED || message == CHAT_WAITS || message == CONTACT_DELETED ||
                message == SENDING_PAUSED || message == UNLOCK_ONCE || message == SAVE_UNKNOWN || NoRoom.entries.any { it.message == message } -> message
            message.startsWith(FULL_QUEUE) -> FULL_QUEUE
            message.startsWith("text body must be") -> "This message is too long. Send it in shorter parts."
            message == "voice note duration out of bounds" -> "Record a voice note up to 30 minutes long."
            error is IllegalArgumentException && (message.contains("image", ignoreCase = true) ||
                message.contains("JPEG") || message.contains("PNG") || message.contains("WebP")) ->
                "Couldn’t remove the photo’s details. Save it as a new JPEG or PNG and try again."
            else -> fallback
        }
    }

    internal const val PHONE_FULL = "There isn’t enough free space on this phone. Free some space and try again."
    internal const val PHOTO_GONE = "This photo is no longer here."
    internal const val FILE_EXPIRED = "This file is no longer available. Servers only keep files for a while, usually 7 days."
    internal const val FILE_UNAVAILABLE = "Can’t reach the file server. Try again later."

    internal const val FILE_COMES_AGAIN = "The servers lost this file. Haydn is getting it again. That can take a while."

    internal const val FILE_WAITS = "This arrives when you’re both online."

    /** Null if the file isn't gone, but something else is wrong. */
    fun search(error: Throwable): FileSearch? = when (error.message) {
        FILE_COMES_AGAIN -> FileSearch.COMING
        FILE_WAITS -> FileSearch.WAITS
        FILE_EXPIRED, SPACE_FILE_GONE -> FileSearch.GONE
        else -> null
    }

    fun download(error: Throwable): String {
        if (error.saysPhoneFull()) return PHONE_FULL
        return when (val message = error.message) {
            FILE_COMES_AGAIN, FILE_WAITS, FILE_EXPIRED, FILE_UNAVAILABLE, SPACE_FILE_GONE, SPACE_FILE_NOT_THERE, PHOTO_GONE, FILE_GONE, UNLOCK_ONCE -> message
            else -> "Couldn’t verify or open this file. Ask the sender to send it again."
        }
    }
}

/** Android, Java and SQLite each say it in their own way. */
internal fun Throwable.saysPhoneFull(): Boolean = generateSequence(this) { it.cause }.take(16).any { error ->
    val says = error.message.orEmpty()
    says == HaydnErrorCopy.PHONE_FULL || FULL.any { says.contains(it, ignoreCase = true) }
}

private val FULL = listOf("ENOSPC", "No space left on device", "database or disk is full")
