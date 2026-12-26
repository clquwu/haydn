package chat.haydn.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.haydn.shared.BetaSpace
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.SpaceChannelKind
import chat.haydn.shared.SpaceManifestInfo
import chat.haydn.shared.SpaceVoiceParticipant
import chat.haydn.shared.VoiceStageRole
import chat.haydn.ui.haydn.spaces.VoiceSession
import kotlinx.coroutines.launch

internal fun SpaceManifestInfo.canModerateStageTarget(
    me: String, access: SpaceAccess, id: String, isAdmin: Boolean = id in adminAccounts,
): Boolean =
    access.messages && id != me &&
        (id != founderAccountHex || me == founderAccountHex) &&
        (!isAdmin || access.admin)

@Composable
internal fun AudioStage(
    space: BetaSpace, me: String, controller: HaydnBetaController, access: SpaceAccess, action: EditorAction, roster: SpaceRoster,
) {
    // Somebody can also be an admin through a role. The hub refuses the rest.
    val known = roster.firstPage?.getOrNull()?.members.orEmpty()
    val admins = remember(known, space.manifest) {
        space.manifest.adminAccounts + known.filter { space.manifest.accessOf(it).admin }.map { it.accountIdHex }
    }
    val voice = controller.activeSpaceVoice.collectAsState().value
    for (channel in space.manifest.channels.filter { it.kind == SpaceChannelKind.AUDIO_STAGE }) {
        val cid = channel.channelId
        key(cid) {
            Text("#${channel.name}", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            if (voice?.spaceId == space.id && voice.channelId == cid) {
                SheetHint(voice.stageStatus())
                if (voice.myRole == VoiceStageRole.LISTENER) {
                    FilledTonalButton({
                        controller.raiseSpaceVoiceHand(!voice.handRaised)
                    }, SheetControl, enabled = voice.transportLive && !action.busy) {
                        Text(if (voice.handRaised) "Lower hand" else "Raise hand")
                    }
                }
            }
            val people = space.voiceParticipantsByChannel[cid].orEmpty()
            if (people.isEmpty()) SheetHint("No one is here yet.")
            val groups = people.groupBy { it.role }
            for (role in VoiceStageRole.entries) {
                val group = groups[role] ?: continue
                val label = if (role == VoiceStageRole.SPEAKER) "Speakers" else "Listeners"
                key(role) {
                    StageGroup(label, group) { person ->
                        if (space.manifest.canModerateStageTarget(me, access, person.accountIdHex, person.admin || person.accountIdHex in admins)) {
                            StageActions(space.id, cid, person, controller, action)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StageGroup(
    label: String, people: List<SpaceVoiceParticipant>, actions: @Composable (SpaceVoiceParticipant) -> Unit,
) {
    Text("$label · ${people.size}", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    // The sheet already scrolls. Limit how many controls a large audience composes at once.
    var limit by remember { mutableIntStateOf(20) }
    val ordered = remember(people) { people.sortedByDescending { it.handRaised } }
    ordered.take(limit).forEach { person ->
        key(person.accountIdHex) {
            Column {
                Text(person.stageName())
                actions(person)
            }
        }
    }
    if (people.size > limit) {
        TextButton({ limit += 20 }, SheetControl) { Text("Show more ${label.lowercase()}") }
    }
}

@Composable
private fun StageActions(
    spaceId: String, channelId: String, person: SpaceVoiceParticipant, controller: HaydnBetaController, action: EditorAction,
) {
    val invite = person.role == VoiceStageRole.LISTENER
    val roleLabel = if (invite) "Invite to speak" else "Move to audience"
    val target = Modifier.sizeIn(48.dp, 48.dp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({
            val role = if (invite) VoiceStageRole.SPEAKER else VoiceStageRole.LISTENER
            action.run("Updating stage role…", "Could not change the stage role.") {
                controller.setSpaceVoiceRole(spaceId, channelId, person.accountIdHex, role).getOrThrow()
                null
            }
        }, target.semantics { contentDescription = "$roleLabel, ${person.displayName}" }, enabled = !action.busy) {
            Text(roleLabel)
        }
        if (person.role == VoiceStageRole.SPEAKER) {
            val muteLabel = if (person.mutedByMod) "Unmute" else "Mute"
            OutlinedButton({
                action.run("Updating microphone…", "Could not change the speaker’s mute setting.") {
                    controller.modMuteSpaceVoice(spaceId, channelId, person.accountIdHex, !person.mutedByMod).getOrThrow()
                    null
                }
            }, target.semantics { contentDescription = "$muteLabel ${person.displayName}" }, enabled = !action.busy) {
                Text(muteLabel)
            }
        }
    }
}

@Composable
internal fun rememberVoiceJoin(
    controller: HaydnBetaController, space: BetaSpace?, freeMicrophone: suspend () -> Unit, showError: (String?) -> Unit,
): (VoiceSession) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingSpace by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingChannel by rememberSaveable { mutableStateOf<String?>(null) }
    var joining by remember { mutableStateOf(false) }

    fun join(sid: String?, cid: String?) {
        if (space == null || space.id != sid || joining) return
        val ch = space.manifest.channels.firstOrNull {
            it.channelId == cid && it.kind == SpaceChannelKind.AUDIO_STAGE
        } ?: return
        joining = true
        scope.launch {
            try {
                freeMicrophone()
                controller.joinSpaceVoice(space.id, ch.channelId, ch.name)
                    .onSuccess { controller.refreshSpaceVoice(space.id) }
                    .onFailure {
                        showError("Could not join voice. Check your connection and relay settings.")
                    }
            } finally {
                joining = false
            }
        }
    }

    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) join(pendingSpace, pendingChannel)
        else if (pendingSpace == space?.id) showError("Allow microphone access to join voice.")
        pendingSpace = null
        pendingChannel = null
    }
    return { target ->
        if (pendingChannel == null && !joining) {
            showError(null)
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                join(target.spaceId, target.channelId)
            } else {
                pendingSpace = target.spaceId
                pendingChannel = target.channelId
                request.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
}
