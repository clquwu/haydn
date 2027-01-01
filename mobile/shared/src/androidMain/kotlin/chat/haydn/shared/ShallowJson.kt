package chat.haydn.shared

/**
 * Android's JSON parser calls itself for each level, so a deep text fills the stack. It also takes more than JSON, such as
 * comments and 'text'. Those could hide levels from this check, so they are refused.
 */
internal fun requireShallowJson(text: String, most: Int = MOST_LEVELS): String {
    var level = 0
    var at = 0
    var mayBegin = true
    while (at < text.length) when (val c = text[at++]) {
        '"' -> {
            require(mayBegin) { "Not JSON" }
            while (true) {
                require(at < text.length) { "JSON ends too early" }
                val next = text[at++]
                if (next == '\\') at++ else if (next == '"') break
            }
            mayBegin = false
        }
        '{', '[' -> { require(++level <= most) { "Too deep JSON" }; mayBegin = true }
        '}', ']' -> { require(--level >= 0) { "Not JSON" }; mayBegin = false }
        ',', ':' -> mayBegin = true
        ' ', '\n', '\r', '\t' -> Unit
        else -> { require(c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c in "+-.") { "Not JSON" }; mayBegin = false }
    }
    return text
}
