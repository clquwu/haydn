package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/*
 * Saving the contact list and the message backup needs the phone's keys, and those only work while it is unlocked. For somebody who
 * only uses their phone for seconds, a server would hear of the real account just then, together with the chats, and could match
 * them after a few times.
 *
 * So both are prepared and signed during a use, for the time that [SavePace] fixed before, and go out then, also while the phone is
 * locked. See [ShortUses]. The usual code for them runs as far as it gets without a server. What it wants to ask or send is noted,
 * signed and done later, and the next use goes on from there. For that code it is like a server that answers late.
 * - What it has to ask first, mostly after the app was started, is asked some minutes after a use. The save itself needs no answer.
 * - Nothing of this is written to the phone's storage. The signature names the account, and a locked phone has no key to hide that.
 * - A server only takes a list if it still has the one that this phone knew. If another phone saved something in between, the
 *   upload is dropped, and the next one starts with a new look.
 */

/** What the servers said and took. Only kept while the app runs. */
internal class AheadMemory {
    class Answer<T>(val value: T?)

    /** By server and slot, what the server had last. */
    val slots = ConcurrentHashMap<Pair<String, String>, Answer<Pair<Long, ByteArray>>>()
    /** By server and name, parts of the message backup. */
    val chunks = ConcurrentHashMap<Pair<String, String>, Answer<ByteArray>>()
    val taken: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()
    val deleted: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()
    /** Notes for the phone about lists that arrived. They need its storage, so they wait for the next use. */
    val saved = ConcurrentLinkedQueue<() -> Unit>()

    fun revision(server: String, slotId: String): Long = slots[server to slotId]?.value?.first ?: 0L

    /** For an upload during a use. Nobody knows what the server has if it fails. */
    suspend fun noted(server: String, slotId: String, revision: Long, sealed: ByteArray, upload: suspend () -> Unit) {
        forget(server)
        upload()
        slots[server to slotId] = Answer(revision to sealed)
    }

    fun forget(server: String) {
        for (names in listOf(slots.keys, chunks.keys, taken, deleted)) names.removeIf { it.first == server }
    }

    fun clear() {
        for (names in listOf(slots.keys, chunks.keys, taken, deleted)) names.clear()
        saved.clear()
    }
}

internal class AheadPage(val slotId: String, val revision: Long, val sealed: ByteArray)

/** A slot and the revision that it must still have, 0 for none. */
internal typealias OnlyIf = Pair<String, Long>

/** The servers, with everything signed already. */
internal interface AheadServers {
    suspend fun get(server: String, slotId: String): Pair<Long, ByteArray>?
    /** False if the server has something else by now. */
    suspend fun put(server: String, page: AheadPage, onlyIf: OnlyIf): Boolean
    suspend fun chunk(server: String, id: String): ByteArray?
    /** False if the server has something else under this name. */
    suspend fun putChunk(server: String, id: String, sealed: ByteArray): Boolean
    suspend fun deleteChunk(server: String, id: String, onlyIf: OnlyIf): Boolean
}

/** One request that has to be signed. */
internal class AheadRequest(val method: String, val server: String, val path: String, val body: ByteArray = ByteArray(0))

private fun slotPath(slotId: String) = "/v1/backup/slots/$slotId"
private fun chunkPath(id: String) = "/v1/backup/chunks/$id"

internal abstract class Ahead(protected val memory: AheadMemory) {
    /** What has to be known first. */
    abstract fun questions(): List<AheadRequest>
    abstract fun uploads(): List<AheadRequest>
    fun requests() = questions() + uploads()
    protected abstract suspend fun askAll(servers: AheadServers)
    protected abstract suspend fun uploadAll(servers: AheadServers)
    private val failed = mutableSetOf<String>()
    /** Servers that have everything of it now. */
    val savedOn = mutableSetOf<String>()

    /** Fails if something didn't get through. It is prepared anew then. */
    suspend fun send(servers: AheadServers) {
        // One that doesn't answer must not keep the others from it.
        askAll(servers)
        uploadAll(servers)
        savedOn -= failed
        check()
    }

    /** Only [questions]. */
    suspend fun ask(servers: AheadServers) {
        askAll(servers)
        check()
    }

    private fun check() {
        if (failed.isNotEmpty()) throw IOException("${failed.size} servers didn’t get everything")
    }

    protected open fun noRoomOn(server: String) = Unit

