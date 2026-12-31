package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Room for files in chats that have an account of their own (`ChatAccount`). Such an account is new and gets hardly any room.
 * So the user's real account gets vouchers from the server and the chat's account pays with them. The server signs them
 * without seeing them, and can't tell later to whom it gave them. Its half is services/haydn-relay/src/vouchers.rs.
 */

/** What a server sent may be anything. */
internal inline fun <T> readVouchers(read: () -> T): T =
    try { read() } catch (e: IllegalArgumentException) { throw IOException("Not an answer about vouchers", e) }

/** `core/haydn-quil-delivery/src/blind.rs`: RFC 9497 with ristretto255. */
internal object VoucherNative {
    init {
        System.loadLibrary("haydn_quil_delivery")
    }

    /** 96 bytes for each: the number, what hides it, and what the server may see. */
    external fun hide(count: Int): ByteArray

    /** 64 bytes for each of [hidden]. An [IOException] if the server didn't sign all of them with [key]. */
    external fun open(key: ByteArray, hidden: ByteArray, signed: ByteArray, proof: ByteArray): ByteArray
}

/** What vouchers pay for, and how many a phone asks for at a time, so that the number says nothing about the files. */
internal enum class VoucherKind(
    val path: String, val atOnce: Int,
    /** The server has a new key after this time. */
    val keyFor: Long,
    /** While there are vouchers left, each look at a new key happens at any time within this. */
    val looksWithin: Long,
) {
    FILES("/v1/vouchers", 10, keyFor = 7 * DAY_MS, looksWithin = 12 * HOUR_MS),
    /** For pieces that are passed on, see `PassedOn.kt`. All that there are for one day. */
    PASSING("/v1/passing/vouchers", 50, keyFor = DAY_MS, looksWithin = HOUR_MS),
}

internal class VoucherAnswer(val code: Int, val given: VouchersGiven?, val noRoom: NoRoomAnswer? = null)

/**
 * What a server says to anybody. If a phone had a [key], a [week] or anything else here for itself alone, the server would
 * recognize its vouchers. So another server asks for it, once for everybody. While that one can't do this, the phone looks
 * twice without saying who it is, and both have to be the same. Only then does its real account ask for vouchers.
 */
@Serializable
data class VoucherOffer(
    val week: Long,
    val key: String,
    /** Of the week before. Its vouchers still count. */
    @SerialName("key_before") val keyBefore: String,
    val unit: Int,
    @SerialName("until_ms") val untilMs: Long,
)

internal class SeenOffer(val offer: VoucherOffer?, val forEverybody: Boolean)

/** Perhaps one that the server made only for this phone. */
internal class OtherVoucherKeyException(server: String) : IOException("$server showed another key for vouchers than before")

@Serializable
internal data class VoucherAsk(val week: Long, val shown: List<String>)

@Serializable
data class VouchersGiven(val signed: List<String>, val proof: String)

/** Written down before the server gets them, because it signs the same ones again when its answer got lost. */
@Serializable
data class AskedVouchers(val offer: VoucherOffer, val hidden: String)

