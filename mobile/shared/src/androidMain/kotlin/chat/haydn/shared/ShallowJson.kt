package chat.haydn.shared

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Upper bound on total JSON values/keys parsed from a single server response so tiny elements cannot exhaust memory. */
internal const val MOST_JSON_ELEMENTS = 200_000

/** Higher bound for Space replication exports (up to 32 MiB, up to 100,000 members). */
internal const val MOST_REPLICATE_JSON_ELEMENTS = 2_000_000

/**
 * Android's JSON parser calls itself for each level, so a deep text fills the stack. It also takes more than JSON, such as
 * comments and 'text'. Those could hide levels from this check, so they are refused.
 */
internal fun requireShallowJson(text: String, most: Int = MOST_LEVELS, mostElements: Int = MOST_JSON_ELEMENTS): String {
    var level = 0
    var elements = 0
    var at = 0
    var mayBegin = true
    while (at < text.length) when (val c = text[at++]) {
        '"' -> {
            require(mayBegin) { "Not JSON" }
            require(++elements <= mostElements) { "Too many JSON elements" }
            while (true) {
                require(at < text.length) { "JSON ends too early" }
                val next = text[at++]
                if (next == '\\') at++ else if (next == '"') break
            }
            mayBegin = false
        }
        '{', '[' -> {
            require(++level <= most) { "Too deep JSON" }
            require(++elements <= mostElements) { "Too many JSON elements" }
            mayBegin = true
        }
        '}', ']' -> { require(--level >= 0) { "Not JSON" }; mayBegin = false }
        ',', ':' -> mayBegin = true
        ' ', '\n', '\r', '\t' -> Unit
        else -> {
            require(c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c in "+-.") { "Not JSON" }
            if (mayBegin) require(++elements <= mostElements) { "Too many JSON elements" }
            mayBegin = false
        }
    }
    return text
}

/** Parses a server answer only after checking its nesting depth so a hostile server cannot trigger a StackOverflowError. */
internal fun Json.readAnswer(text: String, mostElements: Int = MOST_JSON_ELEMENTS): JsonElement = try {
    parseToJsonElement(requireShallowJson(text, mostElements = mostElements))
} catch (e: IllegalArgumentException) {
    throw IOException("The answer can't be read", e)
}
