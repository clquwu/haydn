package chat.haydn.app

import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.GifSearchItem
import chat.haydn.shared.GifSearchResponse
import chat.haydn.shared.HaydnAppState
import org.junit.Assert.*
import org.junit.Test

class GifUiTest {
    private val wave = GifSearchItem("wave", "Wave", "/preview", "/wave.gif")

    @Test fun favoritesRequestTrendingOnlyWhenEmpty() {
        assertEquals("", GifTab.Favorites.requestTerm("", emptyList()))
        assertNull(GifTab.Favorites.requestTerm("", listOf(wave)))
        assertNull(GifTab.Favorites.requestTerm("  ", listOf(wave)))
        assertEquals("", GifTab.Trending.requestTerm("  ", listOf(wave)))
    }

    @Test fun searchOverridesEitherTabUntilCleared() {
        for (tab in GifTab.entries) {
            assertEquals("party", tab.requestTerm("party", emptyList()))
            assertEquals("party", tab.requestTerm("party", listOf(wave)))
        }
    }

    @Test fun pagesFollowUntilThereIsNothingNew() {
        val party = wave.copy(id = "party", mediaUrl = "/party.gif")
        val first = GifSearchResponse().with(GifSearchResponse(listOf(wave, wave), nextPos = "2"))
        assertEquals(listOf(wave) to "2", first.items to first.nextPos)
        val second = first.with(GifSearchResponse(listOf(wave, party), nextPos = "3"))
        assertEquals(listOf(wave, party) to "3", second.items to second.nextPos)
        assertNull(second.with(GifSearchResponse(listOf(party), nextPos = "4")).nextPos)
        assertNull(first.with(GifSearchResponse(listOf(party), nextPos = "")).nextPos)
    }

    @Test fun favoriteMatchesControllerByEitherIdOrMediaUrl() {
        val favorites = listOf(wave)
        assertTrue(wave.copy(mediaUrl = "/new.gif").isFavorite(favorites))
        assertTrue(wave.copy(id = "new").isFavorite(favorites))
        assertFalse(wave.copy(id = "new", mediaUrl = "/new.gif").isFavorite(favorites))
    }

    @Test fun onlyGifHeadersQualifyForDirectGifSending() {
        assertTrue(hasGifHeader("GIF89a".encodeToByteArray()))
        assertTrue(hasGifHeader("GIF87a".encodeToByteArray()))
        assertFalse(hasGifHeader("GIF".encodeToByteArray()))
        assertFalse(hasGifHeader("GIF88a".encodeToByteArray()))
        assertFalse(hasGifHeader("RIFF1234WEBP".encodeToByteArray()))
    }

    @Test fun picturesAreWhatTheirContentSays() {
        fun type(start: String) = imageTypeOf(start.toByteArray(Charsets.ISO_8859_1))
        assertEquals("image/gif", type("GIF89a"))
        assertEquals("image/jpeg", type("\u00FF\u00D8\u00FF\u00E0 and more"))
        assertEquals("image/png", type("\u0089PNG\r\n\u001A\n and more"))
        assertEquals("image/webp", type("RIFF1234WEBP"))
        for (other in listOf("", "RIFF1234WAVE", "%PDF-1.7", "<svg/>")) assertNull(other, type(other))
    }

    @Test fun onlyGifsThatAChatCanShowAreSent() {
        fun gif(width: Int, height: Int) =
            "GIF89a".encodeToByteArray() + listOf(width, width shr 8, height, height shr 8).map { it.toByte() }.toByteArray()
        assertNull(gifProblem(gif(4000, 4000)))
        assertTrue(gifProblem(gif(4096, 4096))!!.contains("too large"))
        assertTrue(gifProblem(gif(65535, 65535))!!.contains("too large"))
        assertTrue(gifProblem("not a picture".encodeToByteArray())!!.contains("isn’t a GIF"))
        assertTrue(gifProblem("GIF89a".encodeToByteArray())!!.contains("isn’t a GIF"))
        assertTrue(gifProblem("RIFF1234WEBP".encodeToByteArray())!!.contains("isn’t a GIF"))
    }

    @Test fun mapperRecognizesMimeOrLegacyExtensionInDirectAndGroupMessages() {
        val message = BetaMessage(
            "m", fromMe = true, senderName = null, createdAtMs = 1, timeLabel = "10:00",
            fileName = "wave.bin", fileMimeType = "IMAGE/GIF",
        )
        val conversation = BetaConversation("dm", "dm", "Ada", "ada", messages = listOf(
            message,
            message.copy(eventIdHex = "n", fromMe = false, fileName = "wave.GiF", fileMimeType = null),
            message.copy(eventIdHex = "p", fileName = "wave.gif.png", fileMimeType = "image/png"),
            message.copy(eventIdHex = "q", fileName = "wave.gif.webp", fileMimeType = "image/webp"),
            message.copy(eventIdHex = "r", fileName = "wave.webp", fileMimeType = "image/webp"),
            message.copy(eventIdHex = "hidden", hiddenLocally = true),
        ))
        for (group in listOf(false, true)) {
            val state = HaydnAppState(
                activeConversationId = conversation.id, conversations = listOf(conversation.copy(isGroup = group)),
            )
            val messages = HaydnFixtureMapper.toFixture(state).threadMessages
            assertEquals(listOf(true, true, false, true, false), messages.map { it.file?.isGif })
            assertEquals(listOf(false, false, true, false, true), messages.map { it.file?.isPhoto })
        }
    }

