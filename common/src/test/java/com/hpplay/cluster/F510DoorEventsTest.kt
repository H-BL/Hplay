package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class F510DoorEventsTest {
    private val events = F510DoorEvents()
    private val closed = ClusterTelemetrySnapshot(carBodyWord = 0, doorsOpen = false)
    private val left = closed.copy(carBodyWord = 1, doorsOpen = true, openDoors = listOf("左前"))
    private val right = left.copy(carBodyWord = 2, openDoors = listOf("右前"))
    private val start = 5_000_000_000L

    private fun seed(area: Int = 4) {
        events.observe(area, byteArrayOf(0), true, start - 1, start)
        assertSame(closed, events.correct(closed, start))
    }

    @Test fun allAreasReplaceOnlyTheReportedDoorAndPreserveOtherWarnings() {
        val areas = listOf(1, 4, 16, 64, 0x20000000)
        val bits = listOf(1, 2, 4, 8, 32)
        val names = listOf("左前", "右前", "左后", "右后", "尾门")
        for (i in areas.indices) {
            events.clear()
            seed(areas[i])
            val other = (i + 1) % areas.size
            val raw = left.copy(carBodyWord = 0x1310 or bits[other], lampWord1 = 0x600L, lampWord2 = 7L,
                openDoors = listOf(names[other], "前机盖"), tireKpa = listOf(220, 210, 220, 215), tireAlert = listOf(1, 0, 0, 0))
            events.observe(areas[i], byteArrayOf(1), true, start + 1, start + 2)
            assertEquals(raw.copy(carBodyWord = 0x1310 or bits[i], openDoors = listOf(names[i], "前机盖")),
                events.correct(raw, start + 3))
        }
    }

    @Test fun hubMayLeadAndRepeatedFramesStayCorrectOnlyForThisOpening() {
        seed()
        assertSame(left, events.correct(left, start + 1))
        events.observe(4, byteArrayOf(1), true, start + 2, start + 3)
        for (i in 1..4) {
            val now = start + i * 800_000_000L
            events.observe(4, byteArrayOf(1), true, start + 2, now)
            assertEquals(right, events.correct(left, now))
        }
        val end = start + 3_300_000_000L
        assertSame(closed, events.correct(closed, end))
        events.observe(4, byteArrayOf(1), true, end + 1, end + 1)
        assertSame(left, events.correct(left, end + 2))
    }

    @Test fun missingAndInitialValuesCannotEstablishAnEdge() {
        events.correct(closed, start)
        events.observe(4, byteArrayOf(0), true, 0, start)
        events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
        events.observe(4, byteArrayOf(1), true, start + 2, start + 2)
        assertSame(left, events.correct(left, start + 3))
        events.clear()
        seed()
        events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
        val missing = left.copy(carBodyWord = null)
        assertSame(missing, events.correct(missing, start + 2))
        assertSame(left, events.correct(left, start + 3))
    }

    @Test fun invalidEventsAndCloseNeverSuppressAHubWarning() {
        for ((value, available, at) in listOf(
            Triple(null, true, start + 3), Triple(byteArrayOf(0, 1), true, start + 3),
            Triple(byteArrayOf(2), true, start + 3), Triple(byteArrayOf(1), false, start + 3),
            Triple(byteArrayOf(1), true, start + 4), Triple(byteArrayOf(0), true, start + 1),
            Triple(byteArrayOf(0), true, start + 3), Triple(byteArrayOf(1), true, 0L),
        )) {
            events.clear()
            seed()
            events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
            assertEquals(right, events.correct(left, start + 2))
            events.observe(4, value, available, at, start + 3)
            assertSame(left, events.correct(left, start + 4))
        }
    }

    @Test fun staleOrAmbiguousEdgesAreNotPaired() {
        seed()
        events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
        events.correct(closed, start + 900_000_000L)
        events.observe(4, byteArrayOf(1), true, start + 1, start + 1_500_000_000L)
        assertSame(left, events.correct(left, start + 1_500_000_000L))
        events.clear()
        seed()
        events.observe(16, byteArrayOf(0), true, start, start)
        events.observe(16, byteArrayOf(1), true, start + 1, start + 1)
        events.observe(4, byteArrayOf(1), true, start + 2, start + 2)
        assertSame(left, events.correct(left, start + 3))
        events.clear()
        seed()
        events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
        val multi = left.copy(carBodyWord = 5, openDoors = listOf("左前", "左后"))
        assertSame(multi, events.correct(multi, start + 2))
        assertSame(left, events.correct(left, start + 3))
    }

    @Test fun genericWarningsMissingLabelsAndDuplicatesBreakThePair() {
        for (bad in listOf(
            closed.copy(doorsOpen = true, openDoors = listOf("车门")),
            left.copy(doorsOpen = null), left.copy(openDoors = emptyList()),
            left.copy(openDoors = listOf("左前", "左前")), left.copy(openDoors = listOf("右后")),
        )) {
            events.clear()
            seed()
            events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
            assertSame(bad, events.correct(bad, start + 2))
            assertSame(left, events.correct(left, start + 3))
        }
    }

    @Test fun delayedOrUnconfiguredReadingsDoNotCreateEvidence() {
        seed()
        events.correct(closed, start + 800_000_000L)
        val now = start + 1_600_000_000L
        events.observe(4, byteArrayOf(1), true, start + 1, now)
        events.observe(2, byteArrayOf(0), true, now, now)
        events.observe(2, byteArrayOf(1), true, now + 1, now + 1)
        assertSame(left, events.correct(left, now + 2))
    }

    @Test fun clearDropsBothBaselinesAndMatchedPosition() {
        seed()
        events.observe(4, byteArrayOf(1), true, start + 1, start + 1)
        assertEquals(right, events.correct(left, start + 2))
        events.clear()
        assertSame(left, events.correct(left, start + 3))
        events.correct(closed, start + 4)
        events.observe(4, byteArrayOf(1), true, start + 5, start + 5)
        assertSame(left, events.correct(left, start + 6))
    }
}
