package chat.haydn.shared

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.util.Base64

/**
 * The signed list of servers. It comes with the app, and once a day from any server the user has. Most of [keys]
 * have to have signed it, and an older list never replaces a newer one, so no server can change it.
 */
class KnownServers(context: Context, private val controller: AndroidHaydnBetaController, private val keys: List<String>, builtIn: () -> String,
    /** Asked too, so that new servers can still be learned of when all of the user's own are gone. */
    private val spareServers: List<String> = emptyList(),
) {
    private val saved = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val _list = MutableStateFlow<ServerList?>(null)
    /** Two checks can get different lists, and the older one must not come last. The first check waits for what is here already. */
    private val checking = Mutex(locked = true)
    private val daily = DailyCheck()
    val list: StateFlow<ServerList?> get() = _list

    init {
        controller.spareServers = spareServers
        // Not in the way of the first screen. The controller opens the account in the same queue, so only after this.
        controller.controllerScope.launch {
            try {
                val text = builtIn()
                val own = verified(text)
                val last = saved.getString(LIST, "").orEmpty()
                // The two are mostly the same.
                val list = listOfNotNull(if (last == text) null else verified(last), own).maxByOrNull { it.version }
                // An app that is released later could have an older list in it.
                if (last != text && own != null && own.version == list?.version) saved.edit().putString(LIST, text).apply()
                _list.value = list
                controller.useServerList(list)
            } finally {
                checking.unlock()
            }
        }
    }

    /** Quiet when that fails: the list we have goes on working. */
    suspend fun checkDaily() {
        if (daily.isDue(saved.getLong(CHECKED, 0)) && !checkNow()) daily.failed()
    }

    /** False if no server has a list of ours. */
    suspend fun checkNow(): Boolean = checking.withLock {
        val servers = (controller.state.value.relayUrls + spareServers).map { it.trim().trimEnd('/') }.distinct()
        var found = false
        // Only a list with our signatures counts as an answer. Otherwise the next check doesn't wait a day.
        fromEach(servers, { controller.releasePiece(it, "servers.json", 0) }) { text ->
            val list = verified(text) ?: return@fromEach
            found = true
            if (list.version <= (_list.value?.version ?: 0)) return@fromEach
            saved.edit().putString(LIST, text).apply()
            _list.value = list
            controller.useServerList(list)
        }
        if (!found) return@withLock false
        saved.edit().putLong(CHECKED, System.currentTimeMillis()).apply()
        true
    }

    private fun verified(text: String): ServerList? = runCatching { verifiedServerList(text, keys) }.getOrNull()

    internal companion object {
        private const val FILE = "haydn_server_list"
        private const val LIST = "list"
        private const val CHECKED = "checked_at_ms"

        /** The newest list on this phone, for a process that doesn't open the account. */
        fun newest(context: Context, builtIn: String, keys: List<String>): ServerList? =
            listOf(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(LIST, "").orEmpty(), builtIn)
                .mapNotNull { runCatching { verifiedServerList(it, keys) }.getOrNull() }.maxByOrNull { it.version }
    }
}

@Serializable
private class SignedList(val list: String, val signatures: List<String>)

/** Made by `release/list.sh` in haydn-nodes. */
internal fun verifiedServerList(text: String, keys: List<String>): ServerList? {
    if (keys.isEmpty()) return null
    val file = signedFiles.decodeFromString<SignedList>(text)
    val list = Base64.getDecoder().decode(file.list)
    val signatures = file.signatures.take(20).map { Base64.getDecoder().decode(it) }
    // Each key counts once, whatever is in the file.
    val signed = keys.distinct().count { key -> signatures.any { signedByUs("list", list, it, key) } }
    return if (signed >= keys.distinct().size / 2 + 1) ServerList.parse(list.toString(Charsets.UTF_8)) else null
}
