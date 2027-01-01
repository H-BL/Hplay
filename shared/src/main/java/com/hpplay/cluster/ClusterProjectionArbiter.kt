package com.hpplay.cluster

/** Immutable result of arbitrating the current host display leases. */
data class ClusterArbitration(
    val mode: ClusterProjectionMode = ClusterProjectionMode.NATIVE,
    val sourceId: String? = null,
    /** Increases only when the selected mode or source changes. */
    val generation: Long = 0,
)

/**
 * Host-side, clock-injected lease arbitration for one display stream.
 *
 * ULTRA wins over NAVCAST; no live lease selects NATIVE. One mode can have only one
 * owner, and a newer request for that mode replaces it even if the previous owner
 * had a longer lease. A source re-requesting extends its own lease. NATIVE and
 * FALLBACK are output states and cannot be acquired. Expiry is lazy: call [poll]
 * (which the writer/control loop is expected to do) or any other operation.
 *
 * This class decides what the host should show. It does not itself write video or
 * control packets and does not release another component's sockets.
 */
class ClusterSourceLeaseArbiter(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Lease(val mode: ClusterProjectionMode, val expiresAtMs: Long)

    private val leases = LinkedHashMap<String, Lease>()
    @Volatile private var published = ClusterArbitration()

    /**
     * Acquire or renew a lease and immediately arbitrate. [leaseMs] is a duration
     * from now; the minimum is 1000 ms. Rejects unknown/unacquirable modes and
     * blank or overlong source identifiers without changing existing leases.
     */
    @Synchronized
    fun acquire(
        mode: ClusterProjectionMode,
        sourceId: String,
        leaseMs: Long = DEFAULT_LEASE_MS,
    ): ClusterArbitration {
        require(mode == ClusterProjectionMode.NAVCAST || mode == ClusterProjectionMode.ULTRA) {
            "only NAVCAST or ULTRA can be acquired"
        }
        require(sourceId.isNotBlank() && sourceId.length <= MAX_SOURCE_LENGTH) {
            "sourceId must contain 1..$MAX_SOURCE_LENGTH characters"
        }
        require(leaseMs >= MIN_LEASE_MS) { "leaseMs must be at least $MIN_LEASE_MS" }
        val now = clockMs()
        expire(now)
        // Replacement happens only for a different source asking for the same mode.
        leases.entries.removeAll { it.key != sourceId && it.value.mode == mode }
        val expiresAt = if (leaseMs > Long.MAX_VALUE - now) Long.MAX_VALUE else now + leaseMs
        leases[sourceId] = Lease(mode, expiresAt)
        return updatePublished()
    }

    /** Release a source's lease (if any) and arbitrate. */
    @Synchronized
    fun release(sourceId: String): ClusterArbitration {
        val now = clockMs()
        expire(now)
        leases.remove(sourceId)
        return updatePublished()
    }

    /** Expire unfinished leases and return the currently selected owner. */
    @Synchronized
    fun poll(): ClusterArbitration {
        expire(clockMs())
        return updatePublished()
    }

    private fun expire(now: Long) {
        leases.entries.removeAll { now >= it.value.expiresAtMs }
    }

    private fun updatePublished(): ClusterArbitration {
        var winner: String? = null
        var winnerMode = ClusterProjectionMode.NATIVE
        for ((source, lease) in leases) {
            if (winner == null || priority(lease.mode) > priority(winnerMode)) {
                winner = source
                winnerMode = lease.mode
            }
        }
        val old = published
        val next = if (old.mode == winnerMode && old.sourceId == winner) old
        else ClusterArbitration(winnerMode, winner, old.generation + 1)
        published = next
        return next
    }

    private fun priority(mode: ClusterProjectionMode): Int = when (mode) {
        ClusterProjectionMode.ULTRA -> 2
        ClusterProjectionMode.NAVCAST -> 1
        ClusterProjectionMode.NATIVE, ClusterProjectionMode.FALLBACK -> 0
    }

    companion object {
        const val DEFAULT_LEASE_MS = 5_000L
        const val MIN_LEASE_MS = 1_000L
        const val MAX_SOURCE_LENGTH = 64
    }
}
