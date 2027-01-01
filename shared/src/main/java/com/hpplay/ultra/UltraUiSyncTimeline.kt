package com.hpplay.ultra

import java.util.ArrayDeque
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * All calls, including the still-frame fallback, run under the owning uiSync lock.
 * Only complete presentation snapshots enter this queue, never protocol actions or packets.
 */
internal class UltraUiSyncTimeline<T>(private val owner: Any, private val publish: (T) -> Unit) {
    private data class Entry<T>(val ptsUs: Long, val state: T)
    private val queue = ArrayDeque<Entry<T>>()
    private var frameUs = 0L
    private var lastFrameNs = 0L
    private var timeout: ScheduledFuture<*>? = null
    val size get() = queue.size

    fun reset() {
        frameUs = 0L
        clearQueue()
    }

    private fun clearQueue() {
        queue.clear()
        timeout?.cancel(false)
        timeout = null
    }

    fun onFrame(ptsUs: Long) {
        if (ptsUs <= 0 || frameUs - ptsUs > MAX_SKEW_US) {
            // A clock discontinuity must not leave the old timeline waiting for a future frame.
            val latest = queue.peekLast()
            reset()
            latest?.let { publish(it.state) }
        }
        if (ptsUs <= frameUs) return // Late/repeated frames cannot release a future snapshot.
        frameUs = ptsUs
        lastFrameNs = System.nanoTime()
        var due: Entry<T>? = null
        while (queue.isNotEmpty() && queue.first.ptsUs <= frameUs) due = queue.removeFirst()
        if (queue.isEmpty() && timeout != null) clearQueue()
        due?.let { publish(it.state) }
    }

    // Never compare sender time against elapsedRealtime/wall time, or synthesize an epoch offset.
    fun timestamp(data: Map<*, *>?): Long? {
        if (frameUs == 0L || System.nanoTime() - lastFrameNs > MAX_WAIT_MS * 1_000_000) return null
        val seconds = (data?.get("pts") as? Number)?.toDouble()
        if (seconds != null && seconds.isFinite() && seconds > 0) {
            val us = (seconds * 1_000_000).toLong()
            if (comparable(us)) return us
        }
        // Only a packed 32.32 NTP integer close to the raw sender frame clock is verifiable.
        val ntp = data?.get("presentation_ntp_time") as? Long ?: return null
        val us = (ntp ushr 32) * 1_000_000 + ((ntp and 0xffff_ffffL) * 1_000_000 ushr 32)
        return us.takeIf(::comparable)
    }

    private fun comparable(us: Long) = us > 0 && us - frameUs in -MAX_SKEW_US..MAX_SKEW_US

    fun present(ptsUs: Long?, state: T) {
        if (ptsUs == null || ptsUs <= frameUs) {
            // Untimed/late state supersedes any older snapshot, including its pending callback.
            clearQueue()
            publish(state)
            return
        }
        while (queue.isNotEmpty() && queue.last.ptsUs >= ptsUs) queue.removeLast()
        if (queue.size == MAX_PENDING) queue.removeFirst()
        queue.addLast(Entry(ptsUs, state))
        if (timeout == null) {
            // Bound the *first* wait even when metadata keeps arriving over a frozen video stream.
            lateinit var task: ScheduledFuture<*>
            task = timer.schedule({
                synchronized(owner) {
                    if (timeout === task) {
                        val latest = queue.last
                        clearQueue()
                        publish(latest.state)
                    }
                }
            }, MAX_WAIT_MS, TimeUnit.MILLISECONDS)
            timeout = task
        }
    }

    private companion object {
        const val MAX_SKEW_US = 1_000_000L
        const val MAX_PENDING = 32
        const val MAX_WAIT_MS = 350L
        val timer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "uiSync-frame-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
