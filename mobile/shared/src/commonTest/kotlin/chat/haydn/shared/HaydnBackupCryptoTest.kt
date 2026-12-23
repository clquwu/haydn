package chat.haydn.shared

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * RFC vector verification, security negative-path tests, and latency benchmarks for:
 * - Layer 1: RFC 9106 Argon2id + `.haydn-backup` password & Passkey-PRF identity backup
 * - Layer 2: RFC 5869 HKDF-SHA256 + fixed-size 16 KiB padded recovery directory
 * - Layer 3: Fixed-size 64 KiB padded encrypted message archive chunks & 16 KiB manifest
 */
class HaydnBackupCryptoTest {

    @Test
    fun rfc9106Section53Argon2idVectorExactMatch() {
        val tag = Argon2id.deriveKey(
            password = ByteArray(32) { 0x01 },
            salt = ByteArray(16) { 0x02 },
            memoryKiB = 32,
            iterations = 3,
            parallelism = 4,
            outputLength = 32,
            secret = ByteArray(8) { 0x03 },
            associatedData = ByteArray(12) { 0x04 },
        )
        assertEquals(
            "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659",
            tag.toHexLower(),
        )
    }

    /** Made with `openssl kdf ... ARGON2ID`. The one in the RFC has only two blocks in each segment. */
    @Test
    fun longerSegmentsAreTheSameInOpenSsl() {
        fun hash(memoryKiB: Int, iterations: Int, lanes: Int, old: Boolean = false) = Argon2id.deriveKey(
            "password".encodeToByteArray(), "somesaltsomesalt".encodeToByteArray(), memoryKiB, iterations, lanes, addressesOfOldFiles = old,
        ).toHexLower()
        assertEquals("da0c28b45ad7774fb300526a8770c76839c0c5c52953c86b03fc2147d6b42ecd", hash(4_096, 1, 1))
        assertEquals("06fb80ed27de6ec202ddfe204b2eff122d6cebe86c11f68eb8264c6e5ff2fd28", hash(4_096, 3, 1))
        assertEquals("caf28acc48c75a149b51051279ab7a77215fa3272ed53e4eff36a186662e18bc", hash(4_096, 3, 4))
        assertEquals("994fcb6c81c052a09cff76b839be33a01140c1dc92ce13f5be8cf806a0bc977c", hash(8_192, 2, 3))
        assertEquals("c8513179dc66d3299882a851407944645a779baa8ff4f0c2eb8d17c2169781e4", hash(32_768, 3, 1))
        assertFalse(hash(4_096, 1, 1) == hash(4_096, 1, 1, old = true))
    }

    /** Written by the app before it followed the standard. */
    @Test
    fun aFileFromBeforeCanStillBeOpened() {
        val file = """{ "magic": "haydn.keybackup.v1", "version": 1, "kdf": "argon2id-v1", "memoryKiB": 4096, "iterations": 2, "parallelism": 2, "saltHex": "3fc03848c76909a39c73ea5c52647d3a", "ciphertextHex": "ae51348cd4342ee2622efd997787e7e23be0a1f11f50188fcb2dd4df6118c2037a8659630ef530d30a92e8efb9ccfcc9a568bcb060dc9682b4a24180375c97b3a73f79ca34bc178f6d8090b7887fd547a3499c1a53fdc518c6e3ad1631d639a89ecce43b66c651af70726be94448ec1085d98a02caf27366c6b2068243cc042d5537a49744da506d9482d9dac1df7b8eca72e71444a54936c4ccdf82fd7e6aadaa76215155915cb462f238cb19e6a374aefe59b88b2df0deea6c0717a9ce7d120453db0f38e699d48c120cb5322b80cdd01076b42a4ed52021ce8da4c727d1797d0032f7fdf557804733e2879d1ab96b0e4c59a6471bdfc03e0dc26f0ba41c6d8666967af2a3051f05d20d8519576fc473f97e080680d8eb569c5cb96fd1b0cd90039ddc791e20317ace244792e8453e9a561a34b90339248b6b3c5d9d7cefa449a5c2f8ed6ac458ce1ff08aee5d4caa0086597ecc3290d2734d0045d77dc6fb155884ad000b040ac03c4cf732971666369403c192a262e5b455e76ab232e0d2c443b58b4868ee101bb31162d509ffb93063afa9b92b9aaa2567a8ea93e8e37a0ba5c43c628e291c303c271c1b5b5705cf032705fc435dd67e1a7878e9145a4265a8d9f8027618dbc143cd5ba8b51c353770a2a90416ac4cf8e27905e9c3956ded19053cc692445c8b0699cea6e1c1521c47011664997a187aa537db4244f2eccf7bc2b953e87f327ddf492dc96a9f996e077879a7ee4e1526f80dc668a3f50467c9e2c8d7515ef71020bc7c954dfa57ede29057085e2b3dd617d7bd5f28a56346" }"""
        val opened = HaydnKeyBackup.importWithPassword(file, "an older password".toCharArray())
        assertEquals(Bip39.entropyToMnemonic(ByteArray(32) { it.toByte() }), opened.words)
        assertEquals("Ada" to listOf("https://a.example"), opened.displayName to opened.servers)

        val new = HaydnKeyBackup.exportWithPassword(opened.words, "a newer password".toCharArray(), memoryKiB = 4_096, iterations = 1)
        assertEquals(2, HaydnKeyBackup.inspectEnvelope(new).version)
        // The way of the older files must not open it.
        assertFailsWith<IllegalArgumentException> {
            HaydnKeyBackup.importWithPassword(new.replace("\"version\": 2", "\"version\": 1"), "a newer password".toCharArray())
        }
    }

