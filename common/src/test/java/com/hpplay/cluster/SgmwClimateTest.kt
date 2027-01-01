package com.hpplay.cluster

import com.sgmw.lingos.hvac.IHvac
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SgmwClimateTest {
    private val calls = mutableListOf<Pair<String, Any?>>()
    private val service = Proxy.newProxyInstance(IHvac::class.java.classLoader, arrayOf(IHvac::class.java)) { _, method, args ->
        calls.add(method.name to args?.singleOrNull())
        null
    } as IHvac

    @Test fun onlyNamedOriginalCommandsAreSentOnce() {
        listOf(HvacCommand.Power(true), HvacCommand.Power(false), HvacCommand.Fan(3), HvacCommand.Fan(0),
            HvacCommand.Direction(4), HvacCommand.Recirculation(true), HvacCommand.Recirculation(false),
            HvacCommand.FrontDefrost(true), HvacCommand.FrontDefrost(false)).forEach { SgmwClimate.send(service, it) }
        assertEquals(listOf("setOnOffStatus" to true, "setOnOffStatus" to false,
            "setWindLevel" to 3, "setWindLevel" to 0, "setWindMode" to 4,
            "setLoopMode" to 1, "setLoopMode" to 2, "setBeforeDeforestOn" to true,
            "setBeforeDeforestOn" to false), calls)
    }

    @Test fun temperatureWritesRawHalfDegreesNotReadbackIndices() {
        for (raw in 14..46) SgmwClimate.send(service, HvacCommand.Temperature(10.0 + raw / 2.0))
        assertEquals((14..46).map { "setTemLevel" to it }, calls)
        assertEquals(24.0, SgmwClimate.decode(true, false, 4, 1, 1, 2, false)!!.targetTemperatureC!!, 0.0)
    }

    @Test fun compressorNeedsASeparateAuthorizedWriterAndDoesNotTogglePower() {
        val commands = mutableListOf<HvacCommand.Property>()
        val ac = HvacCommand.Compressor(true)
        assertFalse(SgmwClimate.send(service, ac))
        assertTrue(SgmwClimate.send(service, ac) { commands.add(it) })
        assertFalse(SgmwClimate.send(service, ac.copy(on = false)) { commands.add(it); false })
        assertEquals(listOf(ac, ac.copy(on = false)), commands)
        assertEquals(622874660 to 1, SgmwProperty.forCommand(ac).let { it.id to it.area })
        assertEquals(589320229 to 2, SgmwProperty.forCommand(HvacCommand.RearDefrost(true)).let { it.id to it.area })
        assertEquals(557863477 to 0, SgmwProperty.forCommand(HvacCommand.EnableAuto).let { it.id to it.area })
        assertTrue(calls.isEmpty())
    }

    @Test fun raw44Is32CAndCannotBeConfirmedByUnknownDiscreteLevel() {
        val state = SgmwClimate.decode(true, false, 0, 2, 2, 2, false)!!
        val request = HvacCommand.Temperature(32.0)
        assertEquals(null, SgmwClimate.matches(state, request))
        assertEquals(true, SgmwClimate.matches(SgmwClimate.withProperties(state, false, true, 44), request))
        assertEquals(false, SgmwClimate.matches(state.copy(targetTemperatureC = 24.0), request))
        assertEquals(true, SgmwClimate.matches(state, HvacCommand.Power(true)))
        assertEquals(false, SgmwClimate.matches(state, HvacCommand.Compressor(true)))
        assertEquals(true, SgmwClimate.matches(state, HvacCommand.Direction(2)))
    }

    @Test fun authorizedPropertySampleUsesOnlyValidAcAndHalfDegreeValues() {
        val state = SgmwClimate.decode(true, false, 0, 2, 3, 1, false)!!
        assertFalse(state.compressorWritable)
        assertEquals(null, state.targetTemperatureC)
        for (raw in 14..46) {
            val actual = SgmwClimate.withProperties(state, true, true, raw)
            assertTrue(actual.compressorWritable)
            assertEquals(true, actual.compressorOn)
            assertEquals(10.0 + raw / 2.0, actual.targetTemperatureC!!, 0.0)
        }
        // 本车写过一次属性后读取会变成不可用：可写性按配置保留，值仍来自 IHvac，不得凭空填充。
        val unreadable = SgmwClimate.withProperties(state, null, true, 0)
        assertTrue(unreadable.compressorWritable)
        assertEquals(state.compressorOn, unreadable.compressorOn)
        assertEquals(state.targetTemperatureC, unreadable.targetTemperatureC)
        assertEquals(state, SgmwClimate.withProperties(state, false, false, 47))
        val readOnly = SgmwClimate.withProperties(state, true, false, 16)
        assertFalse(readOnly.compressorWritable)
        assertEquals(true, readOnly.compressorOn)
        assertEquals(18.0, readOnly.targetTemperatureC!!, 0.0)
    }

    @Test fun propertyFanGearOverridesOnlyValidLevels() {
        val state = SgmwClimate.decode(true, false, 31, 1, 5, 2, true)!!
        assertEquals(1, state.fanLevel)
        // 实车 0x25405016：0=关、1=1 档、3=3 档，跟档位同步。
        assertEquals(3, SgmwClimate.withProperties(state, null, true, 31, 3).fanLevel)
        // 0 与越界不能当档位，必须保留 IHvac 的记忆档位。
        assertEquals(1, SgmwClimate.withProperties(state, null, true, 31, 0).fanLevel)
        assertEquals(1, SgmwClimate.withProperties(state, null, true, 31, 12).fanLevel)
        assertEquals(1, SgmwClimate.withProperties(state, null, true, 31).fanLevel)
        val blank = SgmwClimate.decode(true, false, 31, 0, 5, 2, true)!!
        assertEquals(0, blank.fanLevel)
        assertEquals(4, SgmwClimate.withProperties(blank, null, true, 31, 4).fanLevel)
    }

    @Test fun extraCommandsNeverUseIHvacAndAutoHasNoGuessedOffCommand() {
        assertEquals(null, SgmwClimate.autoStatus(null))
        assertEquals(null, SgmwClimate.autoStatus(255))
        assertEquals(false, SgmwClimate.autoStatus(1))
        assertEquals(true, SgmwClimate.autoStatus(2))
        val rear = HvacCommand.RearDefrost(true)
        val auto = HvacCommand.EnableAuto
        assertFalse(SgmwClimate.send(service, rear))
        assertFalse(SgmwClimate.send(service, auto))
        val state = ClusterClimate(autoClimateOn = false, rearDefrostOn = false,
            autoEnableSupported = true, rearDefrostWritable = true)
        val ready = SgmwClimateReader.Sample(100, state, parked = true, live = true)
        for (command in listOf(rear, auto)) {
            assertTrue(ready.allows(command, 200))
            assertFalse(ready.copy(live = false).allows(command, 200))
            assertFalse(ready.allows(command, 1600))
            assertFalse(ready.copy(state = ClusterClimate()).allows(command, 200))
        }
        assertFalse(ready.copy(state = state.copy(autoClimateOn = true)).allows(auto, 200))
        assertFalse(ready.allows(HvacCommand.Compressor(true), 200))
        assertTrue(calls.isEmpty())
    }

    @Test fun invalidInputsAndExceptionsNeverTriggerAnotherWrite() {
        for (v in listOf(-1, 10, 255)) assertTrue(runCatching { HvacCommand.Fan(v) }.isFailure)
        for (v in listOf(0, 5, 255)) assertTrue(runCatching { HvacCommand.Direction(v) }.isFailure)
        for (v in listOf(16.5, 33.5, 22.25, Double.NaN)) assertTrue(runCatching { HvacCommand.Temperature(v) }.isFailure)
        val unavailable = Proxy.newProxyInstance(IHvac::class.java.classLoader, arrayOf(IHvac::class.java)) { _, method, args ->
            calls.add(method.name to args?.singleOrNull())
            throw IllegalStateException("offline")
        } as IHvac
        assertTrue(runCatching { SgmwClimate.send(unavailable, HvacCommand.Power(true)) }.isFailure)
        assertEquals(listOf("setOnOffStatus" to true), calls)
    }

    @Test fun controlGuardRequiresFreshAdvancingF510cParkingAndNeverFallsBackToCachedData() {
        var now = 0L
        var reply: String? = null
        val guard = WulingHubClusterTelemetrySource(fetch = { _, _ -> reply }, nowMs = { now }, staleAfterMs = 1800)
        fun frame(tick: Int, speed: Int = 0, gear: String = "P", fresh: Boolean = true,
                  valid: Boolean = true, model: String = "F510C") =
            """{"modelId":"$model","uptimeMs":$tick,"speedKmh":$speed,"gear":"$gear","gearValid":$valid,"vehicleFresh":$fresh}"""
        reply = frame(10)
        assertFalse(guard.readParkedF510c()) // 首帧不足以证明已停稳
        reply = frame(11); now = 1000
        assertTrue(guard.readParkedF510c())
        reply = frame(11); now = 1800
        assertTrue(guard.readParkedF510c()) // 仪表时钟按秒推进，本轮未变但仍在有效期内
        now = 2900
        assertFalse(guard.readParkedF510c()) // 超期未推进即撤回，不沿用旧值
        reply = frame(12, speed = 3); now = 3000
        assertFalse(guard.readParkedF510c())
        reply = frame(13, gear = "D"); now = 4000
        assertFalse(guard.readParkedF510c())
        reply = frame(14, fresh = false); now = 5000
        assertFalse(guard.readParkedF510c())
        reply = frame(15, valid = false); now = 6000
        assertFalse(guard.readParkedF510c())
        reply = frame(16, model = "F510S"); now = 7000
        assertFalse(guard.readParkedF510c())
        reply = null; now = 8000
        assertFalse(guard.readParkedF510c())
    }

    @Test fun compressorRequiresPermissionAndLiveDataButNotParking() {
        val on = HvacCommand.Compressor(true)
        val sample = SgmwClimateReader.Sample(100, ClusterClimate(compressorOn = false, compressorWritable = true), parked = false, live = true)
        assertTrue(sample.allows(on, 200))
        assertFalse(sample.allows(on, 1600))
        assertFalse(sample.copy(live = false).allows(on, 200))
        // 这台车写过一次 A/C 属性后就读不回来；此时仍必须能下发，否则第一次写入就把自己锁死。
        assertTrue(sample.copy(state = sample.state.copy(compressorOn = null)).allows(on, 200))
        val ordinary = sample.copy(state = sample.state.copy(compressorWritable = false))
        assertFalse(ordinary.allows(on, 200))
        assertTrue(ordinary.allows(HvacCommand.Fan(3), 200))
    }

    @Test fun staleOrUnavailableVehicleDataBlocksWritesButDoesNotInventReadings() {
        val sample = SgmwClimateReader.Sample(100, ClusterClimate(hvacOn = false), parked = false, live = true)
        assertTrue(sample.writable(100))
        assertFalse(sample.writable(99))
        assertFalse(sample.writable(1600))
        assertFalse(sample.copy(live = false).writable(120))
        assertEquals(false, sample.current(120)?.hvacOn)
    }

    @Test fun liveVehicleDataAllowsClimateWhileMovingAndHubLivenessIgnoresGear() {
        var now = 0L
        var reply: String? = null
        val guard = WulingHubClusterTelemetrySource(fetch = { _, _ -> reply }, nowMs = { now }, staleAfterMs = 1000)
        fun frame(tick: Int, gear: String = "D", speed: Int = 62, fresh: Boolean = true, valid: Boolean = true, model: String = "F510C") =
            """{"modelId":"$model","uptimeMs":$tick,"speedKmh":$speed,"gear":"$gear","gearValid":$valid,"vehicleFresh":$fresh,"soc":50}"""
        reply = frame(10)
        val first = guard.readF510cState()
        assertTrue(first.live)
        assertFalse(first.parked)
        reply = frame(11, gear = "P", speed = 0); now = 700
        val second = guard.readF510cState()
        assertTrue(second.live)
        assertTrue(second.parked)
        reply = frame(11, gear = "P", speed = 0); now = 1400
        val unchanged = guard.readF510cState() // 本轮未推进，但上一帧仍在有效期内
        assertTrue(unchanged.live)
        assertTrue(unchanged.parked)
        now = 1800
        val stale = guard.readF510cState()
        assertFalse(stale.live)
        assertFalse(stale.parked)
        reply = frame(12, fresh = false); now = 1810
        assertFalse(guard.readF510cState().live)
        reply = frame(13, valid = false); now = 1820
        assertFalse(guard.readF510cState().live)
        reply = frame(14, model = "F510S"); now = 1830
        assertFalse(guard.readF510cState().live)
        reply = frame(15); now = 1840
        val moving = guard.readF510cState()
        assertTrue(moving.live)
        assertFalse(moving.parked)
        reply = null; now = 1900
        assertTrue(guard.readF510cState().live) // 抓取失败不立即撤回
        now = 3000
        assertFalse(guard.readF510cState().live)
    }
}
