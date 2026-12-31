package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.json.JSONObject

/*
 * Signs and checks who is behind the account of a chat, see [ChatIdentity]. For that, no server is asked about a real account.
 */

/** An invite can wait for a week and a request by username for a month. The clocks of two phones differ a little. */
private const val ASK_LIFE_SECS = 31L * 86_400L
/** An answer is kept for 30 days, and renewed for as long. A phone that was removed since can't have signed it, whatever this says. */
private const val ANSWER_LIFE_SECS = 62L * 86_400L

private fun JSONObject.asElement(): JsonElement = Json.parseToJsonElement(toString())

/** The user's record as it travels sealed. Without it nothing is sent, or a server would have to be asked for it. */
private fun AndroidHaydnBetaController.ownRecord(): JsonElement {
    val record = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
    if (!ChatIdentity.fits(record) || JSONObject(record).getJSONArray("devices").length() > DevicePairingCrypto.MAX_DEVICES) {
        throw NotDoneException(DevicePairingCrypto.TOO_MANY_BROWSERS)
    }
    return Json.parseToJsonElement(record)
}

/** With the hello for [asked], who gets the invite's code or the request's number [about]. */
internal fun AndroidHaydnBetaController.whoAsks(
    about: String, me: ChatAccount, asked: String, askedSide: String, replyKeyHex: String, tellSide: Boolean = false,
): WhoIAm {
    val account = bundle.appState.meAccountIdHex
    val record = ownRecord()
    val proof = signAsyncDeviceDocument(
        groupHex = ChatIdentity.askSubject(about),
        scopeLabel = ChatIdentity.ASK_SCOPE,
        transcriptBytes = ChatIdentity.askTranscript(about, account, me.accountIdHex, asked, askedSide, replyKeyHex),
        expiresSecs = PlatformCrypto.nowEpochMillis() / 1000L + ASK_LIFE_SECS,
        me = null,
    )
    return WhoIAm(account, chat = me.accountIdHex.takeIf { tellSide }, replyKey = replyKeyHex, proof = proof.asElement(), record = record)
}

/** Throws unless [who] really is behind [side] and asked this account. No server hears of it. */
internal suspend fun AndroidHaydnBetaController.checkAsker(who: WhoIAm, about: String, side: String, askedSide: String): ChatPeer {
    val key = requireNotNull(who.replyKey) { "Nothing to seal an answer with" }
    require(who.account != side && who.account != bundle.appState.meAccountIdHex) { "Not an account of somebody else" }
    val (device, record) = checkSigned(
        who, ChatIdentity.askSubject(about), ChatIdentity.ASK_SCOPE,
        ChatIdentity.askTranscript(about, who.account, side, bundle.appState.meAccountIdHex, askedSide, key), ASK_LIFE_SECS,
    )
    recordToKeep(who.account, record, device)
    return ChatPeer(side, device, record, key)
}

/** With the answer to [peer], who asked as [asker]. Only for inside of what [ChatIdentity.hide] seals. */
internal fun AndroidHaydnBetaController.whoAnswers(group: String, ownerKey: String, me: ChatAccount, asker: String, peer: ChatPeer): JSONObject {
    val account = bundle.appState.meAccountIdHex
    val record = ownRecord()
    val proof = signAsyncDeviceDocument(
        groupHex = group,
        scopeLabel = ChatIdentity.ANSWER_SCOPE,
        transcriptBytes = ChatIdentity.answerTranscript(group, ownerKey, account, me.accountIdHex, asker, peer.side),
        expiresSecs = PlatformCrypto.nowEpochMillis() / 1000L + ANSWER_LIFE_SECS,
        me = null,
    )
    return JSONObject(ChatIdentity.write(WhoIAm(account, proof = proof.asElement(), record = record)))
}

/** The [account] of somebody whose [peer] was checked. */
internal class CheckedPeer(val account: String, val statementJson: String, val peer: ChatPeer)

/** Throws unless the answer is from [owner], behind [ownerSide]. */
internal suspend fun AndroidHaydnBetaController.checkAnswerer(
    answer: JSONObject?, group: String, ownerKey: String, owner: String, ownerSide: String, me: ChatAccount,
): CheckedPeer {
    val who = requireNotNull(ChatIdentity.read(answer?.toString().orEmpty())) { "The answer doesn't say who it is from" }
    require(who.account == owner) { "Somebody else answered" }
    val (device, record) = checkSigned(
        who, group, ChatIdentity.ANSWER_SCOPE,
        ChatIdentity.answerTranscript(group, ownerKey, owner, ownerSide, bundle.appState.meAccountIdHex, me.accountIdHex), ANSWER_LIFE_SECS,
    )
    return CheckedPeer(owner, recordToKeep(owner, record, device), ChatPeer(ownerSide, device, record))
}

