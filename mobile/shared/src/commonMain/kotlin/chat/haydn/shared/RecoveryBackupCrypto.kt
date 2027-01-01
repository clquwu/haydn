package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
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
 *   16 KiB (up to 48 chunks) or 64 KiB padded encrypted manifest slot.
 */
object RecoveryBackupCrypto {
    const val DIRECTORY_BUCKET_BYTES: Int = 16_384
    /**
     * For the pages after the first, which all have the same size: the smallest one that the list fits into. So a server only
     * sees about how long a list is. With 28 bytes of encryption, the last one is the most that a server takes.
     */
    val DIRECTORY_FURTHER_BUCKETS: List<Int> = listOf(32, 64, 128, 256).map { it * 1024 - 28 }
    const val ARCHIVE_MANIFEST_BUCKET_BYTES: Int = 65_536
    const val LEGACY_ARCHIVE_MANIFEST_BUCKET_BYTES: Int = 16_384
    const val SMALL_ARCHIVE_MANIFEST_CHUNKS: Int = 48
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
        val whole = toBytes(payload)
        val raw = if (whole.size <= bucketBytes - 4) whole else toBytes(splitDirectory(payload, maxPages = 1).first())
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

    private const val FIRST_PAGE_SPACES_BYTES = 8_000

    /**
     * Where page [page] of a long directory is. The first one always has the same place. The
     * others have two places, [set] 0 and 1, so that a new directory never overwrites the one that still counts.
     */
    fun directoryPageSlotId(dirKey: ByteArray, page: Int, set: Int = 0): String {
        val name = if (page == 0) "" else ".page$page" + if (set == 0) "" else ".set$set"
        return hmacSha256(dirKey, "haydn.recovery.dir.slot.v1$name".encodeToByteArray()).toHexLower()
    }

    /**
     * A directory has a fixed size, so a long chat list goes on in further pages. Each chat has room for its number and who it
     * is with, and a group for who made it with which phone, before any chat gets more. Then come the names, the secrets of
     * letterboxes, and the names of the people in groups. Private chats come first, then groups, then archived chats, each with
     * the newest first. Groups without a message come last, because a contact can start many of them. What still doesn't fit
     * on the last page is left out, so the backup never stops updating.
     */
    fun splitDirectory(payload: RecoveryDirectoryPayload, maxPages: Int = MAX_DIRECTORY_PAGES): List<RecoveryDirectoryPayload> {
        val chats = payload.contacts.map(::Chat)
        val order = chats.indices.sortedWith(
            compareBy(
                { chats[it].whole.isGroup && chats[it].whole.createdAtMs == 0L },
                { chats[it].whole.archived }, { chats[it].whole.isGroup },
                { -chats[it].whole.createdAtMs }, { -it },
            ),
        )
        // How much each chat gets if the first so many wishes are granted. Everything, if everything fits.
        val wishes = listOf(NAMED, WITH_ACCOUNT, WITH_LETTERBOX, WHOLE).flatMap { part -> order.map { it to part } }
        fun pages(granted: Int, further: Int = DIRECTORY_FURTHER_BUCKETS.last()): Packed {
            val parts = IntArray(chats.size)
            for (i in 0 until granted) parts[wishes[i].first] = wishes[i].second
            return split(payload, order, maxPages, further) { chats[it].size(parts[it]) to parts[it] }
        }
        val whole = DIRECTORY_FURTHER_BUCKETS.firstNotNullOfOrNull { size -> pages(wishes.size, size).takeIf { it.isWhole } }
        var best = whole ?: pages(0)
        if (whole == null) {
            var fits = 0
            var tooMany = wishes.size
            while (best.isWhole && tooMany - fits > 1) {
                val middle = (fits + tooMany) / 2
                val next = pages(middle)
                if (next.isWhole) { fits = middle; best = next } else tooMany = middle
            }
        }
        return best.pages.mapIndexed { i, page ->
            val head = if (i == 0) payload.copy(contacts = emptyList(), spaces = emptyList(), pages = best.pages.size) else furtherHead(payload)
            head.copy(contacts = page.chats.sortedBy { it.first }.map { (chat, part) -> chats[chat].with(part) }, spaces = page.spaces)
        }
    }

