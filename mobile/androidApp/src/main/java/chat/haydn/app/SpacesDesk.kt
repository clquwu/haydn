package chat.haydn.app

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import chat.haydn.ui.haydn.rememberZone
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What moderators see of a Space. It is asked for again after each change. */
internal class SpaceDeskState(private val space: BetaSpace, private val controller: HaydnBetaController, private val action: EditorAction) {
    var desk by mutableStateOf<SpaceDesk?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    suspend fun load() {
        controller.spaceDesk(space.id).onSuccess { desk = it; problem = null }
            .onFailure { problem = (it as? NotDoneException)?.userMessage ?: "Could not load this. Check your connection." }
    }

    fun change(progress: String, failure: String, done: String, work: suspend HaydnBetaController.(spaceId: String) -> Result<Unit>) =
        action.run(progress, failure) {
            controller.work(space.id).getOrThrow()
            load()
            done
        }
}

@Composable
internal fun rememberSpaceDesk(space: BetaSpace, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction): SpaceDeskState? {
    val wanted = access.messages || access.members || access.channels
    val state = remember(space.id, controller, action) { SpaceDeskState(space, controller, action) }
    LaunchedEffect(state, wanted) { if (wanted) state.load() }
    return state.takeIf { wanted }
}

private val moment = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.ENGLISH)

internal fun momentOf(ms: Long, zone: ZoneId): String = Instant.ofEpochMilli(ms).atZone(zone).format(moment)

/** How long a timeout can be, in seconds. */
internal val timeoutChoices = listOf("5 minutes" to 300L, "1 hour" to 3_600L, "1 day" to 86_400L, "1 week" to 604_800L)

