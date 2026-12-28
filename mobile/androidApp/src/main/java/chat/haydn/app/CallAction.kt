package chat.haydn.app

import chat.haydn.shared.isNotes
import android.Manifest
import chat.haydn.shared.ActiveCallState
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.CallPhase
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController

/** Recheck the target after Android returns from the permission dialog. Turning the phone meanwhile saves and restores it. */
internal sealed class CallAction(val video: Boolean) : java.io.Serializable {
    class Start(val conversationId: String, video: Boolean) : CallAction(video)
    class Answer(val callId: String, video: Boolean) : CallAction(video)
    class ResumeVideo(val callId: String) : CallAction(true)

    val permissions: Array<String>
        get() = if (video) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)

    fun available(state: HaydnAppState, call: ActiveCallState, inThread: Boolean): Boolean = when (this) {
        is Start -> {
            val chat = state.activeConversation
            inThread && chat != null && chat.id == conversationId &&
                (call.phase == CallPhase.IDLE || call.phase == CallPhase.ENDED) &&
                state.realCoppiceEncryptionActive && chat.isLocalCoppiceBacked &&
                !chat.isNotes && !chat.isReadOnlyArchive && !chat.isLocked && chat.trustStatus != BetaTrustStatus.KEY_CHANGED &&
                !(video && chat.isGroup)
        }
        is Answer -> call.callIdHex == callId && call.phase == CallPhase.INCOMING_RINGING &&
            (!video || (!call.isGroupCall && call.videoEnabled))
        is ResumeVideo -> call.callIdHex == callId && !call.videoEnabled && (!call.isGroupCall || call.hasRoomForCamera) &&
            call.phase in listOf(CallPhase.OUTGOING_RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE)
    }

    suspend fun perform(controller: HaydnBetaController) {
        when (this) {
            is Start -> controller.startCall(conversationId, video = video).getOrThrow()
            is Answer -> controller.answerIncomingCall(callId, withVideo = video).getOrThrow()
            is ResumeVideo -> if (controller.activeCall.value.callIdHex == callId) controller.toggleCallVideo()
        }
    }
}
