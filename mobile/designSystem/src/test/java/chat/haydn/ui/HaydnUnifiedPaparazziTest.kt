package chat.haydn.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.NightMode
import chat.haydn.ui.haydn.HaydnContactDevicesScreen
import chat.haydn.ui.haydn.HaydnFallbackDarkColorScheme
import chat.haydn.ui.haydn.HaydnInboxScreen
import chat.haydn.ui.haydn.HaydnRecoveryScreen
import chat.haydn.ui.haydn.HaydnTheme
import chat.haydn.ui.haydn.HaydnThreadScreen
import chat.haydn.ui.haydn.MessageSearchHit
import chat.haydn.ui.haydn.MessageSearchPage
import chat.haydn.ui.haydn.MessageSearchState
import chat.haydn.ui.haydn.SearchPill
import chat.haydn.ui.haydn.SearchResults
import chat.haydn.ui.haydn.StartChatShortcut
import chat.haydn.ui.haydn.HaydnWallpaperWarmPreviewScheme
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.variants.codex.LocalSimulatedDeviceFrame
import org.junit.Rule
import org.junit.Test

/**
 * Locked Haydn Material 3 Expressive UI renders:
 * - Live empty inbox without simulated system bars and a large-text thread with the notice hidden
 * - 4 Pixel-6 screens in the neutral dynamic-fallback dark scheme (no hardcoded green)
 * - 2 Pixel-6 renders demonstrating automatic Material You wallpaper adaptation (warm wallpaper seed)
 */
class HaydnUnifiedPaparazziTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6.copy(nightMode = NightMode.NIGHT),
        theme = "android:Theme.Material.NoActionBar",
    )

    private val fixture = FixtureState.sample(privacyClaims = true)

    @Test
    fun haydn_11_inbox_large_text() = paparazzi.snapshot {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            HaydnInboxScreen(fixture, colorSchemeOverride = HaydnFallbackDarkColorScheme)
        }
    }

    @Test
    fun haydn_12_local_search_results() = paparazzi.snapshot {
        HaydnTheme(darkTheme = true, colorSchemeOverride = HaydnFallbackDarkColorScheme) {
            Surface(Modifier.fillMaxSize()) {
                Column {
                    val field = remember { TextFieldState("jonas") }
                    SearchPill(field, active = true, initials = fixture.meInitials, onOpen = {}, onDismiss = {}, onProfile = {})
                    SearchResults(
                        field = field,
                        conversations = fixture.conversations,
                        normalizeStartChatInput = { "@$it" },
                        onStartChat = {},
                        onOpenConversation = {},
                        history = remember {
                            MessageSearchState().apply {
                                result = MessageSearchPage(
                                    listOf(
                                        MessageSearchHit("club", "Book club", "1", "Jonas has the second volume.", "09:12"),
                                        MessageSearchHit("amara", "Amara Diallo", "2", "Did Jonas book a table?", "Mon"),
                                    ),
                                    nextResumeCursors = mapOf("club" to 32L),
                                )
                                loading = false
                            }
                        },
                        onOpenMessageHit = { _, _ -> },
                    )
                }
            }
        }
    }

    @Test
    fun haydn_09_search_shortcuts_large_text() = paparazzi.snapshot {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            HaydnTheme(darkTheme = true, colorSchemeOverride = HaydnFallbackDarkColorScheme) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(16.dp)) {
                        StartChatShortcut("@alice", {}, Modifier)
                        StartChatShortcut("haydn://invite/example", {}, Modifier)
                    }
                }
            }
        }
    }

    @Test
    fun haydn_10_recovery_large_text() = paparazzi.snapshot {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            HaydnRecoveryScreen(fixture, colorSchemeOverride = HaydnFallbackDarkColorScheme)
        }
    }

    @Test
    fun haydn_07_empty_inbox_live_frame() = paparazzi.snapshot {
        CompositionLocalProvider(LocalSimulatedDeviceFrame provides false) {
            HaydnInboxScreen(
                fixture.copy(conversations = emptyList(), contactRequestsCount = 0, syncStatus = "Connected"),
                colorSchemeOverride = HaydnFallbackDarkColorScheme,
                onNewChat = {},
            )
        }
    }

    @Test
    fun haydn_08_thread_large_text_without_banner() = paparazzi.snapshot {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            HaydnThreadScreen(
                fixture, colorSchemeOverride = HaydnFallbackDarkColorScheme, showPrivacyBanner = false,
                onOpenGifPicker = {},
                onStartVoiceCall = {}, onStartVideoCall = {}, onOpenChatInfo = {},
            )
        }
    }

    @Test
    fun haydn_01_inbox() = paparazzi.snapshot {
        val chats = fixture.conversations.map {
            if (it.id == "flat-3b") it.copy(previewSender = "You", tailState = DeliveryState.Read("18:12")) else it
        }
        HaydnInboxScreen(
            fixture.copy(conversations = chats), Modifier.fillMaxSize(), colorSchemeOverride = HaydnFallbackDarkColorScheme,
            onSearchMessages = { _, _ -> MessageSearchPage() }, onOpenMessageHit = { _, _ -> },
        )
    }

    @Test
    fun haydn_02_thread() = paparazzi.snapshot {
        HaydnThreadScreen(
            fixture, Modifier.fillMaxSize(), colorSchemeOverride = HaydnFallbackDarkColorScheme,
            onOpenGifPicker = {},
            onStartVoiceCall = {}, onStartVideoCall = {}, onOpenChatInfo = {},
        )
    }

    @Test
    fun haydn_15_thread_reactions_large_text() = paparazzi.snapshot {
        val messages = fixture.threadMessages
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            HaydnThreadScreen(
                fixture.copy(threadMessages = listOf(
                    messages[1].copy(reactions = listOf("👍" to 2, "😂" to 1)),
                    messages.last().copy(reactions = listOf("❤️" to 2)),
                )),
                colorSchemeOverride = HaydnFallbackDarkColorScheme,
                onOpenGifPicker = {},
                onMessageClick = {}, onReplyToMessage = {},
            )
        }
    }

    @Test
    fun haydn_16_thread_reply_quotes() = paparazzi.snapshot {
        val messages = fixture.threadMessages
        HaydnThreadScreen(
            fixture.copy(threadMessages = listOf(
                messages[1].copy(isFirstInRun = true),
                messages[2].copy(replyPreview = messages[1].text, isLastInRun = true),
                messages[4].copy(file = null, voiceDurationSecs = 8, replyPreview = messages[2].text),
                messages.last().copy(text = "OK"),
            )),
            colorSchemeOverride = HaydnFallbackDarkColorScheme,
            onOpenGifPicker = {},
            onMessageClick = {}, onReplyToMessage = {}, onToggleVoicePlayback = {},
        )
    }

    @Test
    fun haydn_17_thread_read_receipt() = paparazzi.snapshot {
        val messages = fixture.threadMessages
        HaydnThreadScreen(
            fixture.copy(threadMessages = messages.dropLast(1) + messages.last().copy(delivery = DeliveryState.Read("09:49"))),
            colorSchemeOverride = HaydnFallbackDarkColorScheme,
            onOpenGifPicker = {},
        )
    }

    @Test
    fun haydn_03_recovery() = paparazzi.snapshot {
        HaydnRecoveryScreen(fixture, Modifier.fillMaxSize(), colorSchemeOverride = HaydnFallbackDarkColorScheme)
    }

    @Test
    fun haydn_04_contact_devices() = paparazzi.snapshot {
        HaydnContactDevicesScreen(fixture, Modifier.fillMaxSize(), colorSchemeOverride = HaydnFallbackDarkColorScheme)
    }

    @Test
    fun haydn_13_changed_device_large_text() = paparazzi.snapshot {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            HaydnContactDevicesScreen(
                fixture.copy(activeConversationTrust = TrustState.KeyChanged("Jonas’s device changed.")),
                colorSchemeOverride = HaydnFallbackDarkColorScheme,
            )
        }
    }

    @Test
    fun haydn_14_paused_thread() = paparazzi.snapshot {
        val messages = fixture.threadMessages
        HaydnThreadScreen(
            fixture.copy(
                activeConversationTrust = TrustState.KeyChanged("Jonas’s device changed."),
                threadMessages = messages.dropLast(1) + messages.last().copy(delivery = DeliveryState.Failed),
            ),
            colorSchemeOverride = HaydnFallbackDarkColorScheme,
            onStartVoiceCall = {}, onStartVideoCall = {}, onOpenChatInfo = {},
        )
    }

    @Test
    fun haydn_05_inbox_warm_wallpaper() = paparazzi.snapshot {
        HaydnInboxScreen(fixture, Modifier.fillMaxSize(), colorSchemeOverride = HaydnWallpaperWarmPreviewScheme)
    }

    @Test
    fun haydn_06_thread_warm_wallpaper() = paparazzi.snapshot {
        HaydnThreadScreen(
            fixture, Modifier.fillMaxSize(), colorSchemeOverride = HaydnWallpaperWarmPreviewScheme,
            onOpenGifPicker = {},
        )
    }
}
