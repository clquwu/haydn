package chat.haydn.ui.haydn

import android.view.inputmethod.EditorInfo
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession

internal fun withoutLearning(imeOptions: Int) = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING

/** Compose has no option for this. */
internal val NoLearning = object : PlatformTextInputInterceptor {
    override suspend fun interceptStartInputMethod(
        request: PlatformTextInputMethodRequest,
        nextHandler: PlatformTextInputSession,
    ): Nothing = nextHandler.startInputMethod(
        object : PlatformTextInputMethodRequest {
            override fun createInputConnection(outAttributes: EditorInfo) =
                request.createInputConnection(outAttributes).also {
                    outAttributes.imeOptions = withoutLearning(outAttributes.imeOptions)
                }
        },
    )
}
