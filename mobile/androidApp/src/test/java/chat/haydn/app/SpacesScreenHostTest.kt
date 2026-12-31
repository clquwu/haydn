package chat.haydn.app

import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.ChannelKind
import chat.haydn.ui.haydn.spaces.Listener
import chat.haydn.ui.haydn.spaces.VoiceSession
import org.junit.Assert.*
import org.junit.Test

class SpacesScreenHostTest {
    private val space = BetaSpace(
        SpaceManifestInfo(
            spaceId = "sp-1", name = "Test team", founderAccountHex = "founder",
            roles = listOf(SpaceRoleInfo("moderator", "Moderator", 31)),
            activeHubs = listOf("https://fi.example", "https://at.example", "https://pl.example"),
            channels = listOf(
                SpaceChannelInfo("general", "General", unreadCount = 5),
                SpaceChannelInfo("other", "General", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY),
                SpaceChannelInfo("vault", "Vault", privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT,
                    coppiceGroupIdHex = "abc"),
                SpaceChannelInfo("voice", "Lounge", kind = SpaceChannelKind.AUDIO_STAGE),
            ),
        ),
    )

    @Test fun channelRoutingUsesIdsAndNeverPublishesVaultOrVoiceAsHostedText() {
        val ui = space.toSpace(null)
        assertEquals("3 hubs · FI/AT/PL", ui.hubs)
        assertEquals(5, ui.unread)
        assertEquals(ChannelKind.Public, ui.channel("general")!!.kind)
        assertEquals(ChannelKind.Members, ui.channel("other")!!.kind)
        assertFalse(ui.channel("vault")!!.privacyClaims)
        assertFalse(ui.channel("vault")!!.canChat)
        for (channel in ui.channels) assertEquals(space.supportsHostedText(channel.id), channel.canChat)
        assertFalse(space.supportsHostedText("missing"))
    }

    @Test fun localVoiceStateIsScopedToTheJoinedSpaceAndChannel() {
        val session = VoiceSession("sp-1", "voice", "Lounge", muted = true)
        assertEquals(listOf(Listener("You", true)), space.toSpace(session).channels.last().listeners)
        assertTrue(space.toSpace(session.copy(spaceId = "sp-2")).channels.all { it.listeners.isEmpty() })
        assertTrue(space.toSpace(null).channels.all { it.listeners.isEmpty() })
    }

    @Test fun rolesComeFromAuthorIdentityAndManifest() {
        val event = SpaceMessageInfo(1, "sp-1", "general", "msg", "founder", "A", body = "Hello")
        assertEquals("Owner", event.toMessage(space.manifest).role)
        val mod = event.copy(authorAccountHex = "mod", authorRoleIds = listOf("moderator"))
        assertEquals("Mod", mod.toMessage(space.manifest).role)
        assertNull(mod.copy(authorRoleIds = listOf("member")).toMessage(space.manifest).role)
    }

    @Test fun aDeletedSpaceNamesTheServersThatHaveNotConfirmed() {
        val mine = DeletedSpace("s", "Club", byMe = true, waitingFor = listOf("https://b.example"))
        assertTrue(mine.explanation().contains("https://b.example"))
        assertEquals("All of its servers say they deleted it.", mine.copy(waitingFor = emptyList()).explanation())
        assertEquals("Its owner deleted it, so nobody can open it any more.", mine.copy(byMe = false).explanation())
    }

    @Test fun whoeverKeepsTheAccountHearsWhichSpacesAreGone() {
        val deletion = AccountDeletion(waitingFor = listOf("https://b.example"), spaces = mapOf("a" to "Club", "b" to "Choir"))
        assertEquals(listOf("Already deleted for all members: Club", "May already be deleted for all members: Choir"), deletion.spacesNotes(listOf("b")))
        assertEquals(emptyList<String>(), deletion.copy(spaces = emptyMap()).spacesNotes(listOf("b")))
    }

    @Test fun theDeletionScreenNeverClaimsMoreThanWasDone() {
        val waiting = AccountDeletion(waitingFor = listOf("https://b.example"))
        assertEquals("Deleting your account", waiting.title(deleting = true))
        assertEquals("Your account wasn’t deleted", waiting.title(deleting = false))
        assertEquals("Your account may already be deleted", waiting.copy(unsure = waiting.waitingFor).title(deleting = false))
        assertEquals("Your account isn’t deleted everywhere yet", waiting.copy(begun = true).title(deleting = false))
        assertEquals("This phone isn’t erased yet", AccountDeletion(begun = true).title(deleting = false))
    }

    @Test fun anOpenChannelBringsTheVoiceListItself() {
        val channels = space.manifest.channels
        assertTrue(asksForVoice(channels, live = false))
        assertFalse(asksForVoice(channels, live = true))
        assertFalse(asksForVoice(channels.filter { it.kind != SpaceChannelKind.AUDIO_STAGE }, live = false))
    }
}
