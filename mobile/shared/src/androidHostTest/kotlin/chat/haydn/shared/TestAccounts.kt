package chat.haydn.shared

/** The user's account in a chat, for tests where it doesn't matter which one. */
internal val testMe = ChatAccount("5e".repeat(32), "5d".repeat(32), "{}", "haydn.chat.account.test", 0)

/** The secrets of a group in tests that are not about them. */
internal val testSecrets = GroupSecrets.new(1).run { copy(keys = listOf(key.copy(number = 1)), plans = GroupPlans()) }

internal fun hexId(n: Int): String = PlatformCrypto.sha256("id $n".encodeToByteArray()).toHexLower()

/** As long as a real one from [AccountLock.tie]. */
internal fun lockedFor(n: Int): String =
    kotlin.io.encoding.Base64.encode(ByteArray(186) { (it * 31 + n).toByte() }.also { it[0] = 2 })
