package chat.haydn.app

import android.Manifest
import chat.haydn.shared.ActiveCallState
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.CallPhase
import chat.haydn.shared.HaydnAppState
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
        activeConversationId = dm.id, realCoppiceEncryptionActive = true, meAccountIdHex = "me",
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
        assertFalse(canCreateGroup("A", 8))
        assertFalse(canCreateGroup("A", 0))
    }

    @Test
    fun groupCountIncludesLocalUserAndNeverHidesAnArchiveWarning() {
        val selected = state.copy(activeConversationId = group.id)
        val fixture = HaydnFixtureMapper.toFixture(selected)
        assertEquals("2 members", fixture.chatStatus)
        assertEquals(group.memberNames, fixture.groupMemberNames)
        assertEquals("Archived · Read only", fixture.copy(isReadOnlyArchive = true).chatStatus)
        assertNull(HaydnFixtureMapper.toFixture(state).groupMemberNames)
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
    fun groupPlaceholderAndVoiceCardKeepSenderAndReactionsSeparateFromText() {
        val text = BetaMessage("m", fromMe = false, senderName = "Ada", text = "Hi",
            createdAtMs = 1, timeLabel = "10:00", reactions = mapOf("a" to "👍", "b" to "👍", "c" to "❤️"))
        val voice = text.copy(eventIdHex = "v", senderName = "Jonas", text = null,
            voiceDurationMs = 850, voiceCaption = "Hello", replyToEventIdHex = "hidden", replyPreviewText = "Hidden")
        val chat = group.copy(title = "Two Phone Group", messages = listOf(text, voice))
        val fixture = HaydnFixtureMapper.toFixture(state.copy(activeConversationId = chat.id, conversations = listOf(chat)))
        assertEquals("Message group privately", fixture.composerPlaceholder(fixture.activeConversationFirstName))
        assertEquals("Message group", fixture.copy(privacyClaims = false).composerPlaceholder("Two"))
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
            createdAtMs = 1, timeLabel = "10:00", isPreEnrollmentPlaintextIntro = true)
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
        assertEquals("[The username service could read this first hello]\nHi", visible.first().text)
        assertEquals(listOf("Hello", null, null, "Hello", "Hello"), visible.drop(1).map { it.text })
        assertEquals(listOf("Hi", "Hi", "Hi", null, "Hi"), visible.drop(1).map { it.replyPreview })
        assertEquals(listOf(null, null, null, null, "Hi"), thread(hidden = true).map { it.replyPreview })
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
        assertFalse(audio.available(state.copy(realCoppiceEncryptionActive = false), idle, true))
        assertTrue(CallAction.Start(group.id, false).available(selected, idle, true))
        assertFalse(CallAction.Start(group.id, true).available(selected, idle, true))
    }

    @Test
    fun answerCannotCrossCallsOrEnableGroupVideoEvenIfTheVideoFlagIsSet() {
        val ringing = ActiveCallState(callIdHex = "a", phase = CallPhase.INCOMING_RINGING, videoEnabled = true)
        val groupCall = ringing.copy(isGroupCall = true)
        val answer = CallAction.Answer("a", true)
        assertTrue(answer.available(state, ringing, false))
        assertFalse(answer.available(state, ringing.copy(callIdHex = "b"), false))
        assertFalse(answer.available(state, ringing.copy(phase = CallPhase.ENDED), false))
        assertFalse(answer.available(state, groupCall, true))
        assertFalse(groupCall.hasVideo)
        assertTrue(CallAction.Answer("a", false).available(state, groupCall, false))
        assertFalse(CallAction.ResumeVideo("a").available(state, groupCall.copy(phase = CallPhase.ACTIVE, videoEnabled = false), false))
    }

    @Test
    fun encryptionCopyNeedsBothLiveMediaAndPrivacyClaims() {
        val active = ActiveCallState(phase = CallPhase.ACTIVE, liveMediaActive = true)
        assertEquals("Audio call", active.callLabel(false))
        assertEquals("Audio call", active.copy(liveMediaActive = false).callLabel(true))
        assertEquals("Encrypted audio call", active.callLabel(true))
        assertEquals("Encrypted video call", active.copy(videoEnabled = true).callLabel(true))
        assertEquals("Encrypted group audio call", active.copy(isGroupCall = true, videoEnabled = true).callLabel(true))
    }
}