    /** After something failed, the rest for this server would make no sense: a list could name a part that isn't there. */
    protected suspend fun attempt(server: String, work: suspend () -> Unit) {
        if (server in failed) return
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is NotDoneException) noRoomOn(server)
            failed += server
            // Nobody knows what it has now.
            memory.forget(server)
        }
    }

    protected fun later(): Nothing = throw IOException("A server is asked later")
    protected fun refused(): Nothing = throw IOException("Another phone saved something")
}

/** For [DirectorySync.prepare]. */
internal class AheadDirectory(private val phone: DirectoryPhone, memory: AheadMemory) : Ahead(memory), DirectoryPhone by phone {
    /** The first page comes last. */
    private class Upload(val server: String, val pages: List<AheadPage>, val onlyIf: OnlyIf, val saved: () -> Unit)

    private val questions = linkedSetOf<Pair<String, String>>()
    private val uploads = mutableListOf<Upload>()
    private val pages = mutableMapOf<String, MutableList<AheadPage>>()
    val uploadsTo get() = uploads.map { it.server }

    override fun slots(address: String) = object : SlotServer {
        override suspend fun get(slotId: String): Pair<Long, ByteArray>? {
            memory.slots[address to slotId]?.let { return it.value }
            questions += address to slotId
            later()
        }

        override suspend fun put(slotId: String, revision: Long, sealed: ByteArray) {
            pages.getOrPut(address) { mutableListOf() } += AheadPage(slotId, revision, sealed)
        }

        // Rare, so a longer use does it.
        override suspend fun delete(slotId: String) = later()
    }

    override fun afterUpload(server: String, saved: () -> Unit) {
        val all = pages.remove(server) ?: return
        val first = all.last().slotId
        uploads += Upload(server, all, first to memory.revision(server, first), saved)
    }

    override fun questions() = questions.map { (server, slotId) -> AheadRequest("GET", server, slotPath(slotId)) }
    override fun uploads() = uploads.flatMap { upload -> upload.pages.map { AheadRequest("PUT", upload.server, slotPath(it.slotId), it.sealed) } }

    override suspend fun askAll(servers: AheadServers) {
        for (question in questions) attempt(question.first) { memory.slots[question] = AheadMemory.Answer(servers.get(question.first, question.second)) }
    }

    override suspend fun uploadAll(servers: AheadServers) {
        for (upload in uploads) attempt(upload.server) {
            for (page in upload.pages) if (!servers.put(upload.server, page, upload.onlyIf)) refused()
            memory.slots[upload.server to upload.onlyIf.first] = AheadMemory.Answer(upload.pages.last().run { revision to sealed })
            memory.saved += upload.saved
            savedOn += upload.server
        }
    }
}

