package com.hpplay.cluster

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.File

class ClusterFrameSenderTest {
    private class WireClient(port: Int) : AutoCloseable {
        val socket = Socket().apply { connect(InetSocketAddress("127.0.0.1", port), 2_000); soTimeout = 2_000 }
        fun readFrame(size: Int): ByteArray {
            val out = ByteArray(size)
            var offset = 0
            var sequence = -1
            while (offset < size) {
                val header = ByteArray(ClusterFrameSender.HEADER_BYTES)
                readFully(header)
                assertTrue(ClusterFrameSender.MAGIC.contentEquals(header.copyOfRange(0, 8)))
                val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                b.position(8)
                assertEquals(ClusterFrameSender.PROTOCOL_VERSION, b.short.toInt())
                assertEquals(1, b.short.toInt())
                val seq = b.int
                if (sequence < 0) sequence = seq else assertEquals(sequence, seq)
                assertEquals(offset, b.int)
                val length = b.int
                assertEquals(size, b.int)
                assertEquals(0, b.int)
                assertTrue(length in 1..minOf(ClusterFrameSender.CHUNK_BYTES, size - offset))
                readFully(out, offset, length)
                offset += length
            }
            return out
        }
        private fun readFully(dst: ByteArray, offset: Int = 0, length: Int = dst.size) {
            var pos = 0
            while (pos < length) {
                val n = socket.getInputStream().read(dst, offset + pos, length - pos)
                check(n > 0) { "sender closed at $pos/$length" }
                pos += n
            }
        }
        override fun close() = socket.close()
    }

    @Test fun instrumentDialsHostAndReceivesExactFrameBytes() {
        val size = 64 * 8 * 4
        val sender = ClusterFrameSender(0, size); sender.start()
        try {
            WireClient(sender.localPort).use { client ->
                waitUntil { sender.hasClient }
                val frame = ByteArray(size) { (it * 31 + 7).toByte() }
                assertTrue(sender.offer(frame))
                assertArrayEquals(frame, client.readFrame(size))
                waitUntil { sender.framesSent.get() == 1L }
            }
        } finally { sender.close() }
    }

    @Test fun newestFrameSupersedesQueuedFrameAndOfflineFramesAreDropped() {
        val size = 16 * 4 * 4
        val sender = ClusterFrameSender(0, size); sender.start()
        val one = ByteArray(size) { 1 }; val two = ByteArray(size) { 2 }; val three = ByteArray(size) { 3 }
        try {
            assertFalse(sender.offer(one))
            assertEquals(1L, sender.framesDroppedOffline.get())
            WireClient(sender.localPort).use { first ->
                waitUntil { sender.hasClient }
                // A second socket supersedes the first generation; no stale queued frame precedes new ones.
                WireClient(sender.localPort).use { second ->
                    waitUntil { sender.acceptedConnections.get() == 2L }
                    assertTrue(sender.offer(two))
                    assertArrayEquals(two, second.readFrame(size))
                    assertTrue(sender.offer(three))
                    assertArrayEquals(three, second.readFrame(size))
                }
            }
        } finally { sender.close() }
        assertFalse(sender.offer(one))
    }

    @Test fun senderCanBeReopenedOnSamePortAndProducesWellFormedFrames() {
        val size = ClusterFrameSender.DEFAULT_FRAME_BYTES
        val first = ClusterFrameSender(0, size).apply { start() }
        val port = first.localPort
        first.close()
        val second = ClusterFrameSender(port, size).apply { start() }
        try {
            WireClient(port).use { client ->
                waitUntil { second.hasClient }
                val frame = ByteArray(size) { (it and 0xff).toByte() }
                assertTrue(second.offer(frame))
                assertArrayEquals(frame, client.readFrame(size))
            }
        } finally { second.close() }
    }

    @Test fun brokenConnectionRestartsNextFrameFromOffsetZeroWithNewSequence() {
        val size = ClusterFrameSender.DEFAULT_FRAME_BYTES
        val sender = ClusterFrameSender(0, size); sender.start()
        try {
            WireClient(sender.localPort).use { first ->
                waitUntil { sender.hasClient }
                val old = ByteArray(size) { 0x11 }
                assertTrue(sender.offer(old))
                // Consume only the beginning of a packet, then drop the instrument-side socket.
                first.socket.getInputStream().read(ByteArray(100))
            }
            waitUntil { sender.writeFailures.get() >= 1 && !sender.hasClient }
            WireClient(sender.localPort).use { second ->
                waitUntil { sender.acceptedConnections.get() == 2L && sender.hasClient }
                val fresh = ByteArray(size) { ((it % 251) + 1).toByte() }
                assertTrue(sender.offer(fresh))
                // The v2 parser must accept offset zero of the new generation as a restart.
                assertArrayEquals(fresh, second.readFrame(size))
            }
        } finally { sender.close() }
    }

    @Test fun emitsByteExactVectorForArmFirmwareContractTest() {
        val size = ClusterFrameSender.DEFAULT_FRAME_BYTES
        val frame = ByteArray(size) { ((it * 31 + (it ushr 9) * 7 + 13) % 251).toByte() }
        val sender = ClusterFrameSender(0, size); sender.start()
        try {
            Socket("127.0.0.1", sender.localPort).use { raw ->
                raw.soTimeout = 5000
                waitUntil { sender.hasClient }
                assertTrue(sender.offer(frame))
                val expectedBytes = size + (size + ClusterFrameSender.CHUNK_BYTES - 1) / ClusterFrameSender.CHUNK_BYTES * ClusterFrameSender.HEADER_BYTES
                val wire = ByteArray(expectedBytes)
                var position = 0
                while (position < wire.size) {
                    val read = raw.getInputStream().read(wire, position, wire.size - position)
                    check(read > 0) { "sender closed after $position/$expectedBytes bytes" }
                    position += read
                }
                val dir = File("build/wire-contract").apply { mkdirs() }
                File(dir, "sender-v2.wire").writeBytes(wire)
                File(dir, "sender-v2.rgba").writeBytes(frame)
                waitUntil { sender.framesSent.get() == 1L }
            }
        } finally { sender.close() }
    }

    private fun waitUntil(predicate: () -> Boolean) {
        val until = System.nanoTime() + 4_000_000_000L
        while (!predicate()) {
            if (System.nanoTime() > until) throw SocketTimeoutException("condition not reached")
            Thread.sleep(5)
        }
    }
}
