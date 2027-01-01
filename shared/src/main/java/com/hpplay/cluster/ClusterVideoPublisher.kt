package com.hpplay.cluster

import java.util.concurrent.atomic.AtomicLong

/**
 * Output sink for ClusterHudCapture RGBA frames (top-down 1280x480x4).
 * Implementations publish the frames to whichever head-unit/firmware contract is in use.
 */
interface ClusterVideoPublisher : AutoCloseable {
    /** Listening (legacy server) or target (client) port used for diagnostics. */
    val localPort: Int

    /** True when the downstream consumer is connected / able to accept frames. */
    val hasClient: Boolean

    val acceptedConnections: AtomicLong
    val framesSent: AtomicLong
    val framesDroppedOffline: AtomicLong

    fun start()

    /**
     * Consume at most one pending RGBA frame. Implementations must finish consuming the
     * array before returning (copying if they retain it beyond the call); the caller reuses
     * its buffer for the next frame. Returns false when not connected.
     */
    fun offer(frame: ByteArray): Boolean
}

/**
 * Wire contract of the WulingClusterHub head-unit app's open external-video channel
 * (TCP 10020, "WCV1"):
 *   [u32 BE 0x57435631]["WCV1"][u32 BE metaLen][u32 BE jpegLen][meta JSON UTF-8][JPEG bytes]
 * A zero-length JPEG packet closes the layer. Base app coordinates are the full 1280x480 screen.
 */
object HubVideoWcv1Protocol {
    const val MAGIC: Int = 0x57435631 // "WCV1"
    const val DEFAULT_HOST: String = "127.0.0.1"
    const val DEFAULT_PORT: Int = 10020
    const val DEFAULT_LAYER_ID: String = "hplay_ultra"
    const val HEADER_BYTES: Int = 12
    const val MAX_META_BYTES: Int = 16 * 1024
    const val MAX_JPEG_BYTES: Int = 512 * 1024

    /** Fixed full-screen opaque layer meta for the CarPlay Ultra stream. */
    fun fullscreenMeta(
        width: Int = ClusterHudSpec.WIDTH,
        height: Int = ClusterHudSpec.HEIGHT,
        layerId: String = DEFAULT_LAYER_ID,
        zIndex: Int = 90,
    ): ByteArray =
        ("{\"layerId\":\"$layerId\",\"title\":\"CarPlay Ultra (Hplay)\"," +
            "\"x\":0,\"y\":0,\"width\":$width,\"height\":$height," +
            "\"zIndex\":$zIndex,\"alpha\":1.0,\"cornerRadius\":0," +
            "\"slotName\":\"\",\"visible\":true}")
            .toByteArray(Charsets.UTF_8)

    /** Builds a complete WCV1 frame packet (header + meta + JPEG). */
    fun packet(meta: ByteArray, jpeg: ByteArray): ByteArray {
        require(meta.isNotEmpty() && meta.size <= MAX_META_BYTES) { "meta length out of range" }
        require(jpeg.size <= MAX_JPEG_BYTES) { "jpeg length out of range" }
        val out = ByteArray(HEADER_BYTES + meta.size + jpeg.size)
        putBe32(out, 0, MAGIC)
        putBe32(out, 4, meta.size)
        putBe32(out, 8, jpeg.size)
        System.arraycopy(meta, 0, out, HEADER_BYTES, meta.size)
        System.arraycopy(jpeg, 0, out, HEADER_BYTES + meta.size, jpeg.size)
        return out
    }

    /** Zero-length JPEG close packet for an explicit layer release. */
    fun closePacket(meta: ByteArray): ByteArray {
        val out = ByteArray(HEADER_BYTES + meta.size)
        putBe32(out, 0, MAGIC)
        putBe32(out, 4, meta.size)
        putBe32(out, 8, 0)
        System.arraycopy(meta, 0, out, HEADER_BYTES, meta.size)
        return out
    }

    private fun putBe32(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value ushr 24).toByte()
        buf[off + 1] = (value ushr 16).toByte()
        buf[off + 2] = (value ushr 8).toByte()
        buf[off + 3] = value.toByte()
    }
}
