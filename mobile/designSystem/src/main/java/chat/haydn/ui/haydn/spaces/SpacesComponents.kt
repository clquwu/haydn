package chat.haydn.ui.haydn.spaces

import chat.haydn.ui.haydn.LocalPictures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.firstLetter
import chat.haydn.ui.variants.codex.Mono

internal val largeText: Boolean
    @Composable get() = LocalDensity.current.fontScale > 1.3f

@Composable
internal fun SpaceAvatar(space: Space, active: Boolean, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    val (fill, ink) = when {
        active -> c.primary to c.onPrimary
        else -> c.secondaryContainer to c.onSecondaryContainer
    }
    Box(modifier.background(fill, if (active) RoundedCornerShape(32) else CircleShape),
        contentAlignment = Alignment.Center) {
        val shape = if (active) RoundedCornerShape(32) else CircleShape
        if (space.icon != null) Image(space.icon, null, Modifier.matchParentSize().clip(shape), contentScale = ContentScale.Crop)
        else Text(firstLetter(space.shortName), style = MaterialTheme.typography.titleLarge,
            color = ink, modifier = Modifier.clearAndSetSemantics {})
    }
}


@Composable
internal fun Unread(count: Int, mentions: Int = 0) {
    if (count <= 0) return
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.defaultMinSize(24.dp, 22.dp).background(c.primary, CircleShape)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clearAndSetSemantics { contentDescription = "$count unread" + if (mentions > 0) ", $mentions for you" else "" },
        contentAlignment = Alignment.Center,
    ) {
        Text(if (mentions > 0) "@" + (if (mentions > 99) "99+" else mentions) else if (count > 99) "99+" else count.toString(), color = c.onPrimary,
            style = MaterialTheme.typography.labelMedium, fontFamily = Mono)
    }
}

@Composable
internal fun MemberAvatar(name: String, small: Boolean = false, account: String? = null) {
    val picture = account?.let { LocalPictures.current(it) }
    if (picture != null) {
        Image(picture, null, Modifier.size(if (small) 26.dp else 40.dp).clip(CircleShape), contentScale = ContentScale.Crop)
        return
    }
    val c = MaterialTheme.colorScheme
    val (bg, fg) = when (name.hashCode().mod(3)) {
        0 -> c.tertiaryContainer to c.onTertiaryContainer
        1 -> c.secondaryContainer to c.onSecondaryContainer
        else -> c.primaryContainer to c.onPrimaryContainer
    }
    Box(Modifier.size(if (small) 26.dp else 40.dp).background(bg, CircleShape).clearAndSetSemantics {},
        contentAlignment = Alignment.Center) {
        Text(firstLetter(name), style = if (small || largeText) MaterialTheme.typography.labelSmall
            else MaterialTheme.typography.titleMedium, color = fg)
    }
}

@Composable
internal fun VoiceBar(voice: VoiceSession, actions: SpacesActions) {
    val c = MaterialTheme.colorScheme
    val bar = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        .background(c.primaryContainer, RoundedCornerShape(22.dp))
        .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
    if (largeText) {
        Column(bar) {
            VoiceStatus(voice, Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                VoiceControls(voice, actions)
            }
        }
    } else {
        Row(bar, verticalAlignment = Alignment.CenterVertically) {
            // Leave room for the stage name and counts when the speaker toggle is present.
            if (voice.speakerOn == null) {
                Icon(Icons.Rounded.GraphicEq, null, tint = c.onPrimaryContainer)
                Spacer(Modifier.width(10.dp))
            }
            VoiceStatus(voice, Modifier.weight(1f))
            VoiceControls(voice, actions)
        }
    }
}

@Composable
private fun VoiceStatus(voice: VoiceSession, modifier: Modifier) {
    val ink = MaterialTheme.colorScheme.onPrimaryContainer
    Column(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(if (voice.silent) "No sound for you" else if (voice.localOnly) "Connecting voice" else "Voice connected",
            style = MaterialTheme.typography.titleSmall, color = ink)
        Text(voice.name + (voice.statusLabel?.let { " · $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall, color = ink,
            maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
private fun VoiceControls(voice: VoiceSession, actions: SpacesActions) {
    val c = MaterialTheme.colorScheme
    IconButton(actions.mute) {
        Icon(if (voice.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
            if (voice.muted) "Unmute" else "Mute", tint = c.onPrimaryContainer)
    }
    voice.speakerOn?.let { enabled ->
        IconButton(actions.speaker, Modifier.size(48.dp)) {
            Icon(if (enabled) Icons.Rounded.SpeakerPhone else Icons.Rounded.PhoneInTalk,
                if (enabled) "Turn off speaker" else "Turn on speaker", tint = c.onPrimaryContainer)
        }
    }
    IconButton(actions.leaveVoice) {
        Icon(Icons.Rounded.CallEnd, "Leave voice channel", Modifier.size(40.dp)
            .background(c.errorContainer, CircleShape).padding(9.dp), tint = c.onErrorContainer)
    }
}
