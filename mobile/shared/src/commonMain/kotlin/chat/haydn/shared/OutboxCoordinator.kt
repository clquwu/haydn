package chat.haydn.shared

/**
 * Pure KMP crash-safe monotonic outbox coordinator (mirrors `core/haydn-core/src/outbox.rs`).
 * Guarantees:
 * - Positive, strictly monotonic sequence allocation per conversation/device.
 * - Immutable payload bytes persisted before submitting to the checked send path.
 * - Immediate quarantine on audience/revocation rejection (zero sends to revoked devices).
 * - Contiguous resolved-prefix retirement before the 4,096 unretired operation cap.
 */
class OutboxCoordinator(
    private var nextSequence: Long = 1L,
    private var retiredThrough: Long = 0L,
) {
    init {
        // Audit Codex R9-L02: enforce constructor invariants so initial sequence numbering
        // has no arbitrary gaps relative to the retired watermark!
        require(retiredThrough >= 0L) { "retiredThrough must be >= 0" }
        require(nextSequence == retiredThrough + 1L) {
            "nextSequence ($nextSequence) must start strictly at retiredThrough + 1 (${retiredThrough + 1L})"
        }
    }
    sealed class Status {
        data object Queued : Status()
        data class PreparedPendingUpload(val messageIdHex: String) : Status()
        data class Uploaded(val messageIdHex: String) : Status()
        data object Abandoned : Status()
        data class Quarantined(val reason: String, val messageIdHex: String? = null) : Status()
    }

    data class Entry(
        val sequence: Long,
        val payloadBytes: ByteArray,
        val status: Status,
    )

    private val entries = linkedMapOf<Long, Entry>()

    val unretiredCount: Int get() = entries.size
    val currentRetiredWatermark: Long get() = retiredThrough

    fun enqueue(event: HaydnEvent): Entry {
        check(entries.size < HaydnConstants.MAX_UNRETIRED_SENDS) {
            "Outbox capacity paused at ${HaydnConstants.MAX_UNRETIRED_SENDS} unretired sends"
        }
        val bytes = event.encode()
        val seq = nextSequence++
        val entry = Entry(sequence = seq, payloadBytes = bytes.copyOf(), status = Status.Queued)
        entries[seq] = entry
        return entry.copy(payloadBytes = entry.payloadBytes.copyOf())
    }

    /** Audit R8-L04: return a defensive copy of `payloadBytes` so callers cannot mutate immutable journal bytes! */
    fun entry(sequence: Long): Entry? =
        entries[sequence]?.let { it.copy(payloadBytes = it.payloadBytes.copyOf()) }

    fun markPrepared(sequence: Long, messageIdHex: String) {
        update(sequence) { it.copy(status = Status.PreparedPendingUpload(messageIdHex)) }
    }

    fun markUploaded(sequence: Long, messageIdHex: String) {
        update(sequence) { it.copy(status = Status.Uploaded(messageIdHex)) }
    }

    fun markQuarantined(sequence: Long, reason: String, messageIdHex: String? = null) {
        update(sequence) { it.copy(status = Status.Quarantined(reason, messageIdHex)) }
    }

    fun quarantineAllPending(reason: String): Int {
        var count = 0
        for ((seq, entry) in entries.entries.toList()) {
            when (val s = entry.status) {
                is Status.Queued -> {
                    entries[seq] = entry.copy(status = Status.Quarantined(reason, null))
                    count++
                }
                is Status.PreparedPendingUpload -> {
                    entries[seq] = entry.copy(status = Status.Quarantined(reason, s.messageIdHex))
                    count++
                }
                else -> Unit
            }
        }
        return count
    }

    /**
     * Compute the highest contiguous sequence eligible for `retire_sends(through)`.
     * Audit Codex R9-L02: requires strict numeric adjacency (`seq == expectedNext`) starting at
     * `retiredThrough + 1` so gaps can never be silently retired across.
     */
    fun computeRetirableWatermark(): Long? {
        var watermark: Long? = null
        var expectedNext = retiredThrough + 1L
        for ((seq, entry) in entries) {
            if (seq != expectedNext) {
                break
            }
            if (entry.status is Status.Uploaded || entry.status is Status.Abandoned) {
                watermark = seq
                expectedNext = seq + 1L
            } else {
                break
            }
        }
        return watermark
    }

    /**
     * Commit local retirement AFTER the underlying SDK `retire_sends(through)` succeeds.
     * Audit R8-L04: enforce `through` stays within the computed contiguous resolved prefix!
     */
    fun commitRetirement(through: Long) {
        require(through >= retiredThrough) { "Watermark must be monotonic" }
        if (through > retiredThrough) {
            val maxRetirable = computeRetirableWatermark()
            require(maxRetirable != null && through <= maxRetirable) {
                "Refusing to retire sequence $through beyond contiguous resolved prefix ($maxRetirable)"
            }
        }
        retiredThrough = through
        entries.keys.removeAll { it <= through }
    }

    private fun update(sequence: Long, transform: (Entry) -> Entry) {
        val current = requireNotNull(entries[sequence]) { "Unknown outbox sequence $sequence" }
        entries[sequence] = transform(current)
    }
}
