package com.hpplay.cluster

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WulingHubDcaStreamTest {
    private fun state(tick: Long, speed: Int) = """{"uptimeMs":$tick,"speedKmh":$speed,"gear":"D"}"""

    @Test fun streamWinsThenHttpTakesOverWithoutRevivingStaleValues() {
        var now = 0L
        var requests = 0
        var body = state(102, 46)
        val hub = WulingHubClusterTelemetrySource(preferStream = true, nowMs = { now },
            fetch = { _, _ -> requests++; body })
        hub.acceptStreamState(JSONObject(state(101, 42)))
        assertEquals(42, hub.read().speedKmh)
        now += 700L
        hub.acceptStreamState(JSONObject(state(100, 37)))
        assertEquals(42, hub.read().speedKmh)
        assertEquals(0, requests)
        now += 500L
        assertEquals(46, hub.read().speedKmh)
        assertEquals(1, requests)
        now += 1900L
        assertNull(hub.read().speedKmh)
        hub.acceptStreamState(JSONObject(state(102, 46)))
        assertNull(hub.read().speedKmh)
        hub.acceptStreamState(JSONObject(state(103, 50)))
        assertEquals(50, hub.read().speedKmh)
        now += 2000L
        body = state(2, 0)
        assertNull(hub.read().speedKmh)
        hub.acceptStreamState(JSONObject(state(3, 0)))
        assertEquals(0, hub.read().speedKmh)
    }

    @Test fun explicitHubInvalidationWinsOverCachedGearAndDoesNotReviveAnOldTick() {
        var now = 1_000L
        var body = state(100, 65)
        val hub = WulingHubClusterTelemetrySource(preferStream = true, nowMs = { now }, fetch = { _, _ -> body })
        hub.acceptStreamState(JSONObject(body).put("vehicleFresh", true))
        assertEquals(65, hub.read().speedKmh)
        hub.acceptStreamState(JSONObject("""{"vehicleFresh":false,"gear":"P","speedKmh":0}"""))
        assertNull(hub.read().gear)
        hub.acceptStreamState(JSONObject(state(101, 67)).put("vehicleFresh", true))
        assertEquals(67, hub.read().speedKmh)
        now += 1200
        body = JSONObject(state(102, 0)).put("vehicleFresh", false).toString()
        assertNull(hub.read().speedKmh)
        hub.acceptStreamState(JSONObject(state(103, 70))) // 旧版基座没有该字段
        assertEquals(70, hub.read().speedKmh)
    }

    @Test fun acceptsInstrumentUptimeWrapAndDoesNotBlockStreamOnLateHttp() {
        val hub = WulingHubClusterTelemetrySource(preferStream = true, fetch = { _, _ -> error("unexpected GET") })
        hub.acceptStreamState(JSONObject(state(0xfffffff0L, 65)))
        hub.acceptStreamState(JSONObject(state(11, 67)))
        assertEquals(67, hub.read().speedKmh)
        lateinit var late: WulingHubClusterTelemetrySource
        late = WulingHubClusterTelemetrySource(preferStream = true, fetch = { _, _ ->
            late.acceptStreamState(JSONObject(state(999, 17)))
            state(998, 20)
        })
        assertEquals(17, late.read().speedKmh)
    }

    @Test fun lateInvalidHttpReplyCannotClearFreshStreamState() {
        lateinit var hub: WulingHubClusterTelemetrySource
        hub = WulingHubClusterTelemetrySource(preferStream = true, fetch = { _, _ ->
            hub.acceptStreamState(JSONObject(state(500, 55)))
            """{"vehicleFresh":false}"""
        })
        assertEquals(55, hub.read().speedKmh)
    }

    @Test fun loopbackFramesRouteOnlyGenuineHubPageKeysAndVehicleSnapshots() {
        val turns = LinkedBlockingQueue<Int>()
        val hub = WulingHubClusterTelemetrySource(preferStream = true, fetch = { _, _ -> null })
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            WulingHubPageKeyClient(port = server.localPort, onVehicleState = hub::acceptStreamState) { _, _, direction ->
                turns.offer(direction)
            }.use { client ->
                client.start()
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val lines = socket.getInputStream().bufferedReader()
                    assertEquals("GET /telemetry HTTP/1.1", lines.readLine())
                    while (!lines.readLine().isNullOrEmpty()) Unit
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray())
                    fun emit(text: String, opcode: Int = 0x81) {
                        val data = text.toByteArray()
                        require(data.size < 126)
                        out.write(byteArrayOf(opcode.toByte(), data.size.toByte()) + data)
                    }
                    emit("""{"type":"vehicle_state","data":""", 0x01)
                    emit("ping", 0x89)
                    emit(state(123, 33) + "}", 0x80)
                    emit("""{"type":"vehicle_state","message":"page_key","prevPage":0,"newPage":1,"direction":1}""")
                    emit("""{"type":"page_key","prevPage":0,"newPage":1,"direction":0}""")
                    emit("""{"type":"page_key","prevPage":1,"newPage":1,"direction":-1}""")
                    emit("""{"type":"page_key","prevPage":5,"newPage":0,"direction":1}""")
                    emit("""{"type":"page_key","prevPage":0,"newPage":5,"direction":-1}""")
                    out.flush()
                    assertEquals(1, turns.poll(3, TimeUnit.SECONDS))
                    assertEquals(-1, turns.poll(3, TimeUnit.SECONDS))
                    assertNull(turns.poll(100, TimeUnit.MILLISECONDS))
                    assertEquals(33, hub.read().speedKmh)
                }
            }
        }
    }
}