/** Goes to those invited to a vault, through the chat with each. Null if this phone has nothing to sign it with. */
internal fun AndroidHaydnBetaController.vaultAdminProof(group: SmallGroupMeta): String? {
    val me = group.vault.takeIf { it.isNotEmpty() && group.vaultAdmin.isNotEmpty() }
        ?.let { bundle.spaceAccounts[it.substringBefore('/')]?.keys } ?: return null
    val proof = signAsyncDeviceDocument(
        groupHex = group.groupIdHex,
        scopeLabel = ChatIdentity.VAULT_SCOPE,
        transcriptBytes = ChatIdentity.vaultTranscript(group.vault, group.groupIdHex, group.ownerAccountIdHex, me.accountIdHex),
        expiresSecs = PlatformCrypto.nowEpochMillis() / 1000L + ANSWER_LIFE_SECS,
        me = me,
    )
    return ChatIdentity.write(WhoIAm(me.accountIdHex, proof = proof.asElement(), record = Json.parseToJsonElement(me.statementJson)))
}

/** The account in the Space that [owner] showed to be theirs, or an empty text. Without it, the group is one like any other. */
internal suspend fun AndroidHaydnBetaController.vaultAdminOf(keys: EventKind.GroupKeys, owner: String): String = try {
    val who = ChatIdentity.read(keys.vaultAdmin.orEmpty())
    if (who == null) "" else {
        val transcript = ChatIdentity.vaultTranscript(keys.vault.orEmpty(), keys.groupId, owner, who.account)
        checkSigned(who, keys.groupId, ChatIdentity.VAULT_SCOPE, transcript, ANSWER_LIFE_SECS)
        who.account
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    ""
}

/** Which device of [who] signed this, and their record that says so. Everything has to be in what they sent. */
private suspend fun AndroidHaydnBetaController.checkSigned(
    who: WhoIAm, subject: String, scope: String, transcript: ByteArray, lifeSecs: Long,
): Pair<String, String> {
    val record = who.record.toString()
    require(ChatIdentity.isValid(who) && ChatIdentity.fits(record)) { "Not what a phone sends" }
    val info = verifyStatementJsonAndMeta(who.account, record, previousJson = null)
    require(info.deviceIds.size in 1..DevicePairingCrypto.MAX_DEVICES) { "Too many devices" }
    val proof = JSONObject(who.proof.toString())
    // Another one would have to be fetched.
    require(proof.getLong("statement_revision") == info.revision) { "Signed under another record" }
    verifyPeerAsyncDeviceDocument(
        peerAccountIdHex = who.account, peerLatestStmtJson = record, docEnvObj = proof, groupHex = subject, scopeLabel = scope,
        transcriptBytes = transcript, maxLifetimeSecs = lifeSecs,
    )
    return proof.getString("device").lowercase() to record
}

/**
 * What to remember as the record of [account], who sent [record] with [device]. For somebody this phone knows already, their
 * record only moves on (Audit H-02), and the newer one says whether [device] still belongs to them. If some are missing in
 * between, the later check fetches those, see `RecordsLater.kt`.
 */
internal suspend fun AndroidHaydnBetaController.recordToKeep(account: String, record: String, device: String): String {
    val known = bundle.peerStatementsJson[account]?.let { verifyStatementJsonAndMeta(account, it, previousJson = null) } ?: return record
    val sent = verifyStatementJsonAndMeta(account, record, previousJson = null)
    when (HowNew.of(sent.revision, known.revision)) {
        HowNew.SAME -> require(sent.digestHex == known.digestHex) { "Two records with the same number" }
        HowNew.NEXT -> noteStatements(account, listOf(record))
        HowNew.OLDER -> check(device in known.deviceIds) { "They no longer use the phone that this came from." }
        HowNew.LATER -> {}
    }
    return bundle.peerStatementsJson.getValue(account)
}

internal enum class HowNew {
    OLDER, SAME, NEXT, LATER;

    companion object {
        fun of(sent: Long, known: Long): HowNew = when {
            sent < known -> OLDER
            sent == known -> SAME
            sent == known + 1 -> NEXT
            else -> LATER
        }
    }
}

private suspend fun AndroidHaydnBetaController.fetchStatement(account: String, relay: HttpRelayClient): String {
    val found = relay.fetchLatestAccountStatementChecked(account, statementVerifier(), requireAllOperators = relay.operatorUrls.size >= 2, allowOutage = true)
    if (found !is StatementFetchResult.Found) throw IOException("Could not check an account")
    verifyStatementJsonAndMeta(account, found.statementJson, null)
    return found.statementJson
}

/** The record of somebody's account for a chat, which is just on [server]. A new one only comes with a new phone, see [answerNewPhone]. */
internal suspend fun AndroidHaydnBetaController.statementOfSide(side: String, server: String): String {
    bundle.peerStatementsJson[side]?.let { return it }
    return fetchStatement(side, relayClientFor(listOf(server.trim().trimEnd('/')), through = bundle.appState.relayUrls))
}
