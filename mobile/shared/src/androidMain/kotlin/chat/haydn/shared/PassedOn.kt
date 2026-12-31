package chat.haydn.shared

import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Large files when one of the two hides their IP address. Straight from phone to phone would show it, so a server passes the
 * encrypted pieces on: the sender puts one, the other phone takes it, and it is gone. Its half is services/haydn-relay/src/passing.rs.
 *
 * - What goes through at once is a [Load]: one large piece, or several small ones.
 * - The sender pays with vouchers (`Vouchers.kt`), one for each load. The server gives an account so many for a day, and counts
 *   for itself. When there are no more, the file goes on the next day, and both phones say so.
 * - Every request goes through another server, as always, so the one with the pieces doesn't see an IP address.
 * - Only [LOADS_AHEAD] wait there at a time. What broke off goes on with the pieces that the other phone doesn't have.
 * - Only the other phone's own word counts for having arrived ([EventKind.LargeFileGot]), not what the server says.
 */

@Serializable
internal data class PassingOffer(
    val day: Long,
    val key: String,
    @SerialName("key_before") val keyBefore: String,
    val unit: Int,
    @SerialName("until_ms") val untilMs: Long,
) {
    /** The same as for stored files, only by the day. */
    fun asOffer() = VoucherOffer(day, key, keyBefore, unit, untilMs)
}

@Serializable
internal data class PassingAsk(val day: Long, val shown: List<String>)

@Serializable
internal enum class PieceIs {
    @SerialName("none") NONE,
    @SerialName("there") THERE,
    @SerialName("taken") TAKEN,
}

/** Without [waits] the server had no place for the question, so this phone asks again a bit later. */
@Serializable
internal data class PieceAnswer(@SerialName("is") val now: PieceIs, val waits: Boolean = false)

/** A piece itself, not the questions about it. */
internal val PASSED_PIECE = Regex("/v1/passing/[0-9a-f]{64}$")

private const val LOADS_AHEAD = 3
private const val HOLD_SECONDS = 50
/** How long the other phone may need for a piece on a slow connection. The server keeps it for five minutes. */
private const val PIECE_COMES_MS = 3 * 60_000L
private const val PIECE_GOES_MS = 5 * 60_000L
private const val TRIES = 4
private const val PAUSE_MS = 2_000L
private const val LONGEST_WAIT_MS = 2 * 24 * 3_600_000L
/** After something that has nothing to do with the day's part, such as a server without room. */
private const val SOON_MS = 10 * 60_000L

/** Nothing more goes through a server before [untilMs]. */
private class LaterException(val untilMs: Long, val isUsedUp: Boolean) : IOException(if (isUsedUp) "no more today" else "no server takes it now")

/**
 * Which of my servers can pass pieces on, the best first: one that works, and one where this phone already has vouchers, because
 * asking a second one would only show that one too that this account sends something.
 */
internal fun PersistedBetaBundle.passingServers(servers: List<String>, isDown: (String) -> Boolean): List<String> =
    servers.sortedWith(compareBy({ isDown(it) }, { passing[it]?.keys.isNullOrEmpty() }))

/** Only those that the other phone knows too: it asks no server just because somebody names it. */
private fun AndroidHaydnBetaController.passingServersFor(chat: String): List<String> {
    val theirs = bundle.mediaServers(chat)
    val own = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }
    return bundle.passingServers(own.filter { it in theirs || serverKeyring.choice.isListed(it) }, ::isDown)
}

private suspend fun AndroidHaydnBetaController.voucherForPiece(server: String): Payment? {
    takeVouchers(VoucherKind.PASSING, server, LargeFileFormat.MOST_SEALED)?.let { return it }
    val purse = purseOf(VoucherKind.PASSING, server)
    if (purse.isUsedUp && purse.noneUntilMs > PlatformCrypto.nowEpochMillis()) throw LaterException(purse.noneUntilMs, isUsedUp = true)
    return null
}

// --- Sending ---

/** The pieces that go through the server together, as many as one voucher pays for. */
internal class Load(val pieces: List<Int>) {
    companion object {
        fun of(file: LargeFile): List<Load> =
            (0 until file.pieces).chunked(if (file.shape is FilePieces) LargeFileFormat.MOST_SEALED / FilePieces.PART else 1).map(::Load)
    }

