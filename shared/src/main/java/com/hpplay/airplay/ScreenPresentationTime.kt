package com.hpplay.airplay

/** Sender clock only. Zero means no usable presentation time, not a reason to drop the picture. */
internal object ScreenPresentationTime {
    fun fromHeader(header: ByteArray): Long {
        if (header.size < 16 || header[4].toInt() != 0) return 0L
        // VideoFrame +8: little-endian unsigned 32.32 NTP. Scale the halves separately
        // so even timestamps with the high bit set fit in a signed Long, without rounding.
        var ntp = 0L
        for (i in 15 downTo 8) ntp = (ntp shl 8) or (header[i].toLong() and 0xffL)
        val seconds = ntp ushr 32
        val fraction = ntp and 0xffff_ffffL
        return seconds * 1_000_000L + ((fraction * 1_000_000L) ushr 32)
    }
}
