package chat.haydn.shared

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Independent server capabilities advertised by `GET /v1/health` (`haydn-nodes: docs/QUILIBRIUM-BETA-INFRA.md`).
 * Failure of one subsystem on Server 1 MUST NOT disable healthy subsystems on Server 1.
 */
enum class OperatorCapability {
    EDGE,
    QUIL_ANCHOR,
    SIA,
    TURN,
}

/**
 * Pure-KMP per-component operator health tracker and partial-failover selector across `[op1, op2, ...]`.
 *
 * - Updating from `/v1/health` updates each capability's readiness independently.
 * - A runtime `503` or transport failure on `(op1, SIA)` trips ONLY `op1.SIA`,
 *   leaving `op1.TURN`, `op1.QUIL_ANCHOR`, and `op1.EDGE` immediately usable.
 */
@OptIn(ExperimentalAtomicApi::class)
class OperatorFailoverPool(
    rawOperatorUrls: List<String>,
    private val failureCooldownMs: Long = 30_000L,
) {
    val operators: List<String> = rawOperatorUrls
        .map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }
        .distinct()

    private data class Slot(
        val advertisedHealthy: Boolean = true,
        val failedAtMs: Long? = null,
    ) {
        /** Not when the failure is far in the future: the phone's clock was set back. */
        fun coolingDown(nowMs: Long, cooldownMs: Long) = failedAtMs != null && nowMs - failedAtMs in -cooldownMs..<cooldownMs
        fun isHealthy(nowMs: Long, cooldownMs: Long) = advertisedHealthy && !coolingDown(nowMs, cooldownMs)
    }

    /** Also has servers of single chats, which are not among [operators]. Several requests use one pool at the same time, so each change replaces the whole map. */
    private val table = AtomicReference<Map<Pair<String, OperatorCapability>, Slot>>(emptyMap())

    private fun slot(op: String, cap: OperatorCapability): Slot = table.load()[op to cap] ?: Slot()

    private fun update(operatorUrl: String, cap: OperatorCapability, change: (Slot) -> Slot) {
        val norm = operatorUrl.trim().trimEnd('/')
        while (true) {
            val before = table.load()
            if (table.compareAndSet(before, before + ((norm to cap) to change(before[norm to cap] ?: Slot())))) return
        }
    }

    /** Apply a `/v1/health` snapshot for [operatorUrl] without affecting other operators. */
    fun applyHealth(operatorUrl: String, services: RelayServicesHealth, nowMs: Long = 0L) {
        fun advertise(cap: OperatorCapability, healthy: Boolean) = update(operatorUrl, cap) {
            it.copy(advertisedHealthy = healthy, failedAtMs = it.failedAtMs?.takeIf { _ -> !healthy || it.coolingDown(nowMs, failureCooldownMs) })
        }
        advertise(OperatorCapability.EDGE, services.edge)
        advertise(OperatorCapability.QUIL_ANCHOR, services.quilAnchor)
        advertise(OperatorCapability.SIA, services.sia)
        advertise(OperatorCapability.TURN, services.turn)
    }

    /** Record a 503 or transport failure for ONLY `(operatorUrl, capability)`. */
    fun recordFailure(operatorUrl: String, capability: OperatorCapability, nowMs: Long) =
        update(operatorUrl, capability) { it.copy(failedAtMs = nowMs) }

    /** Mark `(operatorUrl, capability)` healthy again after a successful response. */
    fun recordSuccess(operatorUrl: String, capability: OperatorCapability) = update(operatorUrl, capability) { Slot() }

    /** Return all operators currently healthy for [capability] (used for multi-TURN & dual voice mirroring). */
    fun healthyFor(capability: OperatorCapability, nowMs: Long): List<String> =
        operators.filter { slot(it, capability).isHealthy(nowMs, failureCooldownMs) }

    /** Also for a server that isn't among [operators]. */
    fun isHealthy(operatorUrl: String, capability: OperatorCapability, nowMs: Long): Boolean =
        slot(operatorUrl.trim().trimEnd('/'), capability).isHealthy(nowMs, failureCooldownMs)

    fun justFailed(operatorUrl: String, capability: OperatorCapability, nowMs: Long): Boolean =
        slot(operatorUrl.trim().trimEnd('/'), capability).coolingDown(nowMs, failureCooldownMs)

    /** Operators whose last request for [capability] didn't just fail, whatever they say about themselves. */
    fun withoutRecentFailure(capability: OperatorCapability, nowMs: Long): List<String> =
        operators.filterNot { slot(it, capability).coolingDown(nowMs, failureCooldownMs) }

    /**
     * Return operators ordered for failover on [capability]:
     * 1. Currently healthy operators first (in configured order)
     * 2. Remaining operators as last-resort fallback so a transient dual blip never permanently strands calls
     */
    fun orderedFor(capability: OperatorCapability, nowMs: Long): List<String> {
        val (healthy, degraded) = operators.partition {
            slot(it, capability).isHealthy(nowMs, failureCooldownMs)
        }
        return healthy + degraded
    }
}
