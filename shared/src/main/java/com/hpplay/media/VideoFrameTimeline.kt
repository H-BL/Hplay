package com.hpplay.media

/** Decoder-worker only. Match by the local PTS, never by output order or the latest phone time. */
internal class VideoFrameTimeline(private val capacity: Int = 64) {
    class Stamp(val senderPtsUs: Long, val onRendered: (Long) -> Unit)

    init { require(capacity > 0) }

    private val queued = LinkedHashMap<Long, Stamp>()

    fun record(codecPtsUs: Long, stamp: Stamp) {
        if (stamp.senderPtsUs <= 0L) return
        queued[codecPtsUs] = stamp
        // A codec can silently drop an input. Don't keep its callback (and session) forever.
        if (queued.size > capacity) queued.remove(queued.keys.first())
    }

    fun released(codecPtsUs: Long, rendered: Boolean): Stamp? =
        queued.remove(codecPtsUs)?.takeIf { rendered }

    fun clear() = queued.clear()
}