/** The same for [ArchiveSync]. [syncMemory] has the parts that were made and that some server still needs. */
internal class AheadBackup(private val phone: BackupPhone, private val slotId: String, private val syncMemory: BackupMemory, memory: AheadMemory) :
    Ahead(memory), BackupPhone by phone {
    private val lists = linkedSetOf<String>()
    private val parts = linkedSetOf<Pair<String, String>>()
    private val newParts = linkedMapOf<Pair<String, String>, ByteArray>()
    private val newLists = linkedMapOf<String, Pair<AheadPage, OnlyIf>>()
    private val unused = linkedMapOf<Pair<String, String>, OnlyIf>()
    /** Servers without room for the old backup and the new one. They get the list first, once another server has it. */
    private val listFirst = linkedSetOf<String>()
    override val isAhead get() = true
    override fun noRoomOn(server: String) { syncMemory.full += server }
    private var draft: PersistedBetaBundle? = null
    private val isTaken = AtomicBoolean()
    /** Until [prepare] is over, what the last chunk was before, and then the one of this save. */
    var lastChunk: Pair<String, List<ArchivedTextMessage>>? = null
    override val bundle get() = draft ?: phone.bundle
    override fun commitBundle(next: PersistedBetaBundle) = if (draft == null) phone.commitBundle(next) else draft = next

    override fun beginsDraft() {
        // Lists name who wrote them, and that has to be saved first.
        if (phone.bundle.directoryWriter.isEmpty()) phone.commitBundle(phone.bundle.copy(directoryWriter = newWriter()))
        lastChunk = syncMemory.lastChunk
        draft = phone.bundle
    }

    private fun has(server: String): OnlyIf = slotId to memory.revision(server, slotId)

    override fun server(address: String) = object : BackupServer {
        override suspend fun list(): Pair<Long, ByteArray>? {
            memory.slots[address to slotId]?.let { return it.value }
            lists += address
            later()
        }

        /** Once it arrived, the server has another list than before, and [ArchiveSync] finds out as if the answer had been lost. */
        override suspend fun putList(revision: Long, sealed: ByteArray): Boolean {
            newLists[address] = AheadPage(slotId, revision, sealed) to has(address)
            later()
        }

        override suspend fun chunk(id: String): ByteArray? {
            memory.chunks[address to id]?.let { return it.value }
            parts += address to id
            later()
        }

        override suspend fun putChunk(id: String, sealed: ByteArray): Boolean {
            if (address to id in memory.taken) return true
            newParts[address to id] = sealed
            later()
        }

        override fun took(id: String) = address to id in memory.taken && address to id !in memory.deleted

        override suspend fun deleteChunk(id: String) {
            if (address to id in memory.deleted) return
            unused[address to id] = has(address)
            later()
        }

        // Rare, so a longer use does it.
        override suspend fun deleteList() = later()
    }

    suspend fun prepare(archiveKey: ByteArray) {
        syncMemory.settleDraft(phone)
        // Waiting for a server that was only asked later isn't its fault.
        val pauses = syncMemory.serverRetryAtMs.toMap() to syncMemory.chunksRetryAtMs.toMap()
        syncMemory.serverRetryAtMs.clear()
        syncMemory.nextRoundAtMs = 0L
        val sync = ArchiveSync(this, archiveKey, slotId, syncMemory, now = false, isSave = true)
        try {
            sync.run()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            // It goes on later.
        } finally {
            syncMemory.serverRetryAtMs.clear()
            syncMemory.serverRetryAtMs += pauses.first
            syncMemory.chunksRetryAtMs.clear()
            syncMemory.chunksRetryAtMs += pauses.second
        }
        // Each server stops at the first one, but all of them can go at once.
        val known = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }.distinct().filter { memory.slots.containsKey(it to slotId) }
        for (server in known) for (ref in bundle.chunksMissingOn(server)) {
            val name = server to ref.objectIdHex
            if (name !in memory.taken) syncMemory.fresh[ref.objectIdHex]?.let { newParts[name] = it }
        }
        for (server in unused.keys.map { it.first }.distinct()) for (id in bundle.unusedChunksOn(server)) unused[server to id] = has(server)
        noteDraft()
        // And the whole save, instead of one step with each use. Each step only counts if the one before went through.
        val pending = bundle.pendingBackup ?: return
        // What was only on the list before this one.
        newParts.keys.removeAll { (_, id) -> id !in pending.chunks.ids() }
        fun isWhole(server: String) = bundle.chunksMissingOn(server).all { server to it.objectIdHex in newParts }
        fun addList(server: String): Boolean {
            val (revision, sealed) = sync.listAhead(server) ?: return false
            newLists[server] = AheadPage(slotId, revision, sealed) to has(server)
            for (id in bundle.leftoversOn(server)) unused[server to id] = slotId to revision
            return true
        }
        val (tight, others) = known.partition { bundle.isTightOn(it, it in syncMemory.full) }
        val isSafe = others.filter { isWhole(it) && addList(it) }.isNotEmpty()
        for (server in tight) {
            // What is still missing there comes with the next saves.
            if (isSafe) { if (addList(server)) listFirst += server }
            else if (isWhole(server)) addList(server)
        }
    }

    private fun noteDraft() {
        val after = draft ?: return
        val before = phone.bundle
        phone.commitBundle(before.copy(
            draftBackup = draftOf(before, after),
            // An edit that comes from now on counts anew.
            partlySentInBackup = after.partlySentInBackup,
            appState = before.appState.copy(olderMessagesUnreadSinceMs = after.appState.olderMessagesUnreadSinceMs),
        ))
        syncMemory.lastChunk = lastChunk.also { lastChunk = syncMemory.lastChunk }
        syncMemory.signed = this
    }

    /** False if it is on its way already. */
    fun drop(): Boolean = isTaken.compareAndSet(false, true)

    override fun questions() = lists.map { AheadRequest("GET", it, slotPath(slotId)) } + parts.map { (server, id) -> AheadRequest("GET", server, chunkPath(id)) }

    override fun uploads() = newParts.map { (name, sealed) -> AheadRequest("PUT", name.first, chunkPath(name.second), sealed) } +
        newLists.map { (server, list) -> AheadRequest("PUT", server, slotPath(slotId), list.first.sealed) } +
        unused.keys.map { (server, id) -> AheadRequest("DELETE", server, chunkPath(id)) }

    override suspend fun askAll(servers: AheadServers) {
        for (server in lists) attempt(server) { memory.slots[server to slotId] = AheadMemory.Answer(servers.get(server, slotId)) }
        for (part in parts) attempt(part.first) { memory.chunks[part] = AheadMemory.Answer(servers.chunk(part.first, part.second)) }
    }

    override suspend fun uploadAll(servers: AheadServers) {
        // Otherwise a part would stay on the server that is on no list.
        if (!isTaken.compareAndSet(false, true)) throw IOException("Something newer took its place")
        suspend fun putParts(isFirst: Boolean) {
            for ((part, sealed) in newParts) if ((part.first in listFirst) == isFirst) attempt(part.first) {
                if (!servers.putChunk(part.first, part.second, sealed)) refused()
                memory.taken += part
            }
        }
        suspend fun putLists(isFirst: Boolean) {
            for ((server, list) in newLists) if ((server in listFirst) == isFirst) attempt(server) {
                val (page, onlyIf) = list
                if (!servers.put(server, page, onlyIf)) refused()
                memory.slots[server to slotId] = AheadMemory.Answer(page.revision to page.sealed)
                // They were only needed to get here. What was just asked is for the next save.
                memory.chunks.keys.removeIf { it.first == server && it !in parts }
                if (!isFirst) savedOn += server
            }
        }
        suspend fun deleteUnused(isFirst: Boolean) {
            for ((part, onlyIf) in unused) if ((part.first in listFirst) == isFirst) attempt(part.first) {
                if (!servers.deleteChunk(part.first, part.second, onlyIf)) refused()
                memory.deleted += part
            }
        }
        putParts(false); putLists(false); deleteUnused(false)
        // Nothing old leaves unless another server just took this list.
        if (savedOn.isEmpty()) return
        putLists(true); deleteUnused(true); putParts(true)
    }
}

