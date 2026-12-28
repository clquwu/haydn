package chat.haydn.shared

/** Something that didn't work, in words for the user. */
open class NotDoneException(val userMessage: String) : IllegalStateException(userMessage)

/** Only show known, user-facing messages. Other failures can contain server replies or local paths. */
object HaydnErrorCopy {
    internal const val OLD_HUB_SORT = "This Space’s server is too old for this. Nothing was changed."
    internal const val OLD_HUB = "This Space’s server is too old to change who can post. Everything else was saved."
    internal const val SERVER_ADDRESS = "Enter a server address starting with https://"
    internal const val SETUP_PENDING = "Waiting for the servers to confirm your account. Connect to the internet and try again."
    internal const val MANY_NEW_ACCOUNTS = "Too many new accounts came from your internet connection, so a server makes you wait. Haydn tries again by itself. On another network it may work right away."
    internal const val ACCOUNT_UNAVAILABLE = "Couldn’t open your saved account. Unlock your phone and try again, or restore with your 24 recovery words."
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
    internal const val ACCOUNT_NOT_FOUND_YET = "Some servers didn’t answer, and the others don’t know this account. Try again later, or enter the servers you used before under Network settings."

    internal const val ACCOUNT_DELETED = "This account was deleted. It can’t be restored."
    const val CONTACT_DELETED = "This person deleted their account."
    const val GROUP_OWNER_LOST = "Group owner is no longer active. Haydn never silently recreates groups. Start a new group if needed."

    fun account(error: Throwable, restoring: Boolean): String = when (val message = error.message) {
        SERVER_ADDRESS, SETUP_PENDING, NEEDS_SCREEN_LOCK, ACCOUNT_UNAVAILABLE, ACCOUNT_NOT_ON_SERVERS, ACCOUNT_NOT_FOUND_YET, RESTORED_ELSEWHERE, DEVICE_REMOVED,
        ALREADY_OPEN, STILL_OPENING, STILL_ERASING, CHECK_WORDS, ACCOUNT_DELETED, OTHER_ACCOUNT, CONFLICTING_RECORDS, CHECK_CONNECTION,
        HandlePolicy.FORMAT_ERROR, "Enter a display name", "Enter a shorter display name" -> message
        else -> if (restoring) {
            "Couldn’t finish restoring your account. Check your connection and try again."
        } else {
            "Couldn’t finish setting up your account. Check your connection and try again."
        }
    }

    const val ALREADY_ASKED = "You already asked this person for a chat. They will see your first message."
    internal const val SPACE_MOVED = "This Space moved to another server. Ask for a new invite link."
    internal const val SPACE_DELETED = "The owner deleted this Space."

    internal const val SLOW_MODE = "Slow mode is on. Wait a moment before you send again."
    internal const val TOO_FAST = "Too many messages or changes at once. Try again in a minute."
    internal const val LONG_EDIT = "This message is too long. Shorten it and save again."
    const val TIMEOUT = "A moderator put you in timeout. You can read, but not post or change anything."
    internal const val NO_POSTING = "You can’t post in this channel."

    internal const val NOT_POSTED = "Not sent. The server didn’t take this message."

    internal const val NO_ROOM = "Not sent. This Space has no room for more files."
    internal const val FILE_LOST = "Not sent. This phone no longer has the file. Delete this message and choose the file again."
    internal const val SPACE_FILE_GONE = "This file is no longer available."

    internal const val SAVE_UNKNOWN = "Couldn’t check if your message was saved. Restart Haydn and check the channel before sending again."
    internal const val GROUP_UNKNOWN = "Couldn’t check if the group was created. Restart Haydn and look for it before you try again."

    internal const val EMPTY_RECORDING = "This voice note is empty. Record it again."
    internal const val UNREADABLE_VIDEO = "Haydn can’t remove hidden details, such as the location, from this kind of video. Convert it to MP4 and try again."
    internal const val LONG_RECORDING = "This voice note is too large. Try a shorter recording."
    internal const val EMPTY_FILE = "This file is empty. Choose another file."
    internal const val LARGE_FILE = "Choose a file up to 7 MB for this beta."
    internal const val ARCHIVED = "This chat is read-only. Share a new invite to chat again."
    internal const val SENDING_PAUSED = "Sending is paused. Compare security codes and start a new chat."
    internal const val FULL_QUEUE = "Too many messages are waiting. Go online and wait for them to send before sending more."

    fun send(error: Throwable, fallback: String): String {
        val message = error.message.orEmpty()
        return when {
            message == EMPTY_RECORDING || message == LONG_RECORDING || message == EMPTY_FILE ||
                message == LARGE_FILE || message == UNREADABLE_VIDEO || message == ARCHIVED || message == CONTACT_DELETED ||
                message == SENDING_PAUSED || message == PHONE_FULL -> message
            message.startsWith(FULL_QUEUE) -> FULL_QUEUE
            message.startsWith("text body must be") -> "This message is too long. Send it in shorter parts."
            message == "voice note duration out of bounds" -> "Record a voice note up to 30 minutes long."
            error is IllegalArgumentException && (message.contains("image", ignoreCase = true) ||
                message.contains("JPEG") || message.contains("PNG") || message.contains("WebP")) ->
                "Couldn’t safely remove photo details. Save a new copy as JPEG or PNG and try again."
            else -> fallback
        }
    }

    internal const val PHONE_FULL = "There isn’t enough free space on this phone."
    internal const val PHOTO_GONE = "This photo is no longer here."
    internal const val FILE_EXPIRED = "This file is no longer available. Servers only keep files for a while, usually 7 days."
    internal const val FILE_UNAVAILABLE = "Can’t reach the file server. Try again later."

    fun download(error: Throwable): String = when (val message = error.message) {
        FILE_EXPIRED, FILE_UNAVAILABLE, SPACE_FILE_GONE, PHOTO_GONE -> message
        else -> "Couldn’t verify or open this file. Ask the sender to send it again."
    }
}
