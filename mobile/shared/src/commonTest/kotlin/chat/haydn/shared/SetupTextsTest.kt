package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals

/** The exact texts of 30 December 2026. A phone that signs another one can't set up a chat with those that have these. */
class SetupTextsTest {
    private fun answer(route: String = "") = SetupTexts.Answer(
        group = "g", owner = "o", joiner = "j", ownerContact = "c", ownerOffer = "f",
        toOwner = "cap-1", toOwnerPostKey = "p", toJoiner = "cap-2", toJoinerGetKey = "r", route = route,
    )

    private fun same(expected: String, signed: ByteArray) = assertEquals(expected, signed.decodeToString())

    @Test
    fun answers() {
        same("haydn.decision.v2|t|s|i|g|o|j|c|f|cap-1|p|cap-2|r", SetupTexts.answerToInvite("t", "s", "i", answer()))
        same("haydn.decision.v2|t|s|i|g|o|j|c|f|cap-1|p|cap-2|r|quil:q", SetupTexts.answerToInvite("t", "s", "i", answer("q")))
        same("haydn.decision.handle.v3|n|g|o|j|c|f|cap-1|p|cap-2|r", SetupTexts.answerToRequest("n", answer()))
        same("haydn.decision.handle.v3|n|g|o|j|c|f|cap-1|p|cap-2|r|quil:q", SetupTexts.answerToRequest("n", answer("q")))
    }

    @Test
    fun steps() {
        same("haydn.bootstrap.v1|g|k", SetupTexts.bootstrap("g", "k"))
        same("haydn.inv.v3|g|p|f|d", SetupTexts.inventory("g", "p", "f", "d"))
        same("haydn.inv.v3|g|p||d", SetupTexts.inventory("g", "p", "", "d"))
        same("haydn.ready.v3|g|m|a|f|d|e", SetupTexts.ready("g", "m", "a", "f", "d", "e"))
        same("haydn.finalized.v2|g|o|j", SetupTexts.finalized("g", "o", "j"))
        same("haydn.finalized_ack.v1|g|j|o", SetupTexts.finalizedAck("g", "j", "o"))
    }

    @Test
    fun usernames() {
        same("haydn.handle.pubkey.v1|mina|a|k", SetupTexts.usernameKey("mina", "a", "k"))
        assertEquals("haydn.handle_req.v1|mina|a|b|n", SetupTexts.sealedRequest("mina", "a", "b", "n"))
        assertEquals(sha("haydn.handle.pubkey.group.v1|mina"), SetupTexts.usernameKeySubject("mina"))
        assertEquals(sha("haydn.handle.group.v1|mina"), SetupTexts.requestSubject("mina"))
    }

    @Test
    fun scopes() = assertEquals(
        listOf("haydn.enroll.inventory.v3", "haydn.enroll.ready.v3", "haydn.enroll.finalized.v2", "haydn.enroll.finalized_ack.v1", "haydn.handle.pubkey.v1"),
        listOf(SetupTexts.INVENTORY_SCOPE, SetupTexts.READY_SCOPE, SetupTexts.FINALIZED_SCOPE, SetupTexts.FINALIZED_ACK_SCOPE, SetupTexts.USERNAME_KEY_SCOPE),
    )

    private fun sha(text: String) = PlatformCrypto.sha256(text.encodeToByteArray()).toHexLower()
}
