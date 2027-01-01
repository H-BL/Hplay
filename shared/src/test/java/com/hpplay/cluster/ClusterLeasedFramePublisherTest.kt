package com.hpplay.cluster

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterLeasedFramePublisherTest {
    private var now = 20_000L
    private val arbiter = ClusterSourceLeaseArbiter { now }
    private val accepted = mutableListOf<ByteArray>()
    private var sinkOnline = true
    private val sender = ClusterFrameConsumer { frame ->
        if (sinkOnline) { accepted.add(frame.copyOf()); true } else false
    }
    private val publisher = ClusterLeasedFramePublisher(arbiter, sender, FRAME)
    private fun frame(tag: Byte) = ByteArray(FRAME) { tag }

    @Test fun nativeWithoutLeaseNeverPublishes() {
        assertFalse(publisher.submit("AMAP", frame(1)))
        assertTrue(accepted.isEmpty())
        assertEquals(1, publisher.framesDroppedNotSelected)
    }

    @Test fun selectedNavigationSourcePublishesItsActualBytes() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP")
        val nav = frame(2)
        assertTrue(publisher.submit("AMAP", nav))
        assertEquals(1, accepted.size)
        assertArrayEquals(nav, accepted.single())
        assertEquals(1, publisher.framesForwarded)
    }

    @Test fun lowerPrioritySourceIsGatedWhileUltraLeaseIsActiveThenResumes() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP")
        arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA")
        assertFalse(publisher.submit("AMAP", frame(1)))
        assertTrue(publisher.submit("CARPLAY_ULTRA", frame(2)))
        arbiter.release("CARPLAY_ULTRA")
        assertTrue(publisher.submit("AMAP", frame(3)))
        assertEquals(listOf<Byte>(2, 3), accepted.map { it[0] })
        assertEquals(1, publisher.framesDroppedNotSelected)
    }

    @Test fun expiredSourceIsGatedAtLeaseBoundary() {
        arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA", 1_000)
        now += 999
        assertTrue(publisher.submit("CARPLAY_ULTRA", frame(1)))
        now += 1
        assertFalse(publisher.submit("CARPLAY_ULTRA", frame(2)))
        assertEquals(ClusterProjectionMode.NATIVE, publisher.poll().mode)
        assertEquals(1, publisher.framesForwarded)
        assertEquals(1, publisher.framesDroppedNotSelected)
    }

    @Test fun aReplacedSameModeSourceCannotContinuePublishing() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "OLD_NAV")
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "NEW_NAV")
        assertFalse(publisher.submit("OLD_NAV", frame(1)))
        assertTrue(publisher.submit("NEW_NAV", frame(2)))
        assertEquals(1, publisher.framesForwarded)
    }

    @Test fun sinkBackpressureIsReportedSeparatelyFromArbitrationDrop() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP")
        sinkOnline = false
        assertFalse(publisher.submit("AMAP", frame(1)))
        assertEquals(1, publisher.framesRejectedBySink)
        assertEquals(0, publisher.framesDroppedNotSelected)
        sinkOnline = true
        assertTrue(publisher.submit("AMAP", frame(2)))
        assertEquals(1, publisher.framesForwarded)
    }

    @Test fun invalidFrameLengthIsRejectedEvenWhenSourceIsNotSelected() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP")
        assertThrows(IllegalArgumentException::class.java) { publisher.submit("OTHER", ByteArray(FRAME - 1)) }
        assertEquals(0, publisher.framesDroppedNotSelected)
        assertEquals(0, publisher.framesForwarded)
    }

    companion object { private const val FRAME = 32 }
}
