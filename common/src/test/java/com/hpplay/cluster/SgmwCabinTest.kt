package com.hpplay.cluster

import com.sgmw.lingos.hvac.IHvac
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class SgmwCabinTest {
    @Test fun factoryPresetsOnlyTargetComfortAndCanOnlyStopTheActiveOne() {
        val calls = mutableListOf<List<*>>()
        var mode = 0
        var enabled = false
        val api = Proxy.newProxyInstance(IHvac::class.java.classLoader, arrayOf(IHvac::class.java)) { _, method, args ->
            when (method.name) {
                "getScene" -> mode
                "isSceneOn" -> enabled
                "setScene" -> { calls.add(args!!.toList()); null }
                else -> error("Unexpected call ${method.name}")
            }
        } as IHvac
        assertEquals(CabinPreset.OFF, CabinPreset.read(api))
        assertTrue(CabinPreset.COOL.applyTo(api, CabinPreset.OFF))
        mode = 256; enabled = true
        assertEquals(CabinPreset.COOL, CabinPreset.read(api))
        assertFalse(CabinPreset.WARM.applyTo(api, CabinPreset.COOL))
        assertFalse(CabinPreset.OFF.applyTo(api, CabinPreset.WARM))
        assertTrue(CabinPreset.OFF.applyTo(api, CabinPreset.COOL))
        enabled = false
        assertTrue(CabinPreset.WARM.applyTo(api, CabinPreset.OFF))
        for (other in listOf(0, 512, 1024, 65535)) {
            mode = other; enabled = true
            assertNull(CabinPreset.read(api))
            assertFalse(CabinPreset.COOL.applyTo(api, CabinPreset.OFF))
            assertFalse(CabinPreset.OFF.applyTo(api, CabinPreset.COOL))
        }
        assertEquals(listOf(listOf(256, true), listOf(256, false), listOf(768, true)), calls)
    }

    @Test fun typedPreferencesRejectWrongWireTypesAndMissingFeedback() {
        val light = CabinSetting.FOLLOW_HOME
        val time = CabinSetting.LIGHT_DELAY
        assertEquals(0x21705070, light.id)
        assertEquals(0x21705071, time.id)
        assertEquals(2, light.decode(byteArrayOf(2)))
        assertEquals(listOf("15 秒", "30 秒", "60 秒"), time.options)
        assertEquals(3, time.decode(byteArrayOf(3)))
        listOf(null, 2, true, byteArrayOf(), byteArrayOf(1, 2), byteArrayOf(0), byteArrayOf(4)).forEach {
            assertNull(time.decode(it))
        }
        for (key in listOf(CabinSetting.LOCATE_FEEDBACK, CabinSetting.LOCK_FEEDBACK)) {
            assertEquals(1, key.decode(1))
            assertEquals(2, key.decode(2))
            for (invalid in listOf(0, 3, 255, -1, 2.5, byteArrayOf(1), "1")) assertNull(key.decode(invalid))
        }
        assertEquals(4, CabinSetting.entries.map { it.id }.distinct().size)
        assertTrue(runCatching { CabinCommand.Setting(light, 3) }.isFailure)
    }

    @Test fun onlyFreshWritableSettingsAndConfirmedParkingAllowChanges() {
        val key = CabinSetting.FOLLOW_HOME
        val command = CabinCommand.Setting(key, 1)
        val state = CabinState(CabinPreset.OFF, mapOf(key to CabinReading(2, true)))
        val sample = SgmwClimateReader.Sample(100, ClusterClimate(hvacOn = false), parked = true, cabin = state, live = true)
        assertTrue(sample.allowsCabin(command, 101))
        assertFalse(sample.allowsCabin(command.copy(value = 2), 101))
        assertFalse(sample.allowsCabin(command, 1600))
        assertFalse(sample.copy(parked = false).allowsCabin(command, 102))
        assertFalse(sample.copy(cabin = CabinState()).allowsCabin(command, 102))
        assertFalse(sample.copy(cabin = state.copy(settings = mapOf(key to CabinReading(2, false)))).allowsCabin(command, 102))
        assertTrue(sample.allowsCabin(CabinCommand.Preset(CabinPreset.WARM), 110))
        assertFalse(sample.allowsCabin(CabinCommand.Preset(CabinPreset.OFF), 110))
        val moving = sample.copy(parked = false)
        assertTrue(moving.allowsCabin(CabinCommand.Preset(CabinPreset.WARM), 110))
        assertFalse(moving.allowsCabin(command, 110))
        assertFalse(moving.copy(live = false).allowsCabin(CabinCommand.Preset(CabinPreset.WARM), 110))
    }
}