/** The vouchers from one server. */
@Serializable
data class VoucherPurse(
    val vouchers: List<Voucher> = emptyList(),
    /** The key of each week, as this phone first saw it. */
    val keys: Map<Long, String> = emptyMap(),
    /** As the server showed it last, and how often it was the same. */
    val offer: VoucherOffer? = null,
    val looks: Int = 0,
    val lookedAtMs: Long = 0,
    val nextLookAtMs: Long = 0,
    val asked: AskedVouchers? = null,
    /** When to get more, if that is planned. */
    val nextAskAtMs: Long = 0,
    /** The server has none for us until then. */
    val noneUntilMs: Long = 0,
    /** Why it has none, or gave fewer than this phone wanted. */
    val why: NoRoom? = null,
) {
    /** This account got all that it may have. */
    val isUsedUp get() = why == NoRoom.ACCOUNT_FULL

    /** After the server gave none of [asked]. The number is how many it would still give, if that is less but not nothing. */
    internal fun refused(kind: VoucherKind, asked: Int, unit: Int, answer: VoucherAnswer, now: Long): Pair<VoucherPurse, Int> {
        val why = answer.noRoom?.why
        val until = when {
            // The week or the day just ended, or something is wrong for a moment.
            why == null -> now + 60_000
            kind == VoucherKind.PASSING && copy(why = why).isUsedUp -> nextDay(now)
            else -> now + DAY_MS / 4
        }
        val left = ((answer.noRoom?.leftBytes ?: 0) / unit).coerceIn(0, asked.toLong()).toInt()
        return copy(asked = null, noneUntilMs = until, why = why) to if (left < asked) left else 0
    }

    fun fresh(now: Long): VoucherPurse = copy(
        vouchers = vouchers.filter { now < it.untilMs - SPARE_TIME_MS },
        asked = asked?.takeIf { now < it.offer.untilMs - SPARE_TIME_MS },
    )

    /** The server showed the same twice, and that still counts. */
    internal fun isSure(kind: VoucherKind, now: Long): Boolean = looks >= 2 && offer != null && now < (offer.week + 1) * kind.keyFor

    /** After another look. Null if it is something else than before. One look is enough at what is there [forEverybody]. */
    fun with(new: VoucherOffer, now: Long, forEverybody: Boolean = false): VoucherPurse? {
        val both = mapOf(new.week - 1 to new.keyBefore, new.week to new.key)
        if (both.any { (week, key) -> (keys[week] ?: key) != key }) return null
        if (offer != null && (new.week < offer.week || new.week == offer.week && new != offer)) return null
        if (forEverybody) return copy(keys = both, offer = new, looks = 2, lookedAtMs = now)
        if (offer != new) return copy(keys = both, offer = new, looks = 1, lookedAtMs = now)
        // Two at the same moment are like one.
        return if (now - lookedAtMs in 0 until LOOKS_APART_MS) this else copy(looks = looks + 1, lookedAtMs = now)
    }

    /** What pays for [bytes], and what is left then. The oldest go first. Null if there aren't enough of one week. */
    fun pay(bytes: Int): Pair<Payment, VoucherPurse>? {
        for ((week, all) in vouchers.groupBy { it.week }.toSortedMap()) {
            val used = all.take((bytes + all.first().unit - 1) / all.first().unit)
            if (used.size * all.first().unit.toLong() < bytes) continue
            return Payment("$week.${used.joinToString(",") { it.text }}", used) to copy(vouchers = vouchers - used.toSet())
        }
        return null
    }

    private companion object {
        /** An upload on a slow connection may take a while. */
        const val SPARE_TIME_MS = 3_600_000L
    }
}

/** The first part of a file fits into the little room that each chat has by itself. A voucher would pay for four times as much. */
internal const val FREE_FILE_BYTES = FilePieces.FIRST_PART

/** How long a chat's own room counts as full. Files go after a week, or earlier. */
private const val FULL_FOR_MS = 24 * 3_600_000L

/** In which chats nothing fits without vouchers any more, so that no phone sends something only to hear that. */
internal class FullChats(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val fullSince = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun note(chat: String, server: String) { fullSince["$chat|$server"] = now() }
    fun isFull(chat: String, server: String): Boolean = fullSince["$chat|$server"]?.let { now() - it < FULL_FOR_MS } == true
}

/** [why] with the code 507. */
internal data class UploadAnswer(val code: Int, val why: NoRoom? = null)

