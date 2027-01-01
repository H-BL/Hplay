package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WulingHubClusterTelemetryTest {
    // Captured from the real multi-firmware ClusterHub /state endpoint (F510C simulator).
    private val hubState =
        """{"modelId":"F510C","screenWidth":1280,"screenHeight":480,"uptimeMs":1276449,""" +
            """"powertrain":"PHEV","themeDark":true,"gear":"D","driveMode":"S","speedKmh":11,""" +
            """"powerKw":16,"powerPct":15,"soc":78,"evRangeKm":126,"fuelRangeKm":412,"fuelBars":5,""" +
            """"odoKm":23456,"tripKm":132.4,"hevOdoKm":4210,"curPage":0,"allowDisp":true,"dispMode":2,""" +
            """"animDone":true,"faultPopupId":0,"adasPopupId":0,"tireKpa":[242,241,238,240],""" +
            """"tireTempC":[28,29,27,27],"tireAlert":[0,0,0,0],"lampWord1":0,"lampWord2":4096,""" +
            """"activeLamps":["engine_fault"],"swVersion":"F510C-V226","clockText":"14:12"}"""

    @Test fun mapsFreshClusterHubStateWithoutInventingValues() {
        val s = WulingHubClusterTelemetry.parse(hubState)
        assertEquals(11, s.speedKmh)
        assertEquals("D", s.gear)
        assertEquals(78, s.socPercent)
        assertEquals(126, s.rangeKm)
        assertEquals(538, s.combinedRangeKm)
        assertEquals(5, s.fuelBars)
        // Raw hub value 5 is on the base FuelGauge 0..100 scale (low fuel), not /8 segments.
        assertEquals(0, s.fuelPercent)
        assertTrue(s.fuelLow)
        assertEquals(true, s.isHybrid)
        assertEquals("混动", s.powertrainLabel)
        assertEquals(false, s.doorsOpen)
        assertNull(s.charging)
        assertEquals(emptyList<String>(), s.openDoors)
        assertEquals(listOf(242, 241, 238, 240), s.tireKpa)
        assertEquals(listOf(28, 29, 27, 27), s.tireTempC)
        assertEquals(132.4, s.tripKm!!, 0.001)
        assertTrue(s.hasDisplayFields)
        assertTrue(s.alerts.isEmpty())
    }

    @Test fun f510cKeepsEcoPlusDistinctFromEco() {
        fun mode(raw: String) = WulingHubClusterTelemetry.parse(
            """{"uptimeMs":1,"modelId":"F510C","driveMode":"$raw"}""",
        ).driveMode
        assertEquals("EP", mode("e"))
        assertEquals("EP", mode("EP"))
        assertEquals("E", mode("E"))
        for (raw in listOf("N", "n", "S", "s")) assertEquals(raw.uppercase(), mode(raw))
        assertNull(mode("P"))
        assertNull(WulingHubClusterTelemetry.parse("""{"uptimeMs":1,"modelId":"F510C"}""").driveMode)
    }

    @Test fun unknownGaugeDoesNotMeanEmptyOrInvalidateIndependentRange() {
        fun reading(raw: Int) = WulingHubClusterTelemetry.parse(
            """{"uptimeMs":10,"powertrain":"PHEV","fuelBars":$raw,"fuelRangeKm":123,"fuelIndicator":2}""",
        )
        val unknown = reading(255)
        assertNull(unknown.fuelFraction)
        assertNull(unknown.fuelPercent)
        assertFalse(unknown.fuelLow)
        assertEquals(123, unknown.fuelRangeKm)
        assertEquals(123, unknown.rangeKm)
        assertNull(unknown.combinedRangeKm)
        assertEquals(2, unknown.fuelIndicator)
        assertEquals(0, reading(0).fuelPercent)
        assertTrue(reading(0).fuelLow)
    }

    @Test fun pureEvHasNoFuelAndReportsEvLabel() {
        val json =
            """{"uptimeMs":500,"swVersion":"X","powertrain":"EV","soc":66,"evRangeKm":310,""" +
                """"fuelRangeKm":0,"fuelBars":0,"speedKmh":20,"gear":"D","lampWord1":0}"""
        val s = WulingHubClusterTelemetry.parse(json)
        assertEquals(false, s.isHybrid)
        assertEquals("纯电", s.powertrainLabel)
        assertEquals(0, s.fuelBars)
        assertEquals(310, s.rangeKm)
    }

    @Test fun zeroRangeIsARealReadingAndPopupTextUnescapes() {
        val s = WulingHubClusterTelemetry.parse(
            """{"uptimeMs":1,"evRangeKm":0,"fuelRangeKm":0,"faultPopupText":"检查\"A\""}""",
        )
        assertEquals(0, s.evRangeKm)
        assertEquals(0, s.fuelRangeKm)
        assertEquals(0, s.rangeKm)
        assertEquals("检查\"A\"", s.faultPopupText)
    }

    @Test fun f510cTirePageRejectsUnavailableSamplesAndKeepsTheOtherWheelPositions() {
        val sample = """{"modelId":"F510C","vehicleFresh":true,"frameSequence":15317,"uptimeMs":3817992,"tireKpa":[251,251,259,256],"tireTempC":[4,3,4,3],"tireAlert":[0,0,0,0]}"""
        val oldHub = WulingHubClusterTelemetry.parse(sample)
        assertEquals(listOf(251, 251, 259, 256), oldHub.tireKpa)
        val unavailable = WulingHubClusterTelemetry.parse(sample.dropLast(1) + ""","tirePageUnavailable":true}""")
        assertNull(unavailable.tireKpa)
        assertNull(unavailable.tireTempC)
        val mixed = WulingHubClusterTelemetry.parse(sample.replace("[0,0,0,0]", "[0,2,1,4]"))
        assertEquals(listOf(251, 0, 259, 256), mixed.tireKpa)
        assertNull(WulingHubClusterTelemetry.parse(sample.replace("true", "false")).tireKpa)
    }

    @Test fun mapsTiresBodyWordAndDriverAssist() {
        val json =
            """{"uptimeMs":900,"swVersion":"F510S-V1","speedKmh":30,"gear":"D","carBodyWord":19,""" +
                """"tireKpa":[242,241,238,240],"tireAlert":[0,0,1,0],"driverAssist":{"word60":0,""" +
                """"word64":0,"setSpeedKmh":80,"followingGap":2,"speedLimitKmh":60,""" +
                """"laneDeparture":2,"rearCollision":true,"targetType":1,"targetColor":2,""" +
                """"leftLineType":1,"leftLineColor":1,"rightLineType":2,"rightLineColor":3,""" +
                """"laneChange":1,"workingIndicator":4,"takeover":2,"memoryDriving":1,""" +
                """"accState":2,"frontCollision":3,"speedLimitCode":13,"trafficLight":3},""" +
                """"lampWord1":204,"lampWord2":2048,"autoHighBeamMode":2,"hdcState":1,""" +
                """"brakeRedActive":true,"brakeYellowActive":false,"faultPopupId":7,""" +
                """"faultPopupText":"请检查制动系统","adasPopupId":3,"adasPopupText":"请立即接管",""" +
                """"hevOdoKm":12345,"hybridMode":2,"fuelIndicator":1}""""
        val s = WulingHubClusterTelemetry.parse(json)
        assertEquals(listOf(242, 241, 238, 240), s.tireKpa)
        assertEquals(listOf(0, 0, 1, 0), s.tireAlert)
        assertEquals(19, s.carBodyWord)
        assertEquals(listOf("左前", "右前"), s.openDoors) // 0x10 不是前机盖或尾门。
        assertEquals(false, s.tailgateOpen)
        assertEquals(80, s.cruiseSetKmh)
        assertEquals(60, s.speedLimitKmh)
        assertEquals(2, s.laneDeparture)
        assertEquals(true, s.rearCollision)
        assertEquals(1, s.adasTargetType)
        assertEquals(2, s.adasTargetColor)
        assertEquals(1, s.adasLeftLineType)
        assertEquals(1, s.adasLeftLineColor)
        assertEquals(2, s.adasRightLineType)
        assertEquals(3, s.adasRightLineColor)
        assertEquals(2, s.adasFollowingGap)
        assertEquals(1, s.adasLaneChange)
        assertEquals(4, s.adasWorkingIndicator)
        assertEquals(2, s.adasTakeover)
        assertEquals(1, s.adasMemoryDriving)
        assertEquals(2, s.adasAccState)
        assertEquals(3, s.adasFrontCollision)
        assertEquals(13, s.adasSpeedLimitCode)
        assertEquals(3, s.adasTrafficLight)
        assertEquals(204L, s.lampWord1)
        assertEquals(2048L, s.lampWord2)
        assertEquals(2, s.autoHighBeamMode)
        assertEquals(1, s.hdcState)
        assertEquals(true, s.brakeRedActive)
        assertEquals(false, s.brakeYellowActive)
        assertEquals(7, s.faultPopupId)
        assertEquals("请检查制动系统", s.faultPopupText)
        assertEquals(3, s.adasPopupId)
        assertEquals("请立即接管", s.adasPopupText)
        assertEquals(12345L, s.hevOdoKm)
        assertEquals(2, s.hybridMode)
        assertEquals(1, s.fuelIndicator)
        assertEquals(true, s.leftTurnOn)
        assertEquals(true, s.rightTurnOn)
        assertEquals(true, s.hazardsOn)
        assertEquals(true, s.highBeamOn)
        assertEquals(true, s.lowBeamOn)
        assertEquals(true, s.hvOn)
        assertEquals("HEV", s.hybridLabel)
        assertTrue(s.hasAssistSignals)
    }

    @Test fun uninitializedHubDefaultsAreNotLiveData() {
        val defaults =
            """{"modelId":"F510S","screenWidth":1280,"screenHeight":480,"uptimeMs":0,""" +
                """"gear":"P","driveMode":"N","speedKmh":0,"soc":80,"evRangeKm":100,""" +
                """"fuelRangeKm":600,"lampWord1":0,"lampWord2":0,"swVersion":"","animDone":false}"""
        val s = WulingHubClusterTelemetry.parse(defaults)
        assertNull(s.speedKmh); assertNull(s.gear); assertNull(s.socPercent); assertNull(s.rangeKm)
        assertNull(s.doorsOpen); assertFalse(s.hasDisplayFields); assertTrue(s.alerts.isEmpty())
        assertTrue(WulingHubClusterTelemetry.parse("{}").alerts.isEmpty())
        assertTrue(WulingHubClusterTelemetry.parse("not json").alerts.isEmpty())
    }

    @Test fun bodyIdentifiesEachDoorAndTailgateWithoutDuplicatingLampWarnings() {
        val names = listOf("左前", "右前", "左后", "右后")
        for ((bit, name) in names.withIndex()) {
            val s = WulingHubClusterTelemetry.parse(
                """{"uptimeMs":1,"modelId":"F510C","carBodyWord":${1 shl bit}}""",
            )
            assertEquals(listOf(name), s.openDoors)
            assertEquals(true, s.doorsOpen)
            assertNull(s.hoodOpen)
        }
        val all = WulingHubClusterTelemetry.parse(
            """{"uptimeMs":2,"modelId":"F510C","carBodyWord":47,"lampWord1":1792}""",
        )
        assertEquals(names + listOf("前机盖", "尾门"), all.openDoors)
        assertEquals(true, all.hoodOpen)
        assertEquals(true, all.tailgateOpen)
        val tail = WulingHubClusterTelemetry.parse("""{"uptimeMs":3,"modelId":"F510C","carBodyWord":32}""")
        assertEquals(listOf("尾门"), tail.openDoors)
        assertEquals(true, tail.doorsOpen)
        assertEquals(true, tail.tailgateOpen)
    }

    @Test fun bodyZeroNeedsLiveProtocolEvidenceAndMissingSignalsStayUnknown() {
        fun parse(fields: String, model: String = "F510C") = WulingHubClusterTelemetry.parse(
            """{"uptimeMs":1,"vehicleFresh":true,"modelId":"$model","speedKmh":20,$fields}""",
        ).also { assertEquals(20, it.speedKmh) }
        for (s in listOf(
            parse(""""activeLamps":["hood_open","trunk_open","charging_line","rear_fog"]"""),
            parse(""""carBodyWord":0,"powertrain":"PHEV","driverAssist":null"""),
            parse(""""carBodyWord":0,"powertrainCode":"0","driverAssist":{"word60":0}"""),
            parse(""""carBodyWord":-1,"lampWord1":-1"""),
            parse(""""carBodyWord":65536,"lampWord1":4294967296"""),
            parse(""""carBodyWord":801""", model = "UNKNOWN"),
        )) {
            assertNull(s.carBodyWord)
            assertNull(s.doorsOpen)
            assertTrue(s.openDoors.isEmpty())
            assertNull(s.hoodOpen)
            assertNull(s.tailgateOpen)
            assertNull(s.leftTurnOn)
            assertNull(s.rightTurnOn)
            assertNull(s.pluggedIn)
            assertNull(s.rearFogOn)
            assertNull(s.frontFogOn)
        }
        for (s in listOf(
            parse(""""carBodyWord":0,"powertrainCode":0"""),
            parse(""""carBodyWord":0,"driverAssist":{"word60":0,"word64":0}"""),
        )) {
            assertEquals(0, s.carBodyWord)
            assertEquals(false, s.doorsOpen)
            assertEquals(false, s.tailgateOpen)
            assertEquals(false, s.leftTurnOn)
            assertNull(s.hoodOpen)
        }
    }

    @Test fun lampWordsProduceDoorAlertsAndCharging() {
        val lamp1 = (1L shl 8) or (1L shl 10) or (1L shl 12)
        val json =
            """{"uptimeMs":500,"swVersion":"F510C-V226","speedKmh":45,"gear":"D","soc":18,""" +
                """"evRangeKm":25,"fuelRangeKm":380,"lampWord1":$lamp1,"lampWord2":0}"""
        val s = WulingHubClusterTelemetry.parse(json)
        assertEquals(45, s.speedKmh)
        assertEquals(18, s.socPercent)
        assertEquals(25, s.rangeKm)
        assertEquals(true, s.doorsOpen)
        assertEquals(listOf("车门", "尾门"), s.openDoors)
        assertEquals(true, s.tailgateOpen)
        assertEquals(false, s.pluggedIn)
        assertEquals(true, s.charging)
        val alerts = s.alerts
        assertTrue(alerts.any { it.code == "door_open" && it.severity == ClusterAlertSeverity.CAUTION })
        assertTrue(alerts.any { it.code == "low_soc" && it.severity == ClusterAlertSeverity.CRITICAL })
        assertTrue(alerts.any { it.code == "low_range" && it.severity == ClusterAlertSeverity.CRITICAL })
        assertTrue(alerts.any { it.code == "charging" && it.severity == ClusterAlertSeverity.INFO })
        // ULTRA overlay only takes non-INFO alerts (top 3), same as earlier Hplay policy.
        val ultra = ClusterHudOverlayPolicy.content(ClusterProjectionMode.ULTRA, s)
        assertTrue(ultra.telemetry == null)
        assertTrue(ultra.alerts.none { it.severity == ClusterAlertSeverity.INFO })
        assertTrue(ultra.alerts.size <= 3)
    }

    @Test fun outOfRangeAndMissingFieldsStayUnknown() {
        val json =
            """{"uptimeMs":500,"swVersion":"X","speedKmh":301,"gear":"X","soc":101,"evRangeKm":0,"fuelRangeKm":0,"lampWord1":0}"""
        val s = WulingHubClusterTelemetry.parse(json)
        assertNull(s.speedKmh); assertNull(s.gear); assertNull(s.socPercent)
        // Zero range is a valid reading and must be kept; combined range stays 0.
        assertEquals(0, s.evRangeKm); assertEquals(0, s.fuelRangeKm); assertEquals(0, s.rangeKm)
        assertNull(s.charging); assertEquals(false, s.doorsOpen)
        // Range 0 is real data now, so hasDisplayFields is true; invalid values remain null.
        assertTrue(s.hasDisplayFields)
    }

    @Test fun fallbackUsedWhenPrimaryHasNoFreshData() {
        val empty = ClusterTelemetrySnapshot()
        val ling = ClusterTelemetrySnapshot(speedKmh = 66, gear = "D")
        val primary = object : ClusterTelemetrySource { override fun read() = empty }
        val fallback = object : ClusterTelemetrySource { override fun read() = ling }
        assertEquals(ling, FallbackClusterTelemetrySource(primary, fallback).read())

        val hub = WulingHubClusterTelemetry.parse(hubState)
        val p2 = object : ClusterTelemetrySource { override fun read() = hub }
        val f2 = object : ClusterTelemetrySource { override fun read() = ling }
        assertEquals(hub, FallbackClusterTelemetrySource(p2, f2).read())
    }

    @Test fun respectsExplicitGearValidityAndReadsOnlyNestedAssistAndWholeWheels() {
        val json = """{"uptimeMs":3,"gear":"D","gearValid":false,"speedKmh":1.9,"setSpeedKmh":90,"driverAssist":{"setSpeedKmh":65},"tireKpa":[221,null,220,220,219]}"""
        val s = WulingHubClusterTelemetry.parse(json)
        assertNull(s.gear)
        assertNull(s.speedKmh)
        assertNull(s.tireKpa)
        assertEquals(65, s.cruiseSetKmh)
        assertNull(WulingHubClusterTelemetry.parse("""{"uptimeMs":2,"driverAssist":null,"setSpeedKmh":80}""").cruiseSetKmh)
    }

    @Test fun missingFieldsDisconnectAndFrozenUptimeWithdrawHubSignals() {
        var now = 0L
        fun frame(tick: Int, fresh: Boolean = true) =
            """{"modelId":"F510C","uptimeMs":$tick,"vehicleFresh":$fresh,"driveMode":"e","carBodyWord":33,"lampWord1":2672,"powertrain":"PHEV","evRangeKm":50,"fuelRangeKm":100}"""
        var body = frame(1)
        val hub = WulingHubClusterTelemetrySource(fetch = { _, _ -> body }, nowMs = { now }, staleAfterMs = 1000)
        val live = hub.read()
        assertEquals(listOf("左前", "前机盖", "尾门"), live.openDoors)
        assertEquals(true, live.pluggedIn)
        assertEquals(150, live.combinedRangeKm)
        body = """{"uptimeMs":2,"modelId":"F510C","driveMode":"E"}"""
        assertEquals(ClusterTelemetrySnapshot(driveMode = "E"), hub.read())
        body = frame(3)
        assertEquals(live, hub.read())
        body = frame(3, fresh = false)
        val empty = ClusterTelemetrySnapshot()
        assertEquals(empty, WulingHubClusterTelemetry.parse(body))
        assertEquals(empty, hub.read())
        body = frame(3)
        assertEquals(empty, hub.read())
        body = frame(4)
        assertEquals(live, hub.read())
        now += 1000
        assertEquals(empty, hub.read())
    }

    @Test fun interruptedHttpCannotMakeAFrozenHubSnapshotFreshAgain() {
        var time = 0L
        var body: String? = hubState
        val src = WulingHubClusterTelemetrySource(fetch = { _, _ -> body }, nowMs = { time })
        assertEquals(11, src.read().speedKmh)
        time = 1000
        body = null
        assertNull(src.read().speedKmh)
        time = 2500
        body = hubState
        assertNull(src.read().speedKmh)
        body = hubState.replace("1276449", "1276450")
        assertEquals(11, src.read().speedKmh)
    }

    @Test fun httpSourceRejectsStaleUptimeAndEmptyBodies() {
        val clock = longArrayOf(1000)
        var body: String? = hubState.replace("1276449", "500")
        val src = WulingHubClusterTelemetrySource(
            fetch = { _, _ -> body },
            nowMs = { clock[0] },
            staleAfterMs = 2000,
        )
        val first = src.read()
        assertEquals(11, first.speedKmh)
        clock[0] += 1500
        assertEquals(11, src.read().speedKmh) // within stale window
        clock[0] += 1500 // uptime unchanged -> 3s since last change -> stale
        assertFalse(src.read().hasDisplayFields)

        body = null
        assertFalse(src.read().hasDisplayFields)
        body = """{"uptimeMs":0,"swVersion":"","speedKmh":0,"soc":80}"""
        assertFalse(src.read().hasDisplayFields)
    }
}
