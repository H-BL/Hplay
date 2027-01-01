package com.hpplay.cluster

import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded-latency TCP publisher for the Wuling ic_V2.24 WLK-FMAP v2 firmware.
 *
 * The instrument dials this host at port 10014. Only the newest complete frame is queued;
 * a slow link drops whole frames. Every transmitted frame is a sequence of self-contained
 * packets (32-byte header plus at most 32768 RGBA bytes). TCP can split a write anywhere, and
 * a connection can fail halfway through a frame; the instrument restarts cleanly when the
 * next connection begins again at offset zero with a new frame sequence. RGBA rows are
 * top-first; nothing is synthesized here.
 */
class ClusterFrameSender @JvmOverloads constructor(
    val port: Int = DEFAULT_PORT,
    val frameBytes: Int = DEFAULT_FRAME_BYTES,
    private val log: (String) -> Unit = {},
) : ClusterVideoPublisher {
    private val running = AtomicBoolean(false)
    private val latest = AtomicReference<ByteArray?>(null)
    private val wake = Semaphore(0)
    @Volatile private var server: ServerSocket? = null
    private val client = AtomicReference<Socket?>(null)
    private var nextSequence = 1u
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var writerThread: Thread? = null
    override val acceptedConnections = AtomicLong(0)
    val framesQueued = AtomicLong(0)
    override val framesSent = AtomicLong(0)
    override val framesDroppedOffline = AtomicLong(0)
    val writeFailures = AtomicInteger(0)

    override val localPort: Int get() = server?.localPort ?: -1
    override val hasClient: Boolean get() = client.get()?.let { !it.isClosed } == true

    @Synchronized
    override fun start() {
        check(!running.get()) { "sender already started" }
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            bindWithRetry(socket)
            // Bounded accept() so close() can always release the port promptly on Linux/Android,
            // where a listener whose accept() is still blocked keeps the port bound.
            socket.soTimeout = ACCEPT_TIMEOUT_MS
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        server = socket
        running.set(true)
        acceptThread = Thread({ acceptLoop(socket) }, "cluster-link-accept").apply {
            isDaemon = true
            start()
        }
        writerThread = Thread({ writerLoop() }, "cluster-link-writer").apply {
            isDaemon = true
            start()
        }
        log("ClusterLink listening on 0.0.0.0:$localPort")
    }

    /** Copy at most one pending frame. Returns false when no instrument is connected. */
    override fun offer(frame: ByteArray): Boolean {
        require(frame.size == frameBytes) { "expected $frameBytes RGBA bytes, got ${frame.size}" }
        if (!running.get() || !hasClient) {
            framesDroppedOffline.incrementAndGet()
            return false
        }
        val copy = frame.copyOf()
        latest.getAndSet(copy) // an unsent older frame is deliberately discarded
        framesQueued.incrementAndGet()
        wake.release()
        return true
    }

    /**
     * Bind the listener, tolerating a port that the previous sender closed only moments ago.
     *
     * On Linux/Android a listening socket whose accept() is still blocked keeps the address bound
     * after close(), so an immediate re-bind of the same port fails with EADDRINUSE. Retrying for a
     * short bounded window makes restart-on-the-same-port (10014 / 10020) reliable on both platforms.
     */
    private fun bindWithRetry(socket: ServerSocket) {
        val deadline = System.currentTimeMillis() + BIND_RETRY_WINDOW_MS
        while (true) {
            try {
                socket.bind(InetSocketAddress("0.0.0.0", port))
                return
            } catch (e: BindException) {
                if (System.currentTimeMillis() >= deadline) throw e
                runCatching { Thread.sleep(BIND_RETRY_MS.toLong()) }
            }
        }
    }

    private fun acceptLoop(listener: ServerSocket) {
        while (running.get()) {
            val next = try {
                listener.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                if (!running.get()) break
                continue
            }
            try {
                next.tcpNoDelay = true
                next.keepAlive = true
                runCatching { next.sendBufferSize = SEND_BUFFER_BYTES }
            } catch (_: IOException) {
                runCatching { next.close() }
                continue
            }
            val old = client.getAndSet(next)
            if (old != null) runCatching { old.close() }
            latest.set(null) // do not send an old-generation partial session to a fresh instrument connection
            acceptedConnections.incrementAndGet()
            log("ClusterLink instrument connected from ${next.inetAddress?.hostAddress}")
        }
    }

    private fun writerLoop() {
        while (running.get()) {
            try {
                wake.acquire()
            } catch (_: InterruptedException) {
                if (!running.get()) break else continue
            }
            wake.drainPermits()
            var frame = latest.getAndSet(null)
            while (frame != null && running.get()) {
                val socket = client.get()
                if (socket == null || socket.isClosed) {
                    framesDroppedOffline.incrementAndGet()
                } else {
                    try {
                        val out = socket.getOutputStream()
                        val chunkBytes = minOf(CHUNK_BYTES, frameBytes)
                        val packet = ByteArray(HEADER_BYTES + chunkBytes)
                        writeHeader(packet, nextSequence++, 0, chunkBytes, frameBytes)
                        // The sequence belongs to this frame; a failed write consumes it.
                        var offset = 0
                        var first = true
                        while (offset < frameBytes) {
                            val count = minOf(chunkBytes, frameBytes - offset)
                            if (!first) writeHeader(packet, nextSequence - 1u, offset, count, frameBytes)
                            first = false
                            System.arraycopy(frame, offset, packet, HEADER_BYTES, count)
                            out.write(packet, 0, HEADER_BYTES + count)
                            offset += count
                        }
                        out.flush()
                        framesSent.incrementAndGet()
                    } catch (_: IOException) {
                        writeFailures.incrementAndGet()
                        // A partial frame may have reached the instrument. Close this generation;
                        // its firmware receiver must resynchronise on the next full frame.
                        if (client.compareAndSet(socket, null)) runCatching { socket.close() }
                    }
                }
                frame = latest.getAndSet(null)
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { server?.close() }
        server = null
        // Let the accept thread notice the closed listener so the port is really released;
        // bounded so a teardown never waits on the accept()/write() syscalls indefinitely.
        runCatching { acceptThread?.join(ACCEPT_JOIN_MS) }
        runCatching { client.getAndSet(null)?.close() }
        latest.set(null)
        wake.release()
        // Never block a UI/GL teardown thread on an accept()/write() syscall.
        log("ClusterLink closed: accepted=$acceptedConnections sent=$framesSent dropped=${framesDroppedOffline.get()}")
    }

    companion object {
        const val DEFAULT_PORT = 10014
        const val WIDTH = 1280
        const val HEIGHT = 480
        const val DEFAULT_FRAME_BYTES = WIDTH * HEIGHT * 4
        const val HEADER_BYTES = 32
        const val CHUNK_BYTES = 32768
        const val PROTOCOL_VERSION = 2
        val MAGIC = byteArrayOf(
            'W'.code.toByte(), 'U'.code.toByte(), 'L'.code.toByte(), '2'.code.toByte(),
            'M'.code.toByte(), 'A'.code.toByte(), 'P'.code.toByte(), '!'.code.toByte(),
        )
        private const val SEND_BUFFER_BYTES = 1 shl 20
        private const val ACCEPT_TIMEOUT_MS = 200
        private const val ACCEPT_JOIN_MS = 400L
        private const val BIND_RETRY_MS = 50
        private const val BIND_RETRY_WINDOW_MS = 2000L

        private fun putIntLe(dst: ByteArray, offset: Int, value: Int) {
            dst[offset] = value.toByte()
            dst[offset + 1] = (value ushr 8).toByte()
            dst[offset + 2] = (value ushr 16).toByte()
            dst[offset + 3] = (value ushr 24).toByte()
        }

        private fun writeHeader(
            dst: ByteArray, sequence: UInt, frameOffset: Int, chunkLength: Int, frameLength: Int,
        ) {
            System.arraycopy(MAGIC, 0, dst, 0, MAGIC.size)
            dst[8] = PROTOCOL_VERSION.toByte()
            dst[9] = 0
            dst[10] = 1
            dst[11] = 0
            putIntLe(dst, 12, sequence.toInt())
            putIntLe(dst, 16, frameOffset)
            putIntLe(dst, 20, chunkLength)
            putIntLe(dst, 24, frameLength)
            putIntLe(dst, 28, 0)
        }
    }
}
