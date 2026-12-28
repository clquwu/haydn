package chat.haydn.app

import chat.haydn.shared.*
import org.junit.Assert.*
import org.junit.Test

class LimitedChannelsTest {
    private val roles = listOf(SpaceRoleInfo("member", "Member", 3L), SpaceRoleInfo("team", "Team", 3L), SpaceRoleInfo("chief", "Chief", EVERYTHING))
    private val desk = SpaceChannelInfo("desk", "desk", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY, onlyRoles = listOf("team"))
    private val manifest = SpaceManifestInfo("team", "Team", founderAccountHex = "owner", roles = roles, channels = listOf(SpaceChannelInfo("general", "general"), desk))
    private fun access(vararg ids: String, account: String = "me") = manifest.accessOf(SpaceMemberInfo(account, "Me", ids.toList()))
    private fun listed(access: SpaceAccess) = BetaSpace(manifest).toSpace(null, access = access).channels.map { it.id }

    @Test fun onlyPeopleWithTheRoleAndAdminsFindTheChannel() {
        assertEquals(listOf("general"), listed(access("member")))
        assertEquals(listOf("general", "desk"), listed(access("member", "team")))
        assertEquals(listOf("general", "desk"), listed(access("chief")))
        assertEquals(listOf("general", "desk"), listed(access("member", account = "owner")))
        assertFalse(access("member").canRead(desk) || access("member").canSend(desk))
        assertTrue(access("team").canRead(desk) && access("team").canSend(desk))
        // Before the phone knows its own roles.
        assertEquals(listOf("general"), listed(defaultMemberAccess))
    }

    @Test fun nobodyShutsThemselvesOut() {
        assertTrue(access("member").canLimitTo(emptyList()))
        assertFalse(access("member").canLimitTo(listOf("team")))
        assertTrue(access("team").canLimitTo(listOf("team", "chief")))
        assertTrue(access("chief").canLimitTo(listOf("team")))
        assertFalse(canLimit("general", SpaceChannelPrivacyTier.PUBLIC_SIGNED) || canLimit("x", SpaceChannelPrivacyTier.PRIVATE_VAULT))
        assertTrue(canLimit("desk", SpaceChannelPrivacyTier.MEMBERS_ONLY))
    }

    @Test fun slowModeUsesTheUnitThatFits() =
        assertEquals(listOf("Off", "5 s", "1 min", "15 min", "1 hour"), listOf(0, 5, 60, 900, 3600).map(::slowModeLabel))
}
