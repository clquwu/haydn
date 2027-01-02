package chat.haydn.app

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.SpaceSheet
import kotlinx.coroutines.delay

// Permission bits mirror haydn-space-node/src/model.rs. The hub checks each operation again.
internal const val DEFAULT_MEMBER_PERMS = 3L // Read and send
internal const val SEND = 1L shl 1
internal const val MANAGE_MESSAGES = 1L shl 2
internal const val BAN_MEMBERS = 1L shl 3
internal const val MANAGE_CHANNELS = 1L shl 4
internal const val MANAGE_ROLES = 1L shl 5
internal const val ADMIN = 1L shl 6
internal const val EVERYTHING = DEFAULT_MEMBER_PERMS or MANAGE_MESSAGES or BAN_MEMBERS or MANAGE_CHANNELS or MANAGE_ROLES or ADMIN

internal class SpaceAccess(private val mask: Long = 0, val owner: Boolean = false, private val roleIds: List<String> = emptyList()) {
    val admin get() = mask and ADMIN != 0L
    val channels get() = admin || mask and MANAGE_CHANNELS != 0L
    val messages get() = admin || mask and MANAGE_MESSAGES != 0L
    val members get() = admin || mask and BAN_MEMBERS != 0L
    val roles get() = admin || mask and MANAGE_ROLES != 0L

    /** Without exceptions, like the hub: an admin's role can lack a permission too. */
    fun has(permissions: Long) = mask and permissions == permissions
    fun only(permissions: Long) = mask and permissions
    /** The hub lets nobody give away what they don't have, and only the owner makes admins. */
    fun canGive(role: SpaceRoleInfo) = has(role.permissions) && (owner || role.permissions and ADMIN == 0L)
    /** The same as on the hub: only admins act against moderators. */
    fun canRemove(them: SpaceAccess) =
        members && !them.owner && (owner || !them.admin) && (admin || !(them.messages || them.members))
    /** The hub refuses changes to the owner, to admins unless the owner makes them, and to roles that can do more. */
    fun canChangeRolesOf(them: SpaceAccess) = roles && !them.owner && (owner || !them.admin) && (admin || has(them.mask))
    private fun getsIn(channel: SpaceChannelInfo) = channel.onlyRoles.isEmpty() || admin || channel.onlyRoles.any { it in roleIds }
    fun canRead(channel: SpaceChannelInfo) = has(channel.minReadPerm) && getsIn(channel)
    fun canSend(channel: SpaceChannelInfo) = has(channel.minSendPerm) && getsIn(channel)
    /** The hub refuses a channel that shuts out whoever makes it. */
    fun canLimitTo(roles: List<String>) = roles.isEmpty() || admin || roles.any { it in roleIds }
    /** Others don't find it in the list. */
    fun lists(channel: SpaceChannelInfo) = getsIn(channel)
    /** Change its settings or delete it. */
    fun canManage(channel: SpaceChannelInfo) = channels && canRead(channel)
}

internal val defaultMemberAccess = SpaceAccess(DEFAULT_MEMBER_PERMS)

internal fun SpaceManifestInfo.accessOf(member: SpaceMemberInfo): SpaceAccess {
    val id = member.accountIdHex
    if (founderAccountHex == id || id in adminAccounts) return SpaceAccess(EVERYTHING, owner = founderAccountHex == id)
    if (member.banned) return SpaceAccess()
    return SpaceAccess(roles.filter { it.roleId in member.roleIds }.map { it.permissions }.reduceOrNull(Long::or) ?: DEFAULT_MEMBER_PERMS, roleIds = member.roleIds)
}

internal suspend fun SpaceManifestInfo.accessFor(
    me: String, loadFirst: suspend () -> SpaceMembersPage?,
): SpaceAccess {
    if (me.isBlank()) return SpaceAccess()
    if (founderAccountHex == me || me in adminAccounts) return SpaceAccess(EVERYTHING, owner = founderAccountHex == me)
    val page = loadFirst() ?: return defaultMemberAccess
    return if (page.me.accountIdHex == me) accessOf(page.me) else SpaceAccess()
}

internal class SpaceRoster(me: String, known: SpaceAccess? = null, knownPage: SpaceMembersPage? = null) {
    var firstPage by mutableStateOf<Result<SpaceMembersPage>?>(knownPage?.let(Result.Companion::success))
    var access by mutableStateOf(known ?: if (me.isBlank()) SpaceAccess() else defaultMemberAccess)
    var loaded = false
    var pageFresh = false
    var refreshFailed by mutableStateOf(false)

    /** Without an answer the permissions stay as they were, and it asks again until there is one. */
    suspend fun load(manifest: SpaceManifestInfo, me: String, retryMs: Long = 5_000, loadFirst: suspend () -> Result<SpaceMembersPage>) {
        var pauseMs = retryMs
        while (!loaded) {
            var failed = false
            val found = manifest.accessFor(me) {
                val result = loadFirst()
                if (result.isSuccess || firstPage == null) firstPage = result
                if (result.isSuccess) {
                    pageFresh = true
                    refreshFailed = false
                } else {
                    refreshFailed = firstPage?.isSuccess == true
                    failed = true
                }
                result.getOrNull()
            }
            if (failed) {
                delay(pauseMs)
                pauseMs = minOf(pauseMs * 2, 60_000)
            } else {
                access = found
                loaded = true
            }
        }
    }
}

// The header needs permissions even when all text channels allow posting.
@Composable
internal fun rememberSpaceRoster(
    space: BetaSpace?, me: String, controller: HaydnBetaController, request: SpaceSheetRequest?,
): SpaceRoster {
    // Any change to the Space loads permissions again. Until then the last ones stay, or every open sheet would close.
    val known = remember(controller, space?.id, me) { arrayOfNulls<SpaceAccess>(1) }
    val knownPage = remember(controller, space?.id, me) { arrayOfNulls<SpaceMembersPage>(1) }
    val roster = remember(controller, space?.id, me, space?.manifest?.manifestRevision,
        space?.manifest?.membershipRootHex) { SpaceRoster(me, known[0], knownPage[0]) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, roster, request) {
        if (space == null) return@LaunchedEffect
        val showMembers = request?.page == SpaceSheet.Info
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            roster.load(space.manifest, me) { controller.spaceMembers(space.id, 0) }
            known[0] = roster.access
            roster.firstPage?.getOrNull()?.let { knownPage[0] = it }
            if (showMembers && !roster.pageFresh) {
                val result = controller.spaceMembers(space.id, 0)
                if (result.isSuccess || roster.firstPage == null) roster.firstPage = result
                if (result.isSuccess) {
                    roster.pageFresh = true
                    roster.refreshFailed = false
                    result.getOrNull()?.let { knownPage[0] = it }
                } else {
                    roster.refreshFailed = roster.firstPage?.isSuccess == true
                }
            }
        }
    }
    return roster
}
