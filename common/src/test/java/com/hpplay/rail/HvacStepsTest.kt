package com.hpplay.rail

import com.hpplay.lingfans.LingFansClient.Result
import com.hpplay.cluster.HvacCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HvacStepsTest {
    @Test fun onlyPendingControlReceiptsNeedAnotherReadAndUnknownIsNeverSuccess() {
        assertEquals(setOf(Result.QUEUED, Result.RUNNING), Result.entries.filter { it.pending }.toSet())
        assertEquals(setOf(Result.QUEUED, Result.RUNNING, Result.SENT), Result.entries.filter { it.accepted }.toSet())
        for (result in Result.entries) assertEquals(result, Result.parse(result.name))
        assertEquals(Result.UNCONFIRMED, Result.parse("NOT_FOUND"))
        assertEquals(Result.UNCONFIRMED, Result.parse(""))
    }

    @Test fun noReadingNeverStepsFromInventedTemperatureOrZeroFan() {
        val steps = HvacSteps()
        assertNull(steps.temperatureTarget(null, 0.5))
        assertNull(steps.fanTarget(null, -1))
        assertNull(steps.fanTarget(null, 1))
        assertNull(steps.temperatureTarget(33.0, 0.5))
        assertNull(steps.temperatureTarget(17.0, -0.5))
        assertNull(steps.fanTarget(9, 1))
        assertNull(steps.fanTarget(0, -1))
    }

    @Test fun rapidAdjustmentsAccumulateBrieflyWithoutReplacingVehicleReadback() {
        var now = 0L
        val steps = HvacSteps { now }
        assertEquals(22.5, steps.temperatureTarget(22.0, 0.5)!!, 0.0)
        assertEquals(5, steps.fanTarget(4, 1))
        now = 100
        assertEquals(23.0, steps.temperatureTarget(22.0, 0.5)!!, 0.0)
        assertEquals(6, steps.fanTarget(4, 1))
        now = 1_601
        assertEquals(19.5, steps.temperatureTarget(20.0, -0.5)!!, 0.0)
        assertEquals(0, steps.fanTarget(1, -1))
        steps.reset()
        assertNull(steps.temperatureTarget(null, 0.5))
        assertNull(steps.fanTarget(null, 1))
    }

    @Test fun onlyTheFourDocumentedDirectionsAreWritable() {
        for (n in 1..4) assertEquals(n, HvacCommand.Direction(n).mode)
        for (v in listOf(0, 1.5, 5, 255, Double.NaN)) assertNull(HvacCommand.directionCode(v))
    }
}
