package chat.haydn.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.MentionActions
import chat.haydn.ui.haydn.spaces.Mentionable
import chat.haydn.ui.haydn.spaces.Mentions
import kotlinx.coroutines.delay

/** Those who wrote here last come first. In a vault only its group can read a mention. */
internal fun mentionable(
    recent: List<SpaceMessageInfo>, members: List<SpaceMemberInfo>, vault: BetaConversation?, me: String,
): List<Mentionable> {
    if (vault != null) return vault.memberNames.filter { it.isNotBlank() && it != "You" }.distinct().map { Mentionable(it, it) }
    val now = members.filterNot { it.banned }.associate { it.accountIdHex to it.displayName }
    val wrote = recent.asReversed().filterNot { it.deleted }.distinctBy { it.authorAccountHex }.map { Mentionable(it.authorAccountHex, now[it.authorAccountHex] ?: it.authorName) }
    return (wrote + now.map { (account, name) -> Mentionable(account, name) }).distinctBy { it.id }.filter { it.id != me && it.id.isNotBlank() && it.name.isNotBlank() }
}

internal class Mentioning(val actions: MentionActions, private val picked: MutableList<Mentionable>, private val known: List<Mentionable>) {
    /** Who [body] is for. An answer to somebody is for them too. */
    fun inPost(body: String, answered: String?): List<SpaceMention> {
        val named = Mentions.of(body, picked, known).map { SpaceMention(it.id, it.name) }
        return if (answered == null || named.any { it.account == answered }) named else (listOf(SpaceMention(answered)) + named).take(Mentions.MOST)
    }

    fun sent() = picked.clear()
}

@Composable
internal fun rememberMentioning(
    spaceId: String, channelId: String, controller: HaydnBetaController, active: Boolean, known: List<Mentionable>, isVault: Boolean = false,
): Mentioning {
    val picked = remember { mutableStateListOf<Mentionable>() }
    var typed by remember { mutableStateOf<String?>(null) }
    var found by remember { mutableStateOf(emptyList<Mentionable>()) }
    LaunchedEffect(spaceId, channelId, active, typed) {
        val start = typed?.trim().orEmpty()
        if (!active || isVault || start.isEmpty()) return@LaunchedEffect
        delay(200)
        val me = controller.state.value.spaces.firstOrNull { it.id == spaceId }?.me
        controller.findSpaceMembers(spaceId, start).onSuccess { page ->
            found = (page.filterNot { it.banned || it.accountIdHex == me }.map { Mentionable(it.accountIdHex, it.displayName) } + found).distinctBy { it.id }.take(100)
        }
    }
    val all = remember(known, found) { (known + found).distinctBy { it.id } }
    val people = typed?.let { start -> all.filter { Mentions.fits(it.name, start) }.sortedByDescending { it.name.startsWith(start, ignoreCase = true) }.take(MOST_SHOWN) }.orEmpty()
    return Mentioning(MentionActions(people, { typed = it }, { picked += it }), picked, all)
}

private const val MOST_SHOWN = 20

private val SpaceAlerts.label get() = when (this) {
    SpaceAlerts.ALL -> "All posts"
    SpaceAlerts.MENTIONS -> "Only mentions and replies"
    SpaceAlerts.NONE -> "Nothing"
}

@Composable
internal fun AlertsOf(space: BetaSpace, controller: HaydnBetaController, action: EditorAction) {
    ExpandableRow("Alerts", Icons.Rounded.Notifications, space.alertsNow.label) {
        Column(Modifier.selectableGroup()) {
            SpaceAlerts.entries.forEach { alerts ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(space.alertsNow == alerts, enabled = !action.busy, role = Role.RadioButton) {
                        action.run("Saving…", "Could not save that.") {
                            controller.setSpaceAlerts(space.id, alerts).getOrThrow()
                            null
                        }
                    }.padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioButton(space.alertsNow == alerts, onClick = null, enabled = !action.busy)
                    Text(alerts.label)
                }
            }
        }
        SheetHint("Everything else still counts as unread. An alert never shows who wrote or what.")
        SheetHint("For this, your phone stays connected to the server of this Space while Haydn is closed.")
        SheetHint("When Haydn starts or your network changes, alerts from Spaces can come up to 15 minutes later.")
    }
}
