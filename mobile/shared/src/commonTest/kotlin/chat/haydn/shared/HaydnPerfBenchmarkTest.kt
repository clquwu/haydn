package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * Deterministic performance benchmarks for shared Haydn protocol codecs, URL/username normalization,
 * BIP39 key derivation, safety codes, and EXIF stripping.
 */
class HaydnPerfBenchmarkTest {

    @Test
    fun benchEventEncodeDecode1000() {
        val sampleEvents = List(1_000) { i ->
            val id = (i + 1).toString(16).padStart(32, '0')
            val prev = i.coerceAtLeast(1).toString(16).padStart(32, '0')
            when (i % 4) {
                0 -> HaydnEvent(
                    eventIdHex = id,
                    createdAtMs = 1_700_000_000_000L + i,
                    kind = EventKind.Text(
                        body = "Hello post-quantum world #$i — café 🚀",
                        replyToHex = if (i > 0) prev else null,
                    ),
                )
                1 -> HaydnEvent(
                    eventIdHex = id,
                    createdAtMs = 1_700_000_000_000L + i,
                    kind = EventKind.Reaction(targetIdHex = prev, emoji = "👍"),
                )
                2 -> HaydnEvent(
                    eventIdHex = id,
                    createdAtMs = 1_700_000_000_000L + i,
                    kind = EventKind.VoiceNote(
                        durationMs = 4_200,
                        waveform = List(24) { (it * 4) % 100 },
                        objectRef = EncryptedMediaRef(
                            transport = "relay",
                            objectId = "a".repeat(64),
                            keyHex = "b".repeat(64),
                            ciphertextSha256Hex = "c".repeat(64),
                            mirrors = listOf("https://relay-a.example"),
                        ),
                    ),
                )
                else -> HaydnEvent(
                    eventIdHex = id,
                    createdAtMs = 1_700_000_000_000L + i,
                    kind = EventKind.CallOffer(
                        callIdHex = "d".repeat(32),
                        video = (i % 8 == 3),
                        sdp = "v=0\r\no=- $i 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n",
                        relayOnly = true,
                    ),
                )
            }
        }

        val encoded = ArrayList<ByteArray>(sampleEvents.size)
        val encodeDur = measureTime {
            for (evt in sampleEvents) {
                encoded.add(evt.encode())
            }
        }
        val decodeDur = measureTime {
            for (idx in encoded.indices) {
                val dec = HaydnEvent.decode(encoded[idx])
                assertEquals(sampleEvents[idx].eventIdHex, dec.eventIdHex)
            }
        }
        println("[BENCH shared] event_encode_1000=${encodeDur.inWholeMilliseconds}ms | event_decode_1000=${decodeDur.inWholeMilliseconds}ms")
        assertTrue(encodeDur.inWholeMilliseconds < 3_000, "encode_1000 too slow: $encodeDur")
        assertTrue(decodeDur.inWholeMilliseconds < 3_000, "decode_1000 too slow: $decodeDur")
    }

    @Test
    fun benchUsernameAndOriginValidation22000() {
        val handles = listOf("@alice", "Bob.Smith_99", "a", "bad handle!", "haydn.f6faad", "user_12345")
        val origins = listOf(
            "https://relay.haydn.chat:8443/",
            "http://127.0.0.1:8787",
            "http://10.0.2.2:8787/",
            "http://10.0.2.2.evil.tld:8787",
            "https://[2001:db8::1]:443",
        )
        var validCount = 0
        val dur = measureTime {
            repeat(2_000) {
                for (h in handles) {
                    if (HandlePolicy.normalizeExact(h) != null) validCount++
                }
                for (o in origins) {
                    if (isValidOperatorOriginUrl(o, allowLanHttp = true)) validCount++
                }
            }
        }
        println("[BENCH shared] validation_22000=${dur.inWholeMilliseconds}ms (valid=$validCount)")
        assertTrue(validCount > 0)
        assertTrue(dur.inWholeMilliseconds < 3_000, "validation too slow: $dur")
    }

    @Test
    fun benchBip39DeriveAndValidate() {
        val entropy = ByteArray(32) { (it * 7 + 13).toByte() }
        val words = Bip39.entropyToMnemonic(entropy)
        val mnemonicDur = measureTime {
            repeat(100) {
                val w = Bip39.entropyToMnemonic(entropy)
                assertEquals(24, w.size)
            }
        }
        val seedDur = measureTime {
            repeat(5) {
                val seed = Bip39.toSeed64(words)
                assertEquals(64, seed.size)
            }
        }
        println(
            "[BENCH shared] bip39_entropy_to_words_100=${mnemonicDur.inWholeMilliseconds}ms | " +
                "bip39_pbkdf2_seed_5=${seedDur.inWholeMilliseconds}ms (${seedDur.inWholeMilliseconds / 5}ms/seed)",
        )
        assertTrue(seedDur.inWholeMilliseconds < 5_000)
    }
}
