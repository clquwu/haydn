package chat.haydn.shared

/** The invite is on [server], which this account doesn't use yet. Nothing was sent to it. */
class OtherServerException(val server: String) : IllegalArgumentException("This uses another server.")
