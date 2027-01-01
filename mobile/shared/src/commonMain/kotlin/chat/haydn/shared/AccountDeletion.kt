package chat.haydn.shared

import kotlinx.serialization.Serializable

/** The user confirmed deleting the account. From then on nothing else happens with it. */
@Serializable
data class AccountDeletion(
    /** Servers that haven't confirmed it. */
    val waitingFor: List<String> = emptyList(),
    /** At least one server deleted it, so there is no way back. */
    val begun: Boolean = false,
    /** Servers that were asked to delete it and gave no clear answer. They may have done it. */
    val unsure: List<String> = emptyList(),
    /** The phone is being erased. If the app closes meanwhile, the next start goes on with it. */
    val erasing: Boolean = false,
    /** The user's own Spaces, names by ID. Each is noted before the first server is asked to delete it. */
    val spaces: Map<String, String> = emptyMap(),
    /** The Spaces that may go with the account. */
    val agreed: Set<String> = emptySet(),
    /** Spaces that somebody handed to this account since, names by ID. They only go once the user saw them and tried again. */
    val handedOver: Map<String, String> = emptyMap(),
)

internal enum class DeletionAnswer { DELETED, NEVER_THERE, STILL_THERE, NOT_CONFIRMED }

/** Another try only asks those that haven't confirmed it, or servers that take turns being down would never all be done. */
internal fun AccountDeletion?.orNew(servers: List<String>, agreed: Set<String>? = null): AccountDeletion =
    this?.copy(agreed = agreed ?: (this.agreed + handedOver.keys), handedOver = emptyMap()) ?: AccountDeletion(servers, agreed = agreed.orEmpty())

/** Saved before the request is sent, in case its answer gets lost or the app is closed. */
internal fun AccountDeletion.asking(server: String): AccountDeletion = copy(unsure = (unsure + server).distinct())

/** [answers] has two entries for a server that is both a relay and a hub. */
internal fun AccountDeletion.after(server: String, answers: List<DeletionAnswer>): AccountDeletion = copy(
    waitingFor = if (answers.any { it == DeletionAnswer.NOT_CONFIRMED || it == DeletionAnswer.STILL_THERE }) waitingFor else waitingFor - server,
    begun = begun || DeletionAnswer.DELETED in answers,
    unsure = if (DeletionAnswer.NOT_CONFIRMED in answers) unsure else unsure - server,
)

/** What a server of a chat answers when asked for the other person's account. [isSigned]: with a note that their phone signed. */
internal data class AccountAnswer(val status: Int?, val isSigned: Boolean = false)

/** One server alone could make it up, so without the note it takes two. */
internal fun saysAccountDeleted(answers: List<AccountAnswer>): Boolean =
    answers.any { it.status == 410 && it.isSigned } || answers.size >= 2 && answers.all { it.status == 410 }

internal fun saysAccountIsThere(answers: List<Int?>): Boolean = answers.isNotEmpty() && answers.all { it == 200 }

/** A deleted account's chats stay on the phone, but nothing can be sent any more. */
internal fun BetaConversation.withDeletedContact(): BetaConversation = copy(
    isReadOnlyArchive = true,
    archiveDividerNote = HaydnErrorCopy.CONTACT_DELETED,
    messages = messages.map {
        val waiting = it.fromMe && (it.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || it.delivery == BetaDeliveryStatus.SENDING)
        if (waiting) it.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED) else it
    },
)

/**
 * Who owns a Space by now, if [claimed], the settings on one hub, still name this account. Newer settings on another hub
 * or on this phone decide. Null if it is still this account.
 */
internal fun newerOwner(claimed: SpaceManifestInfo, others: List<SpaceManifestInfo>): String? =
    others.filter { it.spaceId == claimed.spaceId && it.manifestRevision > claimed.manifestRevision }
        .maxByOrNull { it.manifestRevision }?.founderAccountHex?.takeIf { it != claimed.founderAccountHex }

/**
 * Settings that may be given to [newerOwner]: the phone's own settings for this Space, and the answer of its main hub.
 * A backup hub's answer is ignored, so one lying hub can't make this phone hand the Space over to a stranger.
 */
internal fun ownerCheckSettings(
    claimed: SpaceManifestInfo,
    knownSpace: BetaSpace?,
    answersByHub: Map<String, SpaceManifestInfo>,
): List<SpaceManifestInfo> {
    val main = knownSpace?.hubs?.firstOrNull() ?: BetaSpace(claimed).listedHubs.firstOrNull()
    return listOfNotNull(main?.let { answersByHub[it] }, knownSpace?.manifest)
}
