package com.hpplay.ultra

import com.hpplay.airplay.AirPlayThemeConfig
import com.hpplay.cluster.ClusterTelemetrySnapshot
import com.hpplay.cluster.HvacCommand
import com.hpplay.iap2.message.Iap2NowPlayingState
import com.hpplay.iap2.message.Iap2PlaybackStatus
import com.hpplay.ultra.UltraVehicleState.Companion.BATTERY_LEVEL
import com.hpplay.ultra.UltraVehicleState.Companion.LANE_HIGH
import com.hpplay.ultra.UltraVehicleState.Companion.LANE_NORMAL
import com.hpplay.ultra.UltraVehicleState.Companion.SPEED
import com.hpplay.ultra.UltraVehicleState.Companion.TRANSMISSION
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UltraVehicleLaneTest {
    private data class Token(val id: Int)

    private val owner = Any()
    private val normal = Token(1)
    private val high = Token(2)
    private val normalFrames = mutableListOf<ByteArray>()
    private val highFrames = mutableListOf<ByteArray>()
    private val logs = mutableListOf<String>()
    private val runtime = UltraThemeRuntime(AirPlayThemeConfig(), log = { logs.add(it) })
    private val state = runtime.vehicleState

    @Before fun bind() {
        state.onTelemetry(ClusterTelemetrySnapshot())
        runtime.bindChannel(owner, LANE_NORMAL, normal) { normalFrames.add(it) }
        runtime.bindChannel(owner, LANE_HIGH, high) { highFrames.add(it) }
    }

    @After fun close() = runtime.close()

    private fun frame(command: String, values: Any?): ByteArray {
        val inner = Opack.dict("command" to command, "transactionID" to 17L, "values" to values)
        return Opack.encode(Opack.dict("pluginID" to 0L, "pluginData" to Opack.encode(inner)))
    }

    private fun decode(frame: ByteArray): OVal {
        val outer = requireNotNull(Opack.decode(frame))
        assertEquals(0L, outer.get("pluginID")?.asInt())
        return requireNotNull(Opack.decode(requireNotNull(outer.get("pluginData")?.asData())))
    }

    private fun request(lane: String, values: Any?, command: String = "registerRequest"): OVal {
        val token = if (lane == LANE_HIGH) high else normal
        val reply = decode(runtime.receiveChannel(lane, token, frame(command, values)).single())
        assertEquals(command.removeSuffix("Request") + "Response", reply.get("command")?.asStr())
        assertEquals(17L, reply.get("transactionID")?.asInt())
        return reply
    }

    private fun OVal.fields(key: String = "values"): Map<Long, OVal> {
        val entries = get(key)?.asDict().orEmpty()
        return entries.associate { requireNotNull(it.first.asInt()) to it.second }.also {
            assertEquals("duplicate IID", entries.size, it.size)
        }
    }

    private fun notification(frames: MutableList<ByteArray>): Map<Long, OVal> {
        val note = decode(frames.single())
        frames.clear()
        assertEquals("updateNotify", note.get("command")?.asStr())
        return note.fields()
    }

    @Test fun splitsByIidAndUsesOnlyOneSubscribedLanePerChange() {
        request(LANE_NORMAL, listOf(SPEED, TRANSMISSION, SPEED))
        request(LANE_NORMAL, listOf(SPEED))
        request(LANE_HIGH, listOf(BATTERY_LEVEL))
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 42, gear = "D", socPercent = 67))
        assertEquals(mapOf(SPEED to OVal.Num(42), TRANSMISSION to OVal.Num(68)), notification(normalFrames))
        assertEquals(mapOf(BATTERY_LEVEL to OVal.Num(67)), notification(highFrames))

        assertEquals(OVal.Num(42), request(LANE_HIGH, listOf(SPEED, SPEED)).fields()[SPEED])
        assertEquals(3, state.diagnostics()["followed"])
        assertEquals(mapOf(LANE_NORMAL to listOf(SPEED, TRANSMISSION), LANE_HIGH to listOf(SPEED, BATTERY_LEVEL)),
            state.diagnostics()["subscribedIdsByLane"])
        val next = ClusterTelemetrySnapshot(speedKmh = 43, gear = "R", socPercent = 66)
        state.onTelemetry(next)
        assertEquals(mapOf(TRANSMISSION to OVal.Num(82)), notification(normalFrames))
        assertEquals(mapOf(SPEED to OVal.Num(43), BATTERY_LEVEL to OVal.Num(66)), notification(highFrames))
        state.onTelemetry(next)
        assertTrue(normalFrames.isEmpty() && highFrames.isEmpty())

        request(LANE_HIGH, listOf(SPEED), "unregisterRequest")
        state.onTelemetry(next.copy(speedKmh = 44))
        assertEquals(mapOf(SPEED to OVal.Num(44)), notification(normalFrames))
        assertTrue(highFrames.isEmpty())
    }

    @Test fun wildcardsStayOnTheRequestingLaneAndDoNotTurnMissingValuesIntoZero() {
        request(LANE_NORMAL, listOf(SPEED))
        val all = request(LANE_HIGH, "*")
        assertFalse(SPEED in all.fields())
        assertEquals(OVal.Num(-6727), all.fields("errors")[SPEED])
        assertEquals(state.diagnostics()["characteristics"], state.diagnostics()["followed"])
        request(LANE_HIGH, listOf("*"), "unregisterRequest")
        assertEquals(listOf(SPEED), state.diagnostics()["subscribedIds"])
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 10))
        assertEquals(mapOf(SPEED to OVal.Num(10)), notification(normalFrames))
        state.onTelemetry(ClusterTelemetrySnapshot())
        assertEquals(mapOf(SPEED to OVal.Null), notification(normalFrames))
        assertTrue(highFrames.isEmpty())
        request(LANE_NORMAL, "*", "unregisterRequest")
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 11))
        assertTrue(normalFrames.isEmpty() && highFrames.isEmpty())
    }

    @Test fun badRegistrationsDoNotSubscribeUnknownIdsOrClearValidSubscriptions() {
        val registered = request(LANE_NORMAL, listOf(SPEED, 99999L, 99999L))
        assertEquals(OVal.Num(-6727), registered.fields("errors")[99999L])
        runtime.bindChannel(Any(), "unknown", high) { error("not a vehicle channel") }
        assertTrue(runtime.receiveChannel("unknown", high, frame("registerRequest", "*")).isEmpty())
        assertTrue(runtime.receiveChannel(LANE_HIGH, high, byteArrayOf(0)).isEmpty())
        for (bad in listOf(null, false, SPEED, "3842", listOf("*", false), listOf("3842", 3842.0))) {
            request(LANE_HIGH, bad)
            request(LANE_NORMAL, bad, "unregisterRequest")
        }
        assertEquals(listOf(SPEED), state.diagnostics()["subscribedIds"])
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 23, adasPopupText = "private notice"))
        assertEquals(mapOf(SPEED to OVal.Num(23)), notification(normalFrames))
        assertTrue(highFrames.isEmpty())
        assertFalse(state.diagnostics().toString().contains("private notice"))
        assertFalse(logs.any { it.contains("private notice") })
    }

    @Test fun replacingOrRemovingOneLaneRejectsOldPacketsWithoutResettingItsPeer() {
        request(LANE_NORMAL, listOf(SPEED))
        request(LANE_HIGH, listOf(SPEED, TRANSMISSION))
        val replacement = high.copy() // Equal tokens are not necessarily the same tunnel.
        val newFrames = mutableListOf<ByteArray>()
        runtime.bindChannel(owner, LANE_HIGH, replacement) { newFrames.add(it) }
        val register = frame("registerRequest", listOf(TRANSMISSION))
        assertTrue(runtime.receiveChannel(LANE_HIGH, high, register).isEmpty())
        assertTrue(runtime.receiveChannel(LANE_NORMAL, replacement, register).isEmpty())
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 20, gear = "D"))
        assertEquals(mapOf(SPEED to OVal.Num(20)), notification(normalFrames))
        assertTrue(highFrames.isEmpty() && newFrames.isEmpty())

        runtime.receiveChannel(LANE_HIGH, replacement, register).single()
        runtime.bindChannel(owner, LANE_HIGH, replacement) { newFrames.add(it) }
        assertTrue(runtime.receiveChannel(LANE_HIGH, high, frame("unregisterRequest", "*")).isEmpty())
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 20, gear = "P"))
        assertEquals(mapOf(TRANSMISSION to OVal.Num(80)), notification(newFrames))
        state.setSender(LANE_HIGH, null)
        assertTrue(runtime.receiveChannel(LANE_HIGH, replacement, register).isEmpty())
        assertEquals(listOf(SPEED), state.diagnostics()["subscribedIds"])
    }

    @Test fun aReopenedHighPrioritySocketMustRegisterAgainWhileNormalContinues() {
        request(LANE_NORMAL, listOf(SPEED))
        request(LANE_HIGH, listOf(SPEED))
        runtime.channelConnection(LANE_HIGH, high, null)
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 21))
        assertEquals(OVal.Num(21), notification(normalFrames)[SPEED])
        runtime.channelConnection(LANE_HIGH, high) { highFrames.add(it) }
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 22))
        assertEquals(OVal.Num(22), notification(normalFrames)[SPEED])
        assertTrue(highFrames.isEmpty())
        request(LANE_HIGH, listOf(SPEED))
        runtime.channelConnection(LANE_HIGH, high.copy(), null)
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 23))
        assertEquals(OVal.Num(23), notification(highFrames)[SPEED])
        assertTrue(normalFrames.isEmpty())
    }

    @Test fun newOwnerStartsEmptyAndLateReleaseCannotClearItsRegistration() {
        request(LANE_NORMAL, listOf(SPEED))
        request(LANE_HIGH, listOf(TRANSMISSION))
        val next = Any()
        runtime.bindChannel(next, LANE_NORMAL, next) { normalFrames.add(it) }
        assertEquals(0, state.diagnostics()["followed"])
        val register = frame("registerRequest", listOf(SPEED))
        assertTrue(runtime.receiveChannel(LANE_NORMAL, normal, register).isEmpty())
        assertTrue(runtime.receiveChannel(LANE_HIGH, high, register).isEmpty())
        runtime.receiveChannel(LANE_NORMAL, next, register).single()
        runtime.releaseChannels(owner)
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 12, gear = "R"))
        assertEquals(mapOf(SPEED to OVal.Num(12)), notification(normalFrames))
        assertTrue(highFrames.isEmpty())
        runtime.releaseChannels(next)
        assertTrue(runtime.receiveChannel(LANE_NORMAL, next, register).isEmpty())
        assertEquals(0, state.diagnostics()["followed"])
        assertEquals(emptyList<String>(), state.diagnostics()["senders"])
    }

    @Test fun writesReplyLocallyButNotifyOnlyTheSubscribedLaneForEachField() {
        request(LANE_NORMAL, listOf(3086L, 3087L))
        request(LANE_HIGH, listOf(3087L))
        val values = Opack.intDict(listOf(3086L to "content", 3087L to true, 3368L to 1L))
        val replies = runtime.receiveChannel(LANE_NORMAL, normal, frame("writeRequest", values))
        assertEquals("writeResponse", decode(replies.first()).get("command")?.asStr())
        assertEquals(mapOf(3086L to OVal.Str("content")), notification(replies.drop(1).toMutableList()))
        assertEquals(mapOf(3087L to OVal.Bool(true)), notification(highFrames))
        assertTrue(normalFrames.isEmpty())
    }

    @Test fun carPlayMusicUsesOneReadOnlyMediaSourceAndNoFakeRadioStations() {
        val catalog = request(LANE_NORMAL, null, "configRequest").get("values")!!.get("accessories")!!.asArr()!!
        fun service(id: Long) = catalog.single { it.get("iid")?.asInt() == id }.get("services")!!.asArr()!!.single()
        val source = service(4096L)
        assertEquals(0x14000006L, source.get("type")?.asInt())
        val sourceFields = source.get("characteristics")!!.asArr()!!
        assertEquals("MEDIA", sourceFields.first().get("initialValue")?.asStr())
        assertEquals("CarPlay", sourceFields.last().get("initialValue")?.asStr())
        val playing = service(4352L)
        assertEquals(0x14000001L, playing.get("type")?.asInt())
        val fields = playing.get("characteristics")!!.asArr()!!
        assertEquals((4354L..4359L).toList(), fields.map { it.get("iid")?.asInt() })
        assertTrue((sourceFields + fields).all { it.get("writable")?.asBool() == false })
        assertEquals(4367L, fields.single { it.get("iid")?.asInt() == 4358L }.get("iidNotifier")?.asInt())
        assertEquals(OVal.Bool(true), request(LANE_NORMAL, listOf(4179L)).fields()[4179L])
    }

    @Test fun realMusicChangesPauseArtworkAndDisconnectStayOnTheirOwnSubscribedSession() {
        val song = Iap2NowPlayingState(title = "原曲标题", artist = "艺人", album = "专辑",
            status = Iap2PlaybackStatus.PLAYING, artworkFileTransferId = 7)
        val cover = ByteArray(70000) { it.toByte() }
        runtime.onNowPlaying(owner, song, null)
        assertTrue(normalFrames.isEmpty() && highFrames.isEmpty())
        val ids = listOf(4179L, 4354L, 4355L, 4356L, 4357L, 4359L)
        val current = request(LANE_HIGH, ids).fields()
        assertEquals(OVal.Bool(false), current[4179L])
        assertEquals(OVal.Str("MEDIA"), current[4354L])
        assertEquals(OVal.Str("原曲标题"), current[4355L])
        assertEquals(OVal.Str("艺人"), current[4356L])
        assertEquals(OVal.Str("专辑"), current[4357L])
        assertEquals(OVal.Num(1), current[4359L])
        request(LANE_NORMAL, listOf(4358L))
        runtime.onNowPlaying(owner, song, cover)
        assertTrue(cover.contentEquals(notification(normalFrames)[4358L]?.asData()))
        runtime.onNowPlaying(owner, song.copy(elapsedMillis = 1000), cover.copyOf())
        assertTrue(normalFrames.isEmpty() && highFrames.isEmpty())
        runtime.onNowPlaying(owner, song.copy(status = Iap2PlaybackStatus.PAUSED), cover)
        assertEquals(mapOf(4359L to OVal.Num(0)), notification(highFrames))
        runtime.onNowPlaying(owner, song.copy(title = "下一首", artworkFileTransferId = null), null)
        assertTrue(notification(normalFrames)[4358L]!!.asData()!!.isEmpty())
        assertEquals(OVal.Str("下一首"), notification(highFrames)[4355L])
        state.refreshPage(UltraThemeRuntime.NativePage.TIRES)
        assertTrue(normalFrames.isEmpty() && highFrames.isEmpty())
        state.refreshPage(UltraThemeRuntime.NativePage.MEDIA)
        assertEquals(ids.toSet(), notification(highFrames).keys)
        assertEquals(setOf(4358L), notification(normalFrames).keys)
        runtime.onNowPlaying(owner, song.copy(status = Iap2PlaybackStatus.STOPPED), null)
        val stopped = notification(highFrames)
        assertEquals(OVal.Str(""), stopped[4355L])
        assertEquals(OVal.Bool(true), stopped[4179L])
        runtime.onNowPlaying(owner, song, cover)
        runtime.releaseChannels(owner)
        runtime.bindChannel(Any(), LANE_HIGH, high) { highFrames.add(it) }
        runtime.onNowPlaying(owner, song, cover)
        val cleared = request(LANE_HIGH, ids + 4358L).fields()
        assertEquals(OVal.Str(""), cleared[4355L])
        assertTrue(cleared[4358L]!!.asData()!!.isEmpty())
        assertTrue(logs.none { it.contains("原曲标题") || it.contains("艺人") })
    }

    @Test fun theme985AdvertisesTheFourWheelLayoutInBothCatalogs() {
        val resources = request(LANE_NORMAL, null, "configRequest").get("values")!!.get("accessories")!!.asArr()!!
            .single { it.get("iid")?.asInt() == 768L }.get("services")!!.asArr()!!.single()
            .get("characteristics")!!.asArr()!!
        val styles = mapOf(770L to 0x48000004L, 771L to 0x48000003L, 772L to 0x48000005L)
        assertEquals(styles, resources.associate { it.get("iid")!!.asInt()!! to it.get("type")!!.asInt()!! })
        assertTrue(resources.all { it.get("initialValue")?.asStr() == "DBX" && it.get("mutable")?.asBool() == false })
        assertEquals(styles.keys.associateWith { OVal.Str("DBX") }, request(LANE_NORMAL, styles.keys.toList(), "readRequest").fields())
        fun variants(r: UltraThemeRuntime): Map<Long, String> {
            val config = (r.vehicleStateInfo()["pluginConfigs"] as List<*>).single() as Map<*, *>
            val vehicle = (config["accessories"] as List<*>).map { it as Map<*, *> }.single { it["iid"] == 768L }
            val service = (vehicle["services"] as List<*>).single() as Map<*, *>
            return (service["characteristics"] as List<*>).map { it as Map<*, *> }
                .associate { it["iid"] as Long to it["initialValue"] as String }
        }
        assertEquals(styles.keys.associateWith { "DBX" }, variants(runtime))
        UltraThemeRuntime(AirPlayThemeConfig(assetIdentifier = "other")).use {
            assertEquals(mapOf(770L to "5Seater"), variants(it))
        }
    }

    @Test fun vehicleAppOffersReadOnlyLiveClimateAndEnergyWithNoStaleValues() {
        fun settings() = request(LANE_NORMAL, null, "configRequest").get("values")!!.get("accessories")!!.asArr()!!
            .single { it.get("type")?.asInt() == 0x05000001L }.get("services")!!.asArr()!!
        val services = settings()
        val sections = services.filter { it.get("type")?.asInt() == 0x16000020L }
        fun field(service: OVal, type: Long) = service.get("characteristics")!!.asArr()!!.single { it.get("type")?.asInt() == type }
        val groups = sections.map { field(it, 0x30000019L).get("initialValue") }
        assertEquals(listOf("HplayVehicle", "Energy", "Wheels"), groups.map { it?.asStr() })
        val rows = services.filter { it.get("type")?.asInt() == 0x16000015L }
        assertEquals(10, rows.size)
        assertTrue(rows.all { field(it, 0x36000028L).get("initialValue") in groups })
        val ids = rows.map { field(it, 0x30000017L).get("iid")!!.asInt()!! }
        assertEquals(listOf(1308L, 1320L, 1328L, 1284L, 1300L, 1352L, 1360L, 1400L, 1408L, 1376L), ids)
        assertTrue(rows.all { field(it, 0x30000017L).get("writable") == OVal.Bool(false) })
        val empty = request(LANE_NORMAL, ids).fields()
        assertEquals(ids.associateWith { OVal.Str("暂无回读") }, empty)
        val live = ClusterTelemetrySnapshot(socPercent = 74, powertrain = "PHEV", evRangeKm = 38, fuelRangeKm = 443,
            driveMode = "EP", openDoors = listOf("左前"), carBodyWord = 1, lampWord1 = (1L shl 11) or (1L shl 2),
            tripKm = 13.2, odoKm = 5163, tireKpa = listOf(251, 0, 259, 256), tireTempC = listOf(4, 3, 4, 3),
            climate = com.hpplay.cluster.ClusterClimate(hvacOn = true, compressorOn = false, targetTemperatureC = 22.5,
                fanLevel = 2, fanDirection = 3, recirculationOn = true, frontDefrostOn = false))
        state.onTelemetry(live)
        val actual = notification(normalFrames)
        assertEquals(listOf("481 km", "经济+", "左前开", "22.5℃ · 2 档", "74% · 已连接", "38 km", "443 km",
            "251 kPa · 4℃ / —", "259 kPa · 4℃ / 256 kPa · 3℃", "5163 km"),
            ids.map { actual[it]?.asStr() })
        val plist = (runtime.vehicleStateInfo()["pluginConfigs"] as List<*>).single() as Map<*, *>
        val vehicle = (plist["accessories"] as List<*>).map { it as Map<*, *> }.single { it["iid"] == 1280L }
        assertEquals(0x05000001L, vehicle["type"])
        assertEquals(OVal.Str("经济+"), field(settings()[1], 0x30000017L).get("initialValue"))
        assertEquals(OVal.Num(-6727), request(LANE_NORMAL, Opack.intDict(listOf(ids[1] to "开")), "writeRequest").fields("errors")[ids[1]])
        state.onTelemetry(ClusterTelemetrySnapshot())
        assertEquals(empty, notification(normalFrames))
    }

    @Test fun configurationSeedsOnlyAvailableClimateAndWheelReadingsAndClearsStaleOnes() {
        fun catalog() = request(LANE_NORMAL, null, "configRequest").get("values")!!
            .get("accessories")!!.asArr()!!.flatMap { it.get("services")!!.asArr()!! }
            .flatMap { it.get("characteristics")!!.asArr()!! }
            .associate { it.get("iid")!!.asInt()!! to it.get("initialValue") }
        val pressure = listOf(2050L, 2055L, 2060L, 2065L)
        val empty = catalog()
        assertTrue(pressure.all { empty[it] == null })
        assertEquals(null, empty[520L])
        val kpa = listOf(253, 253, 262, 262)
        state.onTelemetry(ClusterTelemetrySnapshot(tireKpa = kpa,
            climate = com.hpplay.cluster.ClusterClimate(hvacOn = false, targetTemperatureC = 23.5)))
        val live = catalog()
        assertEquals(kpa.map { it.toLong() }, pressure.map { live[it]?.asInt() })
        assertTrue(pressure.all { live[it + 3]?.asInt() == 1L })
        assertEquals(OVal.Bool(false), live[514L])
        assertEquals(OVal.Real(23.5), live[520L])
        assertEquals(null, live[525L])
        state.onTelemetry(ClusterTelemetrySnapshot())
        val stale = catalog()
        assertTrue(pressure.all { stale[it] == null && stale[it + 3]?.asInt() == 3L })
        // 目标温度不撤值：读空时保持最后一次确认值，温度胶囊不会变成空白。
        assertEquals(OVal.Real(23.5), stale[520L])
    }

    @Test fun climateDoesNotInventDefaultsOrRetainUnverifiedReadings() {
        val dynamic = listOf(514L, 515L, 519L, 520L, 524L, 525L, 528L, 530L)
        val first = request(LANE_HIGH, dynamic)
        assertEquals(emptyMap<Long, OVal>(), first.fields())
        assertEquals(dynamic.toSet(), first.fields("errors").keys)
        // 没有可靠的室外传感器时，不能发布固定 15℃ 或把系统温度当环境温度。
        assertTrue(request(LANE_HIGH, listOf(5634L, 5635L), "readRequest").fields().isEmpty())
        state.onTelemetry(ClusterTelemetrySnapshot(climate = com.hpplay.cluster.ClusterClimate(
            hvacOn = false, compressorOn = false, targetTemperatureC = 23.5, fanLevel = 4)))
        val actual = notification(highFrames)
        assertEquals(OVal.Bool(false), actual[514L])
        assertEquals(OVal.Bool(false), actual[519L])
        assertEquals(OVal.Bool(false), actual[524L])
        assertEquals(OVal.Real(23.5), actual[520L])
        state.onTelemetry(ClusterTelemetrySnapshot())
        val lost = notification(highFrames)
        // 目标温度不在撤值范围内：不发撤值帧，其余热状态照旧清空。
        assertEquals(actual.keys - 520L, lost.keys)
        assertTrue(lost.values.all { it === OVal.Null })
        assertEquals(OVal.Real(23.5), request(LANE_HIGH, listOf(520L), "readRequest").fields()[520L])
        // 520 保留缓存值，其余动态项读空。
        assertEquals(mapOf(520L to OVal.Real(23.5)), request(LANE_HIGH, dynamic, "readRequest").fields())
    }

    @Test fun nativeClimateRegistersBeforeReadbackAndOnlyReportsConfirmedStateAfterWrite() {
        val calls = mutableListOf<HvacCommand>()
        val log = mutableListOf<String>()
        val live = UltraThemeRuntime(AirPlayThemeConfig(), log = { log.add(it) }, vehicleControl = calls::add)
        val ids = listOf(514L, 515L, 519L, 520L, 524L, 525L, 528L, 541L)
        try {
            live.vehicleState.onTelemetry(ClusterTelemetrySnapshot())
            live.bindChannel(owner, LANE_HIGH, high) { highFrames.add(it) }
            live.bindChannel(owner, LANE_NORMAL, normal) { normalFrames.add(it) }
            fun ask(command: String, value: Any, lane: String = LANE_HIGH): OVal {
                val token = if (lane == LANE_HIGH) high else normal
                val answer = decode(live.receiveChannel(lane, token, frame(command, value)).single())
                assertEquals(17L, answer.get("transactionID")?.asInt())
                return answer
            }
            // 实车顺序：先注册部分字段、读目录，再注册剩余字段。无读数不等于不存在。
            val first = ask("registerRequest", ids.take(5) + 99999L)
            assertEquals(setOf(99999L), first.fields("errors").keys)
            assertEquals(ids.take(5).associateWith { OVal.Null }, first.fields())
            ask("configRequest", emptyList<Long>())
            val more = ask("registerRequest", ids.drop(5))
            assertTrue(more.fields("errors").isEmpty())
            assertEquals(ids.drop(5).associateWith { OVal.Null }, more.fields())
            val initial = ask("readRequest", ids)
            assertEquals(ids.associateWith { OVal.Null }, initial.fields())
            assertTrue(initial.fields("errors").isEmpty())
            val ac = ask("writeRequest", Opack.intDict(listOf(515L to true)))
            assertEquals(OVal.Num(-6727), ac.fields("errors")[515L])
            assertTrue(calls.isEmpty())
            assertEquals(OVal.Null, ask("readRequest", listOf(515L)).fields()[515L])
            assertTrue(highFrames.isEmpty() && normalFrames.isEmpty())
            calls.clear()
            val off = com.hpplay.cluster.ClusterClimate(hvacOn = false, compressorOn = false, fanLevel = 0)
            live.vehicleState.onTelemetry(ClusterTelemetrySnapshot(climate = off))
            val initialValues = notification(highFrames)
            assertEquals(OVal.Bool(false), initialValues[514L])
            assertEquals(OVal.Num(0), initialValues[525L])
            val write = ask("writeRequest", Opack.intDict(listOf(514L to true, 525L to 2L)), LANE_NORMAL)
            assertEquals(mapOf(514L to OVal.Num(0), 525L to OVal.Num(0)), write.fields("errors"))
            assertEquals(listOf(HvacCommand.Power(true), HvacCommand.Fan(2)), calls)
            assertTrue(highFrames.isEmpty() && normalFrames.isEmpty())
            assertEquals(OVal.Num(0), ask("readRequest", ids).fields()[525L])
            live.vehicleState.onTelemetry(ClusterTelemetrySnapshot(climate = off.copy(hvacOn = true, fanLevel = 2)))
            val confirmed = notification(highFrames)
            assertEquals(OVal.Bool(true), confirmed[514L])
            assertEquals(OVal.Bool(true), confirmed[519L])
            assertEquals(OVal.Bool(true), confirmed[524L])
            assertEquals(OVal.Num(2), confirmed[525L])
            assertTrue(normalFrames.isEmpty())
            live.vehicleState.onTelemetry(ClusterTelemetrySnapshot())
            assertTrue(notification(highFrames).values.all { it === OVal.Null })
            assertEquals(ids.associateWith { OVal.Null }, ask("readRequest", ids).fields())
            val unsupported = ask("writeRequest", Opack.intDict(listOf(524L to true, 520L to 33.5)))
            assertEquals(setOf(524L, 520L), unsupported.fields("errors").keys)
            assertEquals(2, calls.size)
            assertTrue(log.any { "HVAC iid=515 accepted=false reason=read-only" in it })
            assertTrue(log.any { "HVAC iid=525 accepted=true" in it })
            assertTrue(log.any { "HVAC iid=524 accepted=false reason=read-only" in it })
            assertTrue(log.any { "HVAC iid=520 accepted=false reason=unsupported-value" in it })
            assertTrue(log.any { "HVAC readback hvacAvailable=6 subscribed=5" in it })
            assertTrue(log.none { "33.5" in it || "{\"on\"" in it })
        } finally { live.close() }
    }

    @Test fun blockedOemDoesNotBlockTelemetryOrLeakWritesAcrossConnections() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val calls = mutableListOf<HvacCommand>()
        val runtime = UltraThemeRuntime(AirPlayThemeConfig(), vehicleControl = { command ->
            calls.add(command)
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        })
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            runtime.bindChannel(owner, LANE_HIGH, high) { true }
            runtime.bindChannel(owner, LANE_NORMAL, normal) { normalFrames.add(it) }
            runtime.receiveChannel(LANE_NORMAL, normal, frame("registerRequest", listOf(SPEED)))
            val write = pool.submit<List<ByteArray>> {
                runtime.receiveChannel(LANE_HIGH, high, frame("writeRequest", Opack.intDict(listOf(514L to true, 525L to 3L))))
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            pool.submit {
                runtime.vehicleState.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 41))
                runtime.channelConnection(LANE_HIGH, high, null)
            }.get(2, TimeUnit.SECONDS)
            assertEquals(mapOf(SPEED to OVal.Num(41)), notification(normalFrames))
            release.countDown()
            assertTrue(write.get(2, TimeUnit.SECONDS).isEmpty())
            assertEquals(listOf(HvacCommand.Power(true)), calls)
        } finally {
            release.countDown()
            pool.shutdownNow()
            runtime.close()
        }
    }

    @Test fun recreatedHostUsesOnlyTheNewOemServiceAndFailsClosedAfterDetach() {
        val calls = mutableListOf<String>()
        UltraThemeRuntime(AirPlayThemeConfig(), vehicleControl = { calls.add("old") }).use { live ->
            live.bindChannel(owner, LANE_HIGH, high) { true }
            val write = frame("writeRequest", Opack.intDict(listOf(525L to 3L)))
            fun status() = decode(live.receiveChannel(LANE_HIGH, high, write).single()).fields("errors")[525L]
            live.vehicleState.attachClimateControl { calls.add("new") }
            assertEquals(OVal.Num(0), status())
            live.vehicleState.attachClimateControl(null)
            assertEquals(OVal.Num(-6727), status())
            live.vehicleState.attachClimateControl { false }
            assertEquals(OVal.Num(-6727), status())
            assertEquals(listOf("new"), calls)
        }
    }

    @Test fun noClimateControllerCannotAcceptOrEchoCarCommands() {
        val fields = listOf(514L, 519L, 524L, 526L, 530L)
        request(LANE_NORMAL, fields)
        val reply = request(LANE_NORMAL, Opack.intDict(fields.map { it to true }), "writeRequest")
        assertEquals(fields.toSet(), reply.fields("errors").keys)
        assertTrue(reply.fields("errors").values.all { it.asInt() != 0L })
        assertTrue(request(LANE_NORMAL, fields, "readRequest").fields().isEmpty())
        assertTrue(normalFrames.isEmpty() && highFrames.isEmpty())
    }

    @Test fun standaloneRegistrationStillWorksBeforeSendersAndIsClearedOnDisconnect() {
        val direct = UltraVehicleState(minimalCatalog = true)
        direct.handle(frame("registerRequest", listOf("*"))).single()
        direct.setSender(LANE_NORMAL) { normalFrames.add(it) }
        direct.setSender(LANE_HIGH) { highFrames.add(it) }
        direct.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 15))
        assertEquals(mapOf(SPEED to OVal.Num(15)), notification(highFrames))
        assertTrue(normalFrames.isEmpty())
        direct.clearSenders()
        direct.setSender(LANE_NORMAL) { normalFrames.add(it) }
        direct.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 16))
        assertTrue(normalFrames.isEmpty())
    }
}
