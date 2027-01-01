package com.hpplay.airplay

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ScreenPresentationTimeTest {
    private fun header(ntp: Long): ByteArray = ByteBuffer.allocate(128)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putLong(8, ntp)
        .array()

    @Test fun missingTruncatedAndConfigTimesAreIgnored() {
        assertEquals(0L, ScreenPresentationTime.fromHeader(header(0)))
        assertEquals(0L, ScreenPresentationTime.fromHeader(header(-1).copyOf(15)))
        assertEquals(0L, ScreenPresentationTime.fromHeader(header(-1).apply { this[4] = 1 }))
    }

    @Test fun unsignedNtpIsFlooredToMicrosWithoutChangingEpoch() {
        assertEquals(2_500_000L, ScreenPresentationTime.fromHeader(header(0x00000002_80000000L)))
        assertEquals(999_999L, ScreenPresentationTime.fromHeader(header(0xffff_ffffL)))
        assertEquals(0L, ScreenPresentationTime.fromHeader(header(4_294L)))
        assertEquals(1L, ScreenPresentationTime.fromHeader(header(4_295L)))
        assertEquals(2_147_483_648_000_000L, ScreenPresentationTime.fromHeader(header(Long.MIN_VALUE)))
        assertEquals(4_294_967_295_999_999L, ScreenPresentationTime.fromHeader(header(-1)))
    }

    @Test fun legacyCallbacksStillReceiveFramesWithoutClaimingToHaveRenderedThem() {
        val frames = mutableListOf<ByteArray>()
        val sink = object : MediaSink {
            override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
                assertEquals(111, type)
                frames += naluBytes
            }
        }
        val listener = object : ScreenStream.Listener {
            override fun onFrame(naluBytes: ByteArray) = sink.onVideoFrame(111, naluBytes)
        }
        val bytes = byteArrayOf(1, 2, 3)
        listener.onFrame(bytes, 0L)
        listener.onFrame(bytes, 123L)
        sink.onVideoFrame(111, bytes, 123L) { error("Legacy sink cannot confirm rendering") }
        assertEquals(3, frames.size)
        frames.forEach { assertSame(bytes, it) }
    }
}
