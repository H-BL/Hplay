package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterTelemetryTest {
    @Test fun emptySnapshotDrawsNothingAndRaisesNoAlerts() {
        val snapshot = ClusterTelemetrySnapshot()
        assertFalse(snapshot.hasDisplayFields)
        assertTrue(snapshot.alerts.isEmpty())
    }

    @Test fun turnsUseBodyBitsEightAndNineOnlyWhenLampWordIsMissing() {
        val highBeam = ClusterTelemetrySnapshot(carBodyWord = 0x80)
        assertEquals(false, highBeam.leftTurnOn)
        val left = highBeam.copy(carBodyWord = 0x100)
        assertEquals(true, left.leftTurnOn)
        assertEquals(false, left.rightTurnOn)
        val right = left.copy(carBodyWord = 0x200)
        assertEquals(false, right.leftTurnOn)
        assertEquals(true, right.rightTurnOn)
        val both = left.copy(carBodyWord = 0x300)
        assertEquals(true, both.hazardsOn)
        assertEquals(false, both.copy(lampWord1 = 0L).leftTurnOn)
        assertEquals(false, both.copy(lampWord1 = 1L shl 6).rightTurnOn)
    }

    @Test fun dedicatedLampBitsAreIndependentOfChargingAndDoorWarnings() {
        val unknown = ClusterTelemetrySnapshot(charging = true, doorsOpen = true, openDoors = listOf("前机盖", "尾门"))
        assertNull(unknown.pluggedIn)
        assertNull(unknown.hoodOpen)
        assertNull(unknown.tailgateOpen)
        val rear = ClusterTelemetrySnapshot(lampWord1 = 1L shl 4)
        assertEquals(true, rear.rearFogOn)
        assertEquals(false, rear.frontFogOn)
        val front = rear.copy(lampWord1 = 1L shl 5)
        assertEquals(true, front.frontFogOn)
        assertEquals(false, front.rearFogOn)
        val cable = rear.copy(lampWord1 = 1L shl 11)
        assertEquals(true, cable.pluggedIn)
        assertEquals(cable.chargingCableOn, cable.pluggedIn)
        assertNull(cable.charging)
        val hood = rear.copy(lampWord1 = 1L shl 9)
        assertEquals(true, hood.hoodOpen)
        assertEquals(false, hood.tailgateOpen)
        val body = ClusterTelemetrySnapshot(carBodyWord = 0x1020)
        assertEquals(true, body.rearFogOn)
        assertEquals(true, body.tailgateOpen)
        assertNull(body.frontFogOn)
        assertNull(body.hoodOpen)
        assertEquals(false, body.copy(lampWord1 = 0L).rearFogOn)
        assertEquals(true, body.copy(lampWord1 = 0L).tailgateOpen)
    }

    @Test fun combinedRangeRequiresBothHybridInputsButNeverAddsFuelToEv() {
        val hybrid = ClusterTelemetrySnapshot(powertrain = "PHEV", evRangeKm = 80, fuelRangeKm = 400, rangeKm = 80)
        assertEquals(480, hybrid.combinedRangeKm)
        assertEquals(0, hybrid.copy(evRangeKm = 0, fuelRangeKm = 0).combinedRangeKm)
        assertNull(hybrid.copy(evRangeKm = null).combinedRangeKm)
        assertNull(hybrid.copy(fuelRangeKm = null).combinedRangeKm)
        val ev = hybrid.copy(powertrain = "EV", rangeKm = 400)
        assertEquals(80, ev.combinedRangeKm)
        assertNull(ev.copy(evRangeKm = null).combinedRangeKm)
        // F510C 的 Hub 不带 powertrain 字样：油电两路都在时就是 831，不能只报其中一路。
        val unlabeled = ClusterTelemetrySnapshot(evRangeKm = 80, fuelRangeKm = 751, fuelBars = 50, rangeKm = 80)
        assertEquals(831, unlabeled.combinedRangeKm)
        assertEquals(831, unlabeled.copy(powertrain = "PHEV").combinedRangeKm)
        val ordinary = ClusterTelemetrySnapshot(rangeKm = 120, evRangeKm = 80)
        assertEquals(120, ordinary.combinedRangeKm)
        assertNull(ordinary.copy(rangeKm = null).combinedRangeKm)
    }

    @Test fun closedDoorsAloneDoNotRaiseAnAlert() {
        assertTrue(ClusterTelemetrySnapshot(doorsOpen = false).alerts.isEmpty())
    }

    @Test fun reportedOpenDoorsNameTheAffectedOpenings() {
        val alert = ClusterTelemetrySnapshot(doorsOpen = true, openDoors = listOf("左前", "后备箱")).alerts.single()
        assertEquals("door_open", alert.code)
        assertEquals("车门未关：左前、后备箱", alert.text)
        assertEquals(ClusterAlertSeverity.CAUTION, alert.severity)
    }

    @Test fun aggregateDoorFlagWithoutNamesStillAlerts() {
        val alert = ClusterTelemetrySnapshot(doorsOpen = true).alerts.single()
        assertEquals("车门未关", alert.text)
    }

    @Test fun lowStateOfChargeFollowsExistingRailThresholds() {
        val critical = ClusterTelemetrySnapshot(socPercent = 19).alerts.single()
        assertEquals("电量低 19%", critical.text)
        assertEquals(ClusterAlertSeverity.CRITICAL, critical.severity)
        assertEquals("电量偏低 20%", ClusterTelemetrySnapshot(socPercent = 20).alerts.single().text)
        assertEquals("电量偏低 39%", ClusterTelemetrySnapshot(socPercent = 39).alerts.single().text)
        assertTrue(ClusterTelemetrySnapshot(socPercent = 40).alerts.isEmpty())
    }

    @Test fun lowRangeFollowsExistingRailThresholds() {
        val critical = ClusterTelemetrySnapshot(rangeKm = 29).alerts.single()
        assertEquals("续航低 29km", critical.text)
        assertEquals(ClusterAlertSeverity.CRITICAL, critical.severity)
        assertTrue(ClusterTelemetrySnapshot(rangeKm = 30).alerts.isEmpty())
        assertTrue(ClusterTelemetrySnapshot(rangeKm = 79).alerts.isEmpty())
        assertTrue(ClusterTelemetrySnapshot(rangeKm = 80).alerts.isEmpty())
    }

    @Test fun fuelGaugeMatchesHubFactoryScale() {
        // Base FuelGauge: 8..50 -> raw/100, 51..90 -> raw/91, 91..100 -> full, low 0..14.
        val half = ClusterTelemetrySnapshot(fuelBars = 50)
        assertEquals(0.50f, half.fuelFraction!!, 0.0001f)
        assertEquals(50, half.fuelPercent)
        assertFalse(half.fuelLow)

        val high = ClusterTelemetrySnapshot(fuelBars = 91)
        assertEquals(1f, high.fuelFraction!!, 0.0001f)
        assertEquals(100, high.fuelPercent)

        val low = ClusterTelemetrySnapshot(fuelBars = 14)
        assertTrue(low.fuelLow)
        assertEquals(14, low.fuelPercent)
        assertTrue(ClusterTelemetrySnapshot(fuelBars = 15).fuelLow.not())

        assertTrue(ClusterTelemetrySnapshot(fuelBars = 101).fuelFraction == null)
    }

    @Test fun simultaneousAlertsPutCriticalBeforeCautionAndInfo() {
        val alerts = ClusterTelemetrySnapshot(
            socPercent = 15, rangeKm = 20, charging = true, doorsOpen = true,
        ).alerts
        assertEquals(listOf("low_soc", "low_range", "door_open", "charging"), alerts.map { it.code })
        assertEquals(ClusterAlertSeverity.INFO, alerts.last().severity)
    }

    @Test fun chargingAndDisplayableFieldsAreRealReportedState() {
        val full = ClusterTelemetrySnapshot(88, "D", 73, 360, charging = false)
        assertTrue(full.hasDisplayFields)
        assertTrue(full.alerts.isEmpty())
        assertTrue(ClusterTelemetrySnapshot(charging = true).hasDisplayFields)
    }
}
