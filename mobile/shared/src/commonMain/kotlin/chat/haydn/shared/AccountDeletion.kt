package chat.haydn.shared

import kotlinx.serialization.Serializable

/** The user confirmed deleting the account. From then on nothing else happens with it. */
@Serializable
data class AccountDeletion(
    /** Servers that haven't confirmed it. */
    val waitingFor: List<String> = emptyList(),
    /** At least one server deleted it, so there is no way back. */
    val begun: Boolean = false,
    /** The phone is being erased. If the app closes meanwhile, the next start goes on with it. */
    val erasing: Boolean = false,
)

internal enum class DeletionAnswer { DELETED, NEVER_THERE, NOT_CONFIRMED }

/** [answers] has two entries for a server that is both a relay and a hub. */
internal fun AccountDeletion.after(server: String, answers: List<DeletionAnswer>): AccountDeletion = copy(
    waitingFor = if (DeletionAnswer.NOT_CONFIRMED in answers) waitingFor else waitingFor - server,
    begun = begun || DeletionAnswer.DELETED in answers,
)

/** What the servers of a chat answer (HTTP status, null without an answer) when asked for the other person's account. */
internal fun saysAccountDeleted(answers: List<Int?>): Boolean = 410 in answers && answers.all { it == 410 || it == 404 }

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
