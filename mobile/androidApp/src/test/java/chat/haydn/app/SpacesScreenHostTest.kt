package chat.haydn.app

import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.ChannelKind
import chat.haydn.ui.haydn.spaces.Listener
import chat.haydn.ui.haydn.spaces.SpaceMessage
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

    @Test fun onlyTheVerificationFlagEnablesTheAuthorIndicator() {
        val event = SpaceMessageInfo(1, "sp-1", "general", "msg", "founder", "A",
            body = "Hello", authorSignatureHex = "abcd")
        assertFalse(SpaceMessage("A", "09:00", "Hello").signatureVerified)
        assertFalse(event.toMessage(space.manifest).signatureVerified)
        val signed = event.copy(signatureVerified = true).toMessage(space.manifest)
        assertTrue(signed.signatureVerified)
        assertEquals(event.toMessage(space.manifest).copy(signatureVerified = true), signed)
    }
}
