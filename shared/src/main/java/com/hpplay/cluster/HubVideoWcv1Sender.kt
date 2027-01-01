package com.hpplay.cluster

import android.graphics.Bitmap
import android.os.SystemClock
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Publishes CarPlay Ultra RGBA frames to the WulingClusterHub head-unit app using its
 * documented open video contract (WCV1, TCP 127.0.0.1:10020) — no changes required in the
 * base app. The base app composites this full-screen opaque layer (`hplay_ultra`) with its
 * active theme and forwards the result over the unified XG10 channel to the instrument.
 *
 * Only real decoded RGBA frames from ClusterHudCapture are sent (with the existing HUD
 * overlay baked in). No frame is synthesized. The last frame is re-sent once per second so
 * the base app's 3 s stalled-layer expiry does not drop a static CarPlay Ultra picture while
 * the capture session is still active; closing the capture closes the TCP connection and the
 * base app releases the layer immediately.
 *
 * Frame pipeline (all buffers reused, no per-frame allocation):
 *   offer() copies the GL readback into a spare internal buffer, the writer thread swaps it
 *   with its encode buffer, converts RGBA -> JPEG through Bitmap's native encoder, and writes
 *   [header + meta][JPEG] straight to the socket. Pacing is measured between frame starts so
 *   encoder cost and the frame-rate cap never stack.
 */
