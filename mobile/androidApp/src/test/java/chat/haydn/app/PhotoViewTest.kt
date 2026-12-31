package chat.haydn.app

import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import org.junit.Assert.*
import org.junit.Test

class PhotoViewTest {
    private val whole = PhotoZoom()
    /** All of it is seen 1,000 wide and 750 high, on a screen of 1,000 by 2,000. */
    private val frame = PhotoFrame(1_000f, 2_000f, 4_000, 3_000)

    @Test fun theWholePhotoStaysInTheMiddle() {
        assertEquals(whole, frame.change(whole, 1f, 100f, 50f, moveX = 300f, moveY = -300f))
        assertEquals(whole, frame.change(whole, 0.2f, 100f, 50f))
    }

    @Test fun thePointBetweenTheFingersStaysWhereItIs() {
        val zoomed = frame.change(whole, 4f, 200f, 0f)
        assertEquals(PhotoZoom(4f, -600f, 0f), zoomed)
        // What was 200 to the right is still there: its place in the photo times the zoom, and the move.
        assertEquals(200f, 200f * zoomed.scale + zoomed.x)
    }

    @Test fun nobodyCanPushItOffTheScreen() {
        val far = frame.change(PhotoZoom(4f), 1f, 0f, 0f, moveX = 9_000f, moveY = -9_000f)
        // 4,000 wide and 3,000 high on this screen.
        assertEquals(PhotoZoom(4f, 1_500f, -500f), far)
        // Smaller again, it comes back to the middle.
        assertEquals(whole, frame.change(far, 0.01f, 400f, 400f))
    }

    @Test fun aDoubleTapGoesCloserAndBack() {
        val closer = frame.doubleTap(whole, 0f, 0f)
        assertEquals(2_000f / 750, closer.scale, 0.001f)
        assertEquals(whole, frame.doubleTap(closer, 300f, 0f))
    }

    @Test fun eachPointOfALargePhotoCanBeSeen() {
        assertEquals(8f, frame.most)
        // A small one doesn't become only a few squares.
        assertEquals(4f, PhotoFrame(1_000f, 2_000f, 400, 400).most)
    }

    @Test fun aScreenReaderSaysWhoseItIs() {
        val chat = BetaConversation("c", "g", "Alice", "")
        val message = BetaMessage("m", fromMe = false, senderName = null, createdAtMs = 1, timeLabel = "")
        assertEquals("Photo from Alice", message.photoDescription(chat))
        assertEquals("Photo from Carol", message.copy(senderName = "Carol").photoDescription(chat))
        assertEquals("Photo from you", message.copy(fromMe = true).photoDescription(chat))
        assertEquals("Photo", message.photoDescription(BetaConversation("space:s:general", "space:s:general", "", "")))
    }

    @Test fun aPhotoInPiecesIsAFileInTheList() {
        val photo = BetaMessage("m", fromMe = false, senderName = null, createdAtMs = 1, timeLabel = "", fileName = "a.jpg", fileMimeType = "image/jpeg")
        assertTrue(photo.toAttachment()!!.isPhoto)
        assertFalse(photo.copy(largeFileIdHex = "aa").toAttachment()!!.isPhoto)
        val gif = photo.copy(fileName = "a.gif", fileMimeType = "image/gif")
        assertTrue(gif.toAttachment()!!.isGif)
        assertFalse(gif.copy(largeFileIdHex = "aa").toAttachment()!!.run { isGif || isPhoto })
    }
}
