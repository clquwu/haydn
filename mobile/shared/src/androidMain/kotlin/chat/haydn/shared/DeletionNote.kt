package chat.haydn.shared

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONObject

internal const val DELETION_NOTE_HEADER = "X-Haydn-Deletion-Note"
private const val NOTE_KIND = "haydn.account-deleted.v1"
private const val MOST_NOTE_BYTES = 64 * 1024

/** The same as `note_document` on the server. */
internal fun deletionNoteDocument(account: String, target: String): JsonObject = buildJsonObject {
    put("group", account)
    put("scope", PlatformCrypto.sha256(NOTE_KIND.toByteArray()).toHexLower())
    put("revision", 1)
    put("digest", PlatformCrypto.sha256("$NOTE_KIND|$target".toByteArray()).toHexLower())
}

internal fun AndroidHaydnBetaController.deletionTarget(server: String, account: String) =
    originScopedTarget(relayClientForChat(server).originAuthority(server), "/v1/accounts/$account/delete")

/** Null if it can't be made. The account is deleted all the same. */
internal fun AndroidHaydnBetaController.signDeletionNote(server: String): String? = runCatching {
    val me = bundle.appState.meAccountIdHex
    val command = JSONObject()
        .put("op", "sign_device_document")
        .put("statement", JSONObject(checkNotNull(bundle.myLatestStatementJson)))
        .put("document", JSONObject(deletionNoteDocument(me, deletionTarget(server, me)).toString()))
    val signature = withAccount(null) { decodeOk(it.call(command.toString().toByteArray())).getString("signature") }
    val note = JSONObject()
        .put("device", bundle.appState.meDeviceIdHex)
        .put("signature", signature)
    Base64.getEncoder().encodeToString(note.toString().toByteArray())
}.getOrNull()

internal class DeletionNote(val statementJson: String, val device: String, val signature: String)

/** Null for anything that isn't a note, also if it is too large or too deep. */
internal fun deletionNoteIn(body: ByteArray): DeletionNote? {
    if (body.isEmpty() || body.size > MOST_NOTE_BYTES) return null
    return runCatching {
        val note = Json.parseToJsonElement(requireShallowJson(body.decodeToString(throwOnInvalidSequence = true))).jsonObject
        val statement = note["statement"]?.jsonObject?.toString() ?: return null
        val device = note["device"]?.jsonPrimitive?.takeIf { it.isString }?.content ?: return null
        val signature = note["signature"]?.jsonPrimitive?.takeIf { it.isString }?.content ?: return null
        DeletionNote(statement, device, signature)
    }.getOrNull()
}

/** An older list may still have a phone that was removed. [pinned] is what this phone knows, as revision and digest. */
internal fun listMayProve(revision: Long, digest: String, pinned: Pair<Long, String>?): Boolean =
    pinned == null || revision > pinned.first || revision == pinned.first && digest == pinned.second

internal fun AndroidHaydnBetaController.isSignedDeletion(account: String, server: String, body: ByteArray): Boolean {
    val note = deletionNoteIn(body) ?: return false
    return runCatching {
        // Also checks the root signature, and that the list belongs to this account.
        val list = verifyStatementJsonAndMeta(account, note.statementJson, previousJson = null)
        val pinned = bundle.peerStatementsJson[account]?.let { verifyStatementJsonAndMeta(account, it, previousJson = null) }
        if (!listMayProve(list.revision, list.digestHex, pinned?.let { it.revision to it.digestHex })) return false
        requireDocumentSignature(
            accountIdHex = account,
            statementJson = note.statementJson,
            deviceHex = note.device,
            signatureHex = note.signature,
            document = JSONObject(deletionNoteDocument(account, deletionTarget(server, account)).toString()),
        )
    }.isSuccess
}