/** Uploads with [send], which gets the header with the vouchers, if there are any. */
internal suspend fun FilePayments.sendPaid(server: String, bytes: Int, send: suspend (String?) -> UploadAnswer): UploadAnswer {
    /** The chat's own room being full doesn't matter to anybody. Why there are no vouchers does. */
    suspend fun UploadAnswer.withReason() = if (why == NoRoom.CHAT_FULL) copy(why = whyNone(server) ?: why) else this
    var answer: UploadAnswer? = null
    if (bytes <= FREE_FILE_BYTES && !isChatFull(server)) answer = send(null).also { if (it.why == NoRoom.CHAT_FULL) noteChatFull(server) }
    if (answer != null && answer.code != NO_ROOM) return answer
    val payment = take(server, bytes) ?: return (answer ?: send(null)).withReason()
    var taken = false
    try {
        val paid = send(payment.header)
        // Refused: they are worth nothing. Maybe the file fits without them.
        taken = paid.code in 200..299 || paid.code == REFUSED
        return if (paid.code == REFUSED) send(null) else paid
    } finally {
        // If only the answer got lost, the server refuses them next time.
        if (!taken) giveBack(server, payment)
    }
}

private const val NO_ROOM = 507
private const val REFUSED = 402

private const val REFILL_BELOW = 5

private fun PersistedBetaBundle.purses(kind: VoucherKind) = if (kind == VoucherKind.FILES) vouchers else passing

internal fun AndroidHaydnBetaController.purseOf(kind: VoucherKind, server: String) =
    (bundle.purses(kind)[server] ?: VoucherPurse()).fresh(PlatformCrypto.nowEpochMillis())

internal suspend fun AndroidHaydnBetaController.savePurse(kind: VoucherKind, server: String, purse: VoucherPurse) {
    val all = bundle.purses(kind)
    if (all[server] == purse) return
    val now = all + (server to purse)
    commitBundle(if (kind == VoucherKind.FILES) bundle.copy(vouchers = now) else bundle.copy(passing = now))
}

/** Nothing from it is used any more, until both keys that this phone knows are over. */
private suspend fun AndroidHaydnBetaController.distrust(kind: VoucherKind, server: String) =
    savePurse(kind, server, VoucherPurse(keys = purseOf(kind, server).keys, noneUntilMs = PlatformCrypto.nowEpochMillis() + 2 * kind.keyFor, why = NoRoom.OTHER_KEY))

/** Looks at the key of [server], without saying who asks. */
private suspend fun AndroidHaydnBetaController.look(kind: VoucherKind, server: String): VoucherPurse {
    val now = PlatformCrypto.nowEpochMillis()
    val seen = try {
        relayClient().lookAtVouchers(server, kind)
    } catch (e: OtherVoucherKeyException) {
        distrust(kind, server)
        throw e
    }
    val offer = seen.offer
    if (offer == null || offer.unit <= 0) {
        savePurse(kind, server, purseOf(kind, server).copy(noneUntilMs = now + DAY_MS, why = null))
        throw IOException("This server has no vouchers")
    }
    if (offer.week - now / kind.keyFor !in -1..1) throw IOException("The clock of this phone or of the server is wrong")
    val purse = purseOf(kind, server).with(offer, now, seen.forEverybody)
    if (purse == null) {
        distrust(kind, server)
        throw OtherVoucherKeyException(server)
    }
    savePurse(kind, server, purse)
    return purse
}

/** Somebody waits for vouchers. If it takes two looks, the second one comes soon after the first. That is rare, see [lookAhead]. */
private suspend fun AndroidHaydnBetaController.makeSure(kind: VoucherKind, server: String) {
    // With only one server and no proxy it sees the IP address each time, so waiting longer hides nothing.
    val alone = bundle.appState.run { relayUrls.size < 2 && socks5ProxyAddress.isBlank() } && serverChoice.passers.isEmpty()
    repeat(3) {
        val done = urgentTx {
            val now = PlatformCrypto.nowEpochMillis()
            purseOf(kind, server).run { isSure(kind, now) || now < noneUntilMs } || look(kind, server).isSure(kind, now)
        }
        if (done) return
        kotlinx.coroutines.delay(LOOKS_APART_MS + if (alone) 0 else upTo(25_000))
    }
}

