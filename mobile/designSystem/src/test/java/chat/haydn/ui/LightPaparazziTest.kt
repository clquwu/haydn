package chat.haydn.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import chat.haydn.ui.haydn.HaydnContactDevicesScreen
import chat.haydn.ui.haydn.HaydnFallbackLightColorScheme
import chat.haydn.ui.haydn.HaydnInboxScreen
import chat.haydn.ui.haydn.HaydnRecoveryScreen
import chat.haydn.ui.haydn.HaydnThreadScreen
import chat.haydn.ui.haydn.spaces.HaydnSpacesScreen
import chat.haydn.ui.haydn.spaces.SpacesActions
import chat.haydn.ui.haydn.spaces.VoiceSession
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.TrustState
import org.junit.Rule
import org.junit.Test

/** The same screens on a phone that is set to light. */
class LightPaparazziTest {
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, theme = "android:Theme.Material.Light.NoActionBar")

    private val fixture = FixtureState.sample(privacyClaims = true)
    private val light = HaydnFallbackLightColorScheme

    @Test
    fun inbox() = paparazzi.snapshot { HaydnInboxScreen(fixture, Modifier.fillMaxSize(), colorSchemeOverride = light) }

    @Test
    fun thread() = paparazzi.snapshot {
        val messages = fixture.threadMessages
        HaydnThreadScreen(
            fixture.copy(threadMessages = listOf(
                messages[1].copy(isFirstInRun = true, reactions = listOf("👍" to 2)),
                messages[2].copy(replyPreview = messages[1].text, isLastInRun = true),
                messages[4].copy(file = null, voiceDurationSecs = 8, replyPreview = messages[2].text),
                messages.last().copy(delivery = DeliveryState.Read("09:49")),
            )),
            Modifier.fillMaxSize(), colorSchemeOverride = light, onOpenGifPicker = {}, onMessageClick = {}, onReplyToMessage = {},
            onToggleVoicePlayback = {}, onStartVoiceCall = {}, onStartVideoCall = {}, onOpenChatInfo = {},
        )
    }

    @Test
    fun recovery() = paparazzi.snapshot { HaydnRecoveryScreen(fixture, Modifier.fillMaxSize(), colorSchemeOverride = light) }

    @Test
    fun changedDevice() = paparazzi.snapshot {
        HaydnContactDevicesScreen(
            fixture.copy(activeConversationTrust = TrustState.KeyChanged("Jonas’s device changed.")),
            Modifier.fillMaxSize(), colorSchemeOverride = light,
        )
    }

    @Test
    fun spaces() = spaces(0)

    @Test
    fun channel() = spaces(1)

    private fun spaces(page: Int) = paparazzi.snapshot {
        HaydnSpacesScreen(
            SpacesSample.spaces, "Quilibrium", "general", SpacesSample.messages,
            voice = VoiceSession("Quilibrium", "town-hall", "town-hall", localOnly = false),
            actions = SpacesActions({}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, canManageChannels = true),
            hub = "", onHubChange = {}, initialPage = page, colorSchemeOverride = light,
        )
    }
}
