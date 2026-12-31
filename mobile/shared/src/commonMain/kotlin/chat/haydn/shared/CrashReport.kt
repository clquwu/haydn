package chat.haydn.shared

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What a crash report says, and nothing else. `crash_reports.rs` on the server checks the same.
 *
 * Texts of errors are left out, because they can hold anything: a name, an address or a part of a message.
 */
@Serializable
data class CrashReport(
    val app: App, val phone: Phone, val crash: Crash, val before: Before,
    /** A new random number in every report. Two phones can crash in the same way, and one report can arrive twice. */
    val number: String = "",
) {
    /** [from] is the version before, if it was updated since the last start. */
    @Serializable
    data class App(val version: String, val build: Int, val from: String? = null)

    /** Only the first two for a rare model, which could point to one person. */
    @Serializable
    data class Phone(
        val android: String, val maker: String,
        val model: String? = null, val processor: String? = null, val memory: String? = null, val free: String? = null,
    )

    @Serializable
    data class Crash(
        /** Hours since 1970. */
        val hour: Long,
        val kind: CrashKind,
        /** The type of the error. */
        val what: String,
        /** The newest call first. */
        @SerialName("where") val places: List<String>,
        val thread: String,
        @SerialName("open_for") val openFor: String,
        @SerialName("in_front") val inFront: Boolean,
        val times: String = nth(1),
    )

    @Serializable
    data class Before(val screen: String, val steps: List<String>, val network: String)

    /** The same crash happens at the same place. */
    val title: String get() = listOf(crash.kind.name, crash.what, crash.places.firstOrNull().orEmpty()).joinToString("|")

    fun encoded(): String = json.encodeToString(serializer(), this)

    /** For the person who decides, and for their clipboard. */
    fun readable(hour: String): String = buildString {
        appendLine("App: ${app.version} (${app.build})" + app.from?.let { ", updated from $it since the last start" }.orEmpty())
        appendLine("Phone: Android ${phone.android}, " + listOfNotNull(phone.maker, phone.model, phone.processor, phone.memory?.let { "memory $it" }, phone.free?.let { "free storage $it" }).joinToString())
        appendLine("When: $hour, app was open for ${crash.openFor}, " + if (crash.inFront) "in front" else "in the background")
        appendLine("Crash: ${crash.kind.label}, ${crash.what}, ${crash.times}")
        appendLine("Screen: ${before.screen}")
        appendLine("Steps: " + before.steps.joinToString().ifEmpty { "none" })
        appendLine("Network: ${before.network}")
        append("Where in the app, on the ${crash.thread} thread:")
        crash.places.forEach { append("\n$it") }
        if (crash.places.isEmpty()) append(" unknown")
        if (number.isNotEmpty()) append("\nRandom number, only for this report: $number")
    }

    companion object {
        internal const val MOST_PLACES = 60

        @OptIn(ExperimentalSerializationApi::class)
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

        fun decode(text: String): CrashReport? = runCatching { json.decodeFromString(serializer(), text) }.getOrNull()

        fun nth(times: Int): String = when {
            times > 10 -> "more than 10 times"
            times % 10 == 1 -> "${times}st time"
            times % 10 == 2 -> "${times}nd time"
            times % 10 == 3 -> "${times}rd time"
            else -> "${times}th time"
        }

        fun duration(ms: Long): String = when {
            ms < 60_000 -> "under 1 minute"
            ms < 5 * 60_000 -> "1-5 minutes"
            ms < 15 * 60_000 -> "5-15 minutes"
            ms < 60 * 60_000 -> "15-60 minutes"
            ms < 6 * 3_600_000 -> "1-6 hours"
            else -> "over 6 hours"
        }

        /** Phones report a little less than what is on the box. */
        fun memory(bytes: Long): String = when {
            bytes < 3_500_000_000 -> "under 4 GB"
            bytes < 5_500_000_000 -> "4-6 GB"
            bytes < 7_300_000_000 -> "6-8 GB"
            bytes < 11_000_000_000 -> "8-12 GB"
            else -> "12 GB or more"
        }

        fun storage(bytes: Long): String = when {
            bytes < 1_000_000_000 -> "under 1 GB"
            bytes < 10_000_000_000 -> "1-10 GB"
            bytes < 50_000_000_000 -> "10-50 GB"
            else -> "over 50 GB"
        }

        private val makers = listOf(
            "Google", "Samsung", "Xiaomi", "OPPO", "vivo", "realme", "OnePlus", "Motorola", "HONOR", "Huawei", "Nothing", "Fairphone", "Sony", "ASUS", "Nokia",
        )
        private val pixel = Regex("Pixel \\d{1,2}a?( (Pro|Pro XL|Pro Fold))?")
        /** Only the series, without the letters for the country it was sold in. */
        private val galaxy = Regex("(SM-[SA]\\d{3}).{0,3}")

        /** The model only for phones that millions have. */
        fun phone(android: String, maker: String, model: String, processor: String, memory: Long, free: Long): Phone {
            val known = makers.firstOrNull { it.equals(maker, ignoreCase = true) } ?: "another maker"
            val common = when (known) {
                "Google" -> model.takeIf(pixel::matches)
                "Samsung" -> galaxy.matchEntire(model)?.groupValues?.get(1)
                else -> null
            }
            return if (common == null) Phone(plain(android, 40), known)
                else Phone(plain(android, 40), known, common, plain(processor, 40), memory(memory), storage(free))
        }

        private val unusual = Regex("[^A-Za-z0-9 ._$:+()<>/#,-]")
        private val longHex = Regex("(?<![A-Za-z0-9])[0-9a-fA-F]{16,}(?![A-Za-z0-9])")

        /** Names in code are fine as they are. This is for the ones that aren't. */
        fun plain(text: String, most: Int): String = text.replace(unusual, "_").replace("//", "/").replace(longHex, "_").take(most)

        private val javaCall = Regex("""at ([\w.$]+)\((?:.*:(\d+)|.*)\)""")
        private val nativeCall = Regex("""native: #\d+ pc \w+ +(?:\S*/)?([\w.+-]+)(?: \(([\w:.$~]+).*)?""")

        /** The calls of the main thread in the text that Android writes when an app doesn't react. */
        fun placesInFreeze(trace: String): List<String> = trace.lineSequence().dropWhile { !it.startsWith("\"main\"") }.drop(1).takeWhile { it.isNotBlank() }
            .mapNotNull { line ->
                val text = line.trim()
                javaCall.find(text)?.destructured?.let { (place, number) -> place + if (number.isEmpty()) "" else ":$number" }
                    ?: nativeCall.find(text)?.destructured?.let { (library, function) -> if (function.isEmpty()) library else "$library $function" }
            }.map { plain(it, 150) }.take(MOST_PLACES).toList()
    }
}

@Serializable
enum class CrashKind(val label: String) {
    @SerialName("code") CODE("an error in the app"),
    @SerialName("native") NATIVE("an error in a library"),
    @SerialName("freeze") FREEZE("the app didn’t react"),
    @SerialName("memory") MEMORY("too little memory"),
    @SerialName("closed") CLOSED("closed for an unknown reason"),
}

/** Everything that a report can say about what somebody did. Their place in the list is stored, so new ones go to the end. */
enum class CrashStep(val label: String) {
    START("started the app"), FRONT("opened the app"), BACK("left the app"),
    CHAT("opened a chat"), SPACES("opened Spaces"), CHATS("opened the chat list"), SETTINGS("opened settings"), WORDS("opened recovery words"),
    TEXT("sent a message"), FILE("sent a photo or file"), VOICE_NOTE("sent a voice note"), POST("wrote in a Space"),
    RINGS("call came in"), CALLS("started a call"), CONNECTS("call connects"), TALKS("call goes on"), CALL_ENDS("call ended"),
    VOICE("joined a voice channel"), VOICE_ENDS("left a voice channel"),
    ONLINE("came online"), OFFLINE("went offline"),
}