    fun join(pieces: List<ByteArray>): ByteArray {
        val all = ByteArray(pieces.sumOf { it.size })
        pieces.fold(0) { at, piece -> piece.copyInto(all, at); at + piece.size }
        return all
    }

    /** Null if [sealed] isn't as long as these pieces of [file]. */
    fun split(file: FileParts, sealed: ByteArray): List<ByteArray>? {
        val lengths = pieces.map(file::sealedLengthOf)
        if (sealed.size != lengths.sum()) return null
        var at = 0
        return lengths.map { length -> sealed.copyOfRange(at, at + length).also { at += length } }
    }
}

internal class Passing(val server: String) {
    /** The pieces that the other phone has, as it says itself. */
    val theirs = MutableStateFlow(emptySet<Int>())
}

/** [have]: what the other phone already has, as it says itself. */
internal suspend fun AndroidHaydnBetaController.passPieces(id: String, have: String) {
    val file = bundle.largeFiles[id]?.takeIf { it.mine && !it.done } ?: return
    val theirs = runCatching { PieceMap(file.pieces, have.hexToBytes()) }.getOrElse { PieceMap(file.pieces) }
    // It asks again while this phone still sends. The pieces are where they were, and this phone waits for none that arrived.
    largeFileWork.passing[id]?.let { passing ->
        passing.theirs.value += (0 until file.pieces) - theirs.missing.toSet()
        sendLargeOffer(file.chat, EventKind.LargeFilePass(id, passing.server))
        return
    }
    try {
        largeFileWork.alone(id, file.message) { largeFileWork.among { passPieces(file, theirs) } }
    } catch (e: LaterException) {
        tell("stopped passing pieces on: ${e.message}")
        serializedTx {
            if (e.isUsedUp) commitBundle(bundle.withLargeFile(id) { it.copy(laterAtMs = e.untilMs) })
            sendLargeFileWord(file.chat, EventKind.LargeFileLater(id, e.untilMs))
        }
    } finally {
        largeFileWork.passing.remove(id)
    }
}

private suspend fun AndroidHaydnBetaController.passPieces(file: LargeFile, theirs: PieceMap) {
    val loads = Load.of(file)
    val missing = theirs.missing.toSet().let { left -> loads.indices.filter { load -> loads[load].pieces.any { it in left } } }
    val key = file.keyHex.hexToBytes()
    try {
        var first: Payment? = null
        // The next server only stands in for one that doesn't work, not for one that has given all it gives in a day.
        val server = passingServersFor(file.chat).firstOrNull { at -> voucherForPiece(at)?.also { first = it } != null } ?: throw notNow()
        giveBackVouchers(VoucherKind.PASSING, server, checkNotNull(first))
        val passing = Passing(server).also { largeFileWork.passing[file.id] = it }
        val way = wayThrough(server, key)
        sendLargeOffer(file.chat, EventKind.LargeFilePass(file.id, server))
        val allTaken = way.send(
            missing, passing.theirs.map { have -> loads.indices.filterTo(HashSet()) { have.containsAll(loads[it].pieces) } },
            sealed = { index ->
                val pieces = loads[index].pieces.map { stateStore.largeFiles.get(pieceName(file.id, it)) }
                if (null in pieces) null else loads[index].join(pieces.map(::checkNotNull))
            },
            put = { name, sealed -> if (!putPiece(way, server, name, sealed)) throw notNow() },
            moved = { taken -> largeFileWork.moved(file, (loads.size - missing.size + taken) * file.pieces / loads.size) },
        )
        if (allTaken) tell("sent ${missing.size} of ${loads.size} loads through a server")
    } finally {
        key.fill(0)
    }
}

private fun AndroidHaydnBetaController.wayThrough(server: String, key: ByteArray) = PieceWay(server, key, ::relayClient, ::tell)

