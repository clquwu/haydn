package chat.haydn.shared

/** Local routing only. The controller still verifies the full link, origin and both pins. */
sealed interface ChatInput {
    val prefill: String

    class Invite(override val prefill: String) : ChatInput {
        // A code or a truncated address cannot be submitted on its own. This is a UI hint,
        // not an authenticity check. Pass the original input to the controller without edits.
        val needsFullLink: Boolean
            get() {
                val parts = prefill.substringAfter('#', "").split('&')
                return listOf("a=", "o=").any { key ->
                    parts.none { it.startsWith(key, ignoreCase = true) && it.length > key.length }
                }
            }
    }

    /** [handle] can name a server too, like `alice@relay.example.org`. */
    class Username(val handle: String) : ChatInput {
        override val prefill = "@$handle"
    }

    companion object {
        private val link = Regex(
            """(?:haydn://invite/|https?://[^\s/?#@]+/i/)[^\s/?#]+(?:[?#]\S*)?""",
            RegexOption.IGNORE_CASE,
        )
        private val code = Regex("[0-9a-fA-F]{32}")
        private val displayedCode = Regex("(?:[0-9a-fA-F]{4} ){7}[0-9a-fA-F]{4}")

        fun classify(raw: String): ChatInput? {
            val input = raw.trim()
            // A bare code also fits the handle alphabet. An explicit @ disambiguates it.
            if (code.matches(input) || displayedCode.matches(input) || link.matches(input)) return Invite(input)
            return HandlePolicy.parseAddress(input)?.let { Username(it.toString()) }
        }
    }
}
