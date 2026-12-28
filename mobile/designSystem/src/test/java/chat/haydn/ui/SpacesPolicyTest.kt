package chat.haydn.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import chat.haydn.ui.haydn.HaydnFallbackDarkColorScheme
import chat.haydn.ui.haydn.HaydnWallpaperWarmPreviewScheme
import chat.haydn.ui.haydn.spaces.ChannelKind
import chat.haydn.ui.haydn.spaces.ChannelSection
import chat.haydn.ui.haydn.spaces.followsNewest
import chat.haydn.ui.haydn.spaces.notice
import org.junit.Assert.*
import org.junit.Test

class SpacesPolicyTest {
    private val spaces = SpacesSample.spaces

    @Test fun oneJoinedSpaceAtATimeWithoutAggregateTab() {
        assertEquals(listOf("Quilibrium", "Research", "Team", "Family"), spaces.map { it.shortName })
        assertFalse(spaces.any { it.shortName == "All" })
        assertEquals("papers", spaces[1].channel("general")?.id)
        assertNull(spaces.first().copy(channels = emptyList()).channel("general"))
        assertEquals("general", spaces.first().channel("town-hall")?.id)
    }

    @Test fun audioChannelsAreInTheListWithListenersAndNeverOpenTextChat() {
        val sections = spaces.first().channels.groupBy { it.section }
        assertEquals(ChannelSection.entries.toList(), sections.keys.toList())
        val voice = sections.getValue(ChannelSection.Voice)
        assertEquals(listOf("town-hall", "lounge"), voice.map { it.name })
        assertEquals(3, voice.first().listeners.size)
        assertTrue(voice.all { it.notice.badge == "Audio only" && !it.canChat })
    }

    @Test fun channelsAreShownByKindUntilThereIsACategory() {
        val space = spaces.first()
        assertEquals(ChannelSection.entries.map { it.title }, space.sections().map { it.first })
        assertEquals(space.channels.size, space.sections().sumOf { it.second.size })
        val sorted = space.copy(channels = space.channels.map { if (it.name == "lounge" || it.id == "general") it.copy(category = "Evenings") else it })
        val evenings = sorted.sections().single { it.first == "Evenings" }.second
        assertEquals(setOf("general", "lounge"), evenings.map { it.name }.toSet())
        assertEquals(space.channels.map { it.id }.toSet(), sorted.sections().flatMap { it.second }.map { it.id }.toSet())
        assertTrue(sorted.sections().none { it.second.isEmpty() })
    }

    @Test fun honestLabelsAndGatedVault() {
        assertEquals("Public", ChannelKind.Public.notice(false).badge)
        assertEquals("Members and the hosting server can read public channels.", ChannelKind.Public.notice(false).detail)
        assertEquals("Members only", ChannelKind.Members.notice(false).badge)
        assertEquals("Hosting server enforces access and can read messages.", ChannelKind.Members.notice(false).detail)
        val vault = spaces.first().channel("core-vault")!!
        assertEquals("Private vault · Encrypted", vault.notice.badge)
        assertEquals("Private vault. End-to-end encrypted for approved devices.", vault.notice.detail)
        val unavailable = vault.copy(privacyClaims = false)
        assertFalse(unavailable.canChat)
        assertFalse(unavailable.notice.toString().contains("encrypted", ignoreCase = true))
        val changed = unavailable.copy(readOnly = true)
        assertEquals("A member’s device changed. Sending is paused in this vault.", changed.notice.detail)
    }

    @Test fun onlyAReaderAtTheBottomFollowsNewMessages() {
        val messages = List(40) { SpacesSample.messages.first().copy(id = "$it") }
        assertTrue(followsNewest(messages, followed = "38", firstVisible = 1))
        assertFalse(followsNewest(messages, followed = "38", firstVisible = 30))
        // The newest one was deleted.
        assertTrue(followsNewest(messages, followed = "gone", firstVisible = 0))
        assertFalse(followsNewest(messages, followed = "gone", firstVisible = 30))
    }

    @Test fun spacesCopyAndControlsRespectPolicy() {
        val sources = java.io.File("src/main/java/chat/haydn/ui/haydn/spaces").listFiles()!!.toList() +
            java.io.File("../androidApp/src/main/java/chat/haydn/app").listFiles()!!.filter { it.name.startsWith("Spaces") }
        val copy = sources.joinToString { it.readText() } + spaces + SpacesSample.messages
        assertFalse(copy.contains('\u2014'))
        assertFalse(copy.contains("video", ignoreCase = true))
        assertFalse(copy.contains("\"All\""))
    }
    @Test fun channelTextIconsAndNavigationContrast() {
        fun check(foreground: Color, background: Color, minimum: Double = 4.5) {
            val a = foreground.luminance()
            val b = background.luminance()
            val ratio = (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
            assertTrue("$foreground on $background has contrast $ratio", ratio >= minimum)
        }
        for (c in listOf(HaydnFallbackDarkColorScheme, HaydnWallpaperWarmPreviewScheme)) {
            for (surface in listOf(c.surface, c.surfaceContainer, c.surfaceContainerHigh, c.surfaceContainerHighest)) {
                check(c.onSurface, surface)
                check(c.onSurfaceVariant, surface)
                check(c.primary, surface)
            }
            check(c.onSurfaceVariant, c.primaryContainer)
            check(c.onPrimaryContainer, c.primaryContainer)
            check(c.onPrimary, c.primary)
            check(c.primary, c.primaryContainer, 3.0)
            check(c.onSecondaryContainer, c.secondaryContainer)
            check(c.tertiary, c.surfaceContainerHigh)
            check(c.onTertiaryContainer, c.tertiaryContainer)
            check(c.onTertiary, c.tertiary)
            check(c.tertiary, c.tertiaryContainer, 3.0)
            check(c.outline, c.surface, 3.0)
        }
    }
}