/** How the pieces of one file go through [server], in both directions. Vouchers, messages and what the phone keeps are the caller's. */
internal class PieceWay(
    private val server: String,
    private val key: ByteArray,
    private val relay: () -> HttpRelayClient,
    private val tell: (String) -> Unit,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
) {
    /** [theirs]: what the other phone has, as it says itself. False if somebody didn't come for a piece, or one is gone here. */
    suspend fun send(
        missing: List<Int>,
        theirs: Flow<Set<Int>>,
        sealed: suspend (Int) -> ByteArray?,
        put: suspend (name: String, sealed: ByteArray) -> Unit,
        moved: (Int) -> Unit,
    ): Boolean {
        val ahead = ArrayDeque<Int>()
        suspend fun oldestWasTaken(): Boolean {
            val index = ahead.removeFirst()
            val asked = flow { emit(waitFor(LargeFileFormat.passingName(key, index), PieceIs.TAKEN, PIECE_GOES_MS) { false } == PieceIs.TAKEN) }
            // The other phone may also say it itself.
            return merge(asked, theirs.filter { index in it }.map { true }).first().also { if (!it) tell("nobody took piece ${index + 1}") }
        }
        for ((sent, index) in missing.withIndex()) {
            if (ahead.size == LOADS_AHEAD && !oldestWasTaken()) return false
            if (index in theirs.first()) continue
            val piece = sealed(index) ?: return false
            try {
                put(LargeFileFormat.passingName(key, index), piece)
            } catch (e: LaterException) {
                while (ahead.isNotEmpty()) if (!oldestWasTaken()) break
                throw e
            }
            tell("piece ${index + 1} is on the server")
            ahead += index
            moved(sent + 1 - ahead.size)
        }
        while (ahead.isNotEmpty()) if (!oldestWasTaken()) return false
        return true
    }

    /** Gives each piece to [keep]. False if one didn't come, or [keep] didn't want it. */
    suspend fun take(missing: List<Int>, isOver: () -> Boolean, alongside: (suspend () -> Unit) -> Unit, keep: suspend (Int, ByteArray) -> Boolean): Boolean {
        for (index in missing) {
            val name = LargeFileFormat.passingName(key, index)
            when (waitFor(name, PieceIs.THERE, PIECE_COMES_MS, isOver)) {
                PieceIs.NONE -> return false
                // It was here before and got lost. The others may still come.
                PieceIs.TAKEN -> continue
                PieceIs.THERE -> Unit
            }
            val sealed = takePiece(name)
            // Without it, the sender still has to go on with the others. This phone asks for it again at the end.
            if (sealed != null && !keep(index, sealed)) return false
            alongside { sayTaken(name) }
        }
        return true
    }

    /**
     * Null if the server doesn't have it any more. It hands it out once more if the first answer broke off. Without a connection
     * this goes on: whoever skips a piece waits for the next ones, while the sender waits for this one.
     */
    private suspend fun takePiece(name: String): ByteArray? {
        val until = now() + PIECE_GOES_MS
        while (now() < until) {
            try {
                return relay().takePiece(server, name)
            } catch (e: IOException) {
                tell("couldn't get a piece: ${e.javaClass.simpleName}")
                delay(PAUSE_MS)
            }
        }
        return null
    }

    /** What became of a piece, once it is [awaited] or can't be any more, or after [longestMs]. */
    private suspend fun waitFor(name: String, awaited: PieceIs, longestMs: Long, isOver: () -> Boolean): PieceIs {
        val until = now() + longestMs
        while (now() < until && !isOver()) {
            val answer = pieceIs(name, awaited, HOLD_SECONDS)
            val now = answer?.now
            if (now == awaited || now == PieceIs.TAKEN || now == PieceIs.NONE && awaited == PieceIs.TAKEN) return now
            if (answer?.waits != true) delay(PAUSE_MS)
        }
        return PieceIs.NONE
    }

    suspend fun pieceIs(name: String, awaited: PieceIs, seconds: Int): PieceAnswer? = try {
        relay().awaitPiece(server, name, awaited, seconds)
    } catch (e: IOException) {
        tell("no answer whether a piece is ${awaited.name.lowercase()}: ${e.javaClass.simpleName}")
        null
    }

    /** The sender waits for this, so it doesn't stop at a connection that is gone for a moment. Later the server has forgotten the piece. */
    private suspend fun sayTaken(name: String) {
        val until = now() + PIECE_GOES_MS
        while (now() < until) {
            try {
                return relay().pieceTaken(server, name)
            } catch (e: IOException) {
                tell("couldn't say that a piece was taken: ${e.javaClass.simpleName}")
                delay(PAUSE_MS)
            }
        }
    }
}

