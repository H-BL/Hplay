package com.hpplay.ultra

import com.hpplay.airplay.BplistCodec
import com.hpplay.cluster.ClusterClimate
import com.hpplay.cluster.ClusterTelemetrySnapshot
import com.hpplay.cluster.HvacCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraProtocolTest {
    @Test
    fun opackRoundTripsNestedDictionaries() {
        val original = Opack.dict(
            "name" to "Cluster_Display",
            "count" to 42L,
            "ratio" to 0.5,
            "flag" to true,
            "payload" to byteArrayOf(1, 2, 3),
            "list" to listOf(1L, "two", 3L),
            "child" to mapOf("layout" to "DigiRing"),
        )
        val decoded = Opack.decode(Opack.encode(original))
        assertNotNull(decoded)
        assertEquals("Cluster_Display", decoded!!.get("name")?.asStr())
        assertEquals(42L, decoded.get("count")?.asInt())
        assertEquals(true, decoded.get("flag")?.asBool())
        assertTrue(decoded.get("payload")!!.asData()!!.contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(3, decoded.get("list")!!.asArr()!!.size)
        assertEquals("DigiRing", decoded.get("child")!!.get("layout")?.asStr())
    }

    private fun uiFrame(header: Map<String, Any?>, display: String = "Cluster_Display"): ByteArray = Opack.encode(
        OVal.Dict(
            listOf(
                OVal.Str("displayUUID") to OVal.Str(display),
                OVal.Str("data") to OVal.Data(BplistCodec.encode(header)),
            ),
        ),
    )

    private fun uiHeader(frame: ByteArray): Map<*, *> {
        val dict = Opack.decode(frame)?.asDict() ?: error("not an opack dict")
        val data = dict.firstOrNull { (it.first as? OVal.Str)?.value == "data" }?.second?.asData()
            ?: error("missing data")
        return BplistCodec.decode(data) as Map<*, *>
    }

    @Test
    fun uiSyncResetsAndRequestsTheWantedLayout() {
        val uiSync = UltraUiSync()
        uiSync.select(UltraUiSync.Layout("layout-id", "green", listOf("zone" to "component")))

        val reset = mapOf("type" to 0L, "ssn" to 1L, "id" to "phone", "psn" to 1L, "asn" to 0L, "version" to 2L)
        val replies = uiSync.handle(uiFrame(reset)).map(::uiHeader)
        assertEquals(listOf(reset + ("version" to 3L),
            reset + mapOf("type" to 1L, "psn" to 2L, "asn" to 1L)), replies)
        assertTrue(!uiSync.isReady)
        val complete = uiFrame(reset + mapOf("type" to 1L, "psn" to 2L, "asn" to 1L))
        val answers = uiSync.handle(complete)
        assertEquals(listOf(2L, 2L), answers.map { uiHeader(it)["type"] })
        assertEquals(listOf(3L, 4L), answers.map { uiHeader(it)["psn"] })
        assertEquals(listOf(2L, 2L), answers.map { uiHeader(it)["asn"] })
        val request = sceneRequest(answers[0])
        assertEquals("layout-id", request["layoutID"])
        assertEquals("green", request["paletteID"])
        assertEquals(true, request["fadeInNewLayout"])
        assertEquals("component", (request["activeComponents"] as Map<*, *>)["zone"])
        assertEquals(mapOf("type" to 17L, "data" to mapOf("allow" to true)), uiCommand(answers[1]))
        assertTrue(uiSync.isReady)
        assertTrue(uiSync.handle(complete).isEmpty())
    }

    @Test fun theme985WaitsForThePhoneBeforeCompletingItsV2Reset() {
        val token = Any()
        val log = mutableListOf<String>()
        val runtime = UltraThemeRuntime(mapTheme(), log = { log.add(it) })
        try {
            runtime.bindChannel(token, null, token) { true }
            val phone = "test-peer-not-for-logs"
            val reset = mapOf("type" to 0L, "ssn" to 1L, "psn" to 1L, "asn" to 0L, "id" to phone, "version" to 3L)
            val confirm = reset + mapOf("type" to 1L, "version" to 2L, "psn" to 2L, "asn" to 1L)
            fun receive(header: Map<String, Any?>, panel: String = "Cluster_Display") =
                runtime.receiveChannel(null, token, uiFrame(header, panel))

            // 985 车端只先发自己的 RESET。不能抢在手机确认前发 RESET_COMPLETE。
            assertEquals(listOf(reset + ("version" to 2L)), receive(reset).map(::uiHeader))
            assertTrue(receive(reset).isEmpty())
            assertTrue(receive(confirm, "Center_Display").isEmpty())
            assertTrue(receive(confirm + ("asn" to 2L)).isEmpty())
            assertTrue(receive(confirm + ("id" to "foreign")).isEmpty())
            assertTrue(!runtime.uiSync.turnClusterPage(1) { error("未确认前不得投递翻页") })
            val out = receive(confirm)
            assertEquals(confirm + ("asn" to 2L), uiHeader(out.first()))
            assertEquals(listOf(2L, 3L, 4L, 5L), out.map { uiHeader(it)["psn"] })
            assertEquals(listOf(5L, 17L, 7L), out.drop(1).map { uiCommand(it)["type"] })
            assertEquals(true, sceneRequest(out[1])["fadeInNewLayout"])
            assertTrue(runtime.uiSync.isReady && !runtime.uiSync.isMainReady)
            assertTrue(receive(confirm).isEmpty())
            assertTrue(runtime.uiSync.turnClusterPage(1) { it == 1 })
            assertTrue(log.none { phone in it || "foreign" in it })

            runtime.channelConnection(null, token, null)
            runtime.channelConnection(null, token) { true }
            assertTrue(!runtime.uiSync.isReady && receive(confirm).isEmpty())
            assertEquals(1L, uiHeader(receive(reset).single())["psn"])
            assertEquals(1L, uiHeader(receive(confirm).first())["type"])
        } finally { runtime.close() }
    }

    @Test fun theme985RetriesOnlyTheOutstandingPacketOnItsOwnConnection() {
        val owner = Any()
        val token = Any()
        val sent = mutableListOf<ByteArray>()
        val runtime = UltraThemeRuntime(mapTheme())
        try {
            runtime.bindChannel(owner, null, token) { sent.add(it) }
            val reset = uiFrame(mapOf("type" to 0L, "ssn" to 1L, "version" to 3L, "psn" to 1L))
            val original = runtime.receiveChannel(null, token, reset).single()
            val now = System.nanoTime()
            runtime.onFeedback(Any(), now + 3_000_000_000)
            runtime.onFeedback(owner, now)
            assertTrue(sent.isEmpty())
            for (n in 1..4) runtime.onFeedback(owner, now + n * 2_000_000_000L)
            assertEquals(2, sent.size)
            assertTrue(sent.all { it.contentEquals(original) })
            assertEquals(2L, runtime.uiSync.diagnostics()["nextTx"])
            assertTrue(!runtime.uiSync.isReady)
            runtime.channelConnection(null, token, null)
            runtime.onFeedback(owner, now + 10_000_000_000)
            runtime.channelConnection(null, token) { sent.add(it) }
            runtime.onFeedback(owner, now + 12_000_000_000)
            assertEquals(2, sent.size)

            runtime.receiveChannel(null, token, reset)
            val confirm = Opack.encode(Opack.dict("displayUUID" to "Cluster_Display", "data" to mapOf(
                "ssn" to 1L, "type" to 1L, "psn" to 0L, "asn" to 1L, "version" to 2L)))
            val out = runtime.receiveChannel(null, token, confirm)
            assertEquals(1L, uiHeader(out.first())["type"])
            assertEquals(0L, uiHeader(out.first())["asn"])
            assertTrue(runtime.uiSync.isReady)
            runtime.onFeedback(owner, now + 14_000_000_000)
            assertEquals(2, sent.size)
            val scene = Opack.encode(Opack.dict("displayUUID" to "Cluster_Display", "data" to mapOf(
                "ssn" to 1L, "type" to 2L, "psn" to 1L, "asn" to 4L,
                "data" to mapOf("type" to 3L, "data" to mapOf("layoutID" to UltraThemeCatalog.DIGI_RING)))))
            assertEquals(3L, uiHeader(runtime.receiveChannel(null, token, scene).single())["type"])
            assertEquals(UltraThemeCatalog.DIGI_RING, runtime.scene.layoutId)
        } finally { runtime.close() }
    }

    @Test fun interleavedDisplayResetsAndAcksAreIndependentInEitherOrder() {
        val main = com.hpplay.airplay.AirPlayInfoPlist.MAIN_UUID
        val cluster = "Cluster_Display"
        val layout = UltraThemeCatalog.DIGI_RING
        for (order in listOf(listOf(main, cluster), listOf(cluster, main))) {
            val sync = UltraUiSync(clusterLayoutsOnly = true)
            sync.select(UltraUiSync.Layout(layout, "green", listOf(UltraThemeCatalog.mapZone(layout)!!)))
            fun send(display: String, type: Long, psn: Long = 1, cmd: Long? = null, ssn: Long = 1): List<ByteArray> {
                val header = linkedMapOf<String, Any?>("type" to type, "ssn" to ssn, "psn" to psn,
                    "id" to "same-phone", "version" to 2L)
                if (cmd != null) header["data"] = BplistCodec.encode(mapOf("type" to cmd,
                    "data" to mapOf("preference" to 1L)))
                return sync.handle(uiFrame(header, display)).onEach {
                    assertEquals(display, Opack.decode(it)?.get("displayUUID")?.asStr())
                }
            }
            for (display in order) {
                val reset = send(display, 0).map(::uiHeader)
                assertEquals(listOf(0L, 1L), reset.map { it["type"] })
                assertEquals(listOf(1L, 2L), reset.map { it["psn"] })
                assertEquals(listOf(0L, 1L), reset.map { it["asn"] })
                assertTrue(send(display, 0).isEmpty())
            }
            val primary = send(main, 1)
            // 985 无本地中控布局：仍要先发 REQUEST_LAYOUT，省略布局、配色和分区。
            assertEquals(listOf(5L, 17L), primary.map { uiCommand(it)["type"] })
            assertEquals(mapOf("appearanceMode" to 0L, "fadeInNewLayout" to false,
                "fadeOutOldLayout" to false), sceneRequest(primary[0]))
            assertTrue(sync.isMainReady && !sync.isReady)
            val instrument = send(cluster, 1)
            assertEquals(listOf(5L, 17L), instrument.map { uiCommand(it)["type"] })
            assertEquals(layout, sceneRequest(instrument[0])["layoutID"])
            assertTrue(sync.isReady)
            send(main, 3, 50)
            assertEquals(1, send(main, 2, 51, 19).size)
            assertEquals(false, sync.diagnostics()["light"])
            val replies = send(cluster, 2, 2, 19)
            assertEquals(layout, sceneRequest(replies.last())["layoutID"])
            assertEquals(2L, uiHeader(replies.first())["asn"])
            assertTrue(send(main, 0).isEmpty()) // 旧 RESET 不得打断已就绪的面板
            assertTrue(sync.isMainReady)
            val newMain = uiHeader(send(main, 0, ssn = 2).single())
            assertEquals(1L, newMain["type"])
            assertEquals(2L, newMain["ssn"])
            assertEquals(1L, newMain["psn"])
            assertTrue(sync.isReady && !sync.isMainReady)
            assertTrue(send(main, 1).isEmpty())
            assertTrue(send(main, 0).isEmpty())
            assertTrue(!sync.isMainReady)
            sync.reopen()
            assertTrue(!sync.isReady)
            assertEquals(listOf(1L, 1L), send(main, 0).map { uiHeader(it)["ssn"] })
            sync.mainNightMode = true
            assertEquals(1L, sceneRequest(send(main, 1)[0])["appearanceMode"])
            assertTrue(!sync.isReady)
            assertTrue(send("another-display", 0).isEmpty())
        }
    }

    @Test fun uiSyncVersionIsCappedByBothPeersAndCommandsStayNested() {
        val alias = com.hpplay.airplay.AirPlayInfoPlist.ALT_UUID
        for ((offer, confirm, expected) in listOf(Triple(1L, 3L, 1L), Triple(2L, 3L, 2L),
            Triple(3L, 2L, 2L), Triple(3L, 3L, 3L), Triple(9L, 7L, 3L))) {
            val sync = UltraUiSync()
            sync.select(UltraUiSync.Layout("test", "green", emptyList()))
            fun send(type: Long, version: Long, psn: Long) = sync.handle(uiFrame(mapOf(
                "type" to type, "version" to version, "id" to "phone", "psn" to psn, "ssn" to 42L,
            ), alias)).onEach { assertEquals(alias, Opack.decode(it)?.get("displayUUID")?.asStr()) }
            val reset = send(0, offer, 7).map(::uiHeader)
            assertEquals(listOf(0L, 1L), reset.map { it["type"] })
            assertEquals(listOf(3L, minOf(offer, 3L)), reset.map { it["version"] })
            assertEquals(1L, reset[0]["ssn"])
            assertEquals(42L, reset[1]["ssn"])
            assertEquals(1L, reset[1]["psn"])
            assertEquals(7L, reset[1]["asn"])
            assertEquals(offer > 1L, reset[1].containsKey("id"))
            val replies = send(1, confirm, 8)
            assertEquals(expected, sync.diagnostics()["version"])
            assertEquals(listOf(5L, 17L), replies.map { uiCommand(it)["type"] })
            for (frame in replies) {
                val header = uiHeader(frame)
                assertEquals(setOf("ssn", "psn", "asn", "type", "data"), header.keys)
                assertEquals(42L, header["ssn"])
                assertEquals(8L, header["asn"])
            }
            val request = sceneRequest(replies.first())
            assertEquals(expected < 3, request.containsKey("fadeInNewLayout"))
            assertEquals(true, request["fadeOutOldLayout"])
            assertTrue(sync.isReady && !sync.isMainReady)
        }
    }

    @Test fun uiSyncRejectsWrongPeerInvalidAcksAndStaleSessionsWithoutConsumingSequence() {
        val sync = UltraUiSync()
        sync.select(UltraUiSync.Layout("test", "green", emptyList()))
        val reset = mapOf("type" to 0L, "ssn" to 7L, "version" to 3L, "psn" to 1L, "id" to "peer")
        val complete = reset + mapOf("type" to 1L, "psn" to 2L, "asn" to 1L)
        assertTrue(sync.handle(uiFrame(complete)).isEmpty())
        assertEquals(2, sync.handle(uiFrame(reset)).size)
        for (bad in listOf("ssn" to 1L, "asn" to 2L, "id" to "other", "psn" to 0L, "version" to 0L)) {
            assertTrue(sync.handle(uiFrame(complete + bad)).isEmpty())
            assertTrue(!sync.isReady)
        }
        assertEquals(2, sync.handle(uiFrame(complete)).size)
        val command = complete + mapOf("type" to 2L, "psn" to 3L, "asn" to 3L,
            "data" to BplistCodec.encode(mapOf("type" to 19L, "data" to mapOf("preference" to 1L))))
        for (bad in listOf("ssn" to 6L, "asn" to 0L, "asn" to 4L, "psn" to 3.5)) {
            assertTrue(sync.handle(uiFrame(command + bad)).isEmpty())
        }
        val frames = sync.handle(uiFrame(command))
        val replies = frames.map(::uiHeader)
        assertEquals(listOf(3L, 2L), replies.map { it["type"] })
        assertEquals(listOf(4L, 5L), replies.map { it["psn"] })
        assertEquals(listOf(3L, 3L), replies.map { it["asn"] })
        assertTrue(!sceneRequest(frames.last()).containsKey("fadeInNewLayout"))
        assertTrue(sync.handle(uiFrame(command + mapOf("type" to 3L, "psn" to 4L))).isEmpty())
        val duplicate = uiHeader(sync.handle(uiFrame(command)).single())
        assertEquals(mapOf("type" to 3L, "ssn" to 7L, "psn" to 6L, "asn" to 4L), duplicate)
        assertTrue(sync.handle(uiFrame(command + mapOf("psn" to 5L, "noAck" to true))).isEmpty())
        assertEquals(7L, sync.diagnostics()["nextTx"])
        assertEquals(5L, sync.diagnostics()["lastRx"])
        assertTrue(sync.handle(uiFrame(reset + ("ssn" to 6L))).isEmpty())
        assertEquals(1L, uiHeader(sync.handle(uiFrame(reset + ("ssn" to 8L))).single())["type"])
        assertTrue(sync.handle(uiFrame(complete)).isEmpty())
        assertTrue(sync.handle(uiFrame(command)).isEmpty())
        assertTrue(!sync.isReady)
    }

    @Test fun focusIsHandedOffOnlyOncePerMatchingIntegerTokenAndPanel() {
        val sync = UltraUiSync()
        sync.select(UltraUiSync.Layout("test", "green", emptyList()))
        for ((panel, token) in listOf("Cluster_Display" to 4711L, "Center_Display" to 4712L)) {
            val base = mapOf("ssn" to 1L, "version" to 3L)
            sync.handle(uiFrame(base + ("type" to 0L), panel))
            val initial = sync.handle(uiFrame(base + mapOf("type" to 1L, "psn" to 1L), panel))
            assertEquals(listOf(5L, 17L), initial.map { uiCommand(it)["type"] })
            if (panel == "Center_Display") assertEquals(mapOf("fadeOutOldLayout" to false,
                "appearanceMode" to 0L), sceneRequest(initial.first()))
            var seq = 1L
            fun focus(kind: Long, value: Any): List<ByteArray> {
                val data = BplistCodec.encode(mapOf("type" to kind, "data" to mapOf("tokenID" to value)))
                val replies = sync.handle(uiFrame(base + mapOf("type" to 2L, "psn" to ++seq, "data" to data), panel))
                assertEquals(3L, uiHeader(replies.first())["type"])
                assertEquals(seq, uiHeader(replies.first())["asn"])
                replies.forEach { assertEquals(panel, Opack.decode(it)?.get("displayUUID")?.asStr()) }
                return replies
            }
            val other = if (token == 4711L) 4712L else 4711L
            for (bad in listOf(other, 0L, -1L, token.toDouble(), token.toString())) assertEquals(1, focus(8, bad).size)
            val give = focus(8, token)
            assertEquals(2, give.size)
            assertEquals(mapOf("type" to 7L, "data" to mapOf("tokenID" to token)), uiCommand(give.last()))
            assertEquals(1, focus(7, other).size)
            assertEquals(1, focus(8, token).size)
            assertEquals(1, focus(7, token).size)
            assertEquals(2, focus(8, token).size)
            assertEquals(false, sync.diagnostics()["hasFocus"])
        }
        assertEquals(false, sync.diagnostics()["mainHasFocus"])
    }

    private fun vehicleFrame(inner: Map<String, Any?>): ByteArray = Opack.encode(
        OVal.Dict(
            listOf(
                OVal.Str("pluginID") to OVal.Num(0),
                OVal.Str("pluginData") to OVal.Data(Opack.encode(Opack.value(inner))),
            ),
        ),
    )

    private fun vehicleInner(answer: ByteArray): OVal {
        val outer = Opack.decode(answer) ?: error("bad opack")
        val data = outer.get("pluginData")?.asData() ?: error("missing pluginData")
        return Opack.decode(data) ?: error("bad inner opack")
    }

    private fun UltraVehicleState.request(command: String, values: Any? = null, transaction: Any? = 17L) =
        vehicleInner(handle(vehicleFrame(mapOf("command" to command, "transactionID" to transaction, "values" to values))).single())

    private fun OVal.fields(key: String = "values"): Map<Long, OVal> {
        val entries = get(key)?.asDict().orEmpty()
        return entries.associate { it.first.asInt()!! to it.second }.also { assertEquals(entries.size, it.size) }
    }

    private fun UltraVehicleState.writeFields(vararg fields: Pair<Long, Any?>) =
        request("writeRequest", Opack.intDict(fields.toList())).fields("errors")

    private fun UltraVehicleState.catalog() = request("configRequest").get("values")!!.get("accessories")!!.asArr()!!

    @Test fun advertisedVehicleTreeUsesTheSameWireKeysAsTheRegisteredAccessories() {
        val state = UltraVehicleState()
        val info = BplistCodec.decode(BplistCodec.encode(state.infoPlist())) as Map<*, *>
        val plugin = (info["pluginConfigs"] as List<*>).single() as Map<*, *>
        val advertised = plugin["accessories"] as List<*>
        val reply = state.handle(vehicleFrame(mapOf("command" to "configRequest", "transactionID" to 3L)))
        val actual = vehicleInner(reply.single()).get("values")!!.get("accessories")!!.asArr()!!
        fun compareKeys(value: OVal, wire: Any?) {
            when (value) {
                is OVal.Dict -> {
                    val dict = wire as Map<*, *>
                    assertEquals(value.entries.map { it.first.asStr() }.toSet(), dict.keys)
                    for ((key, field) in value.entries) compareKeys(field, dict[key.asStr()])
                }
                is OVal.Arr -> {
                    val list = wire as List<*>
                    assertEquals(value.items.size, list.size)
                    value.items.forEachIndexed { i, item -> compareKeys(item, list[i]) }
                }
                is OVal.Num -> assertEquals(value.value, wire)
                is OVal.Str -> assertEquals(value.value, wire)
                is OVal.Bool -> assertEquals(value.value, wire)
                else -> Unit
            }
        }
        compareKeys(OVal.Arr(actual), advertised)
    }

    @Test
    fun vehicleStateDescribesAndAnswersRegister() {
        val state = UltraVehicleState()
        val info = state.infoPlist()
        assertEquals("1.0", info["protocolVersion"])
        assertEquals(1L, info["pluginCount"])
        val configs = info["pluginConfigs"] as List<*>
        assertTrue((configs.single() as Map<*, *>).containsKey("accessories"))

        val configReply = state.handle(vehicleFrame(mapOf("command" to "configRequest", "transactionID" to 3L)))
        val config = vehicleInner(configReply.single())
        assertEquals("configResponse", config.get("command")?.asStr())
        assertEquals(3L, config.get("transactionID")?.asInt())
        val accessories = config.get("values")?.get("accessories")?.asArr()
        assertNotNull(accessories)
        assertTrue(accessories!!.size >= 8)

        val registerReply = state.handle(
            vehicleFrame(
                mapOf(
                    "command" to "registerRequest",
                    "transactionID" to 9L,
                    "values" to listOf(UltraVehicleState.SPEED, 12345L),
                ),
            ),
        )
        val register = vehicleInner(registerReply.single())
        assertEquals("registerResponse", register.get("command")?.asStr())
        assertEquals(9L, register.get("transactionID")?.asInt())
        val values = register.get("values")?.asDict().orEmpty()
        assertEquals(0L, values.first { (it.first as OVal.Num).value == UltraVehicleState.SPEED }.second.asInt())
        val errors = register.get("errors")?.asDict().orEmpty()
        assertEquals(-6727L, errors.first { (it.first as OVal.Num).value == 12345L }.second.asInt())
    }

    @Test
    fun vehicleStatePushesFollowedValuesFromTelemetry() {
        val state = UltraVehicleState()
        state.handle(
            vehicleFrame(
                mapOf(
                    "command" to "registerRequest",
                    "transactionID" to 1L,
                    "values" to listOf(UltraVehicleState.SPEED, UltraVehicleState.TRANSMISSION),
                ),
            ),
        )
        val sent = ArrayList<ByteArray>()
        state.setSender(UltraVehicleState.LANE_HIGH) { message ->
            sent.add(message)
            true
        }
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 42, gear = "D"))
        val note = vehicleInner(sent.last())
        assertEquals("updateNotify", note.get("command")?.asStr())
        val values = note.get("values")?.asDict().orEmpty()
        val map = values.associate { ((it.first as OVal.Num).value) to it.second.asInt() }
        assertEquals(42L, map[UltraVehicleState.SPEED])
        assertEquals(68L, map[UltraVehicleState.TRANSMISSION])
    }

    @Test
    fun hubTelemetryDrivesTiresClosuresAndClusterPopovers() {
        val state = UltraVehicleState()
        val tire = 2050L
        val sensor = 2053L
        val doorLatch = 4866L
        val contentUrl = 3074L
        val contentOn = 3075L
        val popoverUrl = 3330L
        // 用真实关门帧建立基线，不能靠启动时假设四门已锁止。
        state.onTelemetry(ClusterTelemetrySnapshot(carBodyWord = 0))
        assertEquals(OVal.Bool(true), state.request("readRequest", listOf(doorLatch)).fields()[doorLatch])
        state.handle(
            vehicleFrame(
                mapOf(
                    "command" to "registerRequest",
                    "transactionID" to 2L,
                    "values" to listOf(
                        tire, sensor, doorLatch, contentUrl, contentOn, popoverUrl,
                        UltraVehicleState.TARGET_SPEED_KMH,
                    ),
                ),
            ),
        )
        val sent = ArrayList<ByteArray>()
        state.setSender(UltraVehicleState.LANE_NORMAL) { message -> sent.add(message); true }

        state.onTelemetry(
            ClusterTelemetrySnapshot(
                tireKpa = listOf(245, 244, 243, 242),
                tireAlert = listOf(0, 0, 0, 0),
                carBodyWord = 0,
                cruiseSetKmh = 80,
            ),
        )
        var values = vehicleInner(sent.last()).get("values")?.asDict().orEmpty()
            .associate { ((it.first as OVal.Num).value) to it.second }
        assertEquals(245L, values[tire]?.asInt())
        assertEquals(1L, values[sensor]?.asInt())
        // No duplicate latch update for an unchanged closed door.
        assertEquals(null, values[doorLatch])
        assertEquals(80L, values[UltraVehicleState.TARGET_SPEED_KMH]?.asInt())

        state.onTelemetry(
            ClusterTelemetrySnapshot(
                tireKpa = listOf(245, 244, 243, 242),
                tireAlert = listOf(0, 0, 0, 0),
                carBodyWord = 1,
            ),
        )
        values = vehicleInner(sent.last()).get("values")?.asDict().orEmpty()
            .associate { ((it.first as OVal.Num).value) to it.second }
        assertEquals(false, values[doorLatch]?.asBool())
        assertEquals("widget://?identifier=com.apple.carBodyStatus", values[contentUrl]?.asStr())
        assertEquals(true, values[contentOn]?.asBool())
        assertEquals("widget://?identifier=com.apple.carBodyStatus", values[popoverUrl]?.asStr())
    }

    @Test fun nativeClosuresUseSeparateHoodAndTailgateSignalsAndWithdrawLostLatches() {
        val state = UltraVehicleState()
        val doors = listOf(4866L, 4869L, 4872L, 4875L)
        val hood = 4878L
        val tailgate = 4881L
        val latches = doors + hood + tailgate
        val popover = 3330L
        val bodyUrl = OVal.Str("widget://?identifier=com.apple.carBodyStatus")
        val sent = mutableListOf<ByteArray>()
        state.setSender(UltraVehicleState.LANE_HIGH) { sent.add(it) }
        val first = state.request("registerRequest", latches + popover)
        assertEquals(latches.toSet(), first.fields("errors").keys)
        fun update(body: Int?, lamps: Long?): Map<Long, OVal> {
            state.onTelemetry(ClusterTelemetrySnapshot(carBodyWord = body, lampWord1 = lamps))
            return vehicleInner(sent.single()).fields().also { sent.clear() }
        }
        // bit 4 既不是尾门也不是前机盖；没有灯字时机盖仍未知。
        assertEquals((doors + tailgate).associateWith { OVal.Bool(true) }, update(0x10, null))
        assertEquals(mapOf(tailgate to OVal.Bool(false), popover to bodyUrl), update(0x20, null))
        assertEquals(mapOf(tailgate to OVal.Bool(true), hood to OVal.Bool(false)), update(0, 1L shl 9))
        val lampOnly = update(null, 1L shl 10)
        assertTrue(doors.all { lampOnly[it] == OVal.Null })
        assertEquals(OVal.Bool(true), lampOnly[hood])
        assertEquals(OVal.Bool(false), lampOnly[tailgate])
        assertEquals(mapOf(hood to OVal.Null, tailgate to OVal.Null, popover to OVal.Str("")), update(null, null))
        assertEquals(latches.toSet(), state.request("readRequest", latches).fields("errors").keys)
    }

    @Test fun vehicleRowsAppendRealReadOnlyStatusAndNeverKeepMissingSignals() {
        val state = UltraVehicleState(use985VehicleLayout = true)
        val services = state.catalog().single { it.get("iid")?.asInt() == 1280L }.get("services")!!.asArr()!!
        val rows = services.filter { it.get("type")?.asInt() == 0x16000015L }
        fun fields(type: Long) = rows.map { row -> row.get("characteristics")!!.asArr()!!.single { it.get("type")?.asInt() == type } }
        val allIds = services.flatMap { listOf(it) + it.get("characteristics")!!.asArr()!! }.map { it.get("iid")!!.asInt()!! }
        assertEquals(allIds.size, allIds.distinct().size)
        val values = fields(0x30000017L)
        val ids = values.map { it.get("iid")!!.asInt()!! }
        // 10 行 3 组：A/C 与送风并进「空调」，充电枪并进动力电池，灯光与小计里程移除。
        assertEquals(listOf(1308L, 1320L, 1328L, 1284L, 1300L, 1352L, 1360L, 1400L, 1408L, 1376L), ids)
        assertEquals(listOf("综合续航", "驾驶模式", "车门与舱盖", "空调", "动力电池", "纯电续航", "燃油续航",
            "前轮 · 左 / 右", "后轮 · 左 / 右", "总里程"),
            fields(0x30000001L).map { it.get("initialValue")?.asStr() })
        val orders = fields(0x30000003L).map { it.get("initialValue")!!.asInt()!! }
        val groups = fields(0x36000028L).map { it.get("initialValue")!!.asStr()!! }
        assertEquals(listOf("HplayVehicle", "HplayVehicle", "HplayVehicle", "HplayVehicle",
            "Energy", "Energy", "Energy", "Wheels", "Wheels", "Wheels"), groups)
        // 组内 order 用 10/20/30/40 跳号，留出插行空间。
        assertEquals(listOf(10L, 20L, 30L, 40L, 10L, 20L, 30L, 10L, 20L, 30L), orders)
        assertTrue(values.all { it.get("writable") == OVal.Bool(false) && it.get("initialValue") == OVal.Str("暂无回读") })
        assertTrue(rows.size == 10)
        val added = listOf(1328L, 1300L, 1352L, 1360L)
        assertEquals(added.associateWith { OVal.Num(-6727) }, state.writeFields(*added.map { it to "开" }.toTypedArray()))
        val sent = mutableListOf<ByteArray>()
        state.setSender(UltraVehicleState.LANE_NORMAL) { sent.add(it) }
        // 顶层卡片 1481～1483 与普通行同一次推送，注册时也必须有回执。
        val watched = ids + listOf(1794L, 1795L, 1796L, 5383L, 5385L, 1481L, 1482L, 1483L)
        state.request("registerRequest", watched)
        val live = ClusterTelemetrySnapshot(driveMode = "EP", powertrain = "HEV", evRangeKm = 11, fuelRangeKm = 50,
            socPercent = 76,
            carBodyWord = 0x20, lampWord1 = (1L shl 9) or (1L shl 5) or (1L shl 11), charging = false)
        state.onTelemetry(live)
        val actual = vehicleInner(sent.single()).fields()
        assertEquals(listOf("61 km", "经济+", "前机盖、尾门开"), ids.slice(0..2).map { actual[it]?.asStr() })
        // 卡片读数与普通行同一快照。
        assertEquals("61 km", actual[1481L]?.get("userVisibleValue")?.asStr())
        assertEquals("经济+", actual[1483L]?.get("userVisibleValue")?.asStr())
        assertEquals("76%", actual[1482L]?.get("userVisibleValue")?.asStr())
        assertEquals(OVal.Str("11 km"), actual[1352L])
        assertEquals(OVal.Str("50 km"), actual[1360L])
        assertEquals(OVal.Num(61), actual[1794L])
        assertEquals(OVal.Num(0), actual[5383L])
        sent.clear()
        state.onTelemetry(ClusterTelemetrySnapshot(charging = true))
        val lost = vehicleInner(sent.single()).fields()
        // 只比对本次真正变过的行：从没有过值的行不会出现在撤值帧里。
        // 动力电池行即使电量缺失，也要把充电状态显示出来，不能被一起吞成「暂无回读」。
        assertTrue(lost.keys.filter { it in ids && it != 1300L }.all { lost[it] == OVal.Str("暂无回读") })
        assertEquals(OVal.Str("充电中"), lost[1300L])
        assertTrue(listOf(1308L, 1320L, 1328L, 1352L, 1360L).all { lost[it] == OVal.Str("暂无回读") })
        assertTrue(listOf(1794L, 1795L, 5383L).all { lost[it] == OVal.Null })
        assertTrue(listOf(1796L, 5385L).all { lost[it] == OVal.Bool(true) })
        val shown = listOf(1320L, 1328L, 1308L)
        fun read(s: ClusterTelemetrySnapshot): List<String?> {
            state.onTelemetry(s)
            val current = state.request("readRequest", shown).fields()
            return shown.map { current[it]?.asStr() }
        }
        assertEquals(listOf("经济", "全部关闭", "61 km"), read(live.copy(driveMode = "E", carBodyWord = 0, lampWord1 = 16L)))
        assertEquals(listOf("暂无回读", "车门开", "暂无回读"),
            read(ClusterTelemetrySnapshot(driveMode = "?", carBodyWord = 0x1001)))
        assertEquals(listOf("经济+", "车门、尾门开", "暂无回读"), read(ClusterTelemetrySnapshot(
            driveMode = "e", doorsOpen = true, openDoors = listOf("车门", "尾门"))))
    }

    @Test fun f510SingleZoneUsesFrontRowAndAcceptsCafBooleansWithoutPretendingAcIsPower() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(use985VehicleLayout = true, vehicleControl = calls::add)
        state.onTelemetry(ClusterTelemetrySnapshot(climate = ClusterClimate(hvacOn = true, compressorOn = false,
            fanLevel = 2, fanDirection = 2, recirculationOn = false)))
        val fields = state.catalog().single { it.get("iid")?.asInt() == 512L }.get("services")!!.asArr()!!
            .flatMap { it.get("characteristics")!!.asArr()!! }.associateBy { it.get("iid")!!.asInt()!! }
        assertEquals(OVal.Str("seat_front"), fields[531L]?.get("initialValue"))
        assertEquals(OVal.Bool(true), fields[515L]?.get("disabled"))
        assertEquals(OVal.Bool(false), fields[515L]?.get("writable"))
        assertEquals(null, fields[520L]?.get("initialValue"))
        assertEquals(OVal.Num(-6727), state.writeFields(515L to 1L)[515L])
        assertEquals(OVal.Num(0), state.writeFields(514L to 0L)[514L])
        assertEquals(OVal.Num(0), state.writeFields(514L to 1L)[514L])
        assertEquals(OVal.Num(0), state.writeFields(520L to 32L)[520L])
        assertEquals(OVal.Num(0), state.writeFields(528L to 1L)[528L])
        assertEquals(listOf(HvacCommand.Power(false), HvacCommand.Power(true), HvacCommand.Temperature(32.0),
            HvacCommand.Recirculation(true)), calls)
        assertEquals(OVal.Null, state.request("readRequest", listOf(520L)).fields()[520L])
        for (bad in listOf(null, -1L, 2L, 1.0, "0")) assertEquals(OVal.Num(-6727), state.writeFields(514L to bad)[514L])
        assertEquals(4, calls.size)
    }

    @Test fun f510FourDirectionsReachableWithoutPowerOrDefrostSideEffects() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(use985VehicleLayout = true, vehicleControl = calls::add)
        fun sample(mode: Int?) = state.onTelemetry(ClusterTelemetrySnapshot(climate = ClusterClimate(
            hvacOn = true, fanLevel = 2, fanDirection = mode, frontDefrostOn = false)))
        sample(null)
        val services = state.catalog().single { it.get("iid")?.asInt() == 512L }.get("services")!!.asArr()!!
        assertEquals(3, services.count { it.get("type")?.asInt() == 0x11000006L })
        val ids = listOf(549L, 554L, 559L)
        assertEquals(ids.associateWith { OVal.Null }, state.request("registerRequest", ids).fields())
        assertEquals(OVal.Num(-6727), state.writeFields(554L to false)[554L])
        assertEquals(OVal.Num(0), state.writeFields(554L to true)[554L])
        sample(1)
        assertEquals(OVal.Num(0), state.writeFields(549L to 1L)[549L])
        sample(4)
        assertEquals(OVal.Num(0), state.writeFields(549L to false)[549L])
        sample(2)
        assertEquals(OVal.Num(0), state.writeFields(554L to 1L)[554L])
        sample(3)
        assertEquals(OVal.Num(0), state.writeFields(559L to 0L)[559L])
        assertEquals(OVal.Num(-6727), state.writeFields(549L to true, 559L to false)[549L])
        assertEquals(listOf(1, 4, 2, 3, 1).map { HvacCommand.Direction(it) }, calls)
    }

    @Test fun separateVentPacketsWithinOneOemPollDoNotCancelTheNewDirectionOrEchoIt() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = calls::add)
        val face = ClusterClimate(hvacOn = true, fanDirection = 1)
        state.onTelemetry(ClusterTelemetrySnapshot(climate = face))
        assertEquals(OVal.Num(0), state.writeFields(559L to true)[559L])
        assertEquals(OVal.Num(0), state.writeFields(554L to false)[554L])
        assertEquals(listOf(HvacCommand.Direction(3), HvacCommand.Direction(2)), calls)
        val actual = state.request("readRequest", listOf(554L, 559L)).fields()
        assertEquals(mapOf(554L to OVal.Bool(true), 559L to OVal.Bool(false)), actual)
        state.clearSenders()
        // 会话重建后基线回到回读值（吹面），关掉中风口＝切到吹脚，必须真下发；回执按受理成功。
        assertEquals(OVal.Num(0), state.writeFields(554L to false)[554L])
        assertEquals(listOf(3, 2, 2).map { HvacCommand.Direction(it) }, calls)
    }

    @Test fun climateCatalogAdvertisesOnlyActualOemControls() {
        val state = UltraVehicleState(vehicleControl = { error("查询目录不允许下发车控") })
        val cfg = vehicleInner(state.handle(vehicleFrame(mapOf("command" to "configRequest", "transactionID" to 4L))).single())
        val climate = cfg.get("values")!!.get("accessories")!!.asArr()!!.single { it.get("iid")?.asInt() == 512L }
        val services = climate.get("services")!!.asArr()!!
        val fields = services.flatMap { it.get("characteristics")!!.asArr()!! }.associateBy { it.get("iid")!!.asInt()!! }
        val writable = fields.filterValues { it.get("writable")?.asBool() == true }
        assertEquals(setOf(514L, 520L, 525L, 528L, 534L, 541L, 549L, 554L, 559L), writable.keys)
        assertEquals(false, fields[515L]?.get("writable")?.asBool())
        // 用户要求：不报 MAX A/C、不报 SYNC；只保留 MAX 除霜（没有车况回读时先按只读处理）。
        assertTrue(516L !in fields)
        // MAX 除霜没有可用的车况回读：初值必须是未知，不能假装是关。
        assertEquals(null, fields[517L]?.get("initialValue"))
        assertEquals(false, fields[517L]?.get("writable")?.asBool())
        assertTrue(listOf(538L, 539L).none { it in fields })
        // AUTO 与后除霜必须出现在目录里，手机上才有这两个控件。
        for (iid in listOf(530L, 545L, 547L)) assertTrue(iid in fields)
        // 出风口自动位按参考实现是初值 true 的共享项，其余可写项都是 null 初值 + 可失效。
        // 目标温度按权限矩阵是共享可写但不可失效：它只能靠保留最后确认值，不能声明 supportsInvalid。
        for (iid in listOf(520L, 534L)) assertTrue(fields[iid]?.get("supportsInvalid") == null)
        for (entry in writable) {
            // 出风口位允许初值 false（另一个风口才是开）；其余可写项都是 null 初值 + 可失效。
            assertTrue(entry.value.get("initialValue") == null || entry.value.get("initialValue") == OVal.Bool(false))
            if (entry.key in listOf(520L, 534L)) continue
            assertEquals(true, entry.value.get("supportsInvalid")?.asBool())
        }
        // 出风口自动位不是空调读数，没有 disabled 字段；其余可写项都不被禁用。
        assertTrue(writable.values.filter { it.get("disabled") != null }
            .all { it.get("disabled")?.asBool() == false })
        assertEquals("seat_front_left", fields[522L]?.get("initialValue")?.asStr())
        assertEquals("seat_front_right", fields[536L]?.get("initialValue")?.asStr())
        assertEquals(OVal.Str("seat_front"), fields[531L]?.get("initialValue"))
        for (key in listOf(552L, 557L, 562L)) assertEquals(OVal.Str("seat_front"), fields[key]?.get("initialValue"))
        assertEquals(OVal.Real(17.0), fields[520L]?.get("minimumValue"))
        assertEquals(OVal.Real(33.0), fields[520L]?.get("maximumValue"))
        assertEquals(OVal.Real(0.5), fields[520L]?.get("stepValue"))
        assertEquals(OVal.Num(9), fields[525L]?.get("maximumValue"))
        assertEquals(OVal.Num(1082), fields[520L]?.get("units"))
        assertEquals("windshield_front", fields[543L]?.get("initialValue")?.asStr())
        assertEquals(0x30000004L, fields[541L]?.get("type")?.asInt())
        assertEquals(1L, fields[541L]?.get("maximumValue")?.asInt())
        // 本车没有座舱温度传感器、也没有独立 AUTO 位：相关特征整条不声明。
        for (iid in listOf(521L, 535L, 526L, 550L, 555L, 560L)) assertTrue("$iid 不该出现在目录里", iid !in fields)
        assertEquals(2L, fields[542L]?.get("initialValue")?.asInt())
    }

    @Test fun nativeVentsDescribeOnlyRealDirectionsAndWithdrawAllThreeOnLoss() {
        val state = UltraVehicleState()
        val ids = listOf(549L, 554L, 559L) // 风挡、面、脚
        fun vents() = state.catalog().single { it.get("iid")?.asInt() == 512L }.get("services")!!.asArr()!!
            .filter { it.get("type")?.asInt() == 0x11000006L }
        fun sample(mode: Int?) = state.onTelemetry(ClusterTelemetrySnapshot(climate = ClusterClimate(fanDirection = mode)))
        for (mode in listOf(null, 0, 5)) {
            sample(mode)
            assertTrue(vents().isEmpty())
            assertEquals((ids + 551L + 552L).toSet(), state.request("readRequest", ids + 551L + 552L).fields("errors").keys)
        }
        val directions = listOf(listOf(false, true, false), listOf(false, false, true),
            listOf(false, true, true), listOf(true, false, true))
        directions.forEachIndexed { index, expected ->
            sample(index + 1)
            val services = vents()
            assertEquals(ids.map { it - 1 }, services.map { it.get("iid")?.asInt() })
            services.forEachIndexed { i, service ->
                val iid = ids[i]
                val fields = service.get("characteristics")!!.asArr()!!
                // 三个风口是手机上的独立开关，原来的 ventAutoMode 已整条删除。
                assertEquals(listOf(iid, iid + 2, iid + 3), fields.map { it.get("iid")?.asInt() })
                assertEquals(listOf(0x30000002L, 0x31000025L, 0x36000065L), fields.map { it.get("type")?.asInt() })
                assertEquals(listOf(0L, 13L, 10L), fields.map { it.get("format")?.asInt() })
                // 没有控制通道（本用例未挂 vehicleControl）时三个风口一律只读。
                assertEquals(listOf(false, false, false), fields.map { it.get("writable") == OVal.Bool(true) })
                assertEquals(OVal.Bool(true), fields[0].get("supportsInvalid"))
                assertEquals(OVal.Bool(expected[i]), fields[0].get("initialValue"))
                // 与参考实现一致：每个风口只声明自己的组合位。
                val combos = listOf(listOf(2L), listOf(16L), listOf(4L))[i]
                assertEquals(combos.map { OVal.Num(it) }, fields[1].get("initialValue")?.asArr())
                assertEquals(OVal.Str("seat_front"), fields[2].get("initialValue"))
            }
            assertEquals(ids.zip(expected.map { OVal.Bool(it) }).toMap(), state.request("readRequest", ids).fields())
        }
        assertEquals(OVal.Num(-6727), state.writeFields(549L to false)[549L])
        val sent = mutableListOf<ByteArray>()
        state.setSender(UltraVehicleState.LANE_NORMAL) { sent.add(it) }
        state.request("registerRequest", ids)
        sample(9)
        assertEquals(ids.associateWith { OVal.Null }, vehicleInner(sent.single()).fields())
        assertTrue(vents().isEmpty())
    }

    @Test fun ventWritesMergeAgainstOneFreshSampleWithoutEchoOrDefrostSubstitution() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = calls::add)
        var sample: ClusterClimate? = ClusterClimate(fanDirection = 1, frontDefrostOn = false)
        var reads = 0
        state.attachClimateReader { reads++; sample }
        val ids = listOf(549L, 554L, 559L)
        val fields = state.catalog().flatMap { it.get("services")!!.asArr()!! }
            .flatMap { it.get("characteristics")!!.asArr()!! }.associateBy { it.get("iid")!!.asInt()!! }
        assertTrue(ids.all { fields[it]?.get("writable") == OVal.Bool(true) })
        val before = state.request("registerRequest", ids + 541L).fields()
        val sent = mutableListOf<ByteArray>()
        state.setSender(UltraVehicleState.LANE_HIGH) { sent.add(it) }
        reads = 0
        assertEquals(ids.associateWith { OVal.Num(0) }, state.writeFields(549L to true, 559L to true, 554L to false))
        assertEquals(1, reads)
        assertEquals(listOf(HvacCommand.Direction(4)), calls)
        assertEquals(before, state.request("readRequest", ids + 541L).fields())
        assertTrue(sent.isEmpty())
        sample = sample!!.copy(fanDirection = 4)
        state.refreshClimate()
        assertEquals(mapOf(549L to OVal.Bool(true), 554L to OVal.Bool(false), 559L to OVal.Bool(true)),
            vehicleInner(sent.single()).fields())
        assertEquals(OVal.Num(0), state.request("readRequest", listOf(541L)).fields()[541L])
        assertEquals(OVal.Num(0), state.writeFields(549L to false)[549L]) // 保留脚
        sample = ClusterClimate(fanDirection = 3)
        assertEquals(OVal.Num(0), state.writeFields(559L to false)[559L]) // 用新回读保留面
        sample = ClusterClimate(fanDirection = 2)
        assertEquals(OVal.Num(0), state.writeFields(554L to true)[554L])
        assertEquals(OVal.Num(0), state.writeFields(541L to 1L)[541L])
        assertEquals(listOf(HvacCommand.Direction(4), HvacCommand.Direction(2), HvacCommand.Direction(1),
            HvacCommand.Direction(3), HvacCommand.FrontDefrost(true)), calls)
        sample = null
        assertEquals(ids.associateWith { OVal.Num(-6727) }, state.writeFields(549L to false, 554L to true, 559L to false))
        assertEquals(5, calls.size)
    }

    @Test fun invalidOrDuplicateVentFieldsRejectTheWholeDirection() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = calls::add)
        state.onTelemetry(ClusterTelemetrySnapshot(climate = ClusterClimate(fanDirection = 1)))
        fun reject(vararg writes: Pair<Long, Any?>) {
            assertEquals(writes.associate { it.first to OVal.Num(-6727) }, state.writeFields(*writes))
        }
        // 只剩面风口开着时点面：原车没有全关档，按单击矩阵落到吹脚。
        assertEquals(OVal.Num(0), state.writeFields(554L to false)[554L])
        assertEquals(listOf(HvacCommand.Direction(2)), calls)
        reject(554L to false, 549L to true, 559L to false) // 明确禁止吹脚，不能合并为脚和风挡
        reject(549L to true, 554L to true) // 同时要求风挡和面
        reject(549L to true, 559L to true, 554L to true) // 三路全开
        reject(559L to true, 554L to false, 559L to true)
        for (bad in listOf(null, -1L, 2L, "true", 1.0)) reject(559L to true, 554L to bad)
        assertEquals(OVal.Num(-6727), state.request("writeRequest", Opack.intDict(listOf(559L to true)), "bad")
            .fields("errors")[559L])
        assertEquals(listOf(HvacCommand.Direction(2)), calls)
        calls.clear()
        state.attachClimateControl { calls.add(it); false }
        reject(549L to true, 559L to true) // 目标与当前不同，下发被拒时整组报错
        assertEquals(listOf(HvacCommand.Direction(4)), calls)
    }

    @Test fun nativeAcUsesLiveOemReadingBeforeVideoAndNeverTreatsAWriteAsFeedback() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = calls::add)
        val off = com.hpplay.cluster.ClusterClimate(hvacOn = true, compressorOn = false,
            targetTemperatureC = 22.5, compressorWritable = true)
        var current: com.hpplay.cluster.ClusterClimate? = off
        state.attachClimateReader { current }
        fun ask(cmd: String, values: Any? = null) = vehicleInner(state.handle(vehicleFrame(mapOf(
            "command" to cmd, "transactionID" to 42L, "values" to values))).single())
        fun ac() = ask("configRequest").get("values")!!.get("accessories")!!.asArr()!!
            .flatMap { it.get("services")!!.asArr()!! }.flatMap { it.get("characteristics")!!.asArr()!! }
            .single { it.get("iid")?.asInt() == 515L }
        fun write(value: Any) = ask("writeRequest", Opack.intDict(listOf(515L to value)))
            .get("errors")!!.asDict()!!.single().second.asInt()
        fun read() = ask("readRequest", listOf(515L)).get("values")!!.asDict()!!.single().second

        // 尚未启动仪表视频，也没有基座车况。握手时只应读取原车快照，不触发控制。
        assertEquals(OVal.Bool(false), ac().get("initialValue"))
        assertEquals(OVal.Bool(true), ac().get("writable"))
        assertEquals(OVal.Bool(false), ac().get("disabled"))
        assertEquals(OVal.Real(22.5), ask("registerRequest", listOf(520L)).get("values")!!.asDict()!!.single().second)
        assertEquals(-6727L, write(2L))
        assertEquals(0L, write(1L))
        assertEquals(listOf(HvacCommand.Compressor(true)), calls)
        assertEquals(OVal.Bool(false), read())
        current = off.copy(compressorOn = true)
        assertEquals(OVal.Bool(true), read())
        current = off.copy(compressorWritable = false)
        assertEquals(-6727L, write(false))
        assertEquals(OVal.Bool(false), ac().get("writable"))
        current = null
        state.onTelemetry(ClusterTelemetrySnapshot(climate = off))
        assertEquals(OVal.Null, read())
        assertEquals(-6727L, write(true))
        assertEquals(1, calls.size)
    }

    @Test fun optionalAutoAndRearDefrostAreIndependentAndWithdrawnOnDisconnect() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = calls::add)
        var current: com.hpplay.cluster.ClusterClimate? = com.hpplay.cluster.ClusterClimate(
            autoClimateOn = false, autoEnableSupported = true, rearDefrostOn = false, rearDefrostWritable = true)
        state.attachClimateReader { current }
        fun ask(command: String, values: Any?) = vehicleInner(state.handle(vehicleFrame(mapOf(
            "command" to command, "transactionID" to 127L, "values" to values))).single())
        fun write(iid: Long, v: Any) = ask("writeRequest", Opack.intDict(listOf(iid to v)))
            .get("errors")!!.asDict()!!.single().second.asInt()
        val config = ask("configRequest", null).get("values")!!.get("accessories")!!.asArr()!!
            .single { it.get("iid")?.asInt() == 512L }.get("services")!!.asArr()!!
            .flatMap { it.get("characteristics")!!.asArr()!! }.associateBy { it.get("iid")!!.asInt()!! }
        assertEquals(OVal.Bool(true), config[530L]?.get("writable"))
        assertEquals(OVal.Bool(true), config[545L]?.get("writable"))
        assertEquals(OVal.Str("windshield_rear"), config[547L]?.get("initialValue"))
        assertEquals(-6727L, write(530, false))
        assertEquals(0L, write(530, true))
        assertEquals(-6727L, write(545, 2L))
        assertEquals(0L, write(545, 1L))
        assertEquals(0L, write(545, 0L))
        current = null
        assertEquals(-6727L, write(530, true))
        assertEquals(-6727L, write(545, 1L))
        assertEquals(listOf(HvacCommand.EnableAuto, HvacCommand.RearDefrost(true), HvacCommand.RearDefrost(false)), calls)
    }

    @Test fun climateWritesAreTypedAndOnlyConfirmedValuesArePublished() {
        val calls = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = calls::add)
        fun ask(command: String, values: Any?) = vehicleInner(state.handle(vehicleFrame(mapOf(
            "command" to command, "transactionID" to 73L, "values" to values))).single())
        fun write(vararg values: Pair<Long, Any?>) = ask("writeRequest", Opack.intDict(values.toList()))
            .get("errors")!!.asDict()!!.associate { it.first.asInt() to it.second.asInt() }
        val ids = listOf(514L, 515L, 520L, 525L, 528L, 541L, 545L)
        ask("registerRequest", ids)
        val sent = mutableListOf<ByteArray>()
        state.setSender(UltraVehicleState.LANE_HIGH) { sent.add(it) }
        val actual = com.hpplay.cluster.ClusterClimate(hvacOn = false, targetTemperatureC = 20.0,
            fanLevel = 0, frontDefrostOn = true, rearDefrostOn = false)
        state.onTelemetry(ClusterTelemetrySnapshot(climate = actual))
        sent.clear()
        val results = write(514L to true, 515L to true, 520L to 23.5, 525L to 6L, 528L to true,
            541L to 0L, 545L to 1L)
        // CAF 的 errors 是逐项返回码，不是仅列失败项。0 表示受理，不能当作回读。
        assertEquals(ids.toSet(), results.keys)
        assertEquals(mapOf(515L to -6727L, 545L to -6727L), results.filterValues { it != 0L })
        assertEquals(listOf(HvacCommand.Power(true), HvacCommand.Temperature(23.5), HvacCommand.Fan(6),
            HvacCommand.Recirculation(true), HvacCommand.FrontDefrost(false)), calls)
        assertTrue(sent.isEmpty())
        val read = ask("readRequest", ids).get("values")!!.asDict()!!.associate { it.first.asInt() to it.second }
        assertEquals(OVal.Bool(false), read[514L])
        assertEquals(OVal.Real(20.0), read[520L])
        assertEquals(OVal.Num(0L), read[525L])
        assertEquals(OVal.Num(1L), read[541L])
        // 后除霜现在始终出现在目录里；没有读数时明确返回空值，而不是隐藏这个控件。
        assertEquals(OVal.Null, read[545L])
        state.onTelemetry(ClusterTelemetrySnapshot(climate = actual.copy(targetTemperatureC = 23.5)))
        assertEquals(520L, vehicleInner(sent.single()).get("values")!!.asDict()!!.single().first.asInt())
        calls.clear()
        assertEquals(mapOf(526L to -6727L, 530L to -6727L), write(526L to true, 530L to true))
        assertTrue(calls.isEmpty())
        assertEquals(mapOf(525L to 0L), write(525L to 0L))
        assertEquals(listOf(HvacCommand.Fan(0)), calls)
        calls.clear()
        assertEquals(setOf(541L, 545L), write(541L to 2L, 545L to true).keys)
        assertEquals(setOf(520L), write(520L to 25.0, 520L to 24.5).keys)
        assertTrue(calls.isEmpty())
    }

    @Test fun unsupportedClimateWritesNeitherActuateNorReportSuccess() {
        val attempted = mutableListOf<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = attempted::add)
        fun reject(iid: Long, value: Any?) {
            val reply = vehicleInner(state.handle(vehicleFrame(mapOf("command" to "writeRequest", "transactionID" to 7,
                "values" to Opack.intDict(listOf(iid to value))))).single())
            assertEquals(7L, reply.get("transactionID")?.asInt())
            assertEquals(iid, reply.get("errors")?.asDict()?.single()?.first?.asInt())
            assertTrue("$iid: $value", reply.get("errors")!!.asDict()!!.single().second.asInt() != 0L)
        }
        for (value in listOf(16.5, 24.25, 33.5, "22", Double.NaN, Double.POSITIVE_INFINITY)) reject(520, value)
        for (value in listOf(-1L, 10L, 2.3, "5", Double.NaN)) reject(525, value)
        for (iid in listOf(514L, 515L, 519L, 524L, 526L, 528L, 530L)) reject(iid, 2L)
        for (iid in listOf(515L, 519L, 524L, 526L, 530L)) reject(iid, 1L)
        for (iid in listOf(519L, 524L, 526L, 530L)) reject(iid, false)
        // 新增的只读项同样不能被写入或回显：当前温度、同步位。
        reject(517, 2L)
        reject(534, 16.5)
        for (iid in listOf(521L, 535L, 538L, 526L, 550L, 555L, 560L)) reject(iid, true)
        assertTrue(attempted.isEmpty())
    }

    @Test
    fun nativeFuelClimateSignalsAndNoticesFollowRealTelemetry() {
        val controls = ArrayList<HvacCommand>()
        val state = UltraVehicleState(vehicleControl = controls::add)
        val iids = listOf(
            UltraVehicleState.TURN_LEFT, UltraVehicleState.TURN_RIGHT,
            1541L, 1542L, 6413L, 6414L,
            514L, 515L, 519L, 520L, 525L, 526L, 528L, 530L,
            3361L, 3362L, 3363L, 3086L, 3087L,
        )
        state.handle(vehicleFrame(mapOf("command" to "registerRequest", "transactionID" to 1L, "values" to iids)))
        val sent = ArrayList<ByteArray>()
        state.setSender(UltraVehicleState.LANE_NORMAL) { sent.add(it); true }

        state.onTelemetry(
            ClusterTelemetrySnapshot(
                lampWord1 = (1L shl 6) or (1L shl 7),
                evRangeKm = 120,
                fuelRangeKm = 300,
                adasPopupId = 3,
                adasPopupText = "请立即接管",
                climate = com.hpplay.cluster.ClusterClimate(
                    hvacOn = true,
                    compressorOn = true,
                    targetTemperatureC = 22.5,
                    fanLevel = 4,
                    fanAuto = true,
                    recirculationOn = true,
                    autoClimateOn = true,
                ),
            ),
        )
        val values = vehicleInner(sent.last()).get("values")?.asDict().orEmpty()
            .associate { ((it.first as OVal.Num).value) to it.second }
        assertEquals(1L, values[UltraVehicleState.TURN_LEFT]?.asInt())
        assertEquals(1L, values[UltraVehicleState.TURN_RIGHT]?.asInt())
        assertEquals(120L, values[6413L]?.asInt())
        assertEquals(300L, values[1541L]?.asInt())
        assertEquals(true, values[514L]?.asBool())
        assertEquals(true, values[515L]?.asBool())
        assertEquals(true, values[519L]?.asBool())
        assertEquals(22.5, (values[520L] as OVal.Real).value, 0.001)
        assertEquals(4L, values[525L]?.asInt())
        assertEquals(true, values[528L]?.asBool())
        assertEquals("驾驶辅助", values[3361L]?.asStr())
        assertEquals("请立即接管", values[3362L]?.asStr())
        assertEquals("adas-3", values[3363L]?.asStr())
        assertEquals("minimalRemoteNotification://", values[3086L]?.asStr())
        assertEquals(true, values[3087L]?.asBool())

        state.onTelemetry(ClusterTelemetrySnapshot())
        val cleared = vehicleInner(sent.last()).get("values")?.asDict().orEmpty()
            .associate { ((it.first as OVal.Num).value) to it.second }
        assertEquals(false, cleared[3087L]?.asBool())

        state.handle(
            vehicleFrame(
                mapOf(
                    "command" to "writeRequest",
                    "transactionID" to 2L,
                    "values" to Opack.intDict(listOf(520L to 23.5, 525L to 6L, 528L to false)),
                ),
            ),
        )
        assertEquals(listOf(HvacCommand.Temperature(23.5), HvacCommand.Fan(6), HvacCommand.Recirculation(false)), controls)
    }

    @Test
    fun uiSyncReopenStartsANewSessionAndAppearanceChangesRelayout() {
        val uiSync = UltraUiSync()
        val layout = UltraUiSync.Layout("layout-id", "green", listOf("zone" to "component"))
        uiSync.select(layout)
        uiSync.handle(uiFrame(mapOf("type" to 0L, "ssn" to 1L, "id" to "phone")))
        uiSync.handle(uiFrame(mapOf("type" to 1L, "ssn" to 1L, "psn" to 1L, "version" to 2L)))
        val sent = ArrayList<ByteArray>()
        uiSync.sender = { sent.add(it); true }

        // Appearance preference 1 = light: re-requests the layout with appearanceMode 0 (light).
        val command = BplistCodec.encode(
            mapOf("type" to 0x13L, "data" to mapOf("preference" to 1L)),
        )
        val ack = uiSync.handle(
            uiFrame(mapOf("type" to 2L, "ssn" to 1L, "psn" to 2L, "data" to command)),
        )
        val headers = ack.map(::uiHeader)
        assertEquals(2, headers.size)
        val relayout = BplistCodec.decode(headers[1]["data"] as ByteArray) as Map<*, *>
        assertEquals(0x05L, (relayout["type"] as Number).toLong())
        assertEquals(0L, ((relayout["data"] as Map<*, *>)["appearanceMode"] as Number).toLong())

        // A reopened channel forgets the old reset and asks for the same layout after RESET_COMPLETE.
        uiSync.reopen()
        val resetReply = uiSync.handle(uiFrame(mapOf("type" to 0L, "ssn" to 1L, "id" to "phone2")))
        assertEquals(listOf(0L, 1L), resetReply.map { uiHeader(it)["type"] })
        val again = uiSync.handle(uiFrame(mapOf("type" to 1L, "ssn" to 1L, "psn" to 1L, "version" to 2L)))
        assertEquals(listOf(5L, 17L), again.map { uiCommand(it)["type"] })
        assertEquals("layout-id", sceneRequest(again.first())["layoutID"])
    }

    private fun startScene(runtime: UltraThemeRuntime, token: Any): Map<*, *> {
        runtime.bindChannel(token, null, token) { true }
        val reset = runtime.receiveChannel(null, token, uiFrame(mapOf("type" to 0L, "ssn" to 1L, "version" to 2L)))
        assertEquals(0L, uiHeader(reset.single())["type"])
        val replies = runtime.receiveChannel(null, token, uiFrame(mapOf("type" to 1L, "ssn" to 1L, "psn" to 1L, "version" to 2L)))
        assertEquals(listOf(1L, 2L, 2L, 2L), replies.map { uiHeader(it)["type"] })
        assertEquals(listOf(5L, 17L, 7L), replies.drop(1).map { uiCommand(it)["type"] })
        return sceneRequest(replies[1])
    }

    private fun uiCommand(frame: ByteArray) = BplistCodec.decode(uiHeader(frame)["data"] as ByteArray) as Map<*, *>

    private fun sceneRequest(frame: ByteArray): Map<*, *> {
        val cmd = uiCommand(frame)
        assertEquals(5L, (cmd["type"] as Number).toLong())
        return cmd["data"] as Map<*, *>
    }

    private fun sceneCommand(seq: Long, kind: Long, data: Map<String, Any?>) = uiFrame(mapOf(
        "type" to 2L, "ssn" to 1L, "psn" to seq,
        "data" to BplistCodec.encode(mapOf("type" to kind, "data" to data)),
    ))

    private fun mapTheme() = com.hpplay.airplay.AirPlayThemeConfig(
        layoutId = UltraThemeCatalog.MAPS_MEDIA,
        activeComponents = mapOf(UltraThemeCatalog.mapZone(UltraThemeCatalog.MAPS_MEDIA)!!),
    )

    @Test fun runtimeFollowsAllClusterLayoutsAndKeepsChoiceAcrossRebind() {
        val saved = mutableListOf<UltraThemeRuntime.Scene>()
        val runtime = UltraThemeRuntime(mapTheme(), rememberScene = { saved.add(it) })
        var redraws = 0
        runtime.refreshScene = { redraws++ }
        val token = Any()
        try {
            assertEquals(UltraThemeCatalog.MAPS_MEDIA, startScene(runtime, token)["layoutID"])
            val layouts = listOf(UltraThemeCatalog.DIGI_RING, UltraThemeCatalog.DIGI_BAND, UltraThemeCatalog.DIGI_BAND_TICKS,
                UltraThemeCatalog.COBRANDED, UltraThemeCatalog.MAPS_MEDIA, UltraThemeCatalog.MODULAR)
            for ((index, layout) in layouts.withIndex()) {
                val replies = runtime.receiveChannel(null, token, sceneCommand(2L + index, 3L,
                    mapOf("layoutID" to layout.lowercase(), "paletteID" to "orange")))
                assertEquals(1, replies.size) // ACK only: no forced MapsMedia request
                assertEquals(3L, (uiHeader(replies.single())["type"] as Number).toLong())
                assertEquals(layout, runtime.scene.layoutId)
                assertEquals(layout, runtime.uiSync.diagnostics()["layout"])
            }
            assertEquals(layouts, saved.map { it.layoutId })
            assertEquals(layouts.size, redraws)
            val next = Any()
            val request = startScene(runtime, next)
            assertEquals(UltraThemeCatalog.MODULAR, request["layoutID"])
            assertEquals("orange", request["paletteID"])
            assertEquals(mapOf(UltraThemeCatalog.mapZone(UltraThemeCatalog.MODULAR)!!), request["activeComponents"])
            runtime.receiveChannel(null, token, sceneCommand(9L, 3L, mapOf("layoutID" to UltraThemeCatalog.MAPS_MEDIA)))
            assertEquals(UltraThemeCatalog.MODULAR, runtime.scene.layoutId)
        } finally { runtime.close() }
    }

    @Test fun paletteOnlyAndRegionReportsDoNotRestoreOldMapLayout() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            fun send(seq: Long, type: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, token, sceneCommand(seq, type, data))
            send(2, 16, mapOf("layoutIdentifier" to UltraThemeCatalog.MODULAR, "paletteIdentifier" to "orange"))
            send(3, 16, mapOf("paletteIdentifier" to "blue"))
            send(4, 6, mapOf("layoutID" to UltraThemeCatalog.MAPS_MEDIA, "regions" to emptyList<Any>()))
            send(5, 3, mapOf("layoutID" to "Center_Display"))
            send(6, 3, mapOf("layoutID" to "DB7C6944"))
            assertEquals(UltraThemeRuntime.Scene(UltraThemeCatalog.MODULAR, "blue"), runtime.scene)
            val request = sceneRequest(send(7, 19, mapOf("preference" to 1L)).last())
            assertEquals(UltraThemeCatalog.MODULAR, request["layoutID"])
            assertEquals("blue", request["paletteID"])
        } finally { runtime.close() }
    }

    @Test fun switchingLayoutWithoutPaletteUsesThatLayoutsDefaultOnScreenAndOnRebind() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val defaults = linkedMapOf(UltraThemeCatalog.DIGI_RING to "green", UltraThemeCatalog.MODULAR to "blue",
                UltraThemeCatalog.DIGI_BAND_TICKS to "orange", UltraThemeCatalog.COBRANDED to "custom",
                UltraThemeCatalog.DIGI_BAND to "starlight", UltraThemeCatalog.MAPS_MEDIA to "vibrant")
            var seq = 2L
            for ((layout, palette) in defaults) {
                runtime.receiveChannel(null, token, sceneCommand(seq++, 3, mapOf("layoutID" to layout)))
                assertEquals(UltraThemeRuntime.Scene(layout, palette), runtime.scene)
                assertEquals(palette, runtime.uiSync.diagnostics()["palette"])
            }
            assertEquals("vibrant", startScene(runtime, Any())["paletteID"])
        } finally { runtime.close() }
    }

    @Test fun theme985HandsOnlyTheNativeClusterTheKnobAndRecoversEmptyAdasOnThemeChange() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            runtime.bindChannel(token, null, token) { true }
            fun connect(panel: String): List<ByteArray> {
                val header = mapOf("ssn" to 1L, "psn" to 1L, "version" to 3L)
                runtime.receiveChannel(null, token, uiFrame(header + ("type" to 0L), panel))
                return runtime.receiveChannel(null, token, uiFrame(header + ("type" to 1L), panel)).drop(1)
            }
            val cluster = connect("Cluster_Display")
            assertEquals(listOf(5L, 17L, 7L), cluster.map { uiCommand(it)["type"] })
            assertEquals(mapOf("tokenID" to 4711L), uiCommand(cluster.last())["data"])
            assertEquals(false, runtime.uiSync.diagnostics()["hasFocus"])
            assertEquals(listOf(5L, 17L), connect("Center_Display").map { uiCommand(it)["type"] })
            assertEquals(true, runtime.uiSync.diagnostics()["mainHasFocus"])
            fun send(n: Long, kind: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, token, sceneCommand(n, kind, data))
            val layout = UltraThemeCatalog.DIGI_RING
            val (zone, map) = UltraThemeCatalog.mapZone(layout)!!
            val adas = "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4"
            val active = mapOf("layoutID" to layout, "paletteID" to "blue", "activeComponents" to mapOf(zone to adas))
            assertEquals(1, send(2, 3, active).size)
            assertEquals(1, send(3, 4, emptyMap()).size)
            assertEquals(1, send(4, 6, mapOf("layoutID" to UltraThemeCatalog.MODULAR)).size)
            val finished = send(5, 6, emptyMap())
            assertEquals(listOf(3L, 2L), finished.map { uiHeader(it)["type"] })
            val restored = sceneRequest(finished.last())
            assertEquals(layout, restored["layoutID"])
            assertEquals("blue", restored["paletteID"])
            assertEquals(mapOf(zone to map), restored["activeComponents"])
            assertEquals(1, send(6, 6, active).size)
            assertEquals(1, send(7, 3, active).size)
            assertEquals(1, send(8, 6, active).size)
            assertEquals(1, send(9, 8, mapOf("tokenID" to 4711L)).size)
        } finally { runtime.close() }
    }

    @Test fun reportedAdasPageNeverReplacesMapOnRelayoutAndReconnectRestoresMap() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val layout = UltraThemeCatalog.DIGI_RING
            val (zone, map) = UltraThemeCatalog.mapZone(layout)!!
            val adas = "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4"
            fun send(psn: Long, type: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, token, sceneCommand(psn, type, data))
            fun report(psn: Long, id: String, component: String) = send(psn, 6,
                mapOf("layoutID" to id, "activeComponents" to mapOf(zone to component)))
            send(2, 3, mapOf("layoutID" to layout))
            assertEquals(1, report(4, layout, adas.lowercase()).size)
            report(3, layout, map)
            report(5, UltraThemeCatalog.MODULAR, map)
            report(6, layout, "A14BB3E6-6CB2-534F-B4A8-D2C8E8D71E33") // 弹窗不是主页
            send(7, 16, mapOf("paletteIdentifier" to "blue"))
            val light = sceneRequest(send(8, 19, mapOf("preference" to 1L)).last())
            // 985 的 ADAS 页是车端 adasView 输入槽，Hplay 未提供画面时重发布局仍保留地图，
            // 不能把空白的 DCA_ADAS 组件再次发给手机。
            assertEquals(mapOf(zone to map), light["activeComponents"])
            assertEquals("blue", light["paletteID"])
            assertEquals(mapOf(zone to map), startScene(runtime, Any())["activeComponents"])
        } finally { runtime.close() }
    }

    @Test fun unavailableAdasReturnsToNativeMapOnlyAfterThePhoneFinishesTransition() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val id = UltraThemeCatalog.DIGI_RING
            val (zone, map) = UltraThemeCatalog.mapZone(id)!!
            val adas = "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4"
            fun send(seq: Long, type: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, token, sceneCommand(seq, type, data))
            fun target(seq: Long, component: String) = send(seq, 1, mapOf("targetComponents" to mapOf(zone to component)))
            fun end(seq: Long) = send(seq, 4, mapOf("regions" to emptyList<Any>()))
            send(2, 3, mapOf("layoutID" to id, "paletteID" to "orange"))
            assertTrue(runtime.uiSync.turnClusterPage(-1) { true })
            assertEquals(1, target(3, adas).size)
            assertEquals(1, send(4, 2, mapOf("regions" to emptyList<Any>())).size)
            val restore = sceneRequest(end(5).last())
            assertEquals(mapOf(zone to map), restore["activeComponents"])
            assertEquals("orange", restore["paletteID"])
            assertEquals(1, end(6).size)
            assertEquals(1, target(7, adas).size)
            assertEquals(1, end(8).size)
            assertTrue(runtime.uiSync.turnClusterPage(1) { true })
            target(9, adas)
            target(10, map)
            assertEquals(1, end(11).size)
            assertEquals(map, runtime.uiSync.diagnostics()["phoneComponent"])
            assertEquals(false, runtime.uiSync.diagnostics()["awaitingPage"])
        } finally { runtime.close() }
    }

    @Test fun phoneGeneratedDcaIsNotAdasAndSurvivesAppearanceButNotReconnect() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val id = UltraThemeCatalog.DIGI_RING
            val (zone, map) = UltraThemeCatalog.mapZone(id)!!
            val generated = "$zone.component.AppleExample"
            fun send(seq: Long, type: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, token, sceneCommand(seq, type, data))
            send(2, 3, mapOf("layoutID" to id))
            assertTrue(runtime.uiSync.turnClusterPage(1) { true })
            send(3, 1, mapOf("targetComponents" to mapOf(zone to generated)))
            assertEquals(1, send(4, 9, mapOf("isTransitioning" to false)).size)
            assertEquals(null, runtime.uiSync.diagnostics()["phoneComponent"])
            assertEquals(1, send(5, 4, emptyMap()).size)
            assertEquals(generated, runtime.uiSync.diagnostics()["phoneComponent"])
            assertEquals(false, runtime.uiSync.diagnostics()["awaitingPage"])
            val light = sceneRequest(send(6, 19, mapOf("preference" to 1L)).last())
            assertEquals(mapOf(zone to generated), light["activeComponents"])
            assertEquals(mapOf(zone to map), startScene(runtime, Any())["activeComponents"])
            for (bad in listOf("$zone.component.", "$zone.component.\n", "${id}.component.AppleExample")) {
                assertEquals(null, UltraThemeCatalog.activeZone(id, mapOf(zone to bad)))
            }
            val full = UltraThemeCatalog.mapZone(UltraThemeCatalog.MAPS_MEDIA)!!.first
            assertEquals(null, UltraThemeCatalog.activeZone(UltraThemeCatalog.MAPS_MEDIA,
                mapOf(full to "$full.component.AppleExample")))
        } finally { runtime.close() }
    }

    @Test fun turningFromMapToCarPlayMusicDoesNotReassertTheMapDuringTheTransition() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val id = UltraThemeCatalog.DIGI_RING
            val (zone, map) = UltraThemeCatalog.mapZone(id)!!
            val music = "$zone.component.App_com.apple.CarRadio"
            fun send(seq: Long, kind: Long, data: Map<String, Any?> = emptyMap()) =
                runtime.receiveChannel(null, token, sceneCommand(seq, kind, data))
            send(2, 3, mapOf("layoutID" to id, "activeComponents" to mapOf(zone to map)))
            send(3, 6)
            assertTrue(runtime.uiSync.turnClusterPage(1) { true })
            assertEquals(emptyMap<String, String>(), sceneRequest(send(4, 5).last())["activeComponents"])
            send(5, 1, mapOf("targetComponents" to mapOf(zone to music)))
            assertEquals(emptyMap<String, String>(), sceneRequest(send(6, 5).last())["activeComponents"])
            send(7, 4)
            assertEquals(UltraThemeRuntime.NativePage.MEDIA, runtime.scene.nativePage)
            assertEquals(mapOf(zone to music), sceneRequest(send(8, 5).last())["activeComponents"])
            assertTrue(runtime.uiSync.turnClusterPage(-1) { true })
            assertEquals(null, runtime.scene.nativePage)
            val tires = "$zone.component.App_com.apple.CarTirePressure_com.apple.tires"
            send(9, 4, mapOf("activeComponents" to mapOf(zone to tires)))
            assertEquals(mapOf(zone to tires), sceneRequest(send(10, 5).last())["activeComponents"])
        } finally { runtime.close() }
    }

    @Test fun phoneCanAskForTheCurrentLayoutWithoutResettingNativeContent() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val id = UltraThemeCatalog.DIGI_RING
            val zone = UltraThemeCatalog.mapZone(id)!!.first
            val active = mapOf(zone to "$zone.component.AppleExample")
            runtime.receiveChannel(null, token, sceneCommand(2, 3,
                mapOf("layoutID" to id, "paletteID" to "orange", "activeComponents" to active)))
            val request = sceneCommand(3, 5, emptyMap())
            val replies = runtime.receiveChannel(null, token, request)
            assertEquals(listOf(3L, 2L), replies.map { uiHeader(it)["type"] })
            val layout = sceneRequest(replies.last())
            assertEquals(id, layout["layoutID"])
            assertEquals("orange", layout["paletteID"])
            assertEquals(active, layout["activeComponents"])
            assertEquals(3L, uiHeader(runtime.receiveChannel(null, token, request).single())["type"])
        } finally { runtime.close() }
    }

    @Test fun clusterPresentationTracksSenderPtsAndPackedNtpWithoutHoldingAcks() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val sync = runtime.uiSync
            sync.sender = { error("帧回调不得异步发送协议包") }
            fun send(seq: Long, type: Long, data: Map<String, Any?>) {
                val ack = runtime.receiveChannel(null, token, sceneCommand(seq, type, data)).single()
                assertEquals(mapOf("type" to 3L, "ssn" to 1L, "psn" to seq + 4, "asn" to seq), uiHeader(ack))
            }
            val id = UltraThemeCatalog.DIGI_RING
            val zone = UltraThemeCatalog.mapZone(id)!!.first
            val generated = "$zone.component.Native"
            sync.onClusterVideoFrame(10_000_000)
            send(2, 3, mapOf("layoutID" to id, "pts" to 10.125))
            assertEquals(UltraThemeCatalog.MAPS_MEDIA, runtime.scene.layoutId)
            sync.onClusterVideoFrame(10_124_999)
            sync.onClusterVideoFrame(10_100_000) // 迟到帧不应提前发布
            assertEquals(UltraThemeCatalog.MAPS_MEDIA, runtime.scene.layoutId)
            sync.onClusterVideoFrame(10_125_000)
            assertEquals(id, runtime.scene.layoutId)
            assertTrue(sync.turnClusterPage(1) { true })
            send(3, 1, mapOf("targetComponents" to mapOf(zone to generated), "pts" to 10.25))
            val regions = mapOf(zone to "not-a-page")
            send(4, 2, mapOf("regions" to regions, "presentation_ntp_time" to ((10L shl 32) or 0x8000_0000L)))
            send(5, 2, mapOf("regions" to listOf("older"), "pts" to 10.375))
            send(6, 4, mapOf("pts" to 10.75))
            assertEquals(null, sync.diagnostics()["regions"])
            assertEquals(false, sync.diagnostics()["transitioning"])
            sync.onClusterVideoFrame(10_250_000)
            assertEquals(true, sync.diagnostics()["transitioning"])
            assertEquals(null, sync.diagnostics()["regions"])
            sync.onClusterVideoFrame(10_500_000)
            assertEquals(regions, sync.diagnostics()["regions"])
            assertEquals(null, sync.diagnostics()["phoneComponent"])
            assertEquals(true, sync.diagnostics()["awaitingPage"])
            sync.onClusterVideoFrame(10_750_000)
            assertEquals(generated, sync.diagnostics()["phoneComponent"])
            assertEquals(false, sync.diagnostics()["transitioning"])
            assertEquals(false, sync.diagnostics()["awaitingPage"])
            assertEquals(11L, sync.diagnostics()["nextTx"])
        } finally { runtime.close() }
    }

    @Test fun unavailableOrIncomparableClockFallsBackAndOldFramesCannotUndoNewerChoices() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val sync = runtime.uiSync
            var seq = 1L
            fun layout(id: String, time: Map<String, Any?>) {
                val ack = runtime.receiveChannel(null, token, sceneCommand(++seq, 3, time + ("layoutID" to id))).single()
                assertEquals(3L, uiHeader(ack)["type"])
            }
            val digi = UltraThemeCatalog.DIGI_RING
            val maps = UltraThemeCatalog.MAPS_MEDIA
            layout(digi, mapOf("pts" to 1.125)) // 尚未收到视频帧
            assertEquals(digi, runtime.scene.layoutId)
            sync.onClusterVideoFrame(1_000_000)
            for (time in listOf(emptyMap(), mapOf("pts" to 0.0), mapOf("pts" to Double.NaN),
                mapOf("pts" to Double.POSITIVE_INFINITY), mapOf("pts" to -1.0), mapOf("pts" to 1_100_000L),
                mapOf("presentation_ntp_time" to (10000L shl 32)))) {
                layout(maps, mapOf("pts" to 1.125))
                assertEquals(1, sync.diagnostics()["pendingFrames"])
                layout(digi, time)
                assertEquals(0, sync.diagnostics()["pendingFrames"])
                assertEquals(digi, runtime.scene.layoutId)
            }
            sync.onClusterVideoFrame(1_125_000)
            assertEquals(digi, runtime.scene.layoutId)
            layout(maps, mapOf("pts" to 1.25))
            sync.onClusterVideoFrame(0)
            assertEquals(maps, runtime.scene.layoutId)
            sync.onClusterVideoFrame(2_000_000)
            repeat(50) { i -> layout(digi, mapOf("pts" to 2.1 + i * 0.01)) }
            assertEquals(32, sync.diagnostics()["pendingFrames"])
            runtime.releaseChannels(token)
            sync.onClusterVideoFrame(3_000_000)
            assertEquals(0, sync.diagnostics()["pendingFrames"])
            assertEquals(maps, runtime.scene.layoutId)
            assertEquals(maps, startScene(runtime, Any())["layoutID"])
        } finally { runtime.close() }
    }

    @Test fun aStillFrameCannotLeaveAFutureLayoutStuck() {
        val changed = java.util.concurrent.CountDownLatch(1)
        val runtime = UltraThemeRuntime(mapTheme(), rememberScene = { changed.countDown() })
        val token = Any()
        try {
            startScene(runtime, token)
            val sync = runtime.uiSync
            sync.onClusterVideoFrame(100_000_000)
            val ack = runtime.receiveChannel(null, token, sceneCommand(2, 3,
                mapOf("layoutID" to UltraThemeCatalog.DIGI_RING, "pts" to 100.25))).single()
            assertEquals(3L, uiHeader(ack)["type"])
            assertEquals(UltraThemeCatalog.MAPS_MEDIA, runtime.scene.layoutId)
            assertTrue(changed.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(UltraThemeCatalog.DIGI_RING, runtime.scene.layoutId)
            assertEquals(0, sync.diagnostics()["pendingFrames"])
        } finally { runtime.close() }
    }

    @Test fun onlyTheCurrentVideoOwnerAdvancesPopoverAndResetClearsItWithoutPersisting() {
        val saved = mutableListOf<UltraThemeRuntime.Scene>()
        val runtime = UltraThemeRuntime(mapTheme(), rememberScene = { saved.add(it) })
        val token = Any()
        try {
            startScene(runtime, token)
            val id = UltraThemeCatalog.DIGI_RING
            val region = mapOf("identifier" to "popover:info?zone=13810C29-CC04-5887-9815-22219CA34620",
                "bounds" to listOf(1290, 30, 600, 600), "transform2D" to listOf(1, 0, 0, 1, 0, 0), "opacity" to 1)
            runtime.receiveChannel(null, token, sceneCommand(2, 3, mapOf("layoutID" to id)))
            runtime.onClusterVideoFrame(token, 1_000_000)
            runtime.receiveChannel(null, token, sceneCommand(3, 2, mapOf("regions" to listOf(region), "pts" to 1.15)))
            runtime.onClusterVideoFrame(Any(), 1_200_000)
            assertTrue(runtime.scene.popovers.isEmpty())
            runtime.onClusterVideoFrame(token, 1_200_000)
            assertEquals(UltraThemeCatalog.rightDial, runtime.scene.popovers.single().zone)
            runtime.releaseChannels(token)
            assertTrue(runtime.scene.popovers.isEmpty())
            assertTrue(saved.single().popovers.isEmpty())
        } finally { runtime.close() }
    }

    @Test fun timedAdasCorrectionIsReturnedWithItsAckOnlyOnce() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            val sync = runtime.uiSync
            val id = UltraThemeCatalog.DIGI_RING
            val (zone, map) = UltraThemeCatalog.mapZone(id)!!
            val adas = "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4"
            fun send(seq: Long, type: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, token, sceneCommand(seq, type, data))
            sync.sender = { error("回退只能跟随当前 ACK，不能由帧回调抢先发包") }
            send(2, 3, mapOf("layoutID" to id))
            assertTrue(sync.turnClusterPage(1) { true })
            sync.onClusterVideoFrame(5_000_000)
            send(3, 1, mapOf("targetComponents" to mapOf(zone to adas), "pts" to 5.125))
            val end = send(4, 4, mapOf("pts" to 5.25))
            assertEquals(listOf(3L, 2L), end.map { uiHeader(it)["type"] })
            assertEquals(listOf(8L, 9L), end.map { uiHeader(it)["psn"] })
            assertEquals(mapOf(zone to map), sceneRequest(end.last())["activeComponents"])
            assertEquals(10L, uiHeader(send(4, 4, emptyMap()).single())["psn"])
            sync.onClusterVideoFrame(5_250_000)
            assertEquals(11L, uiHeader(send(5, 4, emptyMap()).single())["psn"])
            assertEquals(false, sync.diagnostics()["awaitingPage"])
            // A layout transition must wait for its own end, not an unrelated zone completion.
            assertTrue(sync.turnClusterPage(-1) { true })
            val active = mapOf("layoutID" to id, "activeComponents" to mapOf(zone to adas))
            assertEquals(1, send(6, 3, active).size)
            assertEquals(1, send(7, 4, emptyMap()).size)
            val correction = send(8, 6, mapOf("layoutID" to id))
            assertEquals(mapOf(zone to map), sceneRequest(correction.last())["activeComponents"])
            assertEquals(1, send(9, 6, active).size)
        } finally { runtime.close() }
    }

    @Test fun nativeTirePageReplaysAllFourRealWheelsWithPositionsOnlyOnSubscribedLanes() {
        UltraThemeRuntime(mapTheme()).use { runtime ->
            val owner = Any()
            startScene(runtime, owner)
            val high = Any()
            val normal = Any()
            val fast = mutableListOf<ByteArray>()
            val regular = mutableListOf<ByteArray>()
            runtime.bindChannel(owner, UltraVehicleState.LANE_HIGH, high) { fast.add(it) }
            runtime.bindChannel(owner, UltraVehicleState.LANE_NORMAL, normal) { regular.add(it) }
            val pressures = listOf(2050L, 2055L, 2060L, 2065L)
            val kpa = listOf(251, 251, 259, 256)
            val names = listOf("tire_front_left", "tire_front_right", "tire_rear_left", "tire_rear_right")
            runtime.vehicleState.onTelemetry(ClusterTelemetrySnapshot(tireKpa = kpa, tireAlert = List(4) { 0 }))
            fun values(packet: ByteArray) = vehicleInner(packet).get("values")!!.asDict()!!
                .associate { it.first.asInt()!! to it.second }
            fun subscribe(lane: String, token: Any, ids: List<Long>) = values(runtime.receiveChannel(lane, token,
                vehicleFrame(mapOf("command" to "registerRequest", "transactionID" to 9L, "values" to ids))).single())
            val first = subscribe(UltraVehicleState.LANE_HIGH, high, pressures)
            assertEquals(kpa.map { it.toLong() }, pressures.map { first[it]?.asInt() })
            val position = subscribe(UltraVehicleState.LANE_NORMAL, normal, pressures.flatMap { listOf(it + 1, it + 3) })
            assertEquals(names, pressures.map { position[it + 1]?.asStr() })
            val id = UltraThemeCatalog.DIGI_BAND
            val zone = UltraThemeCatalog.mapZone(id)!!.first
            val tires = "$zone.component.App_com.apple.CarTirePressure_com.apple.tires"
            fun send(seq: Long, kind: Long, data: Map<String, Any?>) =
                runtime.receiveChannel(null, owner, sceneCommand(seq, kind, data))
            send(2, 3, mapOf("layoutID" to id))
            send(3, 6, mapOf("layoutID" to id))
            assertTrue(runtime.uiSync.turnClusterPage(1) { true })
            send(4, 1, mapOf("targetComponents" to mapOf(zone to tires)))
            runtime.onFeedback(owner)
            assertTrue(fast.isEmpty() && regular.isEmpty())
            send(5, 4, emptyMap())
            runtime.onFeedback(Any())
            assertTrue(fast.isEmpty() && regular.isEmpty())
            runtime.onFeedback(owner)
            runtime.onFeedback(owner)
            assertEquals(first, values(fast.single()))
            val replay = values(regular.single())
            assertEquals(position, replay)
            assertTrue(pressures.all { replay[it + 3]?.asInt() == 1L })
        }
    }

    @Test fun lostHubReadingsWithdrawAccAndEachStaleWheelAndNewPhoneMustSubscribe() {
        val state = UltraVehicleState()
        val frames = mutableListOf<ByteArray>()
        val ids = listOf(2050L, 2053L, 2055L, 2058L, 5122L, 5124L, 3074L, 3075L, 1796L)
        fun get(command: String) = vehicleInner(state.handle(vehicleFrame(mapOf(
            "command" to command, "transactionID" to 1L, "values" to ids,
        ))).single()).get("values")!!.asDict()!!.associate { it.first.asInt() to it.second }
        state.setSender(UltraVehicleState.LANE_NORMAL) { frames.add(it) }
        get("registerRequest")
        val live = ClusterTelemetrySnapshot(cruiseSetKmh = 80, adasAccState = 1,
            tireKpa = listOf(246, 244, 243, 240), rangeKm = 315)
        state.onTelemetry(live)
        assertEquals(3L, get("readRequest")[5124L]?.asInt())
        state.onTelemetry(live.copy(cruiseSetKmh = null, adasAccState = 0, tireKpa = listOf(0, 178, 243, 240)))
        val off = get("readRequest")
        assertEquals(0L, off[5122L]?.asInt())
        assertEquals(1L, off[5124L]?.asInt())
        assertEquals(3L, off[2053L]?.asInt())
        assertEquals(1L, off[2058L]?.asInt())
        assertEquals(178L, off[2055L]?.asInt())
        assertEquals("widget://?identifier=com.apple.tires", off[3074L]?.asStr())
        state.onTelemetry(ClusterTelemetrySnapshot())
        val empty = get("readRequest")
        assertEquals(0L, empty[5124L]?.asInt())
        assertEquals(3L, empty[2058L]?.asInt())
        assertTrue(empty[2055L]?.asInt() != 178L)
        assertEquals(false, empty[3075L]?.asBool())
        assertEquals(true, empty[1796L]?.asBool())
        state.clearSenders()
        state.setSender(UltraVehicleState.LANE_NORMAL) { frames.add(it) }
        frames.clear()
        state.onTelemetry(live)
        assertTrue(frames.isEmpty())
        assertEquals(246L, get("registerRequest")[2050L]?.asInt())
    }

    @Test fun nativeRangeUsesHubPowertrainAndHidesPartialPhevRange() {
        val state = UltraVehicleState()
        fun range(snapshot: ClusterTelemetrySnapshot): Map<Long?, OVal> {
            state.onTelemetry(snapshot)
            val result = state.handle(vehicleFrame(mapOf("command" to "readRequest", "transactionID" to 1L,
                "values" to listOf(1794L, 1796L, 6413L, 1541L))))
            return vehicleInner(result.single()).get("values")!!.asDict()!!.associate { it.first.asInt() to it.second }
        }
        val phev = ClusterTelemetrySnapshot(powertrain = "PHEV", evRangeKm = 86, fuelRangeKm = 310, rangeKm = 86)
        val both = range(phev)
        assertEquals(396L, both[1794L]?.asInt())
        assertEquals(86L, both[6413L]?.asInt())
        assertEquals(310L, both[1541L]?.asInt())
        assertEquals(true, range(phev.copy(fuelRangeKm = null))[1796L]?.asBool())
        assertEquals(310L, range(phev.copy(evRangeKm = 0))[1794L]?.asInt())
        assertEquals(86L, range(phev.copy(powertrain = "EV"))[1794L]?.asInt())
    }

    @Test fun nativePagesAcceptOnlyTheirOwnLayoutComponents() {
        val adas = listOf("C1A48632-8A76-54EA-B1E9-D9D15A4EAF0E", "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4",
            "3E54DD57-2BB8-5D1C-931B-BBED915D60A8", "A7BEAACD-59EA-5952-B4E4-3FEA02F16899", "DAC15BD9-E31F-5DD7-8A4D-49569F1505C1")
        for ((index, layout) in UltraThemeCatalog.Layout.entries.withIndex()) {
            val (zone, map) = UltraThemeCatalog.mapZone(layout.id)!!
            assertEquals(zone to map, UltraThemeCatalog.activeZone(layout.id, mapOf(zone to map)))
            for ((n, id) in adas.withIndex()) {
                val selected = UltraThemeCatalog.activeZone(layout.id, mapOf(zone to id))
                assertEquals(if (n == index) zone to id else null, selected)
            }
        }
    }

    @Test fun nativeKnobNeverSelectsALocalOrGuessedPage() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        val turns = mutableListOf<Int>()
        try {
            val sync = runtime.uiSync
            assertTrue(!sync.turnClusterPage(1) { error("未完成握手") })
            startScene(runtime, token)
            assertTrue(!sync.turnClusterPage(0) { error("无效方向") })
            assertTrue(!sync.turnClusterPage(1) { false })
            for (direction in listOf(1, 1, -1, -1)) assertTrue(sync.turnClusterPage(direction) { turns.add(it) })
            assertEquals(listOf(1, 1, -1, -1), turns)
            val replies = runtime.receiveChannel(null, token, sceneCommand(2, 19, mapOf("preference" to 1L)))
            val (dcaZone, dcaMap) = UltraThemeCatalog.mapZone(UltraThemeCatalog.MAPS_MEDIA)!!
            assertEquals(mapOf(dcaZone to dcaMap), sceneRequest(replies.last())["activeComponents"])
            val beforeTarget = sync.diagnostics()["phoneComponent"]
            runtime.receiveChannel(null, token, sceneCommand(3, 1, mapOf(
                "targetComponents" to mapOf(dcaZone to "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4"))))
            assertEquals(beforeTarget, sync.diagnostics()["phoneComponent"])
            val (zone, component) = UltraThemeCatalog.mapZone(UltraThemeCatalog.MAPS_MEDIA)!!
            runtime.receiveChannel(null, token, sceneCommand(4, 6, mapOf("layoutID" to UltraThemeCatalog.MAPS_MEDIA,
                "activeComponents" to mapOf(zone to component))))
            assertEquals(component, sync.diagnostics()["phoneComponent"])
            runtime.releaseChannels(token)
            assertEquals(null, sync.diagnostics()["phoneComponent"])
        } finally { runtime.close() }
    }

    @Test fun pinUsesCurrentSceneNotInitialDefaultAndCanBeReleased() {
        val runtime = UltraThemeRuntime(mapTheme())
        val token = Any()
        try {
            startScene(runtime, token)
            fun select(seq: Long, id: String) = runtime.receiveChannel(null, token, sceneCommand(seq, 3, mapOf("layoutID" to id)))
            select(2, UltraThemeCatalog.MODULAR)
            runtime.uiSync.pinCurrentLayout(true)
            val retry = select(3, UltraThemeCatalog.MAPS_MEDIA)
            assertEquals(UltraThemeCatalog.MODULAR, sceneRequest(retry.last())["layoutID"])
            assertEquals(UltraThemeCatalog.MODULAR, runtime.scene.layoutId)
            runtime.uiSync.pinCurrentLayout(false)
            assertEquals(1, select(4, UltraThemeCatalog.DIGI_RING).size)
            assertEquals(UltraThemeCatalog.DIGI_RING, runtime.scene.layoutId)
        } finally { runtime.close() }
    }

    @Test
    fun uiSyncPinnedLayoutIgnoresPhoneLayoutChanges() {
        val uiSync = UltraUiSync(lockedLayoutId = "locked-layout")
        uiSync.select(UltraUiSync.Layout("locked-layout", "green", listOf("zone" to "component")))
        uiSync.handle(uiFrame(mapOf("type" to 0L, "ssn" to 1L, "id" to "phone")))
        uiSync.handle(uiFrame(mapOf("type" to 1L, "ssn" to 1L, "psn" to 1L, "version" to 2L)))
        val command = BplistCodec.encode(
            mapOf(
                "type" to 0x03L,
                "data" to mapOf("layoutID" to "other-layout", "paletteID" to "green"),
            ),
        )
        val out = uiSync.handle(
            uiFrame(mapOf("type" to 2L, "ssn" to 1L, "psn" to 2L, "data" to command)),
        )
        val headers = out.map(::uiHeader)
        assertEquals(2, headers.size)
        val relayout = BplistCodec.decode(headers[1]["data"] as ByteArray) as Map<*, *>
        assertEquals(0x05L, (relayout["type"] as Number).toLong())
        assertEquals("locked-layout", (relayout["data"] as Map<*, *>)["layoutID"])
        assertEquals("locked-layout", uiSync.diagnostics()["layout"])
        val repeated = uiSync.handle(uiFrame(mapOf("type" to 2L, "ssn" to 1L, "psn" to 3L, "data" to command)))
        assertEquals(3L, uiHeader(repeated.single())["type"])
    }

    @Test
    fun vehicleStatePrefersHighPriorityLaneForUpdateNotify() {
        val state = UltraVehicleState()
        state.handle(
            vehicleFrame(
                mapOf(
                    "command" to "registerRequest",
                    "transactionID" to 1L,
                    "values" to listOf(UltraVehicleState.SPEED),
                ),
            ),
        )
        val normalSent = ArrayList<ByteArray>()
        val highSent = ArrayList<ByteArray>()
        state.setSender(UltraVehicleState.LANE_NORMAL) { normalSent.add(it); true }
        state.setSender(UltraVehicleState.LANE_HIGH) { highSent.add(it); true }
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 30))
        assertTrue(normalSent.isEmpty())
        assertEquals(1, highSent.size)
        state.onTelemetry(ClusterTelemetrySnapshot(speedKmh = 31))
        assertEquals(2, highSent.size)
    }
}
