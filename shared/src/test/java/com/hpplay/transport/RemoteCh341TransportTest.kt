package com.hpplay.transport

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the wire format of [RemoteCh341Transport] against a stand-in bridge.
 *
 * The bridge in `tools/ch341-mfi-doctor/internal/bridge` speaks:
 * `opcode(1) | length(2, big endian) | payload` for requests and
 * `status(1) | length(2, big endian) | payload` for answers.
 */
class RemoteCh341TransportTest {

    private class Bridge(private val onTransaction: (ByteArray) -> ByteArray) : Thread("bridge") {
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val requests = mutableListOf<Pair<Int, ByteArray>>()

        override fun run() {
            server.accept().use { socket: Socket ->
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                while (true) {
                    val opcode = try {
                        input.read()
                    } catch (_: Exception) {
                        return
                    }
                    if (opcode < 0) return
                    val length = input.readUnsignedShort()
                    val payload = ByteArray(length)
                    input.readFully(payload)
                    requests += opcode to payload
                    val answer: ByteArray = when (opcode) {
                        OP_OPEN_SESSION -> byteArrayOf(0x01, 0x2A)
                        OP_TRANSACTION -> onTransaction(payload)
                        else -> ByteArray(0)
                    }
                    output.writeByte(0)
                    output.writeShort(answer.size)
                    output.write(answer)
                    output.flush()
                }
            }
        }
    }

    @Test
    fun transactionUsesTheDocumentedFrame() {
        val bridge = Bridge { payload ->
            // The payload is session(2) | address(1) | writeLen(2) | data | readLen(2).
            assertEquals(0x012A, ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff))
            assertEquals(0x11, payload[2].toInt())
            assertEquals(1, ((payload[3].toInt() and 0xff) shl 8) or (payload[4].toInt() and 0xff))
            assertEquals(0x00, payload[5].toInt())
            assertEquals(2, ((payload[6].toInt() and 0xff) shl 8) or (payload[7].toInt() and 0xff))
            byteArrayOf(0x21, 0x03)
        }
        bridge.start()

        val transport = RemoteCh341Transport("127.0.0.1", bridge.port, 2000, 2000)
        transport.open()
        val data = transport.transaction(0x11, byteArrayOf(0x00), 2)
        assertArrayEquals(byteArrayOf(0x21, 0x03), data)
        transport.close()

        assertEquals(3, bridge.requests.size)
        assertEquals(OP_OPEN_SESSION, bridge.requests[0].first)
        assertEquals(OP_TRANSACTION, bridge.requests[1].first)
        assertEquals(OP_CLOSE_SESSION, bridge.requests[2].first)
        assertTrue(bridge.requests[1].second.size == 8)
        bridge.server.close()
    }

    private companion object {
        const val OP_OPEN_SESSION = 0x02
        const val OP_CLOSE_SESSION = 0x03
        const val OP_TRANSACTION = 0x04
    }
}
