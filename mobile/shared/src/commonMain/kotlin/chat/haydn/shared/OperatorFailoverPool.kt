package chat.haydn.shared

/**
 * Independent server capabilities advertised by `GET /v1/health` (`haydn-nodes: docs/QUILIBRIUM-BETA-INFRA.md`).
 * Failure of one subsystem on Server 1 MUST NOT disable healthy subsystems on Server 1.
 */
enum class OperatorCapability {
    EDGE,
    QUIL_ANCHOR,
    SIA,
    TURN,
    WAKE,
}

/**
 * Pure-KMP per-component operator health tracker and partial-failover selector across `[op1, op2, ...]`.
 *
 * - Updating from `/v1/health` updates each capability's readiness independently.
 * - A runtime `503` or transport failure on `(op1, SIA)` trips ONLY `op1.SIA`,
 *   leaving `op1.TURN`, `op1.QUIL_ANCHOR`, and `op1.EDGE` immediately usable.
 */
class OperatorFailoverPool(
    rawOperatorUrls: List<String>,
    private val failureCooldownMs: Long = 30_000L,
) {
    val operators: List<String> = rawOperatorUrls
        .map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }
        .distinct()

    private data class Slot(
        var advertisedHealthy: Boolean = true,
        var failedAtMs: Long? = null,
    ) {
        fun isHealthy(nowMs: Long, cooldownMs: Long): Boolean {
            if (!advertisedHealthy) return false
            val failed = failedAtMs ?: return true
            return (nowMs - failed) >= cooldownMs
        }
    }

    private val table: MutableMap<Pair<String, OperatorCapability>, Slot> = mutableMapOf()

    private fun slot(op: String, cap: OperatorCapability): Slot =
        table.getOrPut(op to cap) { Slot() }

    /** Apply a `/v1/health` snapshot for [operatorUrl] without affecting other operators. */
    fun applyHealth(operatorUrl: String, services: RelayServicesHealth, nowMs: Long = 0L) {
        val norm = operatorUrl.trim().trimEnd('/')
        if (norm !in operators) return
        updateAdvertised(norm, OperatorCapability.EDGE, services.edge, nowMs)
        updateAdvertised(norm, OperatorCapability.QUIL_ANCHOR, services.quilAnchor, nowMs)
        updateAdvertised(norm, OperatorCapability.SIA, services.sia, nowMs)
        updateAdvertised(norm, OperatorCapability.TURN, services.turn, nowMs)
        updateAdvertised(norm, OperatorCapability.WAKE, services.wake, nowMs)
    }

    private fun updateAdvertised(op: String, cap: OperatorCapability, healthy: Boolean, nowMs: Long) {
        val s = slot(op, cap)
        s.advertisedHealthy = healthy
        if (healthy && s.failedAtMs != null && (nowMs - s.failedAtMs!!) >= failureCooldownMs) {
            s.failedAtMs = null
        }
    }

    /** Record a 503 or transport failure for ONLY `(operatorUrl, capability)`. */
    fun recordFailure(operatorUrl: String, capability: OperatorCapability, nowMs: Long) {
        val norm = operatorUrl.trim().trimEnd('/')
        if (norm !in operators) return
        slot(norm, capability).failedAtMs = nowMs
    }

    /** Mark `(operatorUrl, capability)` healthy again after a successful response. */
    fun recordSuccess(operatorUrl: String, capability: OperatorCapability) {
        val norm = operatorUrl.trim().trimEnd('/')
        if (norm !in operators) return
        val s = slot(norm, capability)
        s.advertisedHealthy = true
        s.failedAtMs = null
    }

    /** Return all operators currently healthy for [capability] (used for multi-TURN & dual voice mirroring). */
    fun healthyFor(capability: OperatorCapability, nowMs: Long): List<String> =
        operators.filter { slot(it, capability).isHealthy(nowMs, failureCooldownMs) }

    /** Operators whose last request for [capability] didn't just fail, whatever they say about themselves. */
    fun withoutRecentFailure(capability: OperatorCapability, nowMs: Long): List<String> =
        operators.filter { op -> slot(op, capability).failedAtMs?.let { nowMs - it >= failureCooldownMs } ?: true }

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