/** Gets more from [server], for the user's real account, which only asks when the key is sure. [count] is only given when the server said how many are left. */
private suspend fun AndroidHaydnBetaController.askForVouchers(kind: VoucherKind, server: String, count: Int = kind.atOnce) {
    val now = PlatformCrypto.nowEpochMillis()
    val purse = purseOf(kind, server)
    val offer = purse.offer?.takeIf { purse.isSure(kind, now) } ?: throw IOException("The key isn't sure yet")
    val asked = purse.asked?.takeIf { it.offer == offer } ?: AskedVouchers(offer, VoucherNative.hide(count).toHexLower())
    savePurse(kind, server, purse.copy(asked = asked))
    val hidden = asked.hidden.hexToBytes()
    val shown = (0 until hidden.size / HIDDEN_BYTES).map { hidden.copyOfRange(it * HIDDEN_BYTES + 64, (it + 1) * HIDDEN_BYTES).toHexLower() }
    val answer = relayClient().askForVouchers(server, kind, offer.week, shown) { body -> proofSigner("POST", kind.path, body, me = null) }
    val given = answer.given
    if (given == null) {
        val (left, fewer) = purse.refused(kind, shown.size, offer.unit, answer, now)
        savePurse(kind, server, left)
        if (fewer > 0) return askForVouchers(kind, server, fewer)
        throw IOException("No vouchers (HTTP ${answer.code})")
    }
    val (key, signed, proof) = readVouchers {
        Triple(offer.key.hexToBytes(), given.signed.joinToString("").hexToBytes(), given.proof.hexToBytes())
    }
    val paid = try {
        VoucherNative.open(key, hidden, signed, proof)
    } catch (e: IOException) {
        // Signed with another key than the one that was shown. Either server may have lied, so this phone looks again later.
        savePurse(kind, server, VoucherPurse(vouchers = purse.vouchers, keys = purse.keys - offer.week, noneUntilMs = now + DAY_MS / 4, why = NoRoom.OTHER_KEY))
        throw e
    }
    val new = shown.indices.map { i ->
        val number = hidden.copyOfRange(i * HIDDEN_BYTES, i * HIDDEN_BYTES + 32).toHexLower()
        Voucher(offer.week, offer.unit, offer.untilMs, "$number.${paid.copyOfRange(i * 64, (i + 1) * 64).toHexLower()}")
    }
    savePurse(kind, server, purse.copy(vouchers = purse.vouchers + new, asked = null, nextAskAtMs = 0).let {
        // If these are the last ones, asking again would bring nothing.
        if (count < kind.atOnce) it else it.copy(noneUntilMs = 0, why = null)
    })
}

/** The server's day, some minutes later: otherwise all phones would ask in the same second. */
private fun nextDay(now: Long) = (now / DAY_MS + 1) * DAY_MS + upTo(10 * 60_000L)

private fun upTo(ms: Long) = PlatformCrypto.randomBytes(2).fold(0L) { sum, byte -> sum * 256 + (byte.toInt() and 0xff) } * ms / 65_536

private const val HIDDEN_BYTES = 96
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS
private const val LOOKS_APART_MS = 5_000L

/** Keeps some ready, so that getting them has nothing to do with the moment when a photo or a file is sent. */
internal suspend fun AndroidHaydnBetaController.fillVouchers() {
    val own = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }
    if (bundle.appState.meAccountIdHex.isEmpty()) return
    if ((bundle.vouchers.keys + bundle.passing.keys).any { it !in own }) {
        commitBundle(bundle.copy(vouchers = bundle.vouchers.filterKeys { it in own }, passing = bundle.passing.filterKeys { it in own }))
    }
    for (server in own) fill(VoucherKind.FILES, server, below = REFILL_BELOW)
    // Whoever needed them once probably does again. One server is enough.
    if (bundle.appState.callsHideIp || bundle.passing.isNotEmpty()) bundle.passingServers(own, isDown = ::isDown).firstOrNull()?.let { fill(VoucherKind.PASSING, it, below = 1) }
}

