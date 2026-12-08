package com.hpplay.transport

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * I2C transport that reaches a CH341-MFi board through the CH341-MFi Doctor bridge.
 *
 * The doctor tool owns the USB device on the desktop; this transport forwards every transaction
 * to it over TCP so the head unit can run the complete CarPlay admission flow without the board
 * being plugged into the car.
 *
 * The wire format is deliberately small and mirrors the Go implementation in
 * `tools/ch341-mfi-doctor/internal/bridge`:
 *
 * ```
 * request  := opcode(1) | length(2, big endian) | payload
 * response := status(1) | length(2, big endian) | payload
 * ```
 *
 * Opcodes: `0x01` list devices, `0x02` open session, `0x03` close session, `0x04` transaction,
 * `0x05` ping. A response status of `0` means success; any other value is followed by a UTF-8
 * error message.
 *
 * Call [open] before the first transaction and [close] when the receiver shuts down. Every call
 * blocks and must stay off the Android main thread.
 */
class RemoteCh341Transport(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMillis: Int = 3000,
    private val readTimeoutMillis: Int = 3000,
) : I2cTransport, Closeable {

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var sessionId: Int = 0

    /** Opens the TCP connection and asks the bridge for a session. */
    @Synchronized
    @Throws(I2cTransportException::class)
    fun open() {
        if (socket != null) return
        val connection = try {
            // `apply` would shadow `port` with `Socket.port`, which is -1 before the socket is
            // connected, so the address is built before the socket exists.
            val candidate = Socket()
            candidate.connect(InetSocketAddress(host, port), connectTimeoutMillis)
            candidate.soTimeout = readTimeoutMillis
            candidate.tcpNoDelay = true
            candidate
        } catch (failure: Exception) {
            throw I2cTransportException.DeviceUnavailable(
                "无法连接 CH341 桥接服务 $host:$port：${failure.message}",
                failure,
            )
        }
        socket = connection
        input = DataInputStream(connection.getInputStream())
        output = DataOutputStream(connection.getOutputStream())

        val response = request(OP_OPEN_SESSION, ByteArray(0))
        if (response.status != STATUS_OK) {
            close()
            throw I2cTransportException.Protocol(
                "桥接服务拒绝开会话：${response.payload.toString(Charsets.UTF_8)}",
            )
        }
        if (response.payload.size < 2) {
            close()
            throw I2cTransportException.Protocol("桥接服务返回了非法的会话号")
        }
        sessionId = ((response.payload[0].toInt() and 0xff) shl 8) or
            (response.payload[1].toInt() and 0xff)
    }

    /** Releases the session and the connection. */
    @Synchronized
    @Throws(I2cTransportException::class)
    override fun close() {
        val session = sessionId
        if (session != 0) {
            try {
                request(
                    OP_CLOSE_SESSION,
                    byteArrayOf((session ushr 8).toByte(), session.toByte()),
                )
            } catch (_: I2cTransportException) {
                // The connection is going away anyway.
            }
        }
        sessionId = 0
        val socket = this.socket
        this.output = null
        this.input = null
        this.socket = null
        try {
            socket?.close()
        } catch (_: Exception) {
            // Closing a broken socket is not worth reporting.
        }
    }

    /**
     * Executes one I2C transaction on the remote board.
     *
     * The write and the read stay separate bus operations, exactly like the LIVI register protocol
     * requires, so the remote board behaves like a local CH341.
     */
    @Throws(I2cTransportException::class)
    override fun transaction(address7Bit: Int, writeData: ByteArray, readLength: Int): ByteArray {
        if (address7Bit !in 0..0x7f) {
            throw I2cTransportException.InvalidRequest("I2C 地址必须是 7 位值")
        }
        if (readLength < 0) {
            throw I2cTransportException.InvalidRequest("读取长度不能为负数")
        }
        if (writeData.isEmpty() && readLength == 0) {
            throw I2cTransportException.InvalidRequest("I2C 事务必须读或写数据")
        }

        val payload = ByteArray(7 + writeData.size)
        payload[0] = (sessionId ushr 8).toByte()
        payload[1] = sessionId.toByte()
        payload[2] = address7Bit.toByte()
        payload[3] = (writeData.size ushr 8).toByte()
        payload[4] = writeData.size.toByte()
        writeData.copyInto(payload, destinationOffset = 5)
        payload[5 + writeData.size] = (readLength ushr 8).toByte()
        payload[6 + writeData.size] = readLength.toByte()

        val response = request(OP_TRANSACTION, payload)
        if (response.status != STATUS_OK) {
            val message = response.payload.toString(Charsets.UTF_8)
            throw when (response.status) {
                STATUS_NO_SESSION -> I2cTransportException.DeviceUnavailable(message)
                STATUS_IO -> I2cTransportException.Protocol(message)
                else -> I2cTransportException.Protocol(message)
            }
        }
        if (response.payload.size != readLength) {
            throw I2cTransportException.Protocol(
                "桥接服务返回 ${response.payload.size} 字节，期望 $readLength 字节",
            )
        }
        return response.payload
    }

    /** Writes one request frame and reads the matching response frame. */
    @Throws(I2cTransportException::class)
    private fun request(opcode: Int, payload: ByteArray): Response {
        val output = this.output
        val input = this.input
        if (output == null || input == null) {
            throw I2cTransportException.DeviceUnavailable("桥接连接尚未建立")
        }
        try {
            output.writeByte(opcode)
            output.writeShort(payload.size)
            output.write(payload)
            output.flush()
        } catch (failure: Exception) {
            throw I2cTransportException.DeviceUnavailable("向桥接服务发送请求失败", failure)
        }
        return try {
            val status = input.readUnsignedByte()
            val length = input.readUnsignedShort()
            val body = ByteArray(length)
            input.readFully(body)
            Response(status, body)
        } catch (failure: java.net.SocketTimeoutException) {
            throw I2cTransportException.TimedOut("桥接服务响应超时", failure)
        } catch (failure: Exception) {
            throw I2cTransportException.DeviceUnavailable("读取桥接服务响应失败", failure)
        }
    }

    /** One response frame. */
    private class Response(val status: Int, val payload: ByteArray)

    private companion object {
        const val OP_OPEN_SESSION = 0x02
        const val OP_CLOSE_SESSION = 0x03
        const val OP_TRANSACTION = 0x04

        const val STATUS_OK = 0x00
        const val STATUS_NO_SESSION = 0x03
        const val STATUS_IO = 0x04
    }
}