private fun notNow() = LaterException(PlatformCrypto.nowEpochMillis() + SOON_MS, isUsedUp = false)

/** False if the server doesn't take it. */
private suspend fun AndroidHaydnBetaController.putPiece(way: PieceWay, server: String, name: String, sealed: ByteArray): Boolean {
    repeat(TRIES) { n ->
        if (n > 0) {
            delay(n * PAUSE_MS)
            // Perhaps only the answer got lost. Then it is paid for already.
            if (way.pieceIs(name, PieceIs.THERE, 0)?.now in setOf(PieceIs.THERE, PieceIs.TAKEN)) return true
        }
        val voucher = voucherForPiece(server) ?: return false
        val code = try {
            relayClient().putPiece(server, name, sealed, voucher.header)
        } catch (e: IOException) {
            null
        }
        // 402: it was used before. In every other case but 201 the server didn't need it.
        if (code != 201 && code != 402) giveBackVouchers(VoucherKind.PASSING, server, voucher)
        if (code == 200 || code == 201) return true
    }
    return false
}

// --- Getting ---

internal fun AndroidHaydnBetaController.onLargeFilePass(chat: String, pass: EventKind.LargeFilePass, createdAtMs: Long) {
    if (kotlin.math.abs(PlatformCrypto.nowEpochMillis() - createdAtMs) > FRESH_MS || !mayUseLargeFiles(chat)) return
    val file = bundle.largeFiles[pass.fileId]?.takeIf { it.chat == chat && !it.mine && it.wanted && !it.done } ?: return
    val server = pass.server.trim().trimEnd('/')
    val isKnown = server in bundle.mediaServers(chat) || server in bundle.appState.relayUrls.map { it.trim().trimEnd('/') } || serverKeyring.choice.isListed(server)
    if (!isKnown || largeFileWork.isBusy(file.id) || largeFileWork.hasGivenUp(file.id)) return
    inBackground { tryToGet(file) { takePassed(file, server) } }
}

internal fun AndroidHaydnBetaController.onLargeFileLater(chat: String, later: EventKind.LargeFileLater) {
    val file = bundle.largeFiles[later.fileId]?.takeIf { it.chat == chat && !it.mine && it.wanted && !it.done } ?: return
    val atMs = minOf(later.atMs, PlatformCrypto.nowEpochMillis() + LONGEST_WAIT_MS)
    keepOutcome(bundle.withLargeFile(file.id) { it.copy(laterAtMs = atMs) }, savedLater = true)
}

/** False if some of it is still missing. */
private suspend fun AndroidHaydnBetaController.takePassed(file: LargeFile, server: String): Boolean {
    val key = file.keyHex.hexToBytes()
    fun waitsForTomorrow() = (bundle.largeFiles[file.id]?.laterAtMs ?: Long.MAX_VALUE) > PlatformCrypto.nowEpochMillis()
    try {
        val left = piecesHere(file).missing.toMutableSet()
        val loads = Load.of(file)
        val keep = checksAndKeeps(file)
        val before = file.pieces - left.size
        tell("asks for pieces through a server")
        tell("begins with $before of ${file.pieces}")
        largeFileWork.moved(file, before)
        val nothingBroke = wayThrough(server, key).take(loads.indices.filter { load -> loads[load].pieces.any { it in left } }, ::waitsForTomorrow, { work -> inBackground(work) }) { index, sealed ->
            val pieces = loads[index].pieces
            val isKept = loads[index].split(file.shape, sealed)?.withIndex()?.all { (at, piece) -> pieces[at] !in left || keep(pieces[at], piece).also { if (it) left -= pieces[at] } } == true
            if (isKept) gotPieces(file, file.pieces - left.size)
            isKept
        }
        if (!nothingBroke || left.isNotEmpty()) return false
        finished(file)
        serializedTx { sendLargeFileWord(file.chat, EventKind.LargeFileGot(file.id)) }
        return true
    } finally {
        key.fill(0)
    }
}