    @Test
    fun rfc5869AppendixA1HkdfSha256VectorExactMatch() {
        val okm = RecoveryBackupCrypto.hkdfSha256(
            ikm = ByteArray(22) { 0x0b },
            salt = "000102030405060708090a0b0c".hexToBytes(),
            info = "f0f1f2f3f4f5f6f7f8f9".hexToBytes(),
            length = 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.toHexLower(),
        )
    }

    @Test
    fun layer1PasswordKeyBackupRoundTripZeroPlaintextLeakAndTamperRejection() {
        val words = Bip39.entropyToMnemonic(ByteArray(32) { (it * 5 + 3).toByte() })
        val pass = "correct-horse-battery-staple-99".toCharArray()
        lateinit var exported: String
        val exportDur = measureTime {
            exported = HaydnKeyBackup.exportWithPassword(
                words = words,
                passphrase = pass.copyOf(),
                displayName = "Alice Secret Name",
                createdAtMs = 1_766_000_000_000L,
            )
        }
        // Zero plaintext metadata outside AES-GCM ciphertext!
        assertFalse(exported.contains("Alice Secret Name"), "Display name must NEVER appear in plaintext")
        assertFalse(exported.contains(words.first()), "Recovery words must NEVER appear in plaintext")

        lateinit var imported: HaydnKeyBackup.DecryptedKeyBackup
        val importDur = measureTime {
            imported = HaydnKeyBackup.importWithPassword(exported, pass.copyOf())
        }
        assertEquals(words, imported.words)
        assertEquals("Alice Secret Name", imported.displayName)
        assertEquals(emptyList(), imported.servers)
        val withServers = HaydnKeyBackup.exportWithPassword(words, pass.copyOf(), servers = listOf("https://a.example"))
        assertFalse(withServers.contains("a.example"))
        assertEquals(listOf("https://a.example"), HaydnKeyBackup.importWithPassword(withServers, pass.copyOf()).servers)
        val many = List(2_000) { "https://$it.example" }
        val kept = HaydnKeyBackup.importWithPassword(HaydnKeyBackup.exportWithPassword(words, pass.copyOf(), servers = many), pass.copyOf()).servers
        assertTrue(kept.size > 100 && kept == many.take(kept.size), "a file that is saved can always be opened")
        println("[BACKUP BENCH] argon2id_32mib_export=${exportDur.inWholeMilliseconds}ms | import=${importDur.inWholeMilliseconds}ms")

        // Wrong password MUST fail closed
        assertFailsWith<IllegalArgumentException> {
            HaydnKeyBackup.importWithPassword(exported, "wrong-password-12345".toCharArray())
        }
        // Short password on export MUST be rejected
        assertFailsWith<IllegalArgumentException> {
            HaydnKeyBackup.exportWithPassword(words, "short".toCharArray())
        }
        // Tampered header (iterations changed -> AAD mismatch) MUST fail closed
        val tamperedHeader = exported.replace("\"iterations\": 3", "\"iterations\": 2")
        assertFailsWith<IllegalArgumentException> {
            HaydnKeyBackup.importWithPassword(tamperedHeader, pass.copyOf())
        }
        // Malicious DoS memory parameter (>128 MiB) MUST be rejected before Argon2 allocates!
        val dosEnvelope = exported.replace("\"memoryKiB\": 32768", "\"memoryKiB\": 2097152")
        assertFailsWith<IllegalArgumentException> {
            HaydnKeyBackup.importWithPassword(dosEnvelope, pass.copyOf())
        }
    }

