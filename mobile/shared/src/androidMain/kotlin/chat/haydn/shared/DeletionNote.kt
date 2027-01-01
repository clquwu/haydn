package chat.haydn.shared

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

internal const val DELETION_NOTE_HEADER = "X-Haydn-Deletion-Note"
private const val NOTE_KIND = "haydn.account-deleted.v1"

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
