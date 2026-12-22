package chat.haydn.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Decides whether a chat pauses after a contact removes a device from their account.
 * True when the device this chat was set up with is gone, or when that device is unknown.
 *
 * @param peerBindingJson the contact's signed binding, verified when the chat was set up
 * @param keptDeviceIds the devices present in every new account statement
 */
internal fun peerDeviceRemoved(peerBindingJson: String?, keptDeviceIds: Set<String>): Boolean {
    val device = runCatching {
        Json.parseToJsonElement(peerBindingJson.orEmpty()).jsonObject.getValue("device").jsonPrimitive.content.lowercase()
    }.getOrNull()
    return device.isNullOrEmpty() || device !in keptDeviceIds
}