    @Test
    fun layer1PasskeyPrfKeyBackupRoundTripAndWrongSecretRejection() {
        runBlocking {
            val words = Bip39.entropyToMnemonic(ByteArray(32) { (it + 77).toByte() })
            val hwSecret = ByteArray(32) { (0x90 + it).toByte() }
            val exported = HaydnKeyBackup.exportWithPasskeyPrf(
                words = words,
                prfDeriver = HaydnKeyBackup.PasskeyPrfKeyDeriver { hwSecret.copyOf() },
                displayName = "Passkey User",
            )
            assertEquals(HaydnKeyBackup.KDF_PASSKEY_PRF, HaydnKeyBackup.inspectEnvelope(exported).kdf)
            val imported = HaydnKeyBackup.importWithPasskeyPrf(
                rawJson = exported,
                prfDeriver = HaydnKeyBackup.PasskeyPrfKeyDeriver { hwSecret.copyOf() },
            )
            assertEquals(words, imported.words)
            assertEquals("Passkey User", imported.displayName)

            // Wrong PRF output MUST fail closed
            assertFailsWith<IllegalArgumentException> {
                HaydnKeyBackup.importWithPasskeyPrf(
                    rawJson = exported,
                    prfDeriver = HaydnKeyBackup.PasskeyPrfKeyDeriver { ByteArray(32) { 0x11 } },
                )
            }
        }
    }

    @Test
    fun aDamagedBackupFileLeavesNoKeyBehind() {
        val key = ByteArray(32) { 5 }
        val file = HaydnKeyBackup.KeyBackupEnvelope(kdf = "x", saltHex = "00".repeat(16), ciphertextHex = "not hex")
        assertFailsWith<IllegalArgumentException> { HaydnKeyBackup.decryptWithKek(file, key) }
        assertContentEquals(ByteArray(32), key)
    }

    @Test
    fun layer2RecoveryDirectoryFixed16KiBSizeAadBindingAndSubkeyDeterminism() {
        val seed = ByteArray(64) { (it * 3 + 1).toByte() }
        val keys1 = RecoveryBackupCrypto.deriveSubkeys(seed)
        val keys2 = RecoveryBackupCrypto.deriveSubkeys(seed)
        assertContentEquals(keys1.dirKey, keys2.dirKey)
        assertEquals(keys1.dirSlotIdHex, keys2.dirSlotIdHex)
        assertContentEquals(keys1.archiveKey, keys2.archiveKey)
        assertEquals(keys1.archiveManifestSlotIdHex, keys2.archiveManifestSlotIdHex)
        assertFalse(keys1.dirSlotIdHex == keys1.archiveManifestSlotIdHex)

        val acct = "aa".repeat(32)
        val smallDir = RecoveryDirectoryPayload(
            revision = 1,
            updatedAtMs = 1_766_000_000_000L,
            displayName = "Alice",
            relayUrls = listOf("http://127.0.0.1:8787"),
            contacts = listOf(
                RecoveryContactEntry("g1", "bb".repeat(32), "Bob", "http://127.0.0.1:8787", isOwner = true),
            ),
        )
        val biggerDir = smallDir.copy(
            revision = 2,
            contacts = List(20) { idx ->
                RecoveryContactEntry("g$idx", "cc".repeat(32), "Contact #$idx", "http://127.0.0.1:8787")
            },
        )
        val ct1 = RecoveryBackupCrypto.sealDirectory(keys1.dirKey, acct, keys1.dirSlotIdHex, smallDir)
        val ct2 = RecoveryBackupCrypto.sealDirectory(keys1.dirKey, acct, keys1.dirSlotIdHex, biggerDir)

        // Fixed-size size-hiding invariant: 1 contact and 20 contacts produce IDENTICAL wire size!
        assertEquals(RecoveryBackupCrypto.DIRECTORY_BUCKET_BYTES + 28, ct1.size)
        assertEquals(ct1.size, ct2.size)

        val opened = RecoveryBackupCrypto.openDirectory(keys1.dirKey, acct, keys1.dirSlotIdHex, 2, ct2)
        assertEquals(biggerDir, opened)

        // Wrong revision AAD MUST fail closed (anti-rollback binding)
        assertFailsWith<Throwable> {
            RecoveryBackupCrypto.openDirectory(keys1.dirKey, acct, keys1.dirSlotIdHex, 1, ct2)
        }
        // Wrong account AAD MUST fail closed
        assertFailsWith<Throwable> {
            RecoveryBackupCrypto.openDirectory(keys1.dirKey, "ff".repeat(32), keys1.dirSlotIdHex, 2, ct2)
        }
        keys1.zeroize()
        keys2.zeroize()
    }