    /** A chat with more and more of what is known about it, and how much room that takes. */
    private class Chat(val whole: RecoveryContactEntry) {
        private val sizes = IntArray(WHOLE + 1)

        fun with(part: Int) = whole.copy(
            createdAtMs = 0L, title = if (part >= NAMED) whole.title else "", goesOn = if (part >= WITH_ACCOUNT) whole.goesOn else null,
            letterbox = if (part >= WITH_LETTERBOX) whole.letterbox else "", memberNames = if (part >= WHOLE) whole.memberNames else emptyList(),
        )

        fun size(part: Int): Int {
            if (sizes[part] == 0) sizes[part] = DirectoryPage.sizeOf(with(part))
            return sizes[part]
        }
    }

    private const val NAMED = 1
    private const val WITH_ACCOUNT = 2
    private const val WITH_LETTERBOX = 3
    private const val WHOLE = 4

    /** One page: its Spaces, and which chats it has with how much of each. */
    private class PackedPage(val spaces: List<RecoverySpaceAccount>, val chats: List<Pair<Int, Int>>)

    private class Packed(val pages: List<PackedPage>, val isWhole: Boolean)

    private fun furtherHead(payload: RecoveryDirectoryPayload) = RecoveryDirectoryPayload(revision = payload.revision, updatedAtMs = payload.updatedAtMs, writer = payload.writer)

    /** The size for the further ones of these [pages]. */
    fun furtherBucket(pages: List<RecoveryDirectoryPayload>): Int =
        pages.drop(1).maxOfOrNull { toBytes(it).size }.let { most -> DIRECTORY_FURTHER_BUCKETS.first { (most ?: 0) <= it - 4 } }

    private fun split(payload: RecoveryDirectoryPayload, order: List<Int>, maxPages: Int, further: Int, chat: (Int) -> Pair<Int, Int>): Packed {
        // Room for any number, so that the next revision leaves out the same contacts as this one.
        fun sizeOf(head: RecoveryDirectoryPayload) = json.encodeToString(head.copy(revision = Long.MAX_VALUE, updatedAtMs = Long.MAX_VALUE)).encodeToByteArray().size
        val pages = mutableListOf<PackedPage>()
        var next = 0
        var nextSpace = 0
        var skipped = 0
        while (pages.isEmpty() || ((next < order.size || nextSpace < payload.spaces.size) && pages.size < maxPages)) {
            val isFirst = pages.isEmpty()
            val head = if (isFirst) payload.copy(contacts = emptyList(), spaces = emptyList(), pages = maxPages) else furtherHead(payload)
            var room = (if (isFirst) DIRECTORY_BUCKET_BYTES else further) - 4 - DirectoryPage.FRAME_BYTES - sizeOf(head)
            // The first page keeps room for contacts, because it is the one that every server has to have.
            val leave = if (isFirst) (room - FIRST_PAGE_SPACES_BYTES).coerceAtLeast(0) else 0
            val firstSpace = nextSpace
            val hubs = LinkedHashSet<String>()
            fun addresses(servers: List<String>) = DirectoryPage.sizeOfNew(servers, hubs)
            while (nextSpace < payload.spaces.size) {
                val size = DirectoryPage.sizeOf(payload.spaces[nextSpace], hubs)
                if (size > room - leave) break
                room -= size
                hubs += payload.spaces[nextSpace++].hubs
            }
            val here = mutableListOf<Pair<Int, Int>>()
            while (next < order.size) {
                val (own, part) = chat(order[next])
                val servers = if (part >= WITH_ACCOUNT) payload.contacts[order[next]].goesOn?.servers.orEmpty() else emptyList()
                val size = own + addresses(servers)
                if (size > room) break
                room -= size
                hubs += servers
                here += order[next++] to part
            }
            // One entry too big for a page of its own is skipped.
            if (here.isEmpty() && nextSpace == firstSpace && !isFirst) {
                next++
                skipped++
            }
            pages += PackedPage(payload.spaces.subList(firstSpace, nextSpace), here)
        }
        return Packed(pages, isWhole = next == order.size && nextSpace == payload.spaces.size && skipped == 0)
    }

