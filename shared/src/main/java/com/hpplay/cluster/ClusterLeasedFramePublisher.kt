package com.hpplay.cluster

/** Minimal synchronous frame sink; [ClusterFrameSender.offer] has this shape. */
fun interface ClusterFrameConsumer {
    fun offer(frame: ByteArray): Boolean
}

/**
 * Gates real captured frames through [ClusterSourceLeaseArbiter] before handing them
 * to one sink. Only the currently selected source may publish; lower-priority,
 * expired, released and unknown sources are dropped. The source must acquire/renew
 * its own lease through [arbiter] and keep doing so while producing frames.
 *
 * Gating is synchronous at ingress. A previously accepted frame may already be in
 * the sink's writer queue; this class does not implement instrument-side NATIVE
 * restoration or protocol-level cut/control markers.
 */
class ClusterLeasedFramePublisher(
    private val arbiter: ClusterSourceLeaseArbiter,
    private val sink: ClusterFrameConsumer,
    private val expectedFrameBytes: Int = ClusterFrameSender.DEFAULT_FRAME_BYTES,
) {
    private var forwarded = 0L
    private var notSelected = 0L
    private var rejectedBySink = 0L

    val framesForwarded: Long @Synchronized get() = forwarded
    val framesDroppedNotSelected: Long @Synchronized get() = notSelected
    val framesRejectedBySink: Long @Synchronized get() = rejectedBySink

    @Synchronized
    fun submit(sourceId: String, frame: ByteArray): Boolean {
        require(frame.size == expectedFrameBytes) {
            "expected $expectedFrameBytes RGBA bytes, got ${frame.size}"
        }
        val selected = arbiter.poll()
        if (selected.mode == ClusterProjectionMode.NATIVE || selected.sourceId != sourceId) {
            notSelected++
            return false
        }
        if (sink.offer(frame)) {
            forwarded++
            return true
        }
        rejectedBySink++
        return false
    }

    /** Advances leases even when no frame arrives, for status/control polling. */
    fun poll(): ClusterArbitration = arbiter.poll()
}