    @Test
    fun aLongContactListGoesOnInFurtherPages() {
        val keys = RecoveryBackupCrypto.deriveSubkeys(ByteArray(64) { it.toByte() })
        val acct = "aa".repeat(32)
        val many = RecoveryDirectoryPayload(
            revision = 3, updatedAtMs = 1L, displayName = "Ada", spaces = listOf(RecoverySpaceEntry("sp-1", "http://127.0.0.1:8788")),
            contacts = List(250) { RecoveryContactEntry(it.toString().padStart(64, '0'), "cc".repeat(32), "Contact $it", "http://127.0.0.1:8787", createdAtMs = it.toLong()) },
        )
        val pages = RecoveryBackupCrypto.splitDirectory(many)
        assertTrue(pages.size in 2..RecoveryBackupCrypto.MAX_DIRECTORY_PAGES)
        assertEquals(pages.size, pages.first().pages)
        val opened = pages.mapIndexed { page, content ->
            val slot = RecoveryBackupCrypto.directoryPageSlotId(keys.dirKey, page)
            val size = if (page == 0) RecoveryBackupCrypto.DIRECTORY_BUCKET_BYTES else RecoveryBackupCrypto.DIRECTORY_FURTHER_BUCKET_BYTES
            val sealed = RecoveryBackupCrypto.sealDirectory(keys.dirKey, acct, slot, content, size)
            assertEquals(size + 28, sealed.size)
            RecoveryBackupCrypto.openDirectory(keys.dirKey, acct, slot, 3, sealed)
        }
        assertEquals(many.contacts.toSet(), opened.flatMap { it.contacts }.toSet())
        assertEquals("Ada", opened.first().displayName)
        assertEquals(keys.dirSlotIdHex, RecoveryBackupCrypto.directoryPageSlotId(keys.dirKey, 0))
        assertEquals(listOf(many.copy(contacts = many.contacts.take(3))), RecoveryBackupCrypto.splitDirectory(many.copy(contacts = many.contacts.take(3))))

        val tooMany = many.copy(contacts = List(2_000) { many.contacts[0].copy(conversationId = "$it", createdAtMs = it.toLong()) })
        val kept = RecoveryBackupCrypto.splitDirectory(tooMany)
        assertEquals(RecoveryBackupCrypto.MAX_DIRECTORY_PAGES, kept.size)
        assertTrue(kept.flatMap { it.contacts }.any { it.conversationId == "1999" })
        assertTrue(kept.flatMap { it.contacts }.none { it.conversationId == "0" })
        keys.zeroize()
    }

    @Test
    fun directoryKeepsNewestChatsAndSpacesWhenItIsFull() {
        val keys = RecoveryBackupCrypto.deriveSubkeys(ByteArray(64) { it.toByte() })
        val acct = "aa".repeat(32)
        val full = RecoveryDirectoryPayload(
            revision = 1,
            updatedAtMs = 1L,
            contacts = List(120) { i ->
                RecoveryContactEntry("g$i", "cc".repeat(32), "Contact $i", "http://127.0.0.1:8787", archived = i >= 110, createdAtMs = i.toLong())
            },
            spaces = listOf(RecoverySpaceEntry("sp-1", "http://127.0.0.1:8788")),
        )
        val sealed = RecoveryBackupCrypto.sealDirectory(keys.dirKey, acct, keys.dirSlotIdHex, full)
        assertEquals(RecoveryBackupCrypto.DIRECTORY_BUCKET_BYTES + 28, sealed.size)
        val opened = RecoveryBackupCrypto.openDirectory(keys.dirKey, acct, keys.dirSlotIdHex, 1, sealed)
        assertEquals(full.spaces, opened.spaces)
        assertTrue(opened.contacts.size > 40)
        assertTrue(opened.contacts.none { it.archived })
        assertEquals("g109", opened.contacts.last().conversationId)
        assertEquals(opened.contacts, full.contacts.filterNot { it.archived }.takeLast(opened.contacts.size))
        keys.zeroize()
    }