@Composable
internal fun Timeout(member: SpaceMemberInfo, desk: SpaceDeskState, action: EditorAction) {
    val now = desk.desk ?: return
    val id = member.accountIdHex
    val until = now.timeouts[id]
    if (until != null) {
        SheetHint("In timeout until ${momentOf(until, rememberZone())}")
        TextButton({
            desk.change("Ending timeout…", "Could not end the timeout.", "Timeout ended.") { setSpaceTimeout(it, id, 0) }
        }, SheetControl, enabled = !action.busy) { Text("End timeout") }
        return
    }
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }, SheetControl, enabled = !action.busy) { Text("Timeout") }
    if (!open) return
    var chosen by remember { mutableStateOf(timeoutChoices.first()) }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Put ${member.displayName} in timeout?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("They can still read, but not post, react or talk.")
                Choices(timeoutChoices, chosen) { chosen = it }
            }
        },
        confirmButton = {
            TextButton({
                open = false
                desk.change("Saving…", "Could not start the timeout.", "Timeout started.") { setSpaceTimeout(it, id, chosen.second) }
            }, Modifier.heightIn(min = 48.dp)) { Text("Start timeout") }
        },
        dismissButton = { TextButton({ open = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

@Composable
private fun <T> Choices(all: List<Pair<String, T>>, chosen: Pair<String, T>, choose: (Pair<String, T>) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        all.forEach { FilterChip(it == chosen, { choose(it) }, { Text(it.first) }, Modifier.sizeIn(48.dp, 48.dp)) }
    }

internal fun SpaceDesk.nameOf(account: String) = names[account] ?: "Somebody who left"

@Composable
internal fun Reports(space: BetaSpace, state: SpaceDeskState, access: SpaceAccess, action: EditorAction) {
    val desk = state.desk
    // Several people can report the same message.
    val messages = desk?.reports.orEmpty().groupBy { it.channelId to it.eventId }
    val open = when (messages.size) { 0 -> null; 1 -> "1 message"; else -> "${messages.size} messages" }
    ExpandableRow("Reports", Icons.Rounded.Flag, open) {
        if (desk == null) SheetHint(state.problem ?: "Loading…")
        else if (messages.isEmpty()) SheetHint("Nothing was reported.")
        val zone = rememberZone()
        messages.values.forEach { reports ->
            val first = reports.last()
            key(first.id) {
                val channel = space.manifest.channels.find { it.channelId == first.channelId }?.name ?: "a deleted channel"
                Text("${desk!!.nameOf(first.author)} · #$channel", style = MaterialTheme.typography.titleSmall)
                if (first.deleted) SheetHint("This message was deleted.") else Text(first.body.ifBlank { "A file" })
                reports.forEach { report ->
                    val why = report.reason.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                    SheetHint("${desk.nameOf(report.from)}, ${momentOf(report.atMs, zone)}$why")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (access.messages && !first.deleted) TextButton({
                        state.change("Deleting…", "Could not delete the message.", "Message deleted.") {
                            deleteSpaceMessage(it, first.channelId, first.eventId).mapCatching { _ -> closeSpaceReport(space.id, first.id).getOrThrow() }
                        }
                    }, Modifier.heightIn(min = 48.dp), enabled = !action.busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete reported message") }
                    TextButton({
                        state.change("Saving…", "Could not close the report.", "Report closed.") { closeSpaceReport(it, first.id) }
                    }, Modifier.heightIn(min = 48.dp), enabled = !action.busy) { Text("Close report") }
                }
                HorizontalDivider()
            }
        }
    }
}

/** One line of the log. Hubs can be newer than this app, so an unknown word isn't an error. */
internal fun SpaceDesk.sentence(entry: SpaceDesk.Entry, channels: List<SpaceChannelInfo>): String {
    val by = nameOf(entry.by)
    val whom = nameOf(entry) ?: nameOf(entry.whom)
    val channel = "#" + (channels.find { it.channelId == entry.channelId }?.name ?: entry.detail.ifBlank { "a deleted channel" })
    val here = "#" + (channels.find { it.channelId == entry.channelId }?.name ?: "a deleted channel")
    return when (entry.what) {
        "ban" -> when (entry.detail) {
            "files" -> "$by banned $whom and deleted their files"
            "files_later" -> "$by banned $whom. Their files are deleted after a day, unless the ban is removed"
            else -> "$by banned $whom"
        }
        "unban" -> "$by removed the ban of $whom"
        "kick" -> "$by removed $whom"
        "timeout" -> "$by put $whom in timeout for ${lengthOf(entry.detail.toLongOrNull() ?: 0)}"
        "timeout_ended" -> "$by ended the timeout of $whom"
        "roles" -> "$by changed the roles of $whom to ${entry.detail.ifBlank { "none" }}"
        "role" -> "$by changed the role ${entry.detail}"
        "role_gone" -> "$by deleted the role ${entry.detail}"
        "channel_new" -> "$by created $channel"
        "channel" -> "$by changed $channel"
        "files_kept" -> "$by set how long files stay in $here: ${keepFilesLabel(entry.detail.toIntOrNull() ?: 0)}"
        "files_full" -> "Too many files came in on this day, most of them in $here" + (if (entry.whom.isEmpty()) "" else ", and there from $whom") +
            ". Whoever sent many had to wait until the next day."
        "text_full" -> "Messages take up most of their room in this Space. When it is full, new ones push out the oldest photos and files."
        "channel_gone" -> "$by deleted #${entry.detail}"
        "message_gone" -> "$by deleted a message of $whom in $channel"
        "report_closed" -> "$by closed a report about $whom in $channel"
        "space" -> "$by changed the Space"
        "invite" -> "$by made an invite for ${lengthOf((entry.detail.toLongOrNull() ?: 0) * 3_600)}"
        "invite_ended" -> "$by ended an invite"
        "invite_replaced" -> "$by replaced the invite link"
        else -> "$by changed something. Update Haydn to see what."
    }
}

internal fun lengthOf(seconds: Long): String {
    fun of(count: Long, unit: String) = if (count == 1L) "1 $unit" else "$count ${unit}s"
    return when {
        seconds >= 604_800 && seconds % 604_800 == 0L -> of(seconds / 604_800, "week")
        seconds >= 86_400 -> of(seconds / 86_400, "day")
        seconds >= 3_600 -> of(seconds / 3_600, "hour")
        else -> of((seconds / 60).coerceAtLeast(1), "minute")
    }
}

@Composable
internal fun ModerationLog(space: BetaSpace, state: SpaceDeskState) {
    ExpandableRow("Moderation log", Icons.Rounded.History) {
        val desk = state.desk
        val zone = rememberZone()
        var shown by remember { mutableIntStateOf(20) }
        if (desk == null) SheetHint(state.problem ?: "Loading…")
        else if (desk.log.isEmpty()) SheetHint("Nothing yet.")
        else SheetHint("Kept for 90 days. Only moderators can see it.")
        desk?.log.orEmpty().take(shown).forEach { entry ->
            Column {
                Text(desk!!.sentence(entry, space.manifest.channels))
                SheetHint(momentOf(entry.atMs, zone))
            }
        }
        if (desk != null && desk.log.size > shown) TextButton({ shown += 50 }, SheetControl) { Text("Show older") }
    }
}

private val inviteLengths = listOf("1 hour" to 1, "1 day" to 24, "1 week" to 24 * 7)

/** Invites besides the main one, which works until somebody replaces it. */
@Composable
internal fun EndingInvites(space: BetaSpace, state: SpaceDeskState, action: EditorAction, share: (String) -> Unit) =
    ExpandableRow("Invites that end", Icons.Rounded.Timer, state.desk?.invites?.size?.takeIf { it > 0 }?.let { "$it open" }) {
        EndingInviteList(space, state, action, share)
    }

@Composable
private fun EndingInviteList(space: BetaSpace, state: SpaceDeskState, action: EditorAction, share: (String) -> Unit) {
    val context = LocalContext.current
    val zone = rememberZone()
    var length by remember { mutableStateOf(inviteLengths[1]) }
    var forOne by remember { mutableStateOf(false) }
    val desk = state.desk
    if (desk == null) {
        SheetHint(state.problem ?: "Loading…")
        return
    }
    desk.invites.forEach { invite ->
        key(invite.code) {
            val link = remember(invite) { runCatching { SpaceInviteLink.build(space.id, invite.code, invite.hub, emptyList()) }.getOrNull() }
            val people = when (invite.left) { null -> ""; 1 -> " · for 1 person"; else -> " · for ${invite.left} people" }
            val ends = "Ends ${momentOf(invite.endsMs, zone)}"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(ends + people)
                    SheetHint("By ${desk.nameOf(invite.by)}")
                }
                if (link != null) {
                    IconButton({ context.copySensitive("Space invite link", link) }, Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.ContentCopy, "Copy invite. $ends")
                    }
                    IconButton({ share("Join ${space.name} on Haydn. $link\n$GET_HAYDN") }, Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.Share, "Share invite. $ends")
                    }
                }
                IconButton({
                    state.change("Ending the invite…", "Could not end the invite.", "Invite ended.") { endSpaceInvite(it, invite.code) }
                }, Modifier.size(48.dp), enabled = !action.busy) { Icon(Icons.Rounded.Close, "End invite. $ends") }
            }
        }
    }
    Choices(inviteLengths, length) { length = it }
    FilterChip(forOne, { forOne = !forOne }, { Text("Only for one person") }, Modifier.sizeIn(48.dp, 48.dp))
    OutlinedButton({
        state.change("Creating…", "Could not create the invite.", "Invite created.") { createSpaceInvite(it, length.second, if (forOne) 1 else null) }
    }, SheetControl, enabled = !action.busy) { Text("Create invite that ends") }
}

/** Asks before it tells the moderators, because they see who reported it. */
@Composable
internal fun ReportMessage(space: BetaSpace, channelId: String, messageId: String, controller: HaydnBetaController, feed: SpacesFeed, close: () -> Unit) {
    val context = LocalContext.current
    val reason = remember { TextFieldState() }
    val text = reason.text.toString()
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Report message?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The moderators of ${space.name} will see the message, your name and what you write here.")
                LimitedField(reason, "Reason (optional)", MAX_REASON, enabled = true)
            }
        },
        confirmButton = {
            TextButton({
                close()
                feed.change("Could not report the message.") {
                    controller.reportSpaceMessage(space.id, channelId, messageId, text).getOrThrow()
                    Toast.makeText(context, "Reported to the moderators.", Toast.LENGTH_SHORT).show()
                }
            }, Modifier.heightIn(min = 48.dp), enabled = text.trim().characters <= MAX_REASON) { Text("Report") }
        },
        dismissButton = { TextButton(close, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

private const val MAX_REASON = 300
