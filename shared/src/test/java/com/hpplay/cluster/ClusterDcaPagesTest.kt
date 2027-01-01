package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClusterDcaPagesTest {
    @Test fun phoneReceivesEveryDirectionEvenOnFullMapAndNeverGetsALocalFallback() {
        val router = ClusterPageRouter()
        val turns = mutableListOf<Int>()
        val oldOrder = listOf(ClusterDcaPages.TYRES, ClusterDcaPages.ENERGY)
        for (maps in listOf(false, true)) {
            router.reset(local = false, order = oldOrder)
            for (step in listOf(1, 1, -1, -1)) {
                val queued = router.turn(step, maps, oldOrder) { turns.add(it); it > 0 }
                assertEquals(step > 0, queued)
                assertNull(router.localPage)
            }
            router.selectLocal(ClusterDcaPages.TRIP)
            assertNull(router.localPage)
            assertEquals(false, router.turn(0, maps, oldOrder) { error("无方向不发事件") })
        }
        assertEquals(listOf(1, 1, -1, -1, 1, 1, -1, -1), turns)
    }

    @Test fun localCardsRequireOptInAndDoNotSurviveLayoutOrModeChanges() {
        val router = ClusterPageRouter()
        val order = listOf(ClusterDcaPages.MAP, ClusterDcaPages.TYRES, ClusterDcaPages.TRIP)
        assertNull(router.localPage)
        router.reset(true, order)
        router.turn(-1, true, order) { error("本地全屏地图不应操作手机") }
        assertEquals(ClusterDcaPages.TRIP, router.localPage)
        router.reset(true, order)
        assertEquals(ClusterDcaPages.MAP, router.localPage)
        val turns = mutableListOf<Int>()
        repeat(3) { router.turn(1, false, order) { turns.add(it) } }
        assertEquals(listOf(1, 1), turns)
        router.reset(true, order.drop(1))
        assertEquals(ClusterDcaPages.TYRES, router.localPage)
        router.reset(false, order)
        assertNull(router.localPage)
    }

    @Test fun cyclesThroughAllSixPagesInBothDirections() {
        var page = ClusterDcaPages.MAP
        val forward = buildList {
            repeat(ClusterDcaPages.COUNT) {
                page = ClusterDcaPages.next(page, 1)
                add(page)
            }
        }
        assertEquals(listOf(1, 2, 3, 4, 5, 0), forward)
        assertEquals(ClusterDcaPages.ENERGY, ClusterDcaPages.next(ClusterDcaPages.MAP, -1))
        assertEquals(ClusterDcaPages.MAP, ClusterDcaPages.next(ClusterDcaPages.ENERGY, 1))
        assertEquals(1, ClusterDcaPages.next(2, -1))
        assertEquals(0, ClusterDcaPages.normalize(-5 + 5))
        assertEquals(ClusterDcaPages.ENERGY, ClusterDcaPages.normalize(11))
    }

    @Test fun mapsMediaCyclesLocalPagesWithoutDrivingThePhoneAwayFromTheMap() {
        val order = listOf(ClusterDcaPages.MAP, ClusterDcaPages.TYRES, ClusterDcaPages.NOW_PLAYING)
        var page = order.first()
        for (expected in order.drop(1) + order.first()) {
            page = ClusterDcaPages.next(page, 1, order)
            assertEquals(expected, page)
            assertEquals(0, ClusterDcaPages.phonePage(page, mapsMedia = true))
        }
        for (p in ClusterDcaPages.DEFAULT_ORDER) assertEquals(0, ClusterDcaPages.phonePage(p, true))
    }

    @Test fun phoneOnlyHasMapAndAdasStops() {
        assertEquals(0, ClusterDcaPages.phonePage(ClusterDcaPages.MAP))
        assertEquals(1, ClusterDcaPages.phonePage(ClusterDcaPages.NOW_PLAYING))
        assertEquals(1, ClusterDcaPages.phonePage(ClusterDcaPages.ADAS))
        assertEquals(1, ClusterDcaPages.phonePage(ClusterDcaPages.TRIP))
        assertEquals(1, ClusterDcaPages.phonePage(ClusterDcaPages.TYRES))
        assertEquals(1, ClusterDcaPages.phonePage(ClusterDcaPages.ENERGY))
    }

    @Test fun customOrderSkipsDisabledPagesInBothDirections() {
        val order = listOf(ClusterDcaPages.TRIP, ClusterDcaPages.MAP, ClusterDcaPages.ENERGY)
        assertEquals(ClusterDcaPages.ENERGY, ClusterDcaPages.next(ClusterDcaPages.MAP, 1, order))
        assertEquals(ClusterDcaPages.ENERGY, ClusterDcaPages.next(ClusterDcaPages.TRIP, -1, order))
        assertEquals(ClusterDcaPages.TRIP, ClusterDcaPages.next(ClusterDcaPages.ENERGY, 1, order))
        assertEquals(ClusterDcaPages.TYRES, ClusterDcaPages.next(ClusterDcaPages.TRIP, 1, emptyList()))
    }

    @Test fun tripTrackerMeasuresDurationAndAverageSpeedFromObservedMotion() {
        var now = 1_000_000L
        val tracker = ClusterTripTracker { now }
        tracker.update(ClusterTelemetrySnapshot(speedKmh = 0, tripKm = 10.0, odoKm = 50_000))
        assertEquals(10.0, tracker.tripKm!!, 0.0001)
        assertEquals(0.0, tracker.measuredKm, 0.0001)
        repeat(100) {
            now += 1_000L
            tracker.update(ClusterTelemetrySnapshot(speedKmh = 36, tripKm = 10.0 + (it + 1) * 0.01, odoKm = 50_000))
        }
        assertEquals(1.0, tracker.measuredKm, 0.0001)
        assertEquals(100_000L, tracker.movingTimeMs)
        assertEquals(36.0, tracker.averageSpeedKmh!!, 0.0001)
    }

    @Test fun tripTrackerReportsNothingBeforeEnoughMotion() {
        var now = 5_000L
        val tracker = ClusterTripTracker { now }
        tracker.update(ClusterTelemetrySnapshot(speedKmh = 0, tripKm = 0.0))
        assertNull(tracker.averageSpeedKmh)
        assertEquals(0L, tracker.movingTimeMs)
    }

    @Test fun tripTrackerRestartsWhenTripMeterResets() {
        var now = 0L
        val tracker = ClusterTripTracker { now }
        tracker.update(ClusterTelemetrySnapshot(speedKmh = 50, tripKm = 20.0))
        now += 10_000L
        tracker.update(ClusterTelemetrySnapshot(speedKmh = 50, tripKm = 20.5))
        assertEquals(0.5, tracker.measuredKm, 0.0001)
        now += 10_000L
        tracker.update(ClusterTelemetrySnapshot(speedKmh = 50, tripKm = 0.0))
        assertEquals(0.0, tracker.measuredKm, 0.0001)
        assertEquals(0.0, tracker.tripKm!!, 0.0001)
        assertEquals(0L, tracker.movingTimeMs)
    }


    @Test fun tripTrackerIntegratesDriveAndRecoveryEnergy() {
        var now = 1_000L
        val tracker = ClusterTripTracker { now }
        tracker.update(ClusterTelemetrySnapshot(speedKmh = 36, tripKm = 10.0, powerKw = 0))
        val powers = listOf(36, 36, -36, -36)
        powers.forEach { power ->
            now += 1_000L
            tracker.update(
                ClusterTelemetrySnapshot(
                    speedKmh = 36,
                    tripKm = 10.0 + (now / 1_000L) * 0.01,
                    powerKw = power,
                ),
            )
        }
        assertEquals(0.01, tracker.usedEnergyKwh, 0.000001)
        assertEquals(0.01, tracker.recoveredEnergyKwh, 0.000001)
        assertEquals(0.0, tracker.netEnergyKwh, 0.000001)
    }

    @Test fun tireTrackerRecordsPerWheelExtremaAndIgnoresBadReadings() {
        val tracker = ClusterTireTracker()
        tracker.update(ClusterTelemetrySnapshot(tireKpa = listOf(240, 245, 250, 235)))
        tracker.update(ClusterTelemetrySnapshot(tireKpa = listOf(238, 247, 249, 237)))
        tracker.update(ClusterTelemetrySnapshot(tireKpa = listOf(0, 9999, 248, -1)))
        assertEquals(listOf(238, 240), listOf(tracker.min(0)!!, tracker.max(0)!!))
        assertEquals(listOf(245, 247), listOf(tracker.min(1)!!, tracker.max(1)!!))
        assertEquals(listOf(248, 250), listOf(tracker.min(2)!!, tracker.max(2)!!))
        assertEquals(listOf(235, 237), listOf(tracker.min(3)!!, tracker.max(3)!!))
        assertNull(tracker.min(4))
        assertNull(tracker.max(4))
    }

    @Test fun nowPlayingInterpolatesOnlyWhilePlaying() {
        val playing = ClusterNowPlaying(
            title = "Song", playing = true, elapsedMillis = 30_000L,
            positionAtMs = 1_000L, durationMillis = 120_000L,
        )
        assertEquals(35_000L, playing.elapsedAt(6_000L))
        assertEquals(120_000L, playing.elapsedAt(500_000L))
        val paused = playing.copy(playing = false)
        assertEquals(30_000L, paused.elapsedAt(500_000L))
    }
}
