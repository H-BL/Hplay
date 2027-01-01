package com.hpplay.cluster

import com.hpplay.lingfans.LingFansReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LingFansClusterTelemetryTest {
    private fun map(vararg readings: LingFansReading) =
        LingFansClusterTelemetry.map(readings.associateBy { it.key })
    private fun ok(key: String, value: Any?) = LingFansReading(key, value, "ok")
    private fun stale(key: String, value: Any?) = LingFansReading(key, value, "stale")
    private fun simulated(key: String, value: Any?) = LingFansReading(key, value, "simulated")

    @Test fun staleSimulatedAndMissingReadingsNeverBecomeLiveValues() {
        val state = map(
            stale("vehicle.speed", 120), simulated("vehicle.gearName", "D"),
            stale("battery.soc", 10), simulated("vehicle.remainingRange", 20),
            stale("vehicle.parking", true), stale("battery.power", -12),
            stale("body.doorsOpen", true), simulated("body.door.driver", 1),
        )
        assertNull(state.speedKmh); assertNull(state.gear); assertNull(state.socPercent)
        assertNull(state.rangeKm); assertNull(state.charging); assertNull(state.doorsOpen)
        assertTrue(state.openDoors.isEmpty()); assertFalse(state.hasDisplayFields); assertTrue(state.alerts.isEmpty())
    }

    @Test fun freshCompleteSnapshotIsConvertedWithoutInventingFields() {
        val state = map(
            ok("vehicle.speed", 88.6), ok("vehicle.gearName", " D "), ok("battery.soc", 72.4),
            ok("vehicle.remainingRange", 315.2), ok("vehicle.parking", false), ok("battery.power", 3.2),
            ok("body.doorsOpen", true), ok("body.door.driver", 1), ok("body.door.passenger", 0),
            ok("body.door.rearLeft", "1.0"), ok("body.door.tailgate", 0.0),
        )
        assertEquals(89, state.speedKmh); assertEquals("D", state.gear); assertEquals(72, state.socPercent)
        assertEquals(315, state.rangeKm); assertNull(state.charging); assertEquals(true, state.doorsOpen)
        assertEquals(listOf("左前", "左后"), state.openDoors)
        assertEquals(listOf("door_open"), state.alerts.map { it.code })
    }

    @Test fun implausibleRawRoadSpeedAndOutOfRangeSocAreRejected() {
        assertNull(map(ok("vehicle.speed", 65535)).speedKmh)
        assertNull(map(ok("vehicle.speed", -1)).speedKmh)
        assertNull(map(ok("battery.soc", -1)).socPercent)
        assertNull(map(ok("battery.soc", 101)).socPercent)
        assertEquals(0, map(ok("vehicle.speed", 0), ok("battery.soc", 0)).speedKmh)
        assertEquals(0, map(ok("vehicle.speed", 0), ok("battery.soc", 0)).socPercent)
    }

    @Test fun zeroRawRangeIsUnknownNotAnEmptyBattery() {
        val state = map(ok("battery.soc", 72), ok("vehicle.remainingRange", 0))
        assertNull(state.rangeKm)
        assertEquals(72, state.socPercent)
        assertTrue(state.alerts.isEmpty())
    }

    @Test fun gearFallsBackToKnownRawModelFamilies() {
        assertEquals("P", map(ok("vehicle.gear", 10)).gear)
        assertEquals("R", map(ok("vehicle.gear", 14)).gear)
        assertEquals("N", map(ok("vehicle.gear", 13)).gear)
        assertEquals("D", map(ok("vehicle.gear", 12)).gear)
        assertEquals("P", map(ok("vehicle.gear", 3)).gear)
        assertEquals("R", map(ok("vehicle.gear", 2)).gear)
        assertEquals("N", map(ok("vehicle.gear", 0)).gear)
        assertEquals("D", map(ok("vehicle.gear", 1)).gear)
        assertNull(map(ok("vehicle.gear", 99)).gear)
    }

    @Test fun parkingWinsOverAStaleOrRawGearAndDrivesCharging() {
        val state = map(
            ok("vehicle.parking", true), ok("vehicle.gear", 12), ok("battery.power", -1.5),
        )
        assertEquals("P", state.gear)
        assertEquals(true, state.charging)
        assertTrue(state.alerts.any { it.code == "charging" })
    }

    @Test fun packPowerIsNotChargingWhileDrivingOrInUnknownGear() {
        assertNull(map(ok("battery.power", -10)).charging)
        assertNull(map(ok("vehicle.gearName", "D"), ok("battery.power", -10)).charging)
        assertEquals(false, map(ok("vehicle.parking", true), ok("battery.power", 12)).charging)
        assertEquals(false, map(ok("vehicle.gearName", "P"), ok("battery.power", 2)).charging)
    }

    @Test fun aggregateDoorFlagIsPreservedWhenPerDoorDetailsAreUnavailable() {
        val state = map(ok("body.doorsOpen", true))
        assertEquals(true, state.doorsOpen)
        assertTrue(state.openDoors.isEmpty())
        assertEquals("车门未关", state.alerts.single().text)
        assertEquals(false, map(ok("body.doorsOpen", "false")).doorsOpen)
        assertNull(map(ok("body.doorsOpen", "not-a-bool")).doorsOpen)
    }

    @Test fun desktopCannotSupplyOrOverrideClimateEvenWithOkReadings() {
        val state = map(
            ok("hvac.power", true), ok("hvac.ac", true), ok("hvac.temperature", 22.5),
            ok("hvac.fanSpeed", 4), ok("hvac.auto", true), ok("hvac.recirculation", 1),
            ok("charging.active", true),
        )
        assertNull(state.climate)
        assertTrue(LingFansClusterTelemetrySource.KEYS.none { it.startsWith("hvac.") })
        assertEquals(true, state.charging)
    }

    @Test fun climateRejectsOffGridValuesInsteadOfRounding() {
        for (v in listOf(16.5, 17.25, 33.5, Double.NaN, Double.POSITIVE_INFINITY)) assertNull(HvacCommand.temperatureC(v))
        for (v in listOf(-0.2, 1.5, 9.9, 10.0, Double.NaN)) assertNull(HvacCommand.fanLevel(v))
        for (v in listOf(-1, 0, 10, 255)) assertNull(SgmwClimate.decode(true, false, 0, 1, 2, v, false)!!.recirculationOn)
        val climate = SgmwClimate.decode(false, true, 8, 0, 2, 1, false)!!
        assertEquals(false, climate.hvacOn)
        assertEquals(true, climate.compressorOn)
        assertNull(climate.autoClimateOn)
        assertEquals(0, climate.fanLevel)
        assertEquals(33.0, climate.targetTemperatureC!!, 0.0)
    }

    @Test fun directionAndDefrostHaveSeparateEvidenceAndUnknownNeverMeansOff() {
        val climate = SgmwClimate.decode(true, false, 0, 1, 4, 1, false)!!
        assertEquals(4, climate.fanDirection)
        assertEquals(false, climate.frontDefrostOn)
        assertNull(climate.rearDefrostOn)
        assertNull(map(ok("hvac.fanDirection", 5), stale("hvac.frontDefrost", true), simulated("hvac.rearDefrost", true)).climate)
        assertNull(map(LingFansReading("hvac.power", true, "unverified")).climate)
    }

    @Test fun staleOemDataIsNotKeptAsAnActiveControlState() {
        val actual = ClusterClimate(hvacOn = true, fanLevel = 2)
        val sample = SgmwClimateReader.Sample(500L, actual)
        assertNull(sample.current(499L))
        assertEquals(actual, sample.current(500L))
        assertEquals(actual, sample.current(2499L))
        assertNull(sample.current(2500L))
    }

    @Test fun oemReadingsNeverFillMissingAutoOrRearDefrost() {
        val c = SgmwClimate.decode(true, true, 4, 2, 3, 1, false)!!
        assertEquals(true, c.hvacOn)
        assertEquals(true, c.compressorOn)
        assertEquals(24.0, c.targetTemperatureC!!, 0.0)
        assertEquals(2, c.fanLevel)
        assertEquals(3, c.fanDirection)
        assertEquals(true, c.recirculationOn)
        assertEquals(false, c.frontDefrostOn)
        assertNull(c.rearDefrostOn)
        assertNull(c.autoClimateOn)
        assertNull(c.fanAuto)
    }

    @Test fun oemNeverConvertsAnUnknownLevelToCelsiusAndPreservesActualZeroFan() {
        val c = SgmwClimate.decode(false, true, 0, 0, 2, 2, false)!!
        assertEquals(false, c.hvacOn)
        assertEquals(true, c.compressorOn)
        assertEquals(0, c.fanLevel)
        assertEquals(false, c.recirculationOn)
        assertNull(c.targetTemperatureC)
        assertNull(SgmwClimate.decode(false, false, 0, 0, 0, 0, false))
    }

    @Test fun oemTemperatureUsesOnlyEightNamedLevelsAndRejectsUnmappedReadings() {
        val expected = listOf(17.0, 19.0, 21.0, 24.0, 26.0, 28.0, 30.0, 33.0)
        for ((index, celsius) in expected.withIndex()) {
            assertEquals(celsius, SgmwClimate.decode(true, false, index + 1, 1, 1, 2, true)!!.targetTemperatureC!!, 0.0)
        }
        // getTempLevel 实测返回原码（14..46，0.5℃ 步进）：31 = 25.5℃。
        assertEquals(25.5, SgmwClimate.decode(true, false, 31, 1, 1, 2, true)!!.targetTemperatureC!!, 0.0)
        val invalid = SgmwClimate.decode(true, false, 60, 255, 5, 3, true)!!
        assertNull(invalid.targetTemperatureC)
        assertNull(invalid.fanLevel)
        assertNull(invalid.fanDirection)
        assertNull(invalid.recirculationOn)
        assertEquals(true, invalid.frontDefrostOn)
    }

    @Test fun staleOrSimulatedHvacNeverBecomesLiveClimateState() {
        assertNull(map(stale("hvac.power", true), simulated("hvac.temperature", 22.0)).climate)
        assertNull(map(ok("hvac.temperature", 99.0)).climate)
    }
}
