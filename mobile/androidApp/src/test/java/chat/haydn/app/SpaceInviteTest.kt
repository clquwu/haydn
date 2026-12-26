package chat.haydn.app

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import chat.haydn.shared.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SpaceInviteTest {
    private val defaultHub = "https://default.example"
    private val code = "a1b2c3d4e5f60718"
    private val manifest = SpaceManifestInfo(
        "sp-1", "Team", founderAccountHex = "owner", adminAccounts = listOf("admin"),
        roles = listOf(
            SpaceRoleInfo("organizer", "Organizer", 1L shl 4),
            SpaceRoleInfo("manager", "Manager", 1L shl 6),
            SpaceRoleInfo("moderator", "Moderator", 15),
        ),
    )

    @Test fun incomingAndPastedLinksFillTheSameEditableFields() {
        val link = SpaceInviteLink.build("sp-1", code.uppercase(), "https://Team.example:8443/")
        val incoming = SpaceFormFields(defaultHub, requireNotNull(SpaceInviteLink.parse(link)))
        val pasted = SpaceFormFields(defaultHub, null)
        pasted.name.setTextAndPlaceCursorAtEnd(" $link ")
        pasted.fill(requireNotNull(SpaceInviteLink.parse(pasted.name.text.toString())))
        for (fields in listOf(incoming, pasted)) {
            assertEquals("sp-1", fields.name.text.toString())
            assertEquals(code, fields.detail.text.toString())
            assertEquals("https://team.example:8443", fields.address.text.toString())
        }
    }

    @Test fun backupHubsBelongToTheHubOfTheLink() {
        val hubs = listOf("https://a.example", "https://b.example")
        val fields = SpaceFormFields(defaultHub, SpaceInviteLink.parse(SpaceInviteLink.build("sp-1", code, hubs[0], hubs)))
        assertEquals(listOf(hubs[1]), fields.backupsOf(hubs[0]))
        assertEquals(emptyList<String>(), fields.backupsOf("https://typed.example"))
        for (field in listOf(fields.name, fields.detail)) {
            val own = field.text.toString()
            field.setTextAndPlaceCursorAtEnd("another")
            assertEquals(emptyList<String>(), fields.backupsOf(hubs[0]))
            field.setTextAndPlaceCursorAtEnd(own)
            assertEquals(listOf(hubs[1]), fields.backupsOf(hubs[0]))
        }
    }

    @Test fun linksWithoutAHubUseTheConfiguredHubAndInvalidLinksCannotReplaceFields() {
        val fields = SpaceFormFields(defaultHub, ParsedSpaceInvite("other", code, "https://other.example"))
        fields.name.setTextAndPlaceCursorAtEnd(SpaceInviteLink.build("sp-1", code))
        fields.fill(requireNotNull(SpaceInviteLink.parse(fields.name.text.toString())))
        assertEquals(defaultHub, fields.address.text.toString())
        val malformed = "haydn://space/wrong?code=short&hub=https%3A%2F%2Fwrong.example"
        fields.name.setTextAndPlaceCursorAtEnd(malformed)
        SpaceInviteLink.parse(fields.name.text.toString())?.let(fields::fill)
        assertEquals(malformed, fields.name.text.toString())
        assertEquals(code, fields.detail.text.toString())
        assertEquals(defaultHub, fields.address.text.toString())
    }

    @Test fun founderAndListedAdminsDoNotNeedAMemberLookup() = runBlocking {
        for (me in listOf("owner", "admin")) {
            assertTrue(manifest.canRotateInvite(me) { error("Unexpected lookup") })
        }
        assertFalse(manifest.copy(founderAccountHex = "").canRotateInvite("") { error("No account") })
    }

    @Test fun onlyMyActiveRolesAndTheirPermissionBitsCountAcrossPages() = runBlocking {
        for (role in listOf("organizer", "manager", "moderator", "unknown")) {
            val allowed = manifest.canRotateInvite("me") { cursor ->
                when (cursor) {
                    0 -> SpaceMembersPage(listOf(SpaceMemberInfo("other", "Other", listOf("manager"))), 1)
                    1 -> SpaceMembersPage(listOf(SpaceMemberInfo("me", "Me", listOf("member", role))))
                    else -> error("Unexpected cursor")
                }
            }
            assertEquals(role == "organizer" || role == "manager", allowed)
        }
    }

    @Test fun bannedMembersMissingPagesAndStalledCursorsCannotEnableRotation() = runBlocking {
        val banned = SpaceMemberInfo("me", "Me", listOf("manager"), banned = true)
        assertFalse(manifest.canRotateInvite("me") { SpaceMembersPage(listOf(banned)) })
        assertFalse(manifest.canRotateInvite("me") { null })
        assertFalse(manifest.canRotateInvite("me") { SpaceMembersPage(listOf(banned.copy(accountIdHex = "other")), 0) })
    }
}
