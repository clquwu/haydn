package chat.haydn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.NightMode
import chat.haydn.ui.haydn.HaydnFallbackDarkColorScheme
import chat.haydn.ui.haydn.spaces.*
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import java.io.File

internal object SpacesSample {
    val channels = listOf(
        SpaceChannel("general", ChannelKind.Public, 8),
        SpaceChannel("announcements", ChannelKind.Public, 2),
        SpaceChannel("design", ChannelKind.Members),
        SpaceChannel("core-vault", ChannelKind.Vault, privacyClaims = true),
        SpaceChannel("town-hall", ChannelKind.Stage,
            listeners = listOf(Listener("Amara"), Listener("Jonas", muted = true), Listener("Lea"))),
        SpaceChannel("lounge", ChannelKind.Stage),
    )
    val spaces = listOf(
        Space("Quilibrium", "Quilibrium", "14.2k members", "3 hubs · FI/AT/PL", channels),
        Space("Privacy Research", "Research", "320 members", "2 hubs", listOf(SpaceChannel("papers", ChannelKind.Public, 3))),
        Space("Haydn Team", "Team", "32 members", "2 hubs", listOf(SpaceChannel("android", ChannelKind.Members))),
        Space("Family", "Family", "18 members", "1 hub", listOf(SpaceChannel("weekend", ChannelKind.Members))),
    )
    val messages = listOf(
        SpaceMessage("Amara", "14:05", "Town hall starts at 15:00. What should we cover first?", "Owner"),
        SpaceMessage("Jonas", "14:08", "Could we walk through the new invite flow? I’ve got a fresh install ready.", "Admin"),
        SpaceMessage("Maya", "14:12", "Yes please! I can try joining from my phone."),
        SpaceMessage("Maya", "14:13", "I’ll share my notes in #design."),
        SpaceMessage("Lea", "14:18", "I pinned the agenda in #announcements. We’ve got ten minutes for questions at the end.", "Mod"),
        SpaceMessage("Amara", "14:25", "Perfect. I’m in town-hall now if anyone wants to check their mic.", "Owner"),
        SpaceMessage("Jonas", "14:31", "Coming over now!", "Admin"),
    )
}

class SpacesProposalsPaparazziTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6.copy(nightMode = NightMode.NIGHT),
        theme = "android:Theme.Material.NoActionBar",
        useDeviceResolution = true,
    )
    @get:Rule val name = TestName()

    @Test fun spaces_discord_channels_list() = record(0)
    @Test fun spaces_discord_channel_chat() = record(1)

    @Test fun olderMessagesAreLoadedWhenNoneAreShown() {
        val shown = mutableSetOf<String>()
        paparazzi.snapshot {
            val view = LocalView.current as RootForTest
            Box(Modifier.drawWithContent {
                drawContent()
                fun read(node: SemanticsNode) {
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.let { shown += it }
                    node.children.forEach(::read)
                }
                read(view.semanticsOwner.unmergedRootSemanticsNode)
            }) {
                HaydnSpacesScreen(
                    SpacesSample.spaces, "Quilibrium", "core-vault", emptyList(), voice = null,
                    actions = SpacesActions({}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, canManageChannels = true,
                        channel = ChannelActions({}, { _, _ -> }, loadOlder = { true }, replyingTo = null, cancelReply = {})),
                    hub = "", onHubChange = {}, initialPage = 1,
                    colorSchemeOverride = HaydnFallbackDarkColorScheme,
                )
            }
        }
        assertTrue("$shown", "Loading older messages" in shown)
    }

    private fun record(page: Int) {
        paparazzi.snapshot {
            HaydnSpacesScreen(
                SpacesSample.spaces, "Quilibrium", "general", SpacesSample.messages,
                voice = if (page == 1) VoiceSession("Quilibrium", "town-hall", "town-hall", localOnly = false) else null,
                actions = SpacesActions({}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, canManageChannels = true),
                hub = "", onHubChange = {}, initialPage = page,
                colorSchemeOverride = HaydnFallbackDarkColorScheme,
            )
        }
        if (!java.lang.Boolean.getBoolean("paparazzi.test.record")) return
        val fileName = "${javaClass.packageName}_${javaClass.simpleName}_${name.methodName}.png"
        val golden = File(System.getProperty("paparazzi.snapshot.dir"), "images/$fileName")
        val exportDir = File("../../screenshots/spaces-final")
        exportDir.mkdirs()
        golden.copyTo(File(exportDir, "${name.methodName}.png"), overwrite = true)
    }
}
