package com.hpplay.airplay

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex encrypted DataStream tunnel (CarPlay Ultra theme channels: uiSync and
 * vehicleStateProtocol). Each accepted TCP connection starts its own ChaCha20-Poly1305 framing
 * state; inbound packages are delivered to [onMessage] and outbound messages are sent as
 * APTransportPackage `command` records encrypted with the write key.
 */
class UltraDuplexTunnel(
    private val readKey: ByteArray,
    private val writeKey: ByteArray,
    private val bindAddress: InetAddress,
    private val onMessage: (ByteArray) -> Unit,
    private val log: (String) -> Unit = {},
    private val onConnectionChanged: (Boolean) -> Unit = {},
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val servers = ArrayList<ServerSocket>()
    private val threads = ArrayList<Thread>()
    private val writeLock = Any()
    // All encryption + writes happen on one thread so the ControlCipher nonce counter stays in
    // wire order and callers (uiSync replies, telemetry pushes) never block on socket backpressure.
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ultra-datastream-tx").apply { isDaemon = true }
    }
    private class Peer(val socket: Socket, val cipher: ControlCipher)
    @Volatile private var peer: Peer? = null
    private val peerLock = Any()

    // 同一 SETUP 下 TCP 也可能重开；旧 reader 的 finally 不能清掉新连接的订阅。
    private fun disconnectLocked() {
        val previous = peer ?: return
        peer = null
        runCatching { previous.socket.close() }
        onConnectionChanged(false)
    }

    fun listen(): Int {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(bindAddress, 0))
        servers.add(server)
        val thread = Thread({ acceptLoop(server) }, "ultra-datastream")
        thread.isDaemon = true
        threads.add(thread)
        thread.start()
        return server.localPort
    }

    fun send(message: ByteArray): Boolean {
        if (closed.get()) return false
        val current = peer ?: return false
        return enqueue(current.socket, current.cipher) { buildPackage(PACKAGE_ASYNC, MSG_TYPE_COMMAND, 0L, message) }
    }

    /** Queues one encrypted package on the single writer thread. */
    private fun enqueue(sock: Socket, activeCipher: ControlCipher, build: () -> ByteArray): Boolean {
        if (closed.get()) return false
        return try {
            writer.execute {
                synchronized(writeLock) {
                    try {
                        val out = sock.getOutputStream()
                        val sealed = activeCipher.encrypt(build())
                        out.write(sealed)
                        out.flush()
                        log("[cpTunnel] wrote ${sealed.size}B")
                    } catch (error: Exception) {
                        if (!closed.get()) log("[cpTunnel] send failed: ${error.message}")
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(peerLock) {
            disconnectLocked()
            for (thread in threads) thread.interrupt()
            threads.clear()
        }
        writer.shutdownNow()
        for (server in servers) runCatching { server.close() }
        servers.clear()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!closed.get()) {
            val accepted = try {
                server.accept()
            } catch (error: Exception) {
                if (!closed.get()) log("[cpTunnel] accept failed: ${error.message}")
                return
            }
            if (closed.get()) {
                runCatching { accepted.close() }
                return
            }
            accepted.tcpNoDelay = true
            log("[cpTunnel] data connection from ${accepted.remoteSocketAddress}")
            // Like the reference implementation, a newly accepted connection replaces the
            // previous one: the old reader is unblocked by closing its socket, and a fresh
            // framing/cipher state is created for the new connection. The accept loop must stay
            // free so the phone can reconnect the duplex channel while the reader is blocked.
            val current = Peer(accepted, ControlCipher(readKey, writeKey))
            val reader = Thread({
                try {
                    runReader(accepted, current.cipher)
                } finally {
                    synchronized(peerLock) {
                        if (peer === current) disconnectLocked()
                        threads.remove(Thread.currentThread())
                    }
                    log("[cpTunnel] data connection closed")
                }
            }, "ultra-datastream-rx")
            reader.isDaemon = true
            synchronized(peerLock) {
                if (closed.get()) {
                    runCatching { accepted.close() }
                    return
                }
                disconnectLocked()
                peer = current
                onConnectionChanged(true)
                threads.add(reader)
                reader.start()
            }
        }
    }

    private fun runReader(sock: Socket, activeCipher: ControlCipher) {
        var sealedRest = ByteArray(0)
        var plain = ByteArray(0)
        val buffer = ByteArray(16 * 1024)
        try {
            val input = sock.getInputStream()
            while (!closed.get()) {
                val read = input.read(buffer)
                if (read < 0) break
                val joined = if (sealedRest.isEmpty()) buffer.copyOf(read) else sealedRest + buffer.copyOf(read)
                val decrypted = activeCipher.decrypt(joined)
                sealedRest = decrypted.rest
                plain = if (plain.isEmpty()) decrypted.data else plain + decrypted.data
                plain = parsePackages(sock, plain, activeCipher)
            }
        } catch (error: Exception) {
            if (!closed.get()) log("[cpTunnel] read failed: ${error.message}")
        }
    }

    private fun parsePackages(sock: Socket, input: ByteArray, activeCipher: ControlCipher): ByteArray {
        var offset = 0
        while (input.size - offset >= PACKAGE_HEADER_LEN) {
            val size = readU32Be(input, offset)
            if (size < PACKAGE_HEADER_LEN || size > MAX_PACKAGE) {
                log("[cpTunnel] implausible package size $size")
                return ByteArray(0)
            }
            if (input.size - offset < size) break
            val kind = readU32Be(input, offset + 4)
            val token = readU64Be(input, offset + 20)
            if (kind != PACKAGE_REPLY) {
                if (kind == PACKAGE_SYNC) {
                    // Transport-level ping: answer on the same channel with the same token.
                    enqueue(sock, activeCipher) { buildPackage(PACKAGE_REPLY, 0, token, ByteArray(0)) }
                }
                try {
                    synchronized(peerLock) {
                        if (peer?.socket !== sock) return ByteArray(0)
                        onMessage(input.copyOfRange(offset + PACKAGE_HEADER_LEN, offset + size))
                    }
                } catch (error: Exception) {
                    log("[cpTunnel] handler failed: ${error.message}")
                }
            }
            offset += size
        }
        return if (offset == 0) input else input.copyOfRange(offset, input.size)
    }

    private fun buildPackage(kind: Int, messageType: Int, replyToken: Long, body: ByteArray): ByteArray {
        val out = ByteArray(PACKAGE_HEADER_LEN + body.size)
        writeU32Be(out, 0, PACKAGE_HEADER_LEN + body.size)
        writeU32Be(out, 4, kind)
        // bytes 8..16 stay zero
        writeU32Be(out, 16, messageType)
        writeU64Be(out, 20, replyToken)
        // bytes 28..32 stay zero
        System.arraycopy(body, 0, out, PACKAGE_HEADER_LEN, body.size)
        return out
    }

    private fun readU32Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 24) or
            ((source[offset + 1].toInt() and 0xff) shl 16) or
            ((source[offset + 2].toInt() and 0xff) shl 8) or
            (source[offset + 3].toInt() and 0xff)

    private fun readU64Be(source: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (source[offset + i].toLong() and 0xff)
        }
        return value
    }

    private fun writeU32Be(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun writeU64Be(target: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            target[offset + i] = (value ushr (56 - 8 * i)).toByte()
        }
    }

    private companion object {
        const val PACKAGE_HEADER_LEN = 32
        const val PACKAGE_SYNC = 0x73796E63
        const val PACKAGE_REPLY = 0x72706C79
        const val PACKAGE_ASYNC = 0x6173796E
        const val MSG_TYPE_COMMAND = 0x636D6E64
        const val MAX_PACKAGE = 4 * 1024 * 1024
    }
}
