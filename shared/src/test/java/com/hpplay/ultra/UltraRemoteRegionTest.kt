package com.hpplay.ultra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraRemoteRegionTest {
    private val layout = UltraThemeCatalog.DIGI_RING
    private val zoneId = "13810C29-CC04-5887-9815-22219CA34620"
    private val fields = mapOf(
        "identifier" to "popover:alert?zone=$zoneId&shadowID=popover",
        "bounds" to listOf(1290, 30, 600, 600), "transform2D" to listOf(1, 0, 0, 1, 0, 0),
        "cumulative_opacity" to 0.5, "opacity" to 1, "corner_radius" to 40,
    )

    @Test fun parsesOnlyVisibleCurrentLayoutPopoversAndNeverOverwritesTheSpeedZone() {
        val result = UltraRemoteRegion.parse(layout, mapOf("notification" to fields)).single()
        assertEquals(UltraThemeCatalog.rightDial, result.zone)
        assertEquals(0.5f, result.opacity, 0f)
        assertEquals(40f, result.radius, 0f)
        assertTrue(UltraRemoteRegion.parse(UltraThemeCatalog.DIGI_BAND, listOf(fields)).isEmpty())
        for (change in listOf("identifier" to "popover:test?zone=595BA213-0DDE-5379-B3EB-64E206260778",
            "identifier" to "comp:$zoneId", "cumulative_opacity" to 0, "bounds" to listOf(0, 0, 1920, 720),
            "bounds" to listOf(1300, 30, 600, 600), "transform2D" to listOf(1, 0, 0, 1, Float.NaN, 0))) {
            assertTrue(UltraRemoteRegion.parse(layout, listOf(fields + change)).isEmpty())
        }
    }

    @Test fun mapsMediaUsesRequestZonesInsteadOfTheFullMap() {
        val maps = UltraThemeCatalog.Layout.MAPS_MEDIA
        assertEquals(null, UltraThemeCatalog.popoverZone(maps, UltraThemeCatalog.mapZone(maps.id)!!.first))
        val art = UltraThemeCatalog.popoverZone(maps, "2C0D06EB-E4D1-5744-8E91-D804B2F52BCA")!!
        assertEquals(UltraThemeCatalog.Zone(1250, 46, 570, 574), art)
        for (style in UltraThemeCatalog.Layout.entries.filter { it != maps }) {
            val zone = UltraThemeCatalog.mapZone(style.id)!!.first
            assertEquals(UltraThemeCatalog.dynamicCard, UltraThemeCatalog.popoverZone(style, zone))
        }
    }
}