    internal fun toBytes(payload: RecoveryDirectoryPayload): ByteArray = DirectoryPage.write(
        json.encodeToString(payload.copy(contacts = emptyList(), spaces = emptyList())).encodeToByteArray(), payload.spaces, payload.contacts,
    )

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
            unpadFixedBucket(padded, if (padded.size in DIRECTORY_FURTHER_BUCKETS) padded.size else DIRECTORY_BUCKET_BYTES)
        } finally {
            padded.fill(0)
        }
        val decoded = try {
            val (head, spaces, contacts) = DirectoryPage.read(raw)
            json.decodeFromString<RecoveryDirectoryPayload>(head.decodeToString()).copy(spaces = spaces, contacts = contacts)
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
        // Keep manifests up to 48 chunks in the 16 KiB bucket so older servers and smaller backups stay compact.
        val bucketBytes = if (manifest.chunks.size <= SMALL_ARCHIVE_MANIFEST_CHUNKS) {
            LEGACY_ARCHIVE_MANIFEST_BUCKET_BYTES
        } else {
            ARCHIVE_MANIFEST_BUCKET_BYTES
        }
        // The chunks go first. Of what was hidden and then of what was replaced, the newest that still fit.
        fun ArchiveManifestPayload.room() = bucketBytes - 4 - json.encodeToString(this).encodeToByteArray().size
        val bare = manifest.copy(hidden = emptyList(), replaced = emptyList())
        val withHidden = bare.copy(hidden = manifest.hidden.asReversed().fitting(bare.room()).asReversed())
        val raw = json.encodeToString(withHidden.copy(replaced = manifest.replaced.asReversed().fitting(withHidden.room()).asReversed())).encodeToByteArray()
        val padded = padToFixedBucket(raw, bucketBytes)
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
            unpadFixedBucket(
                padded,
                if (padded.size == LEGACY_ARCHIVE_MANIFEST_BUCKET_BYTES) LEGACY_ARCHIVE_MANIFEST_BUCKET_BYTES else ARCHIVE_MANIFEST_BUCKET_BYTES,
            )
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
    val archived: Boolean = false,
    /** Decides who comes first in a full list. It isn't saved there. */
    val createdAtMs: Long = 0L,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val isGroup: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val memberNames: List<String> = emptyList(),
    /** The account that made the group. After a restore, only that one can let this phone in again. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val maker: String = "",
    /** The phone that made it, see [MakerPhone]. Another one of the same account can belong to somebody who found the 24 words. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val makerPhone: String = "",
    /** The secret of the letterbox where this contact leaves news about their account, see [LetterboxKey]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val letterbox: String = "",
    /** What a restored phone goes on with. Null if the chat ended, or if the list has no room for it. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val goesOn: GoesOn? = null,
)

/**
 * The accounts of a chat, which stay the same when one of the two gets a new phone. For a group that the user made, only who
 * is in it. The keys of messages aren't in it: a restored phone makes new ones, because old ones must never be used twice.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GoesOn(
    /** The user's account, and its secret, see [AccountLock]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val account: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val locked: String = "",
    /** Where the chat is kept, the first one first. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val servers: List<String> = emptyList(),
    /** The other person's account in this chat. Empty for a group. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val side: String = "",
    /** Only for a group: the others in it, see [memberMark]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val members: List<String> = emptyList(),
    /** Only for a group: the number of its list of members. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val rosterNumber: Long = 0,
) {
    companion object {
        /** Enough to find somebody among the user's own chats. */
        fun memberMark(accountIdHex: String): String = accountIdHex.take(MARK_CHARS)
        const val MARK_CHARS = 16
    }
}

/** Tells whether a phone is the one that made a group. 16 bytes of a hash: nobody can make another phone that has the same. */
object MakerPhone {
    fun of(deviceIdHex: String): String =
        if (deviceIdHex.isEmpty()) "" else PlatformCrypto.sha256("haydn.group.maker|${deviceIdHex.lowercase()}".encodeToByteArray()).toHexLower().take(32)
}