    @Test fun inboxLabelsImagesAndKeepsOtherFileNames() {
        fun preview(name: String, mime: String?): String {
            val message = BetaMessage(
                "m", fromMe = true, senderName = null, createdAtMs = 1, timeLabel = "10:00",
                fileName = name, fileMimeType = mime,
            )
            val chat = BetaConversation("dm", "dm", "Ada", "ada", messages = listOf(message))
            return HaydnFixtureMapper.toFixture(HaydnAppState(conversations = listOf(chat))).conversations.single().previewText
        }
        assertEquals("GIF", preview("wave.GiF", null))
        assertEquals("GIF", preview("wave.bin", "IMAGE/GIF"))
        assertEquals("GIF", preview("wave.gif", "image/png"))
        assertEquals("Photo", preview("wave.gif.png", "image/png"))
        assertEquals("File: doc.pdf", preview("doc.pdf", "application/pdf"))
    }

    @Test fun replyPrefersTextThenMediaVoiceAndFileName() {
        val message = BetaMessage("m", fromMe = false, senderName = null, createdAtMs = 1, timeLabel = "10:00")
        assertEquals("Hello", message.copy(text = "Hello", fileName = "wave.gif").replyTargetText())
        assertEquals("GIF", message.copy(text = " ", fileName = "wave.GIF").replyTargetText())
        assertEquals("GIF", message.copy(fileMimeType = "image/gif").replyTargetText())
        assertEquals("Photo", message.copy(fileMimeType = "IMAGE/PNG").replyTargetText())
        assertEquals("Voice note", message.copy(voiceDurationMs = 500, fileName = "note.opus").replyTargetText())
        assertEquals("doc.pdf", message.copy(fileName = "doc.pdf").replyTargetText())
        assertEquals("Message", message.copy(text = "", fileName = " ").replyTargetText())
    }

    @Test fun cacheEvictsLeastRecentlyUsedAndKeepsActiveCopiesIntact() {
        val cache = GifCache()
        val entries = List(9) { byteArrayOf((it + 1).toByte()) }
        repeat(8) { cache.put(it.toString(), entries[it]) }
        val active = requireNotNull(cache.copy("0"))
        cache.put("8", entries.last())
        assertNull(cache.copy("1"))
        assertArrayEquals(byteArrayOf(0), entries[1])
        assertArrayEquals(byteArrayOf(1), cache.copy("0"))
        cache.close()
        assertTrue(entries.all { it.single() == 0.toByte() })
        assertNull(cache.copy("0"))
        assertArrayEquals(byteArrayOf(1), active)
    }

    @Test fun onlyDrawablePhotosAreShownInline() {
        for (mime in listOf("image/jpeg", "IMAGE/PNG", "image/webp", "image/heic")) assertTrue(mime, isInlinePhotoType(mime))
        for (mime in listOf("image/svg+xml", "image/tiff", "application/pdf", null)) assertFalse("$mime", isInlinePhotoType(mime))
    }

    @Test fun cacheStaysWithinItsByteBudgetButKeepsTheNewestImage() {
        val cache = GifCache(maxBytes = 10)
        cache.put("a", ByteArray(6))
        cache.put("b", ByteArray(6))
        assertNull(cache.copy("a"))
        assertNotNull(cache.copy("b"))
        cache.put("big", ByteArray(20))
        assertNull(cache.copy("b"))
        assertNotNull(cache.copy("big"))
        cache.close()
    }

    @Test fun aPhotoHasItsShapeBeforeItIsThere() {
        assertEquals(4f / 3, photoShape(4000, 3000), 0.001f)
        assertEquals(0.75f, photoShape(3000, 4000), 0.001f)
        assertEquals(1.6f, photoShape(100_000, 1), 0.001f)
        assertEquals(0.6f, photoShape(1, 100_000), 0.001f)
        for ((width, height) in listOf(0 to 0, 0 to 5, -4 to 3)) assertEquals(1f, photoShape(width, height), 0f)
    }

    @Test fun aLateDownloadCannotRepopulateABackgroundedCache() {
        val cache = GifCache()
        cache.close()
        val late = byteArrayOf(7, 42)
        cache.put("wave", late)
        assertArrayEquals(ByteArray(2), late)
        assertNull(cache.copy("wave"))
    }

    @Test fun sendingAndReplacingAPreviewCannotCorruptAnotherOwner() {
        val cache = GifCache()
        val original = byteArrayOf(42)
        cache.put("wave", original)
        requireNotNull(cache.copy("wave")).fill(0)
        assertArrayEquals(byteArrayOf(42), original)
        val replacement = byteArrayOf(19)
        cache.put("wave", replacement)
        assertArrayEquals(byteArrayOf(0), original)
        cache.remove("wave")
        assertArrayEquals(byteArrayOf(0), replacement)
    }
}
