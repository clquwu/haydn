package chat.haydn.shared

/**
 * What the two phones sign while they set up a chat, and what a username's key and a request are signed for. One phone
 * writes such a text and the other one has to come to exactly the same, or there is no chat. So each is only here.
 * Another text needs another version in its name. `SetupTextsTest` keeps them as they are.
 *
 * The owner is the one who accepted, the joiner the one who asked. Both are the accounts for this chat.
 */
internal object SetupTexts {
    const val INVENTORY_SCOPE = "haydn.enroll.inventory.v3"
    const val READY_SCOPE = "haydn.enroll.ready.v3"
    const val FINALIZED_SCOPE = "haydn.enroll.finalized.v2"
    const val FINALIZED_ACK_SCOPE = "haydn.enroll.finalized_ack.v1"
    const val USERNAME_KEY_SCOPE = "haydn.handle.pubkey.v1"

    /** The part of an answer that says which chat it is. */
    class Answer(
        val group: String, val owner: String, val joiner: String, val ownerContact: String, val ownerOffer: String,
        val toOwner: String, val toOwnerPostKey: String, val toJoiner: String, val toJoinerGetKey: String,
        /** The way over Quilibrium, sealed. Empty without one. */
        val route: String,
    ) {
        val text: String
            get() = "$group|$owner|$joiner|$ownerContact|$ownerOffer|$toOwner|$toOwnerPostKey|$toJoiner|$toJoinerGetKey" +
                if (route.isEmpty()) "" else "|quil:$route"
    }

    fun answerToInvite(token: String, offerSha256: String, introReceipt: String, answer: Answer): ByteArray =
        "haydn.decision.v2|$token|$offerSha256|$introReceipt|${answer.text}".encodeToByteArray()

    fun answerToRequest(request: String, answer: Answer): ByteArray = "haydn.decision.handle.v3|$request|${answer.text}".encodeToByteArray()

    fun bootstrap(group: String, ownerPublicKey: String): ByteArray = "haydn.bootstrap.v1|$group|$ownerPublicKey".encodeToByteArray()

    fun inventory(group: String, plan: String, freshOwnerOffer: String, digest: String): ByteArray =
        "haydn.inv.v3|$group|$plan|$freshOwnerOffer|$digest".encodeToByteArray()

    fun ready(group: String, joinerMember: String, joinerOffer: String, freshOwnerOffer: String, ownerDigest: String, joinerDigest: String): ByteArray =
        "haydn.ready.v3|$group|$joinerMember|$joinerOffer|$freshOwnerOffer|$ownerDigest|$joinerDigest".encodeToByteArray()

    fun finalized(group: String, ownerMember: String, joinerMember: String): ByteArray =
        "haydn.finalized.v2|$group|$ownerMember|$joinerMember".encodeToByteArray()

    fun finalizedAck(group: String, joinerMember: String, ownerMember: String): ByteArray =
        "haydn.finalized_ack.v1|$group|$joinerMember|$ownerMember".encodeToByteArray()

    /** Documents need the number of something they are about. */
    fun usernameKeySubject(username: String): String = PlatformCrypto.sha256("haydn.handle.pubkey.group.v1|$username".encodeToByteArray()).toHexLower()

    fun usernameKey(username: String, account: String, publicKey: String): ByteArray = "haydn.handle.pubkey.v1|$username|$account|$publicKey".encodeToByteArray()

    fun requestSubject(username: String): String = PlatformCrypto.sha256("haydn.handle.group.v1|$username".encodeToByteArray()).toHexLower()

    /** What a request is sealed for. */
    fun sealedRequest(username: String, asked: String, asker: String, request: String): String = "haydn.handle_req.v1|$username|$asked|$asker|$request"
}