class HubVideoWcv1Sender(
    private val host: String = HubVideoWcv1Protocol.DEFAULT_HOST,
    private val port: Int = HubVideoWcv1Protocol.DEFAULT_PORT,
    private val frameBytes: Int = ClusterHudSpec.FRAME_BYTES,
    private val width: Int = ClusterHudSpec.WIDTH,
    private val height: Int = ClusterHudSpec.HEIGHT,
    private val layerId: String = HubVideoWcv1Protocol.DEFAULT_LAYER_ID,
    private val qualityLadder: IntArray = intArrayOf(72, 60, 48, 36, 28, 18),
    private val maxFramesPerSecond: Int = 20,
    private val log: (String) -> Unit = {},
) : ClusterVideoPublisher {
    private val running = AtomicBoolean(false)
    private val meta = HubVideoWcv1Protocol.fullscreenMeta(width, height, layerId)
    /** 12-byte WCV1 header + meta JSON; only the JPEG length at offset 8 changes per frame. */
    private val header = ByteArray(HubVideoWcv1Protocol.HEADER_BYTES + meta.size).also { h ->
        putBe32(h, 0, HubVideoWcv1Protocol.MAGIC)
        putBe32(h, 4, meta.size)
        System.arraycopy(meta, 0, h, HubVideoWcv1Protocol.HEADER_BYTES, meta.size)
    }
    private val wake = Semaphore(0)
    private val frameLock = Any()
    /** Spare buffer written by [offer] (GL thread). */
    private var pendingFrame = ByteArray(frameBytes)
    /** Buffer currently owned by the writer thread for encoding. */
    private var encodeFrame = ByteArray(frameBytes)
    private var hasPending = false
    @Volatile private var socket: Socket? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var lastFrame: ByteArray? = null
    @Volatile private var lastSentElapsed = 0L
    @Volatile private var lastEncodeMs = 0L
    @Volatile private var dirty = false
    @Volatile private var waitingLogged = false
    private var writer: Thread? = null
    // Writer-thread-only scratch: ARGB_8888 Bitmaps store bytes in RGBA order on Android,
    // which is exactly what glReadPixels(GL_RGBA, GL_UNSIGNED_BYTE) produces.
    private val pixelBuffer: ByteBuffer = ByteBuffer.allocateDirect(frameBytes).order(ByteOrder.LITTLE_ENDIAN)
    private var bitmap: Bitmap? = null
    private val jpegOut = ByteArrayOutputStream(65536)

    override val localPort: Int get() = port
    @Volatile override var hasClient: Boolean = false
        private set
    override val acceptedConnections = AtomicLong(0)
    override val framesSent = AtomicLong(0)
    override val framesDroppedOffline = AtomicLong(0)
    val framesEncodedFailed = AtomicLong(0)
    private val offersAccepted = AtomicLong(0)
    private val spuriousWakeups = AtomicLong(0)
    private var statWaitNanos = 0L
    private var statEncodeNanos = 0L
    private var statWriteNanos = 0L
    private var statFrames = 0

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        writer = Thread({ writerLoop() }, "hplay-hub-wcv1").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        log("Hplay cluster output: WCV1 client -> $host:$port layer=$layerId (${width}x$height fullscreen, max ${maxFramesPerSecond}fps)")
    }

    override fun offer(frame: ByteArray): Boolean {
        require(frame.size == frameBytes) { "expected $frameBytes RGBA bytes, got ${frame.size}" }
        if (!running.get() || !hasClient) {
            framesDroppedOffline.incrementAndGet()
            return false
        }
        synchronized(frameLock) {
            System.arraycopy(frame, 0, pendingFrame, 0, frameBytes)
            hasPending = true
        }
        offersAccepted.incrementAndGet()
        wake.release()
        return true
    }

    /** Writer side of the double buffer: takes the newest offered frame without allocating. */
    private fun takePending(): ByteArray? {
        synchronized(frameLock) {
            if (!hasPending) return null
            hasPending = false
            val ready = pendingFrame
            pendingFrame = encodeFrame
            encodeFrame = ready
            return ready
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        disconnect("closed")
        wake.release()
        val t = writer
        writer = null
        t?.interrupt()
        runCatching { t?.join(1000) }
        runCatching { bitmap?.recycle() }
        bitmap = null
    }

    private fun writerLoop() {
        while (running.get()) {
            if (!connect()) {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            var nextStartAt = 0L
            while (running.get() && hasClient) {
                try {
                    val waitStart = System.nanoTime()
                    val got = wake.tryAcquire(200, TimeUnit.MILLISECONDS)
                    statWaitNanos += System.nanoTime() - waitStart
                    if (got) wake.drainPermits()
                    val fresh = takePending()
                    if (fresh == null && got) spuriousWakeups.incrementAndGet()
                    if (fresh != null) {
                        lastFrame = fresh
                        dirty = true
                    }
                    val now = SystemClock.elapsedRealtime()
                    val frame = lastFrame ?: continue
                    val minInterval = 1000L / maxFramesPerSecond.coerceAtLeast(1)
                    val keepAliveDue = now - lastSentElapsed >= 950L
                    if (!dirty && !keepAliveDue) continue
                    // Pacing is measured from the previous frame's start, not its completion,
                    // so a slow encode costs encoding time only instead of interval + encode.
                    if (dirty && now < nextStartAt) {
                        Thread.sleep((nextStartAt - now).coerceIn(1L, 12L))
                        continue
                    }
                    nextStartAt = now + minInterval
                    val encodeStart = System.nanoTime()
                    val encoded = encodeInto(frame)
                    val encodeNanos = System.nanoTime() - encodeStart
                    statEncodeNanos += encodeNanos
                    lastEncodeMs = encodeNanos / 1_000_000L
                    if (!encoded) {
                        framesEncodedFailed.incrementAndGet()
                        dirty = false
                        continue
                    }
                    val out = output ?: break
                    val writeStart = System.nanoTime()
                    putBe32(header, 8, jpegOut.size())
                    out.write(header)
                    jpegOut.writeTo(out)
                    out.flush()
                    statWriteNanos += System.nanoTime() - writeStart
                    statFrames++
                    framesSent.incrementAndGet()
                    lastSentElapsed = SystemClock.elapsedRealtime()
                    dirty = false
                    val sent = framesSent.get()
                    if (sent == 1L || sent % 150L == 0L) {
                        val n = statFrames.coerceAtLeast(1)
                        log("WCV1 frame=$sent jpeg=${jpegOut.size()}B accepted=${acceptedConnections.get()} dropped=${framesDroppedOffline.get()} offers=${offersAccepted.get()} enc=${lastEncodeMs}ms avgEnc=${statEncodeNanos / 1_000_000L / n}ms avgWrite=${statWriteNanos / 1_000_000L / n}ms avgWait=${statWaitNanos / 1_000_000L / n}ms spurious=${spuriousWakeups.get()}")
                        statWaitNanos = 0L
                        statEncodeNanos = 0L
                        statWriteNanos = 0L
                        statFrames = 0
                    }
                } catch (_: InterruptedException) {
                    return
                } catch (t: Throwable) {
                    if (running.get()) log("WCV1 send failed: ${t.javaClass.simpleName}: ${t.message}")
                    disconnect("write-error")
                    break
                }
            }
        }
        disconnect("loop-exit")
    }

    private fun connect(): Boolean {
        if (!running.get()) return false
        val s = Socket()
        return try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, port), 450)
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 128 * 1024))
            socket = s
            output = out
            lastSentElapsed = 0L
            dirty = false
            hasClient = true
            acceptedConnections.incrementAndGet()
            log("WCV1 connected to WulingClusterHub $host:$port (layer=$layerId fullscreen)")
            true
        } catch (t: Throwable) {
            runCatching { s.close() }
            hasClient = false
            if (!waitingLogged) {
                waitingLogged = true
                log("Waiting for WulingClusterHub external-video port $host:$port (WCV1)")
            }
            false
        }
    }

    private fun disconnect(reason: String) {
        val was = hasClient
        hasClient = false
        val s = socket
        socket = null
        output = null
        runCatching { s?.close() }
        if (was) log("WCV1 disconnected from WulingClusterHub ($reason)")
    }

    /** Converts the RGBA frame to JPEG in native code; leaves the bytes in [jpegOut]. */
    private fun encodeInto(rgba: ByteArray): Boolean {
        val bmp = bitmap ?: runCatching {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }.getOrNull()?.also { bitmap = it } ?: return false
        pixelBuffer.clear()
        pixelBuffer.put(rgba, 0, frameBytes)
        pixelBuffer.flip()
        bmp.copyPixelsFromBuffer(pixelBuffer)
        for (q in qualityLadder) {
            jpegOut.reset()
            val ok = try {
                bmp.compress(Bitmap.CompressFormat.JPEG, q, jpegOut)
            } catch (_: Throwable) {
                false
            }
            if (ok && jpegOut.size() in 16..HubVideoWcv1Protocol.MAX_JPEG_BYTES) return true
        }
        return false
    }

    private fun putBe32(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value ushr 24).toByte()
        buf[off + 1] = (value ushr 16).toByte()
        buf[off + 2] = (value ushr 8).toByte()
        buf[off + 3] = value.toByte()
    }
}