/** What a [RecoveryContactEntry] says about a letterbox: its secret in hex. Later apps can add others, which look different. */
object LetterboxKey {
    /** Empty for one that this app doesn't know. */
    fun read(text: String): String = text.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }.orEmpty()
}

/**
 * The user's account in a Space. Its secret is all that a restored phone needs to be that member or owner again: the hubs
 * still have the membership, the role and the invite code. It is [locked], see [AccountLock]. The hub that is used comes first.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RecoverySpaceAccount(
    @SerialName("id") val spaceId: String,
    val account: String,
    val locked: String,
    val hubs: List<String>,
    /** The user isn't in it any more, but its hubs still know the account. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val left: Boolean = false,
    /** See [BetaSpace.isQuietFromSetup]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val quiet: Boolean = false,
)

/** A Space that is waiting to be opened again after a restore. */
@Serializable
data class RecoverySpaceEntry(
    val spaceId: String,
    val hubUrl: String,
    /** See [BetaSpace.isQuietFromSetup]. */
    val quiet: Boolean = false,
    /** All of its servers said that they don't know the Space, or that this account isn't in it. That ends nothing, because it can change. */
    val isNowhere: Boolean = false,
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
    /** They go on in the further pages, before the contacts. */
    val spaces: List<RecoverySpaceAccount> = emptyList(),
    /** Opens requests sent to this account's public username, including those sent while the phone was lost. */
    val usernameKeyPrivHex: String = "",
    val usernameKeyPubHex: String = "",
    /** The contacts go on in this many pages, see [RecoveryBackupCrypto.directoryPageSlotId]. */
    val pages: Int = 1,
    /** Which of the two sets those pages are in. */
    val pageSet: Int = 0,
    /** Two phones can use the same revision. This says which install wrote it, and the newest list it knew from each one. */
    val writer: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val seen: Map<String, Long> = emptyMap(),
    /** Accounts that the user blocked, 32 bytes each in base64. Only on the first page. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val blocked: String = "",
)

private const val MOST_BLOCKED_IN_DIRECTORY = 64

/** Up to the last 64 blocked account IDs, 32 bytes each, in base64 (at most 2,732 characters). */
@OptIn(ExperimentalEncodingApi::class)
internal fun blockedText(accounts: Collection<String>): String {
    val raw = accounts.mapNotNull { id ->
        id.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }?.hexToBytes()
    }.takeLast(MOST_BLOCKED_IN_DIRECTORY)
    if (raw.isEmpty()) return ""
    val out = ByteArray(raw.size * 32)
    raw.forEachIndexed { i, bytes -> bytes.copyInto(out, i * 32) }
    return Base64.encode(out)
}

/** Blocked accounts stored in the directory head, or empty if the text is not valid. */
@OptIn(ExperimentalEncodingApi::class)
internal fun RecoveryDirectoryPayload.blockedAccounts(): Set<String> {
    if (blocked.isEmpty()) return emptySet()
    val bytes = runCatching { Base64.decode(blocked) }.getOrNull() ?: return emptySet()
    if (bytes.isEmpty() || bytes.size % 32 != 0 || bytes.size > MOST_BLOCKED_IN_DIRECTORY * 32) return emptySet()
    return buildSet {
        var at = 0
        while (at < bytes.size) {
            add(bytes.copyOfRange(at, at + 32).toHexLower())
            at += 32
        }
    }
}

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
    /** False while a server may still have messages that this list misses. */
    val complete: Boolean = false,
    /** Up to which list everything is in this one, if it isn't [complete]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val completeUpTo: Long = 0L,
    /** As in [RecoveryDirectoryPayload]: which install wrote it, and the newest list from each one that is part of it. */
    val writer: String,
    val seen: Map<String, Long> = emptyMap(),
    /** Messages that the user hid. In the list of another phone, they can still be in some chunk. */
    val hidden: List<String> = emptyList(),
    /** Chunks whose messages are in newer ones since. Another phone that still has them on its list takes them off. */
    val replaced: List<String> = emptyList(),
)
