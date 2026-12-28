package chat.haydn.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Layer 2 & Layer 3 Zero-Knowledge Backup & Restore Cryptography (pure KMP `commonMain`).
 *
 * - RFC 5869 HKDF-SHA256 & HMAC-SHA256 derived deterministically from the 64-byte BIP39 root seed.
 * - Layer 2 Encrypted Recovery Directory: fixed-size 16 KiB padded plaintext bucket sealed with
 *   AES-256-GCM + AAD binding `(accountIdHex, slotIdHex, revision)`.
 * - Layer 3 Encrypted Message Archive (on unless the user turns it off): fixed-size 64 KiB padded text chunks with unique
 *   per-chunk keys `HKDF-SHA256(archiveKey, chunkObjectIdHex, "haydn.archive.chunk.v1")` +
 *   16 KiB padded encrypted manifest slot.
 */
object RecoveryBackupCrypto {
    const val DIRECTORY_BUCKET_BYTES: Int = 16_384
    /** For every page after the first. With 28 bytes of encryption, this is the most that a server takes. */
    const val DIRECTORY_FURTHER_BUCKET_BYTES: Int = 32_740
    const val ARCHIVE_MANIFEST_BUCKET_BYTES: Int = 16_384
    const val ARCHIVE_CHUNK_BUCKET_BYTES: Int = 65_536

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // --- RFC 2104 HMAC-SHA256 & RFC 5869 HKDF-SHA256 ---

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val blockSize = 64
        val kPrime = ByteArray(blockSize)
        val iPad = ByteArray(blockSize + data.size)
        val oPad = ByteArray(blockSize + 32)
        try {
            if (key.size > blockSize) {
                val h = PlatformCrypto.sha256(key)
                h.copyInto(kPrime, 0)
                h.fill(0)
            } else {
                key.copyInto(kPrime, 0)
            }
            for (i in 0 until blockSize) {
                iPad[i] = (kPrime[i].toInt() xor 0x36).toByte()
                oPad[i] = (kPrime[i].toInt() xor 0x5c).toByte()
            }
            data.copyInto(iPad, blockSize)
            val inner = PlatformCrypto.sha256(iPad)
            try {
                inner.copyInto(oPad, blockSize)
                return PlatformCrypto.sha256(oPad)
            } finally {
                inner.fill(0)
            }
        } finally {
            kPrime.fill(0)
            iPad.fill(0)
            oPad.fill(0)
        }
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32)) { "Invalid HKDF length: $length" }
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        try {
            var pos = 0
            var counter = 1
            while (pos < length) {
                val input = ByteArray(t.size + info.size + 1)
                t.copyInto(input, 0)
                info.copyInto(input, t.size)
                input[t.size + info.size] = counter.toByte()
                val nextT = hmacSha256(prk, input)
                input.fill(0)
                t.fill(0)
                t = nextT
                val take = minOf(t.size, length - pos)
                t.copyInto(out, pos, 0, take)
                pos += take
                counter++
            }
            return out
        } finally {
            prk.fill(0)
            t.fill(0)
        }
    }

    /** Deterministic subkeys derived from the 64-byte BIP39 root seed (zeroized after sealing). */
    class RecoverySubkeys(
        val dirKey: ByteArray,
        val dirSlotIdHex: String,
        val archiveKey: ByteArray,
        val archiveManifestSlotIdHex: String,
    ) {
        fun zeroize() {
            dirKey.fill(0)
            archiveKey.fill(0)
        }
    }

    fun deriveSubkeys(rootSeed64: ByteArray): RecoverySubkeys {
        require(rootSeed64.size == 64) { "Root seed must be 64 bytes" }
        val dirKey = hkdfSha256(
            ikm = rootSeed64,
            salt = "haydn.recovery.v1".encodeToByteArray(),
            info = "dir-key".encodeToByteArray(),
            length = 32,
        )
        val dirSlotIdHex = hmacSha256(dirKey, "haydn.recovery.dir.slot.v1".encodeToByteArray()).toHexLower()
        val archiveKey = hkdfSha256(
            ikm = rootSeed64,
            salt = "haydn.archive.v1".encodeToByteArray(),
            info = "archive-key".encodeToByteArray(),
            length = 32,
        )
        val archiveManifestSlotIdHex =
            hmacSha256(archiveKey, "haydn.archive.manifest.slot.v1".encodeToByteArray()).toHexLower()
        return RecoverySubkeys(
            dirKey = dirKey,
            dirSlotIdHex = dirSlotIdHex,
            archiveKey = archiveKey,
            archiveManifestSlotIdHex = archiveManifestSlotIdHex,
        )
    }

    fun deriveArchiveChunkKey(archiveKey: ByteArray, chunkObjectIdHex: String): ByteArray {
        require(archiveKey.size == 32) { "Archive key must be 32 bytes" }
        require(chunkObjectIdHex.length == 64) { "Chunk object ID must be 64 hex chars" }
        return hkdfSha256(
            ikm = archiveKey,
            salt = chunkObjectIdHex.encodeToByteArray(),
            info = "haydn.archive.chunk.v1".encodeToByteArray(),
            length = 32,
        )
    }

    // --- Fixed-Size Bucket Padding (Zero-Knowledge Size-Hiding) ---

    internal fun padToFixedBucket(payload: ByteArray, bucketBytes: Int): ByteArray {
        require(bucketBytes >= 64) { "Bucket too small" }
        require(payload.size <= bucketBytes - 4) {
            "Payload (${payload.size} B) exceeds fixed bucket capacity (${bucketBytes - 4} B)"
        }
        val out = ByteArray(bucketBytes)
        val len = payload.size
        out[0] = ((len ushr 24) and 0xFF).toByte()
        out[1] = ((len ushr 16) and 0xFF).toByte()
        out[2] = ((len ushr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        payload.copyInto(out, 4)
        return out
    }

    internal fun unpadFixedBucket(bucket: ByteArray, expectedBucketBytes: Int): ByteArray {
        require(bucket.size == expectedBucketBytes) {
            "Unexpected padded bucket size (${bucket.size} vs $expectedBucketBytes)"
        }
        val len = ((bucket[0].toInt() and 0xFF) shl 24) or
            ((bucket[1].toInt() and 0xFF) shl 16) or
            ((bucket[2].toInt() and 0xFF) shl 8) or
            (bucket[3].toInt() and 0xFF)
        require(len in 1..(expectedBucketBytes - 4)) { "Invalid padded payload length: $len" }
        // Verify zero padding tail strictly
        for (i in (4 + len) until expectedBucketBytes) {
            require(bucket[i] == 0.toByte()) { "Corrupted non-zero padding byte in backup bucket" }
        }
        return bucket.copyOfRange(4, 4 + len)
    }

    // --- Layer 2: Recovery Directory ---

    fun directoryAad(accountIdHex: String, slotIdHex: String, revision: Long): ByteArray =
        "haydn.dir.v1|$accountIdHex|$slotIdHex|$revision".encodeToByteArray()

    fun sealDirectory(
        dirKey: ByteArray,
        accountIdHex: String,
        slotIdHex: String,
        payload: RecoveryDirectoryPayload,
        bucketBytes: Int = DIRECTORY_BUCKET_BYTES,
    ): ByteArray {
        require(dirKey.size == 32) { "Directory key must be 32 bytes" }
        require(payload.revision >= 1L) { "Directory revision must be >= 1" }
        val whole = json.encodeToString(payload).encodeToByteArray()
        val raw = if (whole.size <= bucketBytes - 4) whole
            else json.encodeToString(splitDirectory(payload, maxPages = 1).first()).encodeToByteArray()
        val padded = padToFixedBucket(raw, bucketBytes)
        try {
            return PlatformCrypto.aes256GcmEncrypt(
                key32 = dirKey,
                plaintext = padded,
                aad = directoryAad(accountIdHex, slotIdHex, payload.revision),
            )
        } finally {
            raw.fill(0)
            padded.fill(0)
        }
    }

    /** Two sets of further pages, the first page and the message backup's list use all 8 slots of an account. */
    const val MAX_DIRECTORY_PAGES: Int = 4
    /** Older apps wrote more, smaller pages. */
    const val MAX_OLD_DIRECTORY_PAGES: Int = 6

    /**
     * Where page [page] of a long directory is. The first one is in the slot that every version of the app knows. The
     * others have two places, [set] 0 and 1, so that a new directory never overwrites the one that still counts.
     */
    fun directoryPageSlotId(dirKey: ByteArray, page: Int, set: Int = 0): String {
        val name = if (page == 0) "" else ".page$page" + if (set == 0) "" else ".set$set"
        return hmacSha256(dirKey, "haydn.recovery.dir.slot.v1$name".encodeToByteArray()).toHexLower()
    }

    /**
     * A directory has a fixed size, so a long chat list goes on in further pages. Private chats come first, then groups,
     * then archived chats, each with the newest first. Groups without a message come last, because a contact can start
     * many of them. What doesn't fit on the last page is left out, so the backup never stops updating.
     */
    fun splitDirectory(payload: RecoveryDirectoryPayload, maxPages: Int = MAX_DIRECTORY_PAGES): List<RecoveryDirectoryPayload> {
        val order = payload.contacts.indices.sortedWith(
            compareBy(
                { payload.contacts[it].isGroup && payload.contacts[it].createdAtMs == 0L },
                { payload.contacts[it].archived }, { payload.contacts[it].isGroup },
                { -payload.contacts[it].createdAtMs }, { -it },
            ),
        )
        val sizes = payload.contacts.map { json.encodeToString(it).encodeToByteArray().size + 1 }
        // Room for any number, so that the next revision leaves out the same contacts as this one.
        fun sizeOf(head: RecoveryDirectoryPayload) = json.encodeToString(head.copy(revision = Long.MAX_VALUE)).encodeToByteArray().size
        val empty = payload.copy(contacts = emptyList())
        val pages = mutableListOf<RecoveryDirectoryPayload>()
        var next = 0
        while (pages.isEmpty() || (next < order.size && pages.size < maxPages)) {
            val head = if (pages.isEmpty()) empty.copy(pages = maxPages)
                else RecoveryDirectoryPayload(revision = payload.revision, updatedAtMs = payload.updatedAtMs, writer = payload.writer)
            var room = (if (pages.isEmpty()) DIRECTORY_BUCKET_BYTES else DIRECTORY_FURTHER_BUCKET_BYTES) - 4 - sizeOf(head)
            val first = next
            while (next < order.size && sizes[order[next]] <= room) room -= sizes[order[next++]]
            pages += head.copy(contacts = order.subList(first, next).sorted().map { payload.contacts[it] })
            // One entry too big for a page of its own is skipped.
            if (next == first && pages.size > 1) next++
        }
        return listOf(pages.first().copy(pages = pages.size)) + pages.drop(1)
    }

    fun openDirectory(
        dirKey: ByteArray,
        accountIdHex: String,
        slotIdHex: String,
        revision: Long,
        ciphertext: ByteArray,
    ): RecoveryDirectoryPayload {
        require(dirKey.size == 32) { "Directory key must be 32 bytes" }
        require(revision >= 1L) { "Directory revision must be >= 1" }
        val padded = PlatformCrypto.aes256GcmDecrypt(
            key32 = dirKey,
            nonceAndCiphertext = ciphertext,
            aad = directoryAad(accountIdHex, slotIdHex, revision),
        )
        val raw = try {
            unpadFixedBucket(padded, if (padded.size == DIRECTORY_FURTHER_BUCKET_BYTES) padded.size else DIRECTORY_BUCKET_BYTES)
        } finally {
            padded.fill(0)
        }
        val decoded = try {
            json.decodeFromString<RecoveryDirectoryPayload>(raw.decodeToString())
        } finally {
            raw.fill(0)
        }
        require(decoded.version == 1) { "Unsupported recovery directory version: ${decoded.version}" }
        require(decoded.revision == revision) { "Recovery directory revision mismatch" }
        return decoded
    }

    // --- Layer 3: Encrypted Message Archive ---

    fun archiveManifestAad(accountIdHex: String, slotIdHex: String, revision: Long): ByteArray =
        "haydn.archive.manifest.v1|$accountIdHex|$slotIdHex|$revision".encodeToByteArray()

    fun archiveChunkAad(accountIdHex: String, chunkObjectIdHex: String): ByteArray =
        "haydn.archive.chunk.v1|$accountIdHex|$chunkObjectIdHex".encodeToByteArray()

    fun sealArchiveChunk(
        archiveKey: ByteArray,
        accountIdHex: String,
        chunkObjectIdHex: String,
        chunk: ArchiveChunkPayload,
    ): Pair<ByteArray, String> {
        val chunkKey = deriveArchiveChunkKey(archiveKey, chunkObjectIdHex)
        val raw = json.encodeToString(chunk).encodeToByteArray()
        val padded = padToFixedBucket(raw, ARCHIVE_CHUNK_BUCKET_BYTES)
        try {
            val ct = PlatformCrypto.aes256GcmEncrypt(
                key32 = chunkKey,
                plaintext = padded,
                aad = archiveChunkAad(accountIdHex, chunkObjectIdHex),
            )
            val shaHex = PlatformCrypto.sha256(ct).toHexLower()
            return ct to shaHex
        } finally {
            chunkKey.fill(0)
            raw.fill(0)
            padded.fill(0)
        }
    }

    fun openArchiveChunk(
        archiveKey: ByteArray,
        accountIdHex: String,
        chunkObjectIdHex: String,
        expectedSha256Hex: String,
        ciphertext: ByteArray,
    ): ArchiveChunkPayload {
        val actualSha = PlatformCrypto.sha256(ciphertext).toHexLower()
        require(actualSha.equals(expectedSha256Hex, ignoreCase = true)) {
            "Encrypted archive chunk SHA-256 mismatch"
        }
        val chunkKey = deriveArchiveChunkKey(archiveKey, chunkObjectIdHex)
        val padded = try {
            PlatformCrypto.aes256GcmDecrypt(
                key32 = chunkKey,
                nonceAndCiphertext = ciphertext,
                aad = archiveChunkAad(accountIdHex, chunkObjectIdHex),
            )
        } finally {
            chunkKey.fill(0)
        }
        val raw = try {
            unpadFixedBucket(padded, ARCHIVE_CHUNK_BUCKET_BYTES)
        } finally {
            padded.fill(0)
        }
        val decoded = try {
            json.decodeFromString<ArchiveChunkPayload>(raw.decodeToString())
        } finally {
            raw.fill(0)
        }
        require(decoded.version == 1) { "Unsupported archive chunk version: ${decoded.version}" }
        return decoded
    }

    fun sealArchiveManifest(
        archiveKey: ByteArray,
        accountIdHex: String,
        slotIdHex: String,
        manifest: ArchiveManifestPayload,
    ): ByteArray {
        require(archiveKey.size == 32) { "Archive key must be 32 bytes" }
        require(manifest.revision >= 1L) { "Archive manifest revision must be >= 1" }
        // The chunks go first. Of what was hidden and then of what was replaced, the newest that still fit.
        fun ArchiveManifestPayload.room() = ARCHIVE_MANIFEST_BUCKET_BYTES - 4 - json.encodeToString(this).encodeToByteArray().size
        val bare = manifest.copy(hidden = emptyList(), replaced = emptyList())
        val withHidden = bare.copy(hidden = manifest.hidden.asReversed().fitting(bare.room()).asReversed())
        val raw = json.encodeToString(withHidden.copy(replaced = manifest.replaced.asReversed().fitting(withHidden.room()).asReversed())).encodeToByteArray()
        val padded = padToFixedBucket(raw, ARCHIVE_MANIFEST_BUCKET_BYTES)
        try {
            return PlatformCrypto.aes256GcmEncrypt(
                key32 = archiveKey,
                plaintext = padded,
                aad = archiveManifestAad(accountIdHex, slotIdHex, manifest.revision),
            )
        } finally {
            raw.fill(0)
            padded.fill(0)
        }
    }

    fun openArchiveManifest(
        archiveKey: ByteArray,
        accountIdHex: String,
        slotIdHex: String,
        revision: Long,
        ciphertext: ByteArray,
    ): ArchiveManifestPayload {
        require(archiveKey.size == 32) { "Archive key must be 32 bytes" }
        require(revision >= 1L) { "Archive manifest revision must be >= 1" }
        val padded = PlatformCrypto.aes256GcmDecrypt(
            key32 = archiveKey,
            nonceAndCiphertext = ciphertext,
            aad = archiveManifestAad(accountIdHex, slotIdHex, revision),
        )
        val raw = try {
            unpadFixedBucket(padded, ARCHIVE_MANIFEST_BUCKET_BYTES)
        } finally {
            padded.fill(0)
        }
        val decoded = try {
            json.decodeFromString<ArchiveManifestPayload>(raw.decodeToString())
        } finally {
            raw.fill(0)
        }
        require(decoded.version == 1) { "Unsupported archive manifest version: ${decoded.version}" }
        require(decoded.revision == revision) { "Archive manifest revision mismatch" }
        return decoded
    }

    /** How much of a chunk [messageBytes] can fill. Some is left for the JSON around them. */
    const val ARCHIVE_CHUNK_ROOM: Int = ARCHIVE_CHUNK_BUCKET_BYTES - 1024 - 64

    fun messageBytes(messages: List<ArchivedTextMessage>): Int = messages.sumOf { json.encodeToString(it).encodeToByteArray().size + 2 }

    /** Pack text messages into 64 KiB-safe batches without exceeding bucket capacity. */
    fun batchMessagesForChunks(messages: List<ArchivedTextMessage>): List<List<ArchivedTextMessage>> {
        if (messages.isEmpty()) return emptyList()
        val maxPayload = ARCHIVE_CHUNK_BUCKET_BYTES - 1024 // safety margin for JSON wrapper
        val batches = mutableListOf<List<ArchivedTextMessage>>()
        var current = mutableListOf<ArchivedTextMessage>()
        var estBytes = 64
        for (m in messages) {
            val itemBytes = json.encodeToString(m).encodeToByteArray().size + 2
            if (current.isNotEmpty() && estBytes + itemBytes > maxPayload) {
                batches += current
                current = mutableListOf()
                estBytes = 64
            }
            if (itemBytes <= maxPayload) {
                current += m
                estBytes += itemBytes
            }
        }
        if (current.isNotEmpty()) batches += current
        return batches
    }
}

/** As many of these addresses, from the first on, as fit into [bytes] of JSON. */
internal fun List<String>.fitting(bytes: Int): List<String> {
    var left = bytes
    return takeWhile { left -= it.encodeToByteArray().size + 3; left >= 0 }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RecoveryContactEntry(
    val conversationId: String,
    val peerAccountIdHex: String,
    val title: String,
    val originOperatorUrl: String = "",
    val isOwner: Boolean = false,
    val archived: Boolean = false,
    val createdAtMs: Long = 0L,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val isGroup: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val memberNames: List<String> = emptyList(),
)

/** Where to find a joined Space after a restore. The hub still holds the membership, role and invite code. */
@Serializable
data class RecoverySpaceEntry(
    val spaceId: String,
    val hubUrl: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RecoveryDirectoryPayload(
    val version: Int = 1,
    val revision: Long,
    val updatedAtMs: Long,
    val displayName: String = "",
    val relayUrls: List<String> = emptyList(),
    val contacts: List<RecoveryContactEntry> = emptyList(),
    val messageBackupEnabled: Boolean = true,
    val spaces: List<RecoverySpaceEntry> = emptyList(),
    /** Opens requests sent to this account's public username, including those sent while the phone was lost. */
    val usernameKeyPrivHex: String = "",
    val usernameKeyPubHex: String = "",
    /** The contacts go on in this many pages, see [RecoveryBackupCrypto.directoryPageSlotId]. */
    val pages: Int = 1,
    /** Which of the two sets those pages are in. */
    val pageSet: Int = 0,
    /** Hubs of Spaces that were left too, because deleting the account has to reach them. */
    val knownSpaceHubs: List<String> = emptyList(),
    /** Two phones can use the same revision. This says which install wrote it, and the newest list it knew from each one. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val writer: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val seen: Map<String, Long> = emptyMap(),
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ArchivedTextMessage(
    val conversationId: String,
    val eventIdHex: String,
    val fromMe: Boolean,
    val senderName: String? = null,
    val text: String,
    val replyToEventIdHex: String? = null,
    val replyPreviewText: String? = null,
    val createdAtMs: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val notSent: Boolean = false,
    /** Not everyone in the group had it. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sentToSome: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val editedAtMs: Long? = null,
)

@Serializable
data class ArchiveChunkPayload(
    val version: Int = 1,
    val messages: List<ArchivedTextMessage> = emptyList(),
)

@Serializable
data class ArchiveChunkRef(
    val objectIdHex: String,
    val sha256Hex: String,
    val messageCount: Int,
    val minCreatedAtMs: Long,
    val maxCreatedAtMs: Long,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ArchiveManifestPayload(
    val version: Int = 1,
    val revision: Long,
    val updatedAtMs: Long,
    val chunks: List<ArchiveChunkRef> = emptyList(),
    /** False while a server may still have messages that this list misses, and in lists from older versions. */
    val complete: Boolean = false,
    /** Up to which list everything is in this one, if it isn't [complete]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val completeUpTo: Long = 0L,
    /** As in [RecoveryDirectoryPayload]: which install wrote it, and the newest list from each one that is part of it. */
    val writer: String = "",
    val seen: Map<String, Long> = emptyMap(),
    /** Messages that the user hid. In the list of another phone, they can still be in some chunk. */
    val hidden: List<String> = emptyList(),
    /** Chunks whose messages are in newer ones since. Another phone that still has them on its list takes them off. */
    val replaced: List<String> = emptyList(),
)