    @Test
    fun layer3ArchiveChunksFixed64KiBSizePerChunkKeysAndManifestRoundTrip() {
        val seed = ByteArray(64) { (it * 7 + 9).toByte() }
        val keys = RecoveryBackupCrypto.deriveSubkeys(seed)
        val acct = "dd".repeat(32)
        val msgs = List(120) { i ->
            ArchivedTextMessage(
                conversationId = "chat-1",
                eventIdHex = (i + 1).toString(16).padStart(32, '0'),
                fromMe = (i % 2 == 0),
                senderName = if (i % 2 == 0) null else "Bob",
                text = "Encrypted archive message #$i — private text",
                createdAtMs = 1_766_000_000_000L + i * 1_000L,
            )
        }
        val batches = RecoveryBackupCrypto.batchMessagesForChunks(msgs)
        assertTrue(batches.isNotEmpty())

        val refs = mutableListOf<ArchiveChunkRef>()
        val store = mutableMapOf<String, ByteArray>()
        val dur = measureTime {
            for (batch in batches) {
                val objId = PlatformCrypto.randomBytes(32).toHexLower()
                val (ct, sha) = RecoveryBackupCrypto.sealArchiveChunk(
                    archiveKey = keys.archiveKey,
                    accountIdHex = acct,
                    chunkObjectIdHex = objId,
                    chunk = ArchiveChunkPayload(messages = batch),
                )
                assertEquals(RecoveryBackupCrypto.ARCHIVE_CHUNK_BUCKET_BYTES + 28, ct.size)
                store[objId] = ct
                refs += ArchiveChunkRef(
                    objectIdHex = objId,
                    sha256Hex = sha,
                    messageCount = batch.size,
                    minCreatedAtMs = batch.minOf { it.createdAtMs },
                    maxCreatedAtMs = batch.maxOf { it.createdAtMs },
                )
            }
            val manifest = ArchiveManifestPayload(
                revision = 1,
                updatedAtMs = 1_766_000_120_000L,
                chunks = refs,
            )
            val mCt = RecoveryBackupCrypto.sealArchiveManifest(
                archiveKey = keys.archiveKey,
                accountIdHex = acct,
                slotIdHex = keys.archiveManifestSlotIdHex,
                manifest = manifest,
            )
            assertEquals(RecoveryBackupCrypto.ARCHIVE_MANIFEST_BUCKET_BYTES + 28, mCt.size)
            val openedManifest = RecoveryBackupCrypto.openArchiveManifest(
                archiveKey = keys.archiveKey,
                accountIdHex = acct,
                slotIdHex = keys.archiveManifestSlotIdHex,
                revision = 1,
                ciphertext = mCt,
            )
            assertEquals(manifest, openedManifest)

            val recovered = openedManifest.chunks.flatMap { ref ->
                RecoveryBackupCrypto.openArchiveChunk(
                    archiveKey = keys.archiveKey,
                    accountIdHex = acct,
                    chunkObjectIdHex = ref.objectIdHex,
                    expectedSha256Hex = ref.sha256Hex,
                    ciphertext = store[ref.objectIdHex]!!,
                ).messages
            }
            assertEquals(msgs, recovered)
        }
        println("[BACKUP BENCH] archive_120_msgs_seal_and_restore=${dur.inWholeMilliseconds}ms")

        // Swapping chunk ciphertext to another objectId MUST fail SHA-256 + AAD!
        val firstRef = refs.first()
        val wrongId = "ee".repeat(32)
        assertFailsWith<Throwable> {
            RecoveryBackupCrypto.openArchiveChunk(
                archiveKey = keys.archiveKey,
                accountIdHex = acct,
                chunkObjectIdHex = wrongId,
                expectedSha256Hex = firstRef.sha256Hex,
                ciphertext = store[firstRef.objectIdHex]!!,
            )
        }
        keys.zeroize()
    }
}
