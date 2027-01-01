package chat.haydn.app

import chat.haydn.shared.MAX_CALL_CAMERAS
import chat.haydn.shared.CallCamera
import android.Manifest
import android.content.pm.ServiceInfo
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import chat.haydn.shared.ActiveCallState
import chat.haydn.shared.ActiveSpaceVoiceState
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.CallPhase
import chat.haydn.shared.ChatInput
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.ParsedSpaceInvite
import chat.haydn.shared.VOICE_ROOM_FULL
import chat.haydn.shared.isIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupAndCallTest {
    private val dm = BetaConversation("dm", "dm", "Ada", "ada", isLocalCoppiceBacked = true)
    private val group = dm.copy(id = "group", isGroup = true, memberNames = listOf("Me", "Ada"))
    private val state = HaydnAppState(
        activeConversationId = dm.id, meAccountIdHex = "me",
        conversations = listOf(dm, group),
    )
    private val idle = ActiveCallState()

    @Test
    fun pickerOffersDistinctActiveContactsOnly() {
        val chats = listOf(
            dm.copy(id = "archive", isReadOnlyArchive = true, peerAccountIdHex = "one"),
            dm.copy(id = "pending", isLocalCoppiceBacked = false, peerAccountIdHex = "two"),
            dm.copy(id = "locked", isLocked = true, peerAccountIdHex = "three"),
            dm.copy(id = "paused", trustStatus = BetaTrustStatus.KEY_CHANGED, peerAccountIdHex = "four"),
            dm.copy(id = "self", peerAccountIdHex = "me"),
            group.copy(peerAccountIdHex = "five"), dm, dm.copy(id = "duplicate"),
        )
        assertEquals(listOf(dm), state.copy(conversations = chats).groupContacts())
        assertFalse(canCreateGroup("   ", 1))
        assertTrue(canCreateGroup("A", 1))
        assertTrue(canCreateGroup("Z".repeat(64), 7))
        assertFalse(canCreateGroup("Z".repeat(65), 1))
        assertFalse("the limit is in bytes", canCreateGroup("王".repeat(22), 1))
        assertFalse(canCreateGroup("A", MOST_IN_GROUP))
        assertFalse(canCreateGroup("A", 0))
    }

    @Test
    fun groupCountIncludesLocalUserAndNeverHidesAnArchiveWarning() {
        val selected = state.copy(activeConversationId = group.id)
        val fixture = HaydnFixtureMapper.toFixture(selected)
        assertEquals("2 members", fixture.chatStatus)
        assertEquals(group.memberNames, fixture.groupMemberNames)
        assertEquals("Archived · Read only", fixture.copy(isReadOnlyArchive = true).chatStatus)
        val lost = group.copy(isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.GROUP_OWNER_LOST)
        val shown = HaydnFixtureMapper.toFixture(selected.copy(conversations = selected.conversations.map { if (it.id == lost.id) lost else it }))
        assertEquals(HaydnErrorCopy.GROUP_OWNER_LOST, shown.chatStatus)
        assertNull(HaydnFixtureMapper.toFixture(state).groupMemberNames)
    }

    @Test
    fun aRestoredChatThatNeedsWordsDoesNotSayUnanswered() {
        val waiting = dm.copy(
            waitsSinceMs = System.currentTimeMillis() - 10 * 24 * 3_600_000L,
            needsWords = true,
        )
        val fixture = HaydnFixtureMapper.toFixture(state.copy(activeConversationId = waiting.id, conversations = listOf(waiting)))
        assertFalse(fixture.isUnanswered)
        assertTrue(fixture.needsWords)
        assertEquals("Enter your 24 recovery words to go on with this chat.", fixture.chatStatus)
        assertEquals("Enter your 24 recovery words to go on with restored chats.", fixture.syncStatus)
    }

    @Test
    fun theChatWithTheLatestMessageComesFirst() {
        fun at(time: Long) = listOf(BetaMessage("m$time", fromMe = true, senderName = null, text = "Hi", createdAtMs = time, timeLabel = ""))
        val chats = listOf(
            dm.copy(id = "new"), dm.copy(id = "quiet", messages = at(1)), dm.copy(id = "busy", messages = at(3)),
            dm.copy(id = "archive", messages = at(2), isReadOnlyArchive = true),
        )
        val shown = HaydnFixtureMapper.toFixture(state.copy(conversations = chats)).conversations
        assertEquals(listOf("new", "busy", "archive", "quiet"), shown.map { it.id })
        assertEquals("Archived · Read only", shown[2].previewLine)
    }

    @Test
    fun aMessageShowsTheTimeWhereThePhoneIsNow() {
        val zone = java.util.TimeZone.getDefault()
        try {
            val late = BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 23 * 3_600_000L, timeLabel = "23:00")
            val chat = dm.copy(messages = listOf(late))
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT+02:00"))
            val fixture = HaydnFixtureMapper.toFixture(state.copy(activeConversationId = chat.id, conversations = listOf(chat)))
            assertEquals("01:00" to "01:00", fixture.threadMessages.single().timeLabel to fixture.conversations.single().timeLabel)
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun aRunOfMessagesEndsAtMidnight() {
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val midnight = 86_400_000L
            val messages = listOf(midnight - 120_000, midnight - 60_000, midnight + 60_000).map {
                BetaMessage("m$it", fromMe = false, senderName = "Ada", text = "Hi", createdAtMs = it, timeLabel = "")
            }
            val chat = group.copy(messages = messages)
            val thread = HaydnFixtureMapper.toFixture(state.copy(activeConversationId = chat.id, conversations = listOf(chat))).threadMessages
            assertEquals(listOf(true, false, true), thread.map { it.isFirstInRun })
            assertEquals(listOf(false, true, true), thread.map { it.isLastInRun })
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun aScreenThatIsStillClosingDoesNotHideTheNewOne() = runBlocking {
        val screens = ScreensInFront()
        val slowSync = CompletableDeferred<Unit>()
        val old = launch { screens.whileInFront { withContext(NonCancellable) { slowSync.await() } } }
        yield()
        old.cancel()
        val new = launch { screens.whileInFront { awaitCancellation() } }
        yield()
        slowSync.complete(Unit)
        old.join()
        assertTrue(screens.any.value)
        new.cancel()
        new.join()
        assertFalse(screens.any.value)
    }

    @Test
    fun groupPlaceholderAndVoiceCardKeepSenderAndReactionsSeparateFromText() {
        val text = BetaMessage("m", fromMe = false, senderName = "Ada", text = "Hi",
            createdAtMs = 1, timeLabel = "10:00", reactions = mapOf("a" to "👍", "b" to "👍", "c" to "❤️"))
        val voice = text.copy(eventIdHex = "v", senderName = "Jonas", text = null,
            voiceDurationMs = 850, voiceCaption = "Hello", replyToEventIdHex = "hidden", replyPreviewText = "Hidden")
        val chat = group.copy(title = "Two Phone Group", messages = listOf(text.copy(eventIdHex = "hidden", hiddenLocally = true), text, voice))
        val fixture = HaydnFixtureMapper.toFixture(state.copy(activeConversationId = chat.id, conversations = listOf(chat)))
        assertEquals("Message group privately", fixture.composerPlaceholder(fixture.activeConversationFirstName))
        assertEquals("Message group", fixture.copy(isEnrolling = true).composerPlaceholder("Two"))
        assertEquals("Message Ada privately", HaydnFixtureMapper.toFixture(state).composerPlaceholder("Ada"))
        val (first, last) = fixture.threadMessages
        assertEquals("Hi", first.text)
        assertTrue(first.isLastInRun)
        assertEquals(listOf("👍" to 2, "❤️" to 1), first.reactions)
        assertEquals("Jonas", last.senderName)
        assertTrue(last.isFirstInRun)
        assertNull(last.text)
        assertNull(last.replyPreview)
        assertEquals(1, last.voiceDurationSecs)
        assertEquals("Hello", last.voiceCaption)
        assertEquals(first.reactions, last.reactions)
    }

    @Test
    fun quotesStaySeparateFromTextAndMediaAndRespectParentVisibility() {
        val parent = BetaMessage("p", fromMe = false, senderName = "Ada", text = "Hi",
            createdAtMs = 1, timeLabel = "10:00")
        val reply = BetaMessage("r", fromMe = true, senderName = null, text = "Hello",
            createdAtMs = 2, timeLabel = "10:01", replyToEventIdHex = "p", replyPreviewText = "Hi")
        val replies = listOf(
            reply,
            reply.copy(eventIdHex = "voice", text = null, voiceDurationMs = 1000),
            reply.copy(eventIdHex = "gif", text = null, fileName = "wave.gif"),
            reply.copy(eventIdHex = "blank", replyPreviewText = "  "),
            reply.copy(eventIdHex = "legacy", replyToEventIdHex = null),
        )
        fun thread(hidden: Boolean) = HaydnFixtureMapper.toFixture(state.copy(
            conversations = listOf(dm.copy(messages = listOf(parent.copy(hiddenLocally = hidden)) + replies)),
        )).threadMessages

        val visible = thread(hidden = false)
        assertEquals("Hi", visible.first().text)
        assertEquals(listOf("Hello", null, null, "Hello", "Hello"), visible.drop(1).map { it.text })
        assertEquals(listOf("Hi", "Hi", "Hi", null, "Hi"), visible.drop(1).map { it.replyPreview })
        assertEquals(listOf(null, null, null, null, "Hi"), thread(hidden = true).map { it.replyPreview })
        val parentNotLoaded = state.copy(conversations = listOf(dm.copy(messages = replies)))
        assertEquals("Hi", HaydnFixtureMapper.toFixture(parentNotLoaded).threadMessages.first().replyPreview)
    }

    @Test
    fun aVoiceNoteStopsWithItsMessage() {
        val note = BetaMessage("v", fromMe = false, senderName = "Ada", text = null, voiceDurationMs = 60_000, createdAtMs = 1, timeLabel = "")
        fun left(vararg messages: BetaMessage) = messages.toList().playableForMs("v", nowMs = 100)
        assertEquals(Long.MAX_VALUE, left(note))
        assertEquals(listOf(50L, 0L), listOf(left(note.copy(expiresAtMs = 150)), left(note.copy(expiresAtMs = 90))))
        assertEquals(listOf(0L, 0L), listOf(left(note.copy(hiddenLocally = true)), left()))
    }

    @Test
    fun aGapInTheThreadIsWhereMessagesAreNotLoadedYet() {
        fun gap(upToMs: Long?) = HaydnFixtureMapper.toFixture(state.copy(conversations = listOf(dm.copy(
            hasOlderMessages = true, olderUpToMs = upToMs,
            messages = listOf(5L, 900L, 901L).map { BetaMessage("m$it", fromMe = false, senderName = "Ada", text = "Hi", createdAtMs = it, timeLabel = "") },
        )))).messageAfterGap
        assertEquals("m900", gap(250))
        assertEquals(listOf(null, null), listOf(gap(null), gap(4)))
    }

    @Test
    fun startActionsRequireTheOriginalThreadAndOnlyVideoNeedsCamera() {
        val audio = CallAction.Start(dm.id, false)
        val video = CallAction.Start(dm.id, true)
        val selected = state.copy(activeConversationId = group.id)
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), audio.permissions)
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA), video.permissions)
        assertTrue(audio.available(state, idle, true))
        assertTrue(video.available(state, idle, true))
        assertFalse(video.available(state, idle, false))
        assertFalse(audio.available(selected, idle, true))
        assertFalse(audio.available(state.copy(conversations = listOf(dm.copy(isLocalCoppiceBacked = false))), idle, true))
        assertTrue(CallAction.Start(group.id, false).available(selected, idle, true))
        assertFalse(CallAction.Start(group.id, true).available(selected, idle, true))
    }

    @Test
    fun answerCannotCrossCallsOrEnableGroupVideoEvenIfTheVideoFlagIsSet() {
        val ringing = ActiveCallState(callIdHex = "a", phase = CallPhase.INCOMING_RINGING, videoEnabled = true)
        val groupCall = ringing.copy(isGroupCall = true)
        // Android keeps it like this while the permission dialog is open and the phone is turned.
        val kept = java.io.ByteArrayOutputStream().also { java.io.ObjectOutputStream(it).writeObject(CallAction.Answer("a", true)) }.toByteArray()
        val answer = java.io.ObjectInputStream(kept.inputStream()).readObject() as CallAction.Answer
        assertTrue(answer.available(state, ringing, false))
        assertFalse(answer.available(state, ringing.copy(callIdHex = "b"), false))
        assertFalse(answer.available(state, ringing.copy(phase = CallPhase.ENDED), false))
        assertFalse(answer.available(state, groupCall, true))
        assertFalse(groupCall.hasVideo)
        assertTrue(CallAction.Answer("a", false).available(state, groupCall, false))
        val active = groupCall.copy(phase = CallPhase.ACTIVE, videoEnabled = false)
        assertTrue(CallAction.ResumeVideo("a").available(state, active, false))
        val full = List(MAX_CALL_CAMERAS) { CallCamera("$it", "Person $it") }
        assertFalse(CallAction.ResumeVideo("a").available(state, active.copy(cameras = full), false))
    }

    @Test
    fun aWaitingInviteOrAnswerIsUsedOnce() {
        val waiting = WaitingActions()
        waiting.open("haydn://invite/one")
        val first = waiting.chatInvite!!.first
        waiting.open(ParsedSpaceInvite("space", "code", null))
        assertNull("the newer link counts", waiting.chatInvite)
        waiting.consumeInvite(first)
        assertEquals("space", waiting.spaceInvite?.second?.spaceId)
        waiting.consumeInvite(waiting.spaceInvite!!.first)
        assertNull(waiting.spaceInvite)

        waiting.answer("", nowMs = 1_000)
        assertTrue(waiting.consumeAnswer(nowMs = 20_000))
        assertFalse(waiting.consumeAnswer(nowMs = 20_000))
        waiting.answer("", nowMs = 1_000)
        assertFalse("somebody else may be calling by now", waiting.consumeAnswer(nowMs = 61_000))
    }

    @Test
    fun aRequestThatEndsLateLeavesTheNextInviteAlone() {
        val waiting = WaitingActions()
        val first = "haydn://invite/one#a=1&o=2"
        waiting.openForm(first, "Hi Ada, it's me")
        val sending = waiting.joinForm
        assertEquals("written before the account was made", "Hi Ada, it's me", sending.helloFor(ChatInput.classify(first)).text.toString())
        waiting.openForm("haydn://invite/two#a=1&o=2", null)
        assertFalse(waiting.closeForm(sending))
        assertEquals("haydn://invite/two#a=1&o=2", waiting.joinForm.input.text.toString())
        assertTrue(waiting.closeForm(waiting.joinForm))
        assertEquals("", waiting.joinForm.input.text.toString())
    }

    @Test
    fun whatWasWrittenForOnePersonNeverGoesToAnother() {
        val form = JoinForm()
        fun hello(to: String) = form.helloFor(ChatInput.classify(to)).text.toString()
        val usual = hello("@bob")
        form.helloFor(ChatInput.classify("@ada")).setTextAndPlaceCursorAtEnd("Dear Ada")
        assertEquals(usual, hello("@bob"))
        assertEquals(usual, hello("haydn://invite/one#a=1&o=2"))
        assertEquals("after a look at another name", "Dear Ada", hello("@ada"))
        form.forgetHellos()
        assertEquals("after the app was locked", usual, hello("@ada"))
    }

    @Test
    fun encryptionCopyNeedsBothLiveMediaAndPrivacyClaims() {
        val active = ActiveCallState(phase = CallPhase.ACTIVE, liveMediaActive = true)
        assertEquals("Audio call", active.callLabel(false))
        assertEquals("Audio call", active.copy(liveMediaActive = false).callLabel(true))
        assertEquals("Encrypted audio call", active.callLabel(true))
        val onlyTheirs = active.copy(remoteVideo = true)
        assertEquals("Encrypted video call", onlyTheirs.callLabel(true))
        assertTrue(onlyTheirs.showsVideo && !onlyTheirs.hasVideo)
        assertFalse(onlyTheirs.copy(isGroupCall = true).showsVideo)
        assertEquals("Encrypted video call", active.copy(videoEnabled = true).callLabel(true))
        assertEquals("Encrypted group audio call", active.copy(isGroupCall = true).callLabel(true))
        assertEquals("Encrypted group video call", active.copy(isGroupCall = true, videoEnabled = true).callLabel(true))
        assertEquals("Encrypted group video call", active.copy(isGroupCall = true, cameras = listOf(CallCamera("a", "Ada"))).callLabel(true))
    }

    @Test
    fun aVoiceChannelKeepsTheMicrophoneLikeACall() {
        val microphone = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val video = ActiveCallState(phase = CallPhase.ACTIVE, videoEnabled = true)
        assertEquals(microphone, mediaTypes(idle, inVoiceChannel = true) { true })
        assertEquals("also while a call rings", microphone, mediaTypes(video.copy(phase = CallPhase.INCOMING_RINGING), inVoiceChannel = true) { true })
        assertEquals(0, mediaTypes(idle, inVoiceChannel = true) { false })
        assertEquals(0, mediaTypes(idle, inVoiceChannel = false) { true })
        assertEquals(microphone or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, mediaTypes(video, inVoiceChannel = false) { true })

        val voice = ActiveSpaceVoiceState("space", "audio", "Audio", statusLabel = "Reconnecting audio...")
        assertTrue(voice.isIn)
        assertFalse(voice.copy(statusLabel = VOICE_ROOM_FULL).isIn)
        assertFalse(voice.copy(statusLabel = "Removed from stage").isIn)
        assertFalse((null as ActiveSpaceVoiceState?).isIn)
    }
}
