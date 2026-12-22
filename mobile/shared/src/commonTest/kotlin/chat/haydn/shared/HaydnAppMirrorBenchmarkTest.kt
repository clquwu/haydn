package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * Mirrors real Android app user-interaction hot paths in shared Kotlin code so future
 * optimizations are measured against real app workloads AND guarded against regressions:
 * - Photo attachment pipeline (`+ -> Photo`: display-name normalization + EXIF/GPS stripping on 2 MiB JPEG & 512 KiB PNG)
 * - Active-chat 500-message event encoding/decoding & AES-256-GCM encryption
 * - Adaptive foreground polling cadence (`SyncPollingPolicy`)
 */
class HaydnAppMirrorBenchmarkTest {

    private fun buildSyntheticJpegWithGpsExif(imageBodyBytes: Int): ByteArray {
        val gpsMarker = "GPS_LAT_48.8566_LON_2.3522_PIXEL8".encodeToByteArray()
        val app1Payload = "Exif\u0000\u0000".encodeToByteArray() + gpsMarker
        val app1Len = app1Payload.size + 2
        val sosHeader = byteArrayOf(
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08,
            0x01, 0x01, 0x00, 0x00, 0x3F, 0x00,
        )
        val scanData = ByteArray(imageBodyBytes) { ((it * 13 + 5) and 0x7F).toByte() }
        val out = ByteArray(2 + 4 + app1Payload.size + sosHeader.size + scanData.size + 2)
        var pos = 0
        out[pos++] = 0xFF.toByte(); out[pos++] = 0xD8.toByte() // SOI
        out[pos++] = 0xFF.toByte(); out[pos++] = 0xE1.toByte() // APP1 EXIF
        out[pos++] = ((app1Len shr 8) and 0xFF).toByte()
        out[pos++] = (app1Len and 0xFF).toByte()
        app1Payload.copyInto(out, pos); pos += app1Payload.size
        sosHeader.copyInto(out, pos); pos += sosHeader.size
        scanData.copyInto(out, pos); pos += scanData.size
        out[pos++] = 0xFF.toByte(); out[pos++] = 0xD9.toByte() // EOI
        return out
    }

    @Test
    fun benchRealAppPhotoAttachmentPipeline2MiB() {
        val rawJpeg = buildSyntheticJpegWithGpsExif(2 * 1024 * 1024)
        assertTrue(rawJpeg.decodeToString().contains("GPS_LAT_48.8566"))

        lateinit var displayName: String
        lateinit var stripped: ByteArray
        lateinit var ciphertext: ByteArray
        lateinit var shaHex: String

        val totalDur = measureTime {
            displayName = attachmentDisplayName("1000048291", "image/jpeg")
            stripped = ExifStripper.stripImageMetadata(
                bytes = rawJpeg,
                declaredMimeType = "image/jpeg",
                declaredFileName = displayName,
            )
            val key = PlatformCrypto.randomBytes(32)
            val aad = "haydn.media.v1|bench-convo|bench-obj".encodeToByteArray()
            ciphertext = PlatformCrypto.aes256GcmEncrypt(key, stripped, aad)
            shaHex = PlatformCrypto.sha256(ciphertext).toHexLower()
            key.fill(0)
        }

        assertEquals("1000048291.jpg", displayName)
        assertFalse(
            stripped.decodeToString().contains("GPS_LAT_48.8566"),
            "SECURITY REGRESSION: GPS EXIF metadata survived photo stripping!",
        )
        assertEquals(64, shaHex.length)
        assertTrue(ciphertext.size > stripped.size)
        println("[APP-MIRROR BENCH] photo_2mib_name_exif_strip_aesgcm_sha256=${totalDur.inWholeMilliseconds}ms")
        assertTrue(totalDur.inWholeMilliseconds < 3_000, "2 MiB photo pipeline too slow: $totalDur")
    }

    @Test
    fun benchRealApp500MessageChatAndPollingCadence() {
        val messages = List(500) { i ->
            HaydnEvent(
                eventIdHex = (i + 1).toString(16).padStart(32, '0'),
                createdAtMs = 1_765_970_000_000L + i * 1_000L,
                kind = EventKind.Text(
                    body = "Real conversation message #$i with some realistic chat text",
                    replyToHex = if (i % 10 == 0 && i > 0) i.toString(16).padStart(32, '0') else null,
                ),
            )
        }

        val chatRoundtripDur = measureTime {
            val encoded = messages.map { it.encode() }
            val decoded = encoded.map { HaydnEvent.decode(it) }
            assertEquals(500, decoded.size)
            assertEquals(messages.last().eventIdHex, decoded.last().eventIdHex)
        }

        // Verify real SyncPollingPolicy stays fast in active chat & backs off only offline
        assertEquals(
            1_500L,
            SyncPollingPolicy.nextDelayMs(
                inActiveThread = true,
                hasActiveCall = false,
                invitesSheetOpen = false,
                hasPendingWork = false,
                relayConnected = true,
                consecutiveOfflinePolls = 0,
            ),
        )
        assertEquals(
            3_000L,
            SyncPollingPolicy.nextDelayMs(
                inActiveThread = false,
                hasActiveCall = false,
                invitesSheetOpen = false,
                hasPendingWork = false,
                relayConnected = true,
                consecutiveOfflinePolls = 0,
            ),
        )
        println("[APP-MIRROR BENCH] chat_500_msgs_encode_decode=${chatRoundtripDur.inWholeMilliseconds}ms")
        assertTrue(chatRoundtripDur.inWholeMilliseconds < 2_000, "500-msg chat codec too slow: $chatRoundtripDur")
    }
}
