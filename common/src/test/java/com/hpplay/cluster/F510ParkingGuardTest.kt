package com.hpplay.cluster

import org.junit.Assert.*
import org.junit.Test

class F510ParkingGuardTest {
    private val guard = F510ParkingGuard()
    private fun read(now: Long, pulse: Long = now - 30, speed: Int = 0, gear: Int = 10, time: Long = 1000) =
        guard.observe(now, F510ParkingGuard.Frame(speed, gear, time, time, pulse))

    @Test fun onChangeValuesRequireLiveCanAndTwoConsistentSamples() {
        assertFalse(read(90000))
        assertFalse(read(90400, 89970))
        assertTrue(read(91000))
        assertTrue(read(91400, 90970))
        assertFalse(read(92900, 90970))
        assertFalse(read(93100))
        assertTrue(read(94100))
        assertFalse(guard.observe(94200, null))
        assertFalse(read(95100))
    }

    @Test fun busMustMatchConfirmedF510cSample() {
        assertTrue(F510ParkingGuard.busHealthy(arrayOf(88, 0)))
        assertTrue(F510ParkingGuard.busHealthy(intArrayOf(88, 0)))
        for (v in listOf(null, 0, intArrayOf(0), arrayOf(88, 1), arrayOf(18, 0), arrayOf(88, "0"))) {
            assertFalse(F510ParkingGuard.busHealthy(v))
        }
    }

    @Test fun gearSpeedAndTimestampsAreStrict() {
        for (raw in listOf(1, -1, 100, 65535)) assertFalse(read(2000, speed = raw))
        for (raw in listOf(0, 3, 12, 13, 14, 255)) assertFalse(read(2000, gear = raw))
        assertFalse(read(2000, time = 0))
        assertFalse(read(2000, time = 2010))
        assertFalse(read(2000, pulse = 2100))
        assertFalse(read(2000)); assertTrue(read(3000))
        assertFalse(read(3100, time = 900))
        assertFalse(read(4000)); assertTrue(read(5000))
        assertFalse(read(5100, pulse = 4400))
        assertFalse(read(6000)); assertTrue(read(7000))
        assertFalse(read(9100))
    }
}
