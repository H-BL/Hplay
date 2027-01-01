package com.hpplay.airplay

import java.io.Closeable
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayMediaEngineTest {
    @Test
    fun streamConnectionIdUsesUnsignedDecimalForHkdfSalt() {
        assertEquals("18446744073709551615", unsignedPlistDecimal(-1L))
        assertEquals(
            BigInteger("18446744073709551615"),
            unsignedPlistInteger(-1L),
        )
    }

    @Test
    fun screenStreamTeardownReportsInactive() {
        val events = mutableListOf<Pair<Int, Boolean>>()
        val clearedRecovery = mutableListOf<Int>()
        val sink = object : MediaSink {
            override fun onVideoRecoveryHandler(type: Int, requestKeyFrame: (() -> Boolean)?) {
                if (requestKeyFrame == null) clearedRecovery += type
            }
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                events += type to active
            }
        }
        val session = testSession()

        try {
            val engine = CarPlayMediaEngine(sink)
            engine.onTeardown(session, 110)
            engine.onTeardown(session, 100)
        } finally {
            session.close()
        }

        assertEquals(listOf(110 to false), events)
        assertEquals(listOf(110), clearedRecovery)
    }

    @Test
    fun sessionCloseReportsAllScreenStreamsInactive() {
        val events = mutableListOf<Pair<Int, Boolean>>()
        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                events += type to active
            }
        }
        val session = testSession()
        val engine = CarPlayMediaEngine(sink)
        val streamsField = CarPlayMediaEngine::class.java.getDeclaredField("streams").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val streams = streamsField.get(engine) as
            MutableMap<CarPlayMediaEngine.StreamKey, Closeable>
        streams[CarPlayMediaEngine.StreamKey(session, 110)] = Closeable {}
        streams[CarPlayMediaEngine.StreamKey(session, 111)] = Closeable {}
        streams[CarPlayMediaEngine.StreamKey(session, 100)] = Closeable {}

        engine.onSessionClosed(session)
        session.close()

        assertEquals(setOf(110 to false, 111 to false), events.toSet())
        assertTrue(streams.isEmpty())
    }

    @Test
    fun oldSessionTeardownAndCloseCannotStopReplacementScreens() {
        val stopped = mutableListOf<Int>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                if (!active) stopped += type
            }
        })
        val old = testSession()
        val replacement = testSession()
        try {
            for (session in listOf(old, replacement)) {
                session.pairVerify.javaClass.getDeclaredField("sharedSecret").apply {
                    isAccessible = true
                    set(session.pairVerify, ByteArray(32) { it.toByte() })
                }
                for (type in listOf(110, 111)) {
                    checkNotNull(engine.onScreen(session, type, mapOf("streamConnectionID" to type.toLong())))
                }
            }
            stopped.clear()
            engine.onTeardown(old, 110)
            engine.onSessionClosed(old)
            assertTrue(stopped.isEmpty())
            engine.onSessionClosed(replacement)
            assertEquals(listOf(110, 111), stopped.sorted())
        } finally {
            engine.onSessionClosed(old)
            engine.onSessionClosed(replacement)
            old.close()
            replacement.close()
        }
    }

    @Test
    fun delayedUltraCloseKeepsNewUiSyncAndVehicleLanes() {
        val runtime = com.hpplay.ultra.UltraThemeRuntime(AirPlayThemeConfig())
        val old = Any()
        val next = Any()
        val send: (ByteArray) -> Boolean = { true }
        try {
            runtime.bindChannel(old, null, old) { false }
            runtime.bindChannel(next, null, next, send)
            runtime.bindChannel(next, com.hpplay.ultra.UltraVehicleState.LANE_NORMAL, Any(), send)
            runtime.releaseChannels(old)
            assertTrue(runtime.uiSync.sender === send)
            assertEquals(listOf(com.hpplay.ultra.UltraVehicleState.LANE_NORMAL), runtime.vehicleState.diagnostics()["senders"])
            assertTrue(runtime.receiveChannel(null, old, byteArrayOf(1)).isEmpty())
            runtime.releaseChannels(next)
            assertEquals(null, runtime.uiSync.sender)
            assertEquals(emptyList<String>(), runtime.vehicleState.diagnostics()["senders"])
        } finally {
            runtime.close()
        }
    }

    @Test
    fun microphoneFollowsTheInputFlagAndThePhonesListeningPort() {
        val input = mapOf<String, Any?>("input" to true, "audioType" to "default", "dataPort" to 12345)
        assertEquals(12345, requestedMicrophonePort(true, 100, input))
        assertEquals(
            12345,
            requestedMicrophonePort(true, 100, input + ("audioType" to "compatibility")),
        )
        assertEquals(12345, requestedMicrophonePort(true, 100, mapOf("input" to 1, "dataPort" to 12345)))
        // A playback SETUP can carry an input port too; only the input flag makes it a microphone.
        assertEquals(
            null,
            requestedMicrophonePort(true, 100, mapOf("audioType" to "default", "dataPort" to 12345)),
        )
        assertEquals(
            null,
            requestedMicrophonePort(true, 100, mapOf("input" to false, "dataPort" to 12345)),
        )
        assertEquals(null, requestedMicrophonePort(false, 100, input))
        assertEquals(null, requestedMicrophonePort(true, 101, input))
        // Speech-recognition and telephony streams are microphone by definition even if iOS omits
        // the input flag; the port still has to be usable.
        assertEquals(
            12345,
            requestedMicrophonePort(
                true,
                100,
                mapOf("audioType" to "speechrecognition", "dataPort" to 12345),
            ),
        )
        assertEquals(
            12345,
            requestedMicrophonePort(
                true,
                100,
                mapOf("audioType" to "telephony", "dataPort" to 12345),
            ),
        )
        assertEquals(
            null,
            requestedMicrophonePort(true, 100, mapOf("audioType" to "media", "dataPort" to 12345)),
        )
        assertEquals(null, requestedMicrophonePort(true, 100, mapOf("input" to true, "dataPort" to 0)))
        assertEquals(null, requestedMicrophonePort(true, 100, mapOf("input" to true, "dataPort" to 65536)))
        assertEquals(null, requestedMicrophonePort(true, 100, mapOf("input" to true)))
    }

    @Test
    fun plistBooleanAcceptsDecodedAndSyntheticSpellings() {
        assertTrue(mapOf("input" to true).plistBoolean("input"))
        assertTrue(mapOf("input" to 1).plistBoolean("input"))
        assertTrue(mapOf("input" to "true").plistBoolean("input"))
        assertEquals(false, mapOf("input" to false).plistBoolean("input"))
        assertEquals(false, mapOf("input" to 0).plistBoolean("input"))
        assertEquals(false, mapOf<String, Any?>().plistBoolean("input"))
    }

    @Test
    fun opusMicrophoneRateFollowsTheSelectedFormatBit() {
        assertEquals(16_000, AudioStreamCodec.opusCaptureRate(0x10000000L))
        assertEquals(24_000, AudioStreamCodec.opusCaptureRate(0x20000000L))
        assertEquals(48_000, AudioStreamCodec.opusCaptureRate(0x40000000L))
    }

    @Test
    fun microphoneStartsAfterSetupResponseWithoutWaitingForDownlinkAudio() {
        val events = mutableListOf<String>()
        val sink = object : MediaSink {
            override fun onMicrophoneStarted(type: Int, config: MicrophoneConfig) {
                events += "start:$type:${config.audioType}"
            }

            override fun onMicrophoneStopped(type: Int) {
                events += "stop:$type"
            }
        }
        val session = testSession()
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val pendingField = CarPlayMediaEngine::class.java.getDeclaredField("pendingMicrophone").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val pending = pendingField.get(engine) as MutableMap<CarPlayMediaEngine.StreamKey, MicrophoneConfig>
        pending[CarPlayMediaEngine.StreamKey(session, 100)] = MicrophoneConfig(
            audioType = "default",
            sampleRate = 16_000,
            channels = 1,
            payloadType = 100,
            frameMillis = 20,
            host = InetAddress.getLoopbackAddress(),
            port = 12345,
            key = ByteArray(32),
        )

        engine.onSetupResponseSent(session)
        engine.onSetupResponseSent(session)
        assertEquals(listOf("start:100:default"), events)

        engine.onTeardown(session, 100)
        session.close()
        assertEquals(listOf("start:100:default", "stop:100"), events)
    }

    @Test
    fun sessionCloseStopsAnActiveMicrophone() {
        val events = mutableListOf<String>()
        val sink = object : MediaSink {
            override fun onMicrophoneStarted(type: Int, config: MicrophoneConfig) {
                events += "start"
            }

            override fun onMicrophoneStopped(type: Int) {
                events += "stop"
            }
        }
        val session = testSession()
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val pendingField = CarPlayMediaEngine::class.java.getDeclaredField("pendingMicrophone").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val pending = pendingField.get(engine) as MutableMap<CarPlayMediaEngine.StreamKey, MicrophoneConfig>
        pending[CarPlayMediaEngine.StreamKey(session, 100)] = MicrophoneConfig(
            audioType = "default",
            sampleRate = 16_000,
            channels = 1,
            payloadType = 100,
            frameMillis = 20,
            host = InetAddress.getLoopbackAddress(),
            port = 12345,
            key = ByteArray(32),
        )

        engine.onSetupResponseSent(session)
        engine.onSessionClosed(session)
        session.close()

        assertEquals(listOf("start", "stop"), events)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun inputSetupStartsTheMicrophoneImmediatelyAndStillAnswersWithPorts() {
        val events = mutableListOf<String>()
        val sink = object : MediaSink {
            override fun onMicrophoneStarted(type: Int, config: MicrophoneConfig) {
                events += "start:$type:${config.audioType}:${config.port}:${config.codec}"
            }

            override fun onMicrophoneStopped(type: Int) {
                events += "stop:$type"
            }
        }
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = Socket().apply { connect(server.localSocketAddress) }
        val accepted = server.accept()
        val session = testSession(client).apply {
            // Pair-verify normally provides the data-stream secret; the microphone key derives from it.
            val sharedField = pairVerify.javaClass.getDeclaredField("sharedSecret").apply {
                isAccessible = true
            }
            sharedField.set(pairVerify, ByteArray(32) { it.toByte() })
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        try {
            val reply = engine.onAudio(
                session,
                100,
                mapOf(
                    "input" to true,
                    "audioType" to "default",
                    "audioFormat" to 0x10L,
                    "dataPort" to 12345,
                    "streamConnectionID" to 7L,
                    "framesPerPacket" to 320,
                ),
            )

            // The uplink starts at SETUP, not after a session-level SETUP response.
            assertEquals(listOf("start:100:default:12345:LPCM"), events)
            // The reply still carries our listening ports; the iPhone tears the recording down in
            // milliseconds without them (regression seen against build 1.9.19).
            assertEquals(
                setOf("type", "dataPort", "controlPort", "streamConnectionID"),
                reply?.keys,
            )
            assertEquals(100, reply?.get("type"))
            assertTrue((reply?.get("dataPort") as? Int ?: 0) in 1..65535)
            assertTrue((reply?.get("controlPort") as? Int ?: 0) in 1..65535)

            engine.onTeardown(session, 100)
            assertEquals(listOf("start:100:default:12345:LPCM", "stop:100"), events)
        } finally {
            session.close()
            accepted.close()
            server.close()
        }
    }


    @Test fun ordinaryMainRequiresIndependentFullClusterGeometryAndDecode() {
        val s = testSession(cluster = AirPlayDisplayConfig(1920, 720))
        try {
            val size = AirPlayWindowSize(1920, 720)
            assertEquals(false, s.fullClusterOutput(size))
            s.clusterViewArea = ScreenViewArea(size, 0, 0, AirPlayWindowSize(1280, 480))
            assertEquals(false, s.fullClusterOutput(size))
            s.clusterViewArea = ScreenViewArea(size, 0, 0, size)
            assertEquals(false, s.fullClusterOutput(null))
            assertEquals(false, s.fullClusterOutput(AirPlayWindowSize(1920, 1080)))
            assertEquals(true, s.fullClusterOutput(size))
            assertEquals(false, s.ultraFeaturesReady)
            s.recordScreenInput(110)
            assertTrue(s.inputDiagnostics().contains("clusterInputAgeMs=null"))
            s.recordScreenInput(111)
            assertEquals(false, s.inputDiagnostics().contains("=null"))
        } finally { s.close() }
    }

    private fun testSession(socket: Socket = Socket(), cluster: AirPlayDisplayConfig? = null): AirPlaySession = AirPlaySession(
        socket = socket,
        config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01",
            sourceVersion = "1.0",
            main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            cluster = cluster,
        ),
        identity = AirPlayIdentity.generate(),
        pairings = PairingStore(),
        mfi = null,
        listener = object : AirPlaySessionListener {},
        media = object : AirPlayMediaHandler {},
    )
}
