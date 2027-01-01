package chat.haydn.app

import android.app.Application
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import chat.haydn.shared.AndroidVoiceRecorder
import chat.haydn.shared.AppUpdateState
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaDeliveryStatus
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.CompanionLinkRequest
import chat.haydn.shared.DeviceLinkSession
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.LinkedDeviceInfo
import chat.haydn.shared.HandlePolicy
import chat.haydn.shared.VoiceDraftState
import chat.haydn.ui.model.DeliveryState
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAndNetworkTest {
    @Test
    fun aChatOnlyComesBackWhenItIsStillTheOpenOne() {
        val thread = BetaScreen.Thread.saved("ada")!!
        assertEquals(BetaScreen.Thread, savedScreen(thread, "ada"))
        assertNull("the user would write to Bob", savedScreen(thread, "bob"))
        assertNull(savedScreen(BetaScreen.Thread.saved(null)!!, null))
        assertEquals(BetaScreen.Spaces, savedScreen(BetaScreen.Spaces.saved("ada")!!, "bob"))
        assertNull(BetaScreen.Recovery.saved("ada"))
    }

    @Test
    fun countAndProfileReflectTheSameDevices() {
        val phone = LinkedDeviceInfo("a", "This phone", isCurrentDevice = true)
        val browser = LinkedDeviceInfo("b", "Laptop")
        assertEquals("1 of 15", HaydnAppState().deviceCountLabel)
        assertFalse(HaydnAppState().showsLinkedDevices(canLink = false))
        assertTrue(HaydnAppState().showsLinkedDevices(canLink = true))
        // Whoever has another device can still remove it.
        assertTrue(HaydnAppState(linkedDevices = listOf(LinkedDeviceInfo("ab", "Old phone"))).showsLinkedDevices(canLink = false))
        val state = HaydnAppState(linkedDevices = listOf(phone, browser))
        assertEquals("2 of 15", state.deviceCountLabel)
        val devices = HaydnFixtureMapper.toFixture(state).devices
        assertTrue(devices.first().isCurrent)
        assertFalse(devices.last().isCurrent)
        assertEquals("Laptop", devices.last().name)
    }

    @Test
    fun mapperShowsClockWrongEvenWhileConnected() {
        val state = HaydnAppState(relayConnected = true)
        assertEquals(HaydnErrorCopy.CLOCK_WRONG, HaydnFixtureMapper.toFixture(state, clockWrong = true).syncStatus)
        assertNull(HaydnFixtureMapper.toFixture(state, clockWrong = false).syncStatus)
    }

    @Test
    fun mapperShowsSilentProxyWhenOfflineWithProxy() {
        val withProxy = HaydnAppState(relayConnected = false, socks5ProxyAddress = "127.0.0.1:9050")
        assertEquals(HaydnErrorCopy.PROXY_SILENT, HaydnFixtureMapper.toFixture(withProxy, online = true).syncStatus)
        assertEquals("Offline", HaydnFixtureMapper.toFixture(withProxy, online = false).syncStatus)
        assertEquals("Offline", HaydnFixtureMapper.toFixture(HaydnAppState(relayConnected = false), online = true).syncStatus)
    }

    @Test
    fun approvalRequiresSameUnexpiredRequestAndSession() {
        val request = CompanionLinkRequest(deviceLabel = "Laptop", deviceIdHex = "other", authorizedDeviceJson = "{}")
        val session = DeviceLinkSession("id", "key", "link", "origin", 100, request)
        assertTrue(session.canApprove(session, 99))
        assertFalse(session.canApprove(session, 100))
        assertFalse(session.canApprove(null, 99))
        assertFalse(session.canApprove(session.copy(sessionIdHex = "new"), 99))
        assertFalse(session.canApprove(session.copy(pendingRequest = request.copy(deviceIdHex = "changed")), 99))
        assertFalse(session.copy(pendingRequest = null).canApprove(session, 99))
    }

    @Test
    fun recoveryRequiresExactly24Words() {
        val input = List(24) { "Word$it" }
        assertNull(recoveryInput(input.drop(1).joinToString(" ")))
        assertNull(recoveryInput((input + "extra").joinToString(" ")))
        assertEquals(input.map { it.lowercase() }, recoveryInput(input.joinToString("  \n ")))
    }

    @Test
    fun networkEditorTrimsAndAllowsExplicitClearing() {
        val input = NetworkPrivacyInput(" 127.0.0.1:9050 ")
        assertFalse(input.invalidProxy)
        assertEquals("127.0.0.1:9050", input.socks)
        val cleared = NetworkPrivacyInput(" ")
        assertFalse(cleared.invalidProxy)
        assertTrue(cleared.socks.isEmpty())
    }

    @Test
    fun aBadProxyAddressIsNoticed() {
        for (proxy in listOf("localhost", "localhost:0", "host:65536", "user@host:80", "host/path:80")) {
            assertTrue(proxy, NetworkPrivacyInput(proxy).invalidProxy)
        }
        for (proxy in listOf("socks5://127.0.0.1:9050", "socks5h://127.0.0.1:9050", "[::1]:9050")) {
            assertFalse(proxy, NetworkPrivacyInput(proxy).invalidProxy)
        }
    }

    @Test
    fun onlyAnAddressThatWorksIsShown() {
        assertEquals("bob@haydn.example:8443", HandlePolicy.addressOn("bob", "https://haydn.example:8443").toString())
        assertEquals(null, HandlePolicy.addressOn("bob", "https://[2001:db8::1]"))
    }

    @Test
    fun attachmentsAreReadUpToTheLimit() = runBlocking {
        for (size in listOf(0, 1, 8_192, 8_193, 50_000)) {
            val bytes = ByteArray(size) { it.toByte() }
            assertTrue(bytes.contentEquals(ByteArrayInputStream(bytes).readAtMost(50_000)))
        }
        assertEquals(null, ByteArrayInputStream(ByteArray(50_001)).readAtMost(50_000))
        // Many providers don't say how much there is.
        val unknown = object : FilterInputStream(ByteArrayInputStream(ByteArray(30_000))) { override fun available() = 0 }
        assertEquals(30_000, unknown.readAtMost(50_000)!!.size)
    }

    @Test
    fun aFileThatSaysItsSizeIsNotCopiedAgain() = runBlocking {
        var target: ByteArray? = null
        val file = object : ByteArrayInputStream(ByteArray(20_000) { 1 }) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { target = b }
        }
        val read = file.readAtMost(50_000)
        assertTrue(read === target)
        assertTrue(read!!.all { it == 1.toByte() })
    }

    @Test
    fun upToDateIsOnlySaidWhileItIsKnown() {
        val day = 86_400_000L
        val checked = AppUpdateState(checkedAtMs = 100 * day)
        assertEquals("Version 1.0 · Up to date", checked.status("1.0", 101 * day))
        assertTrue(checked.status("1.0", 103 * day).startsWith("Version 1.0 · Last checked on "))
        assertTrue("the clock was set back", checked.status("1.0", 99 * day).startsWith("Version 1.0 · Last checked on "))
        assertEquals("Version 1.0", AppUpdateState().status("1.0", day))
    }

    @Test
    fun aReplyEndsWithWhateverIsSentFirst() {
        val drafts = Drafts()
        drafts.startReply("me", "ada", "one")
        drafts.endReply("one")
        assertNull(drafts.replyIn("me", "ada"))
        // Chosen while the file was still on its way.
        drafts.startReply("me", "ada", "two")
        drafts.endReply(null)
        drafts.endReply("one")
        assertEquals("two", drafts.replyIn("me", "ada"))
    }

    @Test
    fun aReplyStaysInItsChat() {
        val drafts = Drafts()
        drafts.startReply("me", "ada", "one")
        // A request was accepted, which opens its chat right away.
        assertNull(drafts.replyIn("me", "bob"))
        assertNull(drafts.replyIn("me", null))
        assertNull(drafts.replyIn("another account", "ada"))
        assertEquals("one", drafts.replyIn("me", "ada"))
        drafts.clear()
        assertNull("the app locked", drafts.replyIn("me", "ada"))
    }

    private fun File.recording(): File? = walk().singleOrNull { it.isFile }

    /** What would be sent. */
    private suspend fun AndroidVoiceRecorder.said(meanwhile: () -> Unit = {}): String? = coroutineScope {
        val bytes = async { readFinalizedBytesAsync(state.value.recordingId)?.first }
        while (!bytes.isCompleted) { yield(); meanwhile() }
        bytes.await()?.decodeToString()
    }

    @Test
    fun aCallWaitsUntilTheVoiceNoteIsSafeAndTheMicrophoneFree() = runBlocking {
        val folder = Files.createTempDirectory("voice").toFile()
        val app = object : Application() {
            override fun getApplicationContext() = this
            override fun getNoBackupFilesDir() = folder
        }
        val waiting = ArrayDeque<Runnable>()
        val notes = VoiceNotes(app) { waiting += it }
        val recorder = notes.inChat("me", "ada").recorder
        recorder.startRecording()
        waiting.removeFirst().run()
        folder.recording()!!.writeText("what was said")
        var atCall: VoiceDraftState.Phase? = null
        val call = launch {
            notes.letGo()
            atCall = recorder.state.value.phase
        }
        yield()
        assertNull("still recording", atCall)
        while (call.isActive) {
            waiting.removeFirstOrNull()?.run()
            yield()
        }
        assertEquals(VoiceDraftState.Phase.REVIEW, atCall)
        assertNull("it is only in memory now", folder.recording())
        assertEquals("what was said", recorder.said { waiting.removeFirstOrNull()?.run() })
        folder.deleteRecursively()
        Unit
    }

    @Test
    fun draftsStayWithTheirChatUntilItIsGoneOrTheAppLocks() {
        val drafts = Drafts()
        val chat = BetaConversation("one", "one", "Ada", "ada")
        val state = HaydnAppState(meAccountIdHex = "me", conversations = listOf(chat, chat.copy(id = "two")))
        drafts.inChat("me", "one").setTextAndPlaceCursorAtEnd("for Ada")
        drafts.inSpace("me", "one", "one").setTextAndPlaceCursorAtEnd("for a channel")
        assertEquals("", drafts.inChat("me", "two").text.toString())
        assertEquals("for a channel", drafts.inSpace("me", "one", "one").text.toString())
        drafts.keepOnly(state)
        assertEquals("for Ada", drafts.inChat("me", "one").text.toString())
        assertEquals("the Space is gone", "", drafts.inSpace("me", "one", "one").text.toString())
        drafts.keepOnly(state.copy(conversations = emptyList()))
        assertEquals("", drafts.inChat("me", "one").text.toString())
        drafts.inChat("me", "two").setTextAndPlaceCursorAtEnd("secret")
        drafts.clear()
        assertEquals("", drafts.inChat("me", "two").text.toString())
    }

    @Test
    fun aMessageOnItsWayStaysOneMessageWhateverTheScreenDoes() = runBlocking {
        val drafts = Drafts()
        val saved = CompletableDeferred<Unit>()
        var sent = 0
        // Each time as a new screen would do it, with the draft that is there then.
        fun tapSend(chat: String) {
            val draft = drafts.inChat("me", chat)
            drafts.send(draft, scope = this) {
                sent++
                saved.await()
                draft.clearText()
            }
        }
        drafts.inChat("me", "one").setTextAndPlaceCursorAtEnd("Hello")
        tapSend("one")
        yield()
        tapSend("one")
        assertTrue(drafts.isSending(drafts.inChat("me", "one")))
        assertFalse("another chat doesn't wait for it", drafts.isSending(drafts.inChat("me", "two")))
        drafts.clear()
        assertEquals("the app locked, but it may still fail", "Hello", drafts.inChat("me", "one").text.toString())
        saved.complete(Unit)
        while (drafts.isSending(drafts.inChat("me", "one"))) yield()
        assertEquals(1, sent)
        assertEquals("", drafts.inChat("me", "one").text.toString())
    }

    @Test
    fun aVoiceNoteStaysWithItsChatUntilItIsSentOrDeleted() = runBlocking {
        val folder = Files.createTempDirectory("voice").toFile()
        val app = object : Application() {
            override fun getApplicationContext() = this
            override fun getNoBackupFilesDir() = folder
        }
        val waiting = ArrayDeque<Runnable>()
        val late = VoiceNotes(app) { waiting += it }
        late.inChat("me", "ada").recorder.startRecording()
        late.pause()
        assertFalse("the screen doesn't wait for the microphone", late.inChat("me", "ada").exists)
        while (waiting.isNotEmpty()) waiting.removeFirst().run()
        assertNotEquals("left while it started", VoiceDraftState.Phase.RECORDING, late.inChat("me", "ada").recorder.state.value.phase)

        val notes = VoiceNotes(app) { it.run() }
        val ada = notes.inChat("me", "ada")
        val bob = notes.inChat("me", "bob")
        fun VoiceNote.record() = recorder.startRecording().also { folder.recording()!!.writeText("said to ${if (this === ada) "Ada" else "Bob"}") }
        ada.record()
        val recording = ada.recorder.state.value
        ada.recorder.startRecording()
        assertEquals("another tap on the microphone", recording, ada.recorder.state.value)
        notes.pause()
        assertEquals("another chat is open now", VoiceDraftState.Phase.REVIEW, ada.recorder.state.value.phase)
        ada.recorder.startRecording()
        assertEquals("said to Ada", ada.recorder.said())
        assertFalse(bob.exists)
        bob.record()
        bob.recorder.stopForReview()
        assertEquals("said to Bob", bob.recorder.said())
        assertEquals("sending it can fail, so it is still there", "said to Bob", bob.recorder.said())
        assertEquals("said to Ada", ada.recorder.said())
        bob.discard()
        assertFalse(bob.exists)
        assertNull(bob.recorder.readFinalizedBytesAsync(1))
        assertNull("nothing of a stopped one is a file", folder.recording())

        val answer = CompletableDeferred<Unit>()
        ada.send(this) { answer.await() }
        yield()
        ada.discard()
        notes.keepOnly(HaydnAppState(meAccountIdHex = "me"))
        assertTrue("it may still fail", ada.exists)
        answer.complete(Unit)
        while (ada.sending) yield()
        val chat = BetaConversation("ada", "ada", "Ada", "ada")
        notes.keepOnly(HaydnAppState(meAccountIdHex = "me", conversations = listOf(chat)))
        assertEquals("said to Ada", ada.recorder.said())
        assertSame(ada, notes.inChat("me", "ada"))
        notes.keepOnly(HaydnAppState(meAccountIdHex = "me"))
        assertEquals("the chat is gone", 0, folder.walk().count { it.isFile })
        ada.start()
        assertFalse("its screen is still open", ada.exists)
        val back = notes.inChat("me", "ada")
        back.start()
        assertTrue(back.exists)
        notes.pause()
        assertNotEquals("the app locks", VoiceDraftState.Phase.RECORDING, back.recorder.state.value.phase)
        folder.deleteRecursively()
        Unit
    }

    @Test
    fun aChangeThatCantBeSavedIsSaidAndDoesNotCrash() = runBlocking {
        val said = mutableListOf<String>()
        assertTrue(saveOrSay(said::add) {})
        assertTrue(said.isEmpty())
        assertFalse(saveOrSay(said::add) { throw java.io.IOException("No space left") })
        assertEquals(1, said.size)
        assertTrue(runCatching { saveOrSay(said::add) { throw kotlinx.coroutines.CancellationException() } }.isFailure)
        assertEquals(1, said.size)
    }

    @Test
    fun whatWasReadShowsThatAndWhatCameAfterDoesNot() {
        val mine = BetaMessage("a", fromMe = true, senderName = null, text = "Hi", createdAtMs = 10, timeLabel = "", delivery = BetaDeliveryStatus.SENT_TO_RELAY)
        val chat = BetaConversation("c", "c", "Ada", "ada", messages = listOf(mine, mine.copy(eventIdHex = "b", createdAtMs = 20)), readByPeerUpToMs = 10, readByPeerAtMs = 15)
        fun shown(chat: BetaConversation) = HaydnFixtureMapper.thread(chat).messages.map { it.delivery }
        assertTrue(shown(chat).first() is DeliveryState.Read)
        assertEquals(DeliveryState.Sent, shown(chat).last())
        assertEquals(listOf<DeliveryState?>(DeliveryState.Sent, DeliveryState.Sent), shown(chat.copy(readByPeerUpToMs = 0)))
    }

    @Test
    fun everyStepOfTheSetupLeadsBackToTheFirst() {
        assertNull("the account is there already", SetupStep.Lock.before)
        for (step in SetupStep.entries - SetupStep.Lock) {
            val way = generateSequence(step) { it.before }.toList()
            assertEquals(SetupStep.Welcome, way.last())
            assertEquals(way.size, way.toSet().size)
        }
    }

    @Test
    fun severalQuickAnswersAreFineButNotAllDay() {
        val answers = QuickAnswers()
        var now = 0L
        fun quick() = answers.pauseMs(now, mostMs = 1_500, nowMs = now + 20).also { now += 20 + it }
        assertEquals(listOf(0L, 0L, 0L, 100L, 200L, 400L, 800L, 1_500L, 1_500L), List(9) { quick() })
        // After a real wait, it begins again.
        assertEquals(0L, answers.pauseMs(now, mostMs = 1_500, nowMs = now + 30_000))
        assertEquals(0L, quick())
        repeat(100) { quick() }
        assertEquals(1_500L, quick())
    }

    @Test
    fun aGlanceAtTheLockedPhoneEndsNoQuestions() {
        val seen = LockChanges().after(unlocked = true)
        val glances = seen.after(unlocked = false).after(unlocked = false)
        assertFalse(glances.endsLockedWatch(seen) { true })
        assertTrue("it isn't locked any more", glances.endsLockedWatch(seen) { false })
        assertTrue("unlocked, and dark again before anybody looked", seen.after(true).after(false).endsLockedWatch(seen) { true })
        assertFalse("nothing happened", seen.endsLockedWatch(seen) { false })
    }
}