private suspend fun AndroidHaydnBetaController.fill(kind: VoucherKind, server: String, below: Int) {
    val now = PlatformCrypto.nowEpochMillis()
    val purse = purseOf(kind, server)
    if (now < purse.noneUntilMs || isDown(server)) return
    if (!purse.isSure(kind, now)) return lookAhead(kind, server, purse, within = if (purse.vouchers.size < below) REFILL_WITHIN_MS else kind.looksWithin)
    if (purse.vouchers.size >= below || now < purse.nextAskAtMs) return
    // Not right after the photo that took the last ones, and not at all servers at once.
    val later = now + 1 + upTo(REFILL_WITHIN_MS)
    if (purse.nextAskAtMs == 0L) return savePurse(kind, server, purse.copy(nextAskAtMs = later))
    try {
        askForVouchers(kind, server)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        savePurse(kind, server, purseOf(kind, server).copy(nextAskAtMs = later))
    }
}

/** Looks at a new key long before somebody needs vouchers. */
private suspend fun AndroidHaydnBetaController.lookAhead(kind: VoucherKind, server: String, purse: VoucherPurse, within: Long) {
    val now = PlatformCrypto.nowEpochMillis()
    val planned = purse.nextLookAtMs
    // A time that passed while the app was closed: not together with everything else that it asks when it starts.
    val isLate = planned != 0L && now > planned + LATE_MS
    if (planned == 0L || isLate || planned > now + within) {
        return savePurse(kind, server, purse.copy(nextLookAtMs = now + 1 + upTo(if (isLate) LATE_MS else within)))
    }
    if (now < planned) return
    try {
        look(kind, server)
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        // The next one is planned as usual.
    }
    savePurse(kind, server, purseOf(kind, server).copy(nextLookAtMs = 0))
}

private const val LATE_MS = 5 * 60_000L
private const val REFILL_WITHIN_MS = 20 * 60_000L

/** What pays for [bytes] at [server], with new vouchers if there are too few. Null if the server gives none. */
internal suspend fun AndroidHaydnBetaController.takeVouchers(kind: VoucherKind, server: String, bytes: Int): Payment? {
    // The real account isn't known on servers of others, and they don't have to learn about it.
    if (bundle.appState.relayUrls.none { it.trim().trimEnd('/') == server }) return null
    fun needsMore() = purseOf(kind, server).run { pay(bytes) == null && PlatformCrypto.nowEpochMillis() >= noneUntilMs }
    return try {
        if (urgentTx { needsMore() }) makeSure(kind, server)
        urgentTx {
            if (needsMore()) askForVouchers(kind, server)
            purseOf(kind, server).pay(bytes)?.let { (payment, left) -> payment.also { savePurse(kind, server, left) } }
        }
    } catch (_: IOException) {
        null
    }
}

internal suspend fun AndroidHaydnBetaController.giveBackVouchers(kind: VoucherKind, server: String, payment: Payment) = urgentTx {
    savePurse(kind, server, purseOf(kind, server).let { it.copy(vouchers = payment.vouchers + it.vouchers) })
}

/** For files that the account of a [chat] sends. */
internal fun AndroidHaydnBetaController.voucherPayments(chat: String): FilePayments = object : FilePayments {
    override fun isChatFull(server: String) = fullChats.isFull(chat, server)
    override fun noteChatFull(server: String) = fullChats.note(chat, server)

    override suspend fun take(server: String, bytes: Int): Payment? = takeVouchers(VoucherKind.FILES, server.trim().trimEnd('/'), bytes)

    override suspend fun whyNone(server: String): NoRoom? = purseOf(VoucherKind.FILES, server.trim().trimEnd('/')).why

    override suspend fun giveBack(server: String, payment: Payment) = giveBackVouchers(VoucherKind.FILES, server.trim().trimEnd('/'), payment)
}
