package com.hpplay.cluster

import com.hpplay.ultra.UltraThemeCatalog
import com.hpplay.ultra.UltraThemeRuntime
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeDcaProbeTest {
    @Test fun samplesOnlyTheConfirmedCardAndNeverChangesItsPixels() {
        val probe = NativeDcaProbe(1280, 480)
        val id = UltraThemeCatalog.DIGI_BAND
        val (zone, map) = UltraThemeCatalog.mapZone(id)!!
        val media = UltraThemeRuntime.Scene(id, "starlight", component = "$zone.component.App_com.apple.CarRadio")
        val tires = media.copy(component = "$zone.component.App_com.apple.CarTirePressure_com.apple.tires")
        val frame = ByteArray(1280 * 480 * 4) { -1 }
        for (y in 80 until 400) frame.fill(0, (y * 1280 + 440) * 4, (y * 1280 + 840) * 4)
        assertNull(probe.sample(media.copy(component = map), frame, 0))
        assertNull(probe.sample(media.copy(layoutId = UltraThemeCatalog.MAPS_MEDIA), frame, 1))
        val original = frame.copyOf()
        assertTrue(probe.sample(media, frame, 2)!!.contains("dark=720/720"))
        assertTrue(original.contentEquals(frame))
        assertNull(probe.sample(media, frame, 300))
        frame.fill(-1, 240 * 1280 * 4, 400 * 1280 * 4)
        assertTrue(probe.sample(media, frame, 702)!!.contains("span=255"))
        assertTrue(probe.sample(media, frame, 2300)!!.contains("sample=3"))
        assertNull(probe.sample(media, frame, 5200))
        assertTrue(probe.sample(tires, frame, 5300)!!.contains("TIRES sample=1"))
    }
}
