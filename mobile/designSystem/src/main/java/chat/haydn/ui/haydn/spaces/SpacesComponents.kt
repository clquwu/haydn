package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.Stroke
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
        space.shortName == "Research" -> c.tertiaryContainer to c.onTertiaryContainer
        space.shortName == "Team" -> c.primaryContainer to c.onPrimaryContainer
        else -> c.secondaryContainer to c.onSecondaryContainer
    }
    Box(modifier.background(fill, if (active) RoundedCornerShape(32) else CircleShape),
        contentAlignment = Alignment.Center) {
        if (space.shortName == "Quilibrium") {
            Canvas(Modifier.fillMaxSize(.74f)) {
                val d = size.minDimension
                repeat(3) { i ->
                    rotate(i * 60f) {
                        drawOval(ink, center - Offset(d * .47f, d * .24f),
                            Size(d * .94f, d * .48f), style = Stroke(d * .065f))
                    }
                }
            }
        } else if (space.shortName !in listOf("Research", "Team", "Family")) {
            Text(firstLetter(space.shortName), style = MaterialTheme.typography.titleLarge,
                color = ink, modifier = Modifier.clearAndSetSemantics {})
        } else {
            val icon = when (space.shortName) {
                "Research" -> Icons.Rounded.Science
                "Team" -> Icons.Rounded.Layers
                else -> Icons.Rounded.Favorite
            }
            Icon(icon, null, Modifier.fillMaxSize(.56f), tint = ink)
        }
    }
}


@Composable
internal fun Unread(count: Int) {
    if (count <= 0) return
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.defaultMinSize(24.dp, 22.dp).background(c.primary, CircleShape)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clearAndSetSemantics { contentDescription = "$count unread" },
        contentAlignment = Alignment.Center,
    ) {
        Text(if (count > 99) "99+" else count.toString(), color = c.onPrimary,
            style = MaterialTheme.typography.labelMedium, fontFamily = Mono)
    }
}

@Composable
internal fun MemberAvatar(name: String, small: Boolean = false) {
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
