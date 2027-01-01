package chat.haydn.ui.haydn

import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateKeyboardTest {
    @Test
    fun setsNoPersonalizedLearningAndKeepsOtherFlags() {
        val original = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        val updated = withoutLearning(original)
        assertTrue(updated and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertEquals(EditorInfo.IME_ACTION_SEND, updated and EditorInfo.IME_MASK_ACTION)
        assertTrue(updated and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0)
    }
}
