package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterHudOverlayPolicyTest {
    private val complete = ClusterTelemetrySnapshot(
        speedKmh = 88,
        gear = "D",
        socPercent = 15,
        rangeKm = 20,
        charging = true,
        doorsOpen = true,
        openDoors = listOf("左前"),
    )

    @Test fun phoneVideoOnlyRepaintsChangesVisibleInTheSafetyLayer() {
        val base = ClusterTelemetrySnapshot(speedKmh = 0, gear = "P", socPercent = 90, rangeKm = 120)
        val other = base.copy(odoKm = 5555L, tireKpa = listOf(233, 233, 234, 232),
            rangeKm = 119, socPercent = 89, powerKw = 14, tripKm = 12.3, adasTargetType = 2)
        assertTrue(ClusterHudOverlayPolicy.sameSafety(base, other))
        for (change in listOf(base.copy(speedKmh = null), base.copy(speedKmh = 1), base.copy(gear = "R"),
            base.copy(doorsOpen = true), base.copy(socPercent = 19), base.copy(rangeKm = 12),
            base.copy(lampWord1 = 1L), base.copy(lampWord2 = 2048L), base.copy(carBodyWord = (1 shl 8) or (1 shl 9)),
            base.copy(brakeYellowActive = true), base.copy(charging = true), base.copy(hdcState = 3),
            base.copy(autoHighBeamMode = 1))) {
            assertFalse(ClusterHudOverlayPolicy.sameSafety(base, change))
            assertFalse(ClusterHudOverlayPolicy.sameSafety(change, base))
        }
    }

    @Test fun gaugesIgnoreLocalPageMetricsButUpdateVisiblePowerAndEnergy() {
        val idle = complete.copy(adasTargetType = 2, tireKpa = listOf(210, 220, 220, 220), tripKm = 18.4)
        assertTrue(ClusterHudOverlayPolicy.sameGauges(complete, idle))
        assertTrue(ClusterHudOverlayPolicy.sameGauges(idle, idle.copy(odoKm = 4567L, clockText = "19:38")))
        for (next in listOf(idle.copy(powerKw = 0), idle.copy(powerPct = -6), idle.copy(fuelBars = 10),
            idle.copy(gear = "R"),
            idle.copy(speedKmh = 109), idle.copy(lampWord1 = 4))) {
            assertFalse(ClusterHudOverlayPolicy.sameGauges(idle, next))
        }
    }

    @Test fun nativeAndFallbackNeverDuplicateHostOrIphoneDashboardContent() {
        for (mode in listOf(ClusterProjectionMode.NATIVE, ClusterProjectionMode.FALLBACK)) {
            val content = ClusterHudOverlayPolicy.content(mode, complete)
            assertNull(mode.name, content.telemetry)
            assertTrue(mode.name, content.alerts.isEmpty())
            assertTrue(mode.name, content.isEmpty)
        }
    }

    @Test fun ultraKeepsOnlySafetyAlertsAndNeverDuplicatesLocalChattels() {
        val content = ClusterHudOverlayPolicy.content(ClusterProjectionMode.ULTRA, complete)
        assertNull(content.telemetry)
        assertEquals(listOf("low_soc", "low_range", "door_open"), content.alerts.map { it.code })
        assertTrue(content.alerts.none { it.severity == ClusterAlertSeverity.INFO })
        assertFalse(content.isEmpty)
    }

    @Test fun ultraWithOnlyInformationalMetadataDrawsNothing() {
        val onlyCharging = ClusterTelemetrySnapshot(socPercent = 75, charging = true)
        val content = ClusterHudOverlayPolicy.content(ClusterProjectionMode.ULTRA, onlyCharging)
        assertTrue(content.isEmpty)
    }

    @Test fun ultraDoesNotTurnUnknownVehicleFieldsIntoGauges() {
        val unknown = ClusterTelemetrySnapshot()
        assertTrue(ClusterHudOverlayPolicy.content(ClusterProjectionMode.ULTRA, unknown).isEmpty)
        assertTrue(ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, unknown).isEmpty)
    }

    @Test fun navcastKeepsReportedTelemetryIncludingRealZeroValues() {
        val reportedZero = ClusterTelemetrySnapshot(speedKmh = 0, gear = "P", socPercent = 0)
        val content = ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, reportedZero)
        assertEquals(reportedZero, content.telemetry)
        assertEquals(listOf("low_soc"), content.alerts.map { it.code })
        assertEquals(ClusterAlertSeverity.CRITICAL, content.alerts.single().severity)
    }

    @Test fun navcastDisplaysAllRelevantAlertsAndChargingAsTelemetry() {
        val content = ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, complete)
        assertEquals(complete, content.telemetry)
        assertEquals(listOf("low_soc", "low_range", "door_open"), content.alerts.map { it.code })
    }

    @Test fun navcastKeepsAlertBannerWhenOnlyDoorFlagIsAvailable() {
        val doorsOnly = ClusterTelemetrySnapshot(doorsOpen = true)
        val content = ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, doorsOnly)
        assertNull(content.telemetry)
        assertEquals("door_open", content.alerts.single().code)
        assertFalse(content.isEmpty)
    }

    @Test fun unchangedContentComparesEqualForRendererUploadCaching() {
        val first = ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, complete.copy())
        val same = ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, complete.copy())
        val changed = ClusterHudOverlayPolicy.content(ClusterProjectionMode.NAVCAST, complete.copy(speedKmh = 89))
        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        assertFalse(first == changed)
    }
}
