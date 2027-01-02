package chat.haydn.shared

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What an earlier version of the app saved, with something in every field that it knew. The values are made up. A version from
 * before the first release may be forgotten once no phone has it any more.
 */
class SavedStateTest {
    /** Nothing uses these any more, so they may get lost. Two were for Spaces that the real account was in, and one for all slots of a group together. */
    private val dropped = setOf("slotsAtMs", "voiceLocalPath", "earliestProjectedCursor", "mobileDataToday", "unchecked", "unsureSpaces", "knownSpaceHubs", "realCoppiceEncryptionActive",
        "relayAttestationStatus", "relayAttestationSummary", "pinnedTeeMeasurements", "ohttpGatewayUrl",
        // From before the contact list and the message backup were saved together.
        "directoryPageSeenOn", "messagesBackedUpAtMs",
        // Nothing ever read it.
        "sdkOfferExpiresSecs", "deliveryBytesB64", "anchorExpiresSecs", "offerSlot", "verifiedAtMs", "ownerAnchorVerified", "pendingFinalizedNotifyJson",
        "bootstrapIssuedAtSecs", "acceptanceDecisionKey", "unretiredSinceLastRetire", "twoWayExchangesCompleted",
        // Read, but nothing ever wrote them.
        "usedReadinessNonces", "usedOwnerProofNonces",
        // Removed dead Quilibrium manifest anchor field.
        "latestAnchor")

    @Test
    fun everythingThatAnEarlierVersionSavedIsStillThere() {
        val saved = checkNotNull(javaClass.getResourceAsStream("/saved/state-2026-12-30.json")).use { it.readBytes().decodeToString() }
        val before = savedStateJson.parseToJsonElement(saved)
        val bundle = savedInThisForm { savedStateJson.decodeFromString(PersistedBetaBundle.serializer(), saved) }
        val lost = mutableListOf<String>()
        compare(before, savedStateJson.encodeToJsonElement(PersistedBetaBundle.serializer(), bundle), "", lost)
        assertEquals(emptyList(), lost)
        assertEquals(emptyList<RestoredToDelete>(), bundle.restoredToDelete)
        assertEquals(emptySet<String>(), bundle.unblockedHere)
        bundle.smallGroups.values.forEach { group ->
            assertEquals(emptySet<String>(), group.shared.again)
            assertEquals(0L, group.shared.savedListNumber)
            assertEquals("", group.shared.listLetter)
            assertEquals(null, group.shared.ownerIntro)
            assertEquals("", group.shared.ownerKey)
        }
    }

    private fun compare(before: JsonElement, now: JsonElement?, at: String, lost: MutableList<String>) {
        when {
            before is JsonObject && now is JsonObject ->
                before.filterKeys { it !in dropped }.forEach { (name, value) -> compare(value, now[name], "$at.$name", lost) }
            before is JsonArray && now is JsonArray && before.size == now.size ->
                before.forEachIndexed { index, value -> compare(value, now[index], "$at[$index]", lost) }
            before != (now ?: JsonNull) -> lost += "$at was $before and is $now"
        }
    }
}
