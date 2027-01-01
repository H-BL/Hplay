package com.hpplay.cluster

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 共用 10021 /telemetry 连接。vehicle_state 只更新快照，page_key 只转发方向。
 * 基座的原车页码不表示 Apple 动态内容区当前选中的页面。
 */
class WulingHubPageKeyClient(
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    private val log: (String) -> Unit = {},
    private val onVehicleState: (JSONObject) -> Unit = {},
    private val onPageKey: (prevPage: Int, newPage: Int, direction: Int) -> Unit,
) : AutoCloseable {
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "wuling-hub-page-keys").apply {
            isDaemon = true
            start()
        }
    }

    private fun runLoop() {
        var failures = 0
        while (running) {
            try {
                Socket().use { sock ->
                    socket = sock
                    if (!running) return@use
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    sock.soTimeout = READ_TIMEOUT_MS
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = sock.getOutputStream()
                    output.write(handshake().toByteArray(Charsets.US_ASCII))
                    output.flush()
                    if (!readHandshake(input)) return@use
                    if (failures > 0) log("[cpPageKey] hub event channel reconnected")
                    failures = 0
                    readFrames(input, output)
                }
            } catch (_: Throwable) {
                // Hub not running / restarted; retry below.
            } finally {
                socket = null
            }
            if (!running) return
            failures++
            if (failures == 1 || failures % 30 == 0) {
                log("[cpPageKey] hub event channel unavailable (retry $failures)")
            }
            try {
                Thread.sleep(RETRY_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun readHandshake(input: InputStream): Boolean {
        val head = ByteArrayOutputStream()
        var matched = 0
        while (head.size() < 4096) {
            val b = input.read()
            if (b < 0) return false
            head.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> break
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val response = head.toString("ISO-8859-1")
        return response.startsWith("HTTP/1.1 101") || response.contains(" 101 ")
    }

    private fun readFrames(input: InputStream, output: java.io.OutputStream) {
        val textBuffer = ByteArrayOutputStream()
        while (running) {
            val b0 = input.read()
            if (b0 < 0) return
            val b1 = input.read()
            if (b1 < 0) return
            val opcode = b0 and 0x0f
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7f).toLong()
            if (length == 126L) {
                val hi = input.read(); val lo = input.read()
                if (hi < 0 || lo < 0) return
                length = ((hi shl 8) or lo).toLong()
            } else if (length == 127L) {
                var value = 0L
                repeat(8) {
                    val byte = input.read()
                    if (byte < 0) return
                    value = (value shl 8) or byte.toLong()
                }
                length = value
            }
            if (length < 0 || length > MAX_FRAME_BYTES) return
            val mask = if (masked) ByteArray(4) { input.read().toByte() } else null
            val payload = ByteArray(length.toInt())
            var offset = 0
            while (offset < payload.size) {
                val read = input.read(payload, offset, payload.size - offset)
                if (read < 0) return
                offset += read
            }
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                OPCODE_CLOSE -> return
                OPCODE_PING -> {
                    if (payload.size > 125) return
                    writeClientFrame(output, OPCODE_PONG, payload)
                    continue
                }
                OPCODE_PONG -> continue
                OPCODE_TEXT -> textBuffer.reset()
                OPCODE_CONTINUATION -> if (textBuffer.size() == 0) return
                else -> return
            }
            if (textBuffer.size() + payload.size > MAX_FRAME_BYTES) return
            textBuffer.write(payload)
            if (b0 and 0x80 != 0 && running) {
                handleText(textBuffer.toString("UTF-8"))
                textBuffer.reset()
            }
        }
    }

    internal fun handleText(text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (frame.opt("type")) {
            "vehicle_state" -> frame.optJSONObject("data")?.let(onVehicleState)
            "page_key" -> {
                val prev = frame.opt("prevPage") as? Int ?: return
                val next = frame.opt("newPage") as? Int ?: return
                val direction = frame.opt("direction") as? Int ?: return
                if (prev !in 0..15 || next !in 0..15 || prev == next || (direction != -1 && direction != 1)) return
                onPageKey(prev, next, direction)
            }
        }
    }

    private fun writeClientFrame(output: java.io.OutputStream, opcode: Int, payload: ByteArray) {
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode)
        if (payload.size <= 125) {
            header.write(0x80 or payload.size)
        } else {
            header.write(0x80 or 126)
            header.write((payload.size shr 8) and 0xff)
            header.write(payload.size and 0xff)
        }
        header.write(mask)
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        synchronized(output) {
            output.write(header.toByteArray())
            output.write(masked)
            output.flush()
        }
    }

    override fun close() {
        running = false
        runCatching { socket?.close() }
        socket = null
        thread?.interrupt()
        thread = null
    }

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 10021
        private const val CONNECT_TIMEOUT_MS = 800
        // 正常时基座至少每秒一帧，连接静默时重建 WS 而不是永远挂在读操作上。
        private const val READ_TIMEOUT_MS = 5_000
        private const val RETRY_DELAY_MS = 1500L
        private const val MAX_FRAME_BYTES = 256 * 1024
        private const val OPCODE_CONTINUATION = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xa

        private fun handshake(): String {
            // Fixed client key; the hub only echoes the SHA-1 accept header and streams frames.
            val key = "SExpbGF5LXBhZ2Uta2V5cw=="
            return "GET /telemetry HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$DEFAULT_PORT\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
        }
    }
}