/** Signs everything that the [parts] noted, for [atMs]. Null if that is nothing. */
internal fun AndroidHaydnBetaController.sign(parts: List<Ahead>, atMs: Long, questionsOnly: Boolean): AheadServers? {
    val signed = parts.flatMap { if (questionsOnly) it.questions() else it.requests() }.associate { Triple(it.method, it.server, it.path) to signForLater(it.method, it.path, listOf(it.server), atMs, it.body) }
    if (signed.isEmpty()) return null
    return object : AheadServers {
        // Only this server is asked, but the request still goes through another one of the user's.
        private fun relay(server: String) = relayClientFor(listOf(server), through = bundle.appState.relayUrls)
        private fun proof(method: String, server: String, path: String) = signed.getValue(Triple(method, server, path))

        private suspend fun <T> answered(work: suspend (onUnreachable: (String) -> Unit) -> T): T {
            var answered = true
            val found = work { answered = false }
            return if (answered) found else throw IOException("The backup server didn’t answer")
        }

        private suspend fun taken(work: suspend () -> Unit): Boolean = try {
            work()
            true
        } catch (e: IllegalStateException) {
            if (e is CancellationException || e is NotDoneException) throw e
            false
        }

        override suspend fun get(server: String, slotId: String) = answered { relay(server).getBackupSlotCandidates(slotId, proof("GET", server, slotPath(slotId)), it) }.firstOrNull()

        override suspend fun put(server: String, page: AheadPage, onlyIf: OnlyIf) =
            taken { relay(server).putBackupSlot(page.slotId, page.revision, page.sealed, proof("PUT", server, slotPath(page.slotId)), onlyIf) }

        override suspend fun chunk(server: String, id: String) = answered { relay(server).getBackupChunk(id, proof("GET", server, chunkPath(id)), it) }

        override suspend fun putChunk(server: String, id: String, sealed: ByteArray) = taken { relay(server).putBackupChunk(id, sealed, proof("PUT", server, chunkPath(id))) }

        override suspend fun deleteChunk(server: String, id: String, onlyIf: OnlyIf) = relay(server).deleteBackupChunk(id, proof("DELETE", server, chunkPath(id)), onlyIf)
    }
}
