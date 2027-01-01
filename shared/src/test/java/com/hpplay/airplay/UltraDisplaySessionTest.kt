package com.hpplay.airplay

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地 RTSP 对端只验证控制面：能力查询、SETUP 应答和视频路由，不模拟手机绘制。 */
class UltraDisplaySessionTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val config = AirPlayConfig(
        "test", "02:00:00:00:00:02", "02:00:00:00:00:01", "950.7.1",
        main = AirPlayDisplayConfig(1920, 1080), cluster = AirPlayDisplayConfig(1920, 720),
        theme = AirPlayThemeConfig(mainDisplayUuid = AirPlayInfoPlist.MAIN_UUID), requestOrdinaryMain = true,
    )

    private fun Socket.request(line: String, values: Map<String, Any?>): Map<*, *> {
        val body = BplistCodec.encode(values)
        val header = "$line RTSP/1.0\r\nCSeq: 1\r\nContent-Length: ${body.size}\r\n\r\n"
        getOutputStream().write(header.toByteArray(Charsets.US_ASCII) + body)
        val buffer = ByteArray(8192)
        var size = 0
        while (size < buffer.size) {
            val read = getInputStream().read(buffer, size, buffer.size - size)
            check(read > 0)
            size += read
            val response = RtspMessage.parseMessages(buffer.copyOf(size)).messages.singleOrNull() ?: continue
            assertEquals("200", response.path)
            if (response.body.isEmpty()) return emptyMap<String, Any?>()
            return BplistCodec.decode(response.body) as Map<*, *>
        }
        error("未收到完整响应")
    }

    @Test fun actualSessionNegotiatesOnlyPairedDisplaysAndBindsTheAdvertisedVideoUuids() {
        for (paired in listOf(true, false)) {
            ServerSocket(0, 1, loopback).use { server ->
                Socket(loopback, server.localPort).use { phone ->
                    phone.soTimeout = 3000
                    val media = object : AirPlayMediaHandler {
                        override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>) = 10000 + type
                        override fun vehicleStateInfo() = mapOf("protocolVersion" to "1.0")
                    }
                    AirPlaySession(server.accept(), config, AirPlayIdentity.generate(), PairingStore(), null,
                        object : AirPlaySessionListener {}, media).use { session ->
                        session.start()
                        val before = phone.request("GET /info", emptyMap())
                        assertEquals(2, (before["displayPanels"] as List<*>).size)
                        val offered = listOf("altScreen", "uiSync", "vehicleStateProtocol", "viewAreas") +
                            if (paired) listOf("uiContext") else emptyList()
                        val setup = phone.request("SETUP /", mapOf("features" to offered))
                        val enabled = setup["enabledFeatures"] as List<*>
                        for (feature in listOf("altScreen", "uiContext", "uiSync")) assertEquals(paired, feature in enabled)
                        assertEquals(paired, session.ultraFeaturesReady)
                        val info = phone.request("GET /info", mapOf("altScreenURLs" to listOf("maps:/car/instrumentcluster")))
                        assertEquals(paired, info.containsKey("displayPanels"))
                        assertEquals(paired, info.containsKey("uiContextNowOnDisplayURLs"))
                        assertFalse("altScreenURLs" in info)
                        val streams = listOf(
                            mapOf("type" to 110, "uuid" to AirPlayInfoPlist.MAIN_UUID),
                            mapOf("type" to 111, "uuid" to AirPlayInfoPlist.ALT_UUID),
                            mapOf("type" to 111, "uuid" to AirPlayInfoPlist.MAIN_UUID),
                        )
                        val accepted = phone.request("SETUP /", mapOf("streams" to streams))["streams"] as List<*>
                        assertEquals(if (paired) listOf(110L, 111L) else listOf(110L), accepted.map { (it as Map<*, *>)["type"] })
                    }
                }
            }
        }
    }

    @Test fun commandWithQueryIsDispatchedRatherThanJustAcknowledged() {
        val commands = LinkedBlockingQueue<String>()
        val listener = object : AirPlaySessionListener {
            override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
                commands.add(type)
            }
        }
        ServerSocket(0, 1, loopback).use { server ->
            Socket(loopback, server.localPort).use { phone ->
                phone.soTimeout = 3000
                AirPlaySession(server.accept(), config, AirPlayIdentity.generate(), PairingStore(), null,
                    listener, object : AirPlayMediaHandler {}).use { session ->
                    session.start()
                    phone.request("SETUP /", mapOf("features" to listOf("uiContext", "altScreen", "uiSync")))
                    val suggestion = mapOf("type" to "suggestUI", "params" to mapOf("urls" to listOf("carplay:/home")))
                    phone.request("POST /command?screen=110", suggestion)
                    assertEquals("suggestUI", commands.poll())
                    phone.request("GET /command", suggestion)
                    phone.request("POST /noop?next=/command", suggestion)
                    assertTrue(commands.isEmpty())

                    val event = RtspMessage.Request("POST", "/command?screen=110", "RTSP/1.0",
                        mapOf("cseq" to "82"), BplistCodec.encode(mapOf("type" to "changeUIContext",
                            "params" to mapOf("uuid" to AirPlayInfoPlist.MAIN_UUID, "url" to "carplay:/home"))))
                    val responses = mutableListOf<String>()
                    session.handleEventRequest(event) { wire ->
                        assertEquals("changeUIContext", commands.poll())
                        val ack = RtspMessage.parseMessages(wire).messages.single()
                        assertEquals("200", ack.path)
                        responses.add(ack.headers.getValue("cseq"))
                    }
                    assertEquals(listOf("82"), responses)
                    session.handleEventRequest(event.copy(path = "/feedback")) { }
                    assertTrue(commands.isEmpty())
                }
            }
        }
    }

    @Test fun compatibleRecordCanRepeatButTheNextConnectionUsesTheOriginalFullWindow() {
        val budget = UltraMainRetry.Budget()
        val retry = budget.claim("paired", AirPlayDisplayConfig(1920, 720), "blank", 10L)!!
        val normal = config.copy(ultraRetry = retry, wirelessAudio = true)
        val records = LinkedBlockingQueue<Boolean>()
        val listener = object : AirPlaySessionListener {
            override fun onSessionActive(session: AirPlaySession) {
                records.add(session.ordinaryMain)
            }
        }
        fun connect(offer: AirPlayConfig, expectedHeight: Long, vararg expectedRecords: Boolean) {
            ServerSocket(0, 1, loopback).use { server ->
                Socket(loopback, server.localPort).use { phone ->
                    phone.soTimeout = 3000
                    AirPlaySession(server.accept(), offer, AirPlayIdentity.generate(), PairingStore(), null,
                        listener, object : AirPlayMediaHandler {}).use { session ->
                        session.start()
                        val displays = phone.request("GET /info", emptyMap())["displays"] as List<*>
                        assertEquals(listOf(expectedHeight, 720L), displays.map { (it as Map<*, *>)["heightPixels"] })
                        for (expected in expectedRecords) {
                            phone.request("RECORD /", emptyMap())
                            assertEquals(expected, records.poll(1, TimeUnit.SECONDS))
                        }
                    }
                }
            }
        }
        val signed = retry.select(normal, "paired", 12L)
        assertTrue(signed.wirelessAudio)
        assertEquals("Center_Display", signed.theme?.mainDisplayUuid)
        connect(signed, 720, false, false)
        assertTrue(normal === retry.select(normal, "paired", 15L))
        connect(normal, 1080, true)
        assertNull(budget.claim("paired", signed.main, "blank", 30_000_000_010L))
        val next = budget.claim("paired", signed.main, "blank", 61_000_000_010L)!!
        assertTrue(normal === next.select(normal, "different", 62_000_000_010L))
        assertTrue(normal === next.select(normal, "paired", 63_000_000_010L))
        assertNull(budget.claim(null, signed.main, "blank"))
        val expired = UltraMainRetry.Budget().claim("paired", signed.main, "blank", 0L)!!
        assertTrue(normal === expired.select(normal, "paired", 60_000_000_000L))
        val unverified = UltraMainRetry.Budget().claim("paired", signed.main, "blank")!!
        connect(config.copy(ultraRetry = unverified), 1080, true)
    }

    @Test fun replacingTheSocketDoesNotLetAnOldReaderDisconnectTheNewPeer() {
        val events = LinkedBlockingQueue<Boolean>()
        UltraDuplexTunnel(ByteArray(32), ByteArray(32), loopback, onMessage = {},
            onConnectionChanged = { events.add(it) }).use { tunnel ->
            val port = tunnel.listen()
            Socket(loopback, port).use {
                assertEquals(true, events.poll(3, TimeUnit.SECONDS))
                Socket(loopback, port).use {
                    assertEquals(false, events.poll(3, TimeUnit.SECONDS))
                    assertEquals(true, events.poll(3, TimeUnit.SECONDS))
                    assertNull(events.poll(100, TimeUnit.MILLISECONDS))
                }
                assertEquals(false, events.poll(3, TimeUnit.SECONDS))
            }
        }
        assertTrue(events.isEmpty())
    }
}
