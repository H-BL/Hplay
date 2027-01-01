package com.hpplay.airplay

import android.util.Log
import com.hpplay.transport.BlockingDuplexByteStream
import com.hpplay.ultra.UltraThemeRuntime
import com.hpplay.ultra.UltraUiSync
import com.hpplay.ultra.UltraVehicleState
import java.io.Closeable
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Rendering seam for the decrypted CarPlay media streams. */
interface MediaSink {
    fun onVideoCodec(type: Int, codec: VideoCodec) {}
    fun onVideoRecoveryHandler(type: Int, requestKeyFrame: (() -> Boolean)?) {}
    fun onVideoConfig(type: Int, codecData: ByteArray) {}
    fun onVideoFrame(type: Int, naluBytes: ByteArray) {}
    /** Only a sink that rendered this exact picture may acknowledge its sender time. */
    fun onVideoFrame(type: Int, naluBytes: ByteArray, senderPtsUs: Long, onRendered: (Long) -> Unit) =
        onVideoFrame(type, naluBytes)
    fun onScreenStreamActive(type: Int, active: Boolean) {}
    fun onAudioStarted(type: Int, format: AudioFormat, firstSample: Int) {}
    fun onAudioRtp(type: Int, format: AudioFormat, rtp: ByteArray, sample: Int) {}
    fun onAudioStopped(type: Int) {}
    fun onMicrophoneStarted(type: Int, config: MicrophoneConfig) {}
    fun onMicrophoneStopped(type: Int) {}
    fun onIapMessage(bytes: ByteArray) {}
}

/**
 * Concrete [AirPlayMediaHandler] that binds the screen, audio and iAP2 DataStream ports,
 * decrypts their payloads, and hands decoded media to a [MediaSink]. Main audio streams can
 * additionally return microphone audio when the phone supplies an input port.
 */
class CarPlayMediaEngine(
    private val sink: MediaSink,
    private val microphoneEnabled: Boolean = false,
    private val audioCaptureDirectory: File? = null,
    /** CarPlay Ultra theme protocol runtime (uiSync + vehicleStateProtocol); null disables it. */
    private val ultra: UltraThemeRuntime? = null,
) : AirPlayMediaHandler {
    internal data class StreamKey(
        val session: AirPlaySession,
        val type: Int,
    )

    private data class AudioMeta(
        val type: Int,
        val format: AudioFormat,
        val connectionId: Any?,
        val playoutLatencyMs: Int,
        @Volatile var firstSample: Int? = null,
        @Volatile var originNs: Long? = null,
    )

    private data class PendingIapTunnel(
        val bridge: AirPlayIapTunnelStream,
        val handler: (BlockingDuplexByteStream) -> Boolean,
    )

    private val streams = ConcurrentHashMap<StreamKey, Closeable>()
    // MediaSink keys decoders by type, not by session. Serialize ownership changes only;
    // never hold this lock while feeding either decoder or closing a socket.
    private val screenLock = Any()
    private val screenOwners = ConcurrentHashMap<Int, Closeable>()

    private fun releaseScreen(key: StreamKey, expected: Closeable? = null): Closeable? = synchronized(screenLock) {
        val current = streams[key]
        if (expected != null && (current !== expected || screenOwners[key.type] !== expected)) {
            return@synchronized null
        }
        val removed = streams.remove(key)
        val owner = screenOwners[key.type]
        if (owner == null || owner === removed) {
            screenOwners.remove(key.type)
            sink.onVideoRecoveryHandler(key.type, null)
            sink.onScreenStreamActive(key.type, false)
        }
        removed
    }
    private val audioMeta = ConcurrentHashMap<Int, AudioMeta>()
    private val pendingMicrophone = ConcurrentHashMap<StreamKey, MicrophoneConfig>()
    private val startedMicrophone = ConcurrentHashMap.newKeySet<StreamKey>()
    private val audioCaptures = ConcurrentHashMap<Int, AudioPacketCapture>()
    private val pendingIapTunnels = ConcurrentHashMap<AirPlaySession, PendingIapTunnel>()
    @Volatile private var iapTunnelHandler: ((BlockingDuplexByteStream) -> Boolean)? = null
    private val videoSettingsChannels = ConcurrentHashMap<AirPlaySession, VideoSettingsChannel>()
    private val ultraTunnels = HashMap<AirPlaySession, MutableList<UltraDuplexTunnel>>()
    // DataStream streamIDs: iAP tunnel uses 1, video settings 2, video remote control 3..;
    // the Ultra theme channels start high so they cannot collide with those.
    private val nextUltraStreamId = AtomicLong(100L)
    @Volatile private var nextRemoteControlStreamId = FIRST_REMOTE_CONTROL_STREAM_ID

    override fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {
        iapTunnelHandler = handler
    }

    override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
        val key = outputKey(session, stream) ?: return null
        val streamKey = StreamKey(session, type)
        Log.i(TAG, "airplay screen key connectionID=${unsignedPlistDecimal(stream["streamConnectionID"])}")
        val screen = ScreenStream(key)
        fun ownsScreen() = screenOwners[type] === screen
        // Bind acknowledgements to this screen, not a mutable listener shared by all type-111 streams.
        val onClusterRendered: (Long) -> Unit = { senderPtsUs ->
            if (senderPtsUs > 0L && !session.isClosed && session.ultraThemeDriven && ownsScreen()) {
                ultra?.onClusterVideoFrame(session, senderPtsUs)
            }
        }
        var clusterShowUiSent = false
        var clusterShowUiAttempts = 0
        val port = screen.listen(
            object : ScreenStream.Listener {
                override fun onViewArea(area: ScreenViewArea?) {
                    if (!ownsScreen()) return
                    if (type == STREAM_TYPE_MAIN_SCREEN) session.mainViewArea = area
                    if (type == STREAM_TYPE_ALT_SCREEN) session.clusterViewArea = area
                    session.logDebug("screen geometry type=$type ${area ?: "viewArea=unknown"}")
                }
                override fun onCodec(codec: VideoCodec) {
                    if (ownsScreen()) sink.onVideoCodec(type, codec)
                }
                override fun onConfig(codecData: ByteArray) {
                    if (ownsScreen()) sink.onVideoConfig(type, codecData)
                }
                override fun onFrame(naluBytes: ByteArray, senderPtsUs: Long) {
                    if (!ownsScreen()) return
                    if (session.ordinaryMain) session.recordScreenInput(type)
                    // Never publish a blank/legacy 111 in place of an explicitly requested Ultra
                    // cluster. Leave the factory cluster alone until SETUP negotiated uiSync.
                    if (type == STREAM_TYPE_ALT_SCREEN && session.ultraRequested && !session.ultraThemeDriven) return
                    if (type == STREAM_TYPE_ALT_SCREEN && ultra != null && session.ultraThemeDriven && senderPtsUs > 0L) {
                        sink.onVideoFrame(type, naluBytes, senderPtsUs, onClusterRendered)
                    } else {
                        sink.onVideoFrame(type, naluBytes)
                    }
                    // Legacy alt-screen fallback: the 111 stream alone is a blank canvas, so the
                    // head unit picks the cluster scene with showUI {uuid, url} once frames flow.
                    // With the native Ultra theme the iPhone drives the cluster itself (uiSync),
                    // so showUI must not switch it back to a map scene.
                    if (type == STREAM_TYPE_ALT_SCREEN && !session.ultraRequested && !session.ultraThemeDriven &&
                        !clusterShowUiSent && clusterShowUiAttempts < 300
                    ) {
                        clusterShowUiAttempts++
                        if (session.sendCommand(clusterShowUiCommand(session.clusterDisplayUuid))) {
                            clusterShowUiSent = true
                            Log.i(TAG, "airplay cluster showUI sent uuid=${session.clusterDisplayUuid}")
                        }
                    }
                }
                override fun onClosed(cause: Throwable?) {
                    Log.w(
                        TAG,
                        "screen stream ended type=$type reason=${cause?.message ?: "peer EOF"}",
                    )
                    if (releaseScreen(streamKey, screen) != null) session.close()
                }
            },
        )
        val previous = synchronized(screenLock) {
            if (session.isClosed) {
                screen.close()
                return null
            }
            val old = screenOwners.put(type, screen)
            streams[streamKey] = screen
            if (old != null) sink.onScreenStreamActive(type, false)
            if (session.ordinaryMain) session.recordScreenInput(type, 0L)
            if (type == STREAM_TYPE_ALT_SCREEN) session.clusterViewArea = null
            if (type == STREAM_TYPE_MAIN_SCREEN) {
                session.mainViewArea = null
                // Only the main decoder can use the no-UUID keyframe command.
                sink.onVideoRecoveryHandler(type) { session.sendCommand(mainScreenKeyFrameCommand()) }
            }
            sink.onScreenStreamActive(type, true)
            old
        }
        previous?.close()
        return port
    }

    override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
        val streamKey = StreamKey(session, type)
        streams.remove(streamKey)?.close()
        audioMeta.remove(type)
        audioCaptures.remove(type)?.close()
        stopMicrophone(streamKey)
        sink.onAudioStopped(type)

        val key = outputKey(session, stream) ?: return null
        val audioType = stream["audioType"]?.toString()?.lowercase() ?: "default"
        val format = AudioStreamCodec.fromFormatBits(
            (stream["audioFormat"] as? Number)?.toLong() ?: 0L,
            type,
            audioType,
        )
        Log.i(
            TAG,
            "airplay audio format type=$type audioType=$audioType codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " +
                "micPort=${(stream["dataPort"] as? Number)?.toInt() ?: 0}",
        )

        // A stream with input=true is the iPhone asking for the head unit's microphone. It still
        // has to be answered like any other audio SETUP: the phone expects our dataPort/controlPort
        // in the reply and tears the stream down within tens of milliseconds without them (field
        // log: 15-40 ms teardown when the reply only carried type+streamConnectionID, versus the
        // 4-6 s of a real hold-to-talk before). What the phone never sends is a follow-up SETUP, so
        // the uplink has to start right here instead of in onSetupResponseSent.
        val microphone = microphoneConfig(session, type, stream, format)
        if (microphone != null) {
            val detail = "Audio: microphone start type=$type audioType=$audioType " +
                "codec=${format.codec} rate=${microphone.sampleRate} " +
                "frameMs=${microphone.frameMillis} targetPort=${microphone.port}"
            Log.i(TAG, "airplay microphone setup $detail")
            // Also into the session log: the server-uploaded log only carries these messages, and
            // without them a failed recording is indistinguishable from one that never started.
            session.logDebug(detail)
            pendingMicrophone[streamKey] = microphone
            if (startedMicrophone.add(streamKey)) sink.onMicrophoneStarted(type, microphone)
        } else if (stream.plistBoolean("input")) {
            Log.w(TAG, "airplay microphone setup type=$type without uplink (no port/key/format)")
            session.logDebug("Audio: microphone unavailable type=$type audioType=$audioType (no port/key/format)")
        }

        val connectionId = stream["streamConnectionID"]
        val latencyMs = (stream["audioLatencyMs"] as? Number)?.toInt() ?: 0
        val meta = AudioMeta(type, format, connectionId, latencyMs)

        val capture = audioCaptureDirectory?.let { AudioPacketCapture(it, type) }
        if (capture != null) audioCaptures[type] = capture
        val audio = AudioStream(key, type)
        val (dataPort, controlPort) = audio.listen(
            object : AudioStream.Listener {
                override fun onStarted(firstSample: Int) {
                    meta.firstSample = firstSample
                    meta.originNs = System.nanoTime()
                    sink.onAudioStarted(type, format, firstSample)
                }

                override fun onRtp(rtp: ByteArray, sample: Int) =
                    sink.onAudioRtp(type, format, rtp, sample)

                override fun onPacket(
                    wire: ByteArray,
                    rtp: ByteArray?,
                    sample: Int?,
                    error: Throwable?,
                ) {
                    capture?.record(wire, rtp, sample, error)
                }
            },
        )
        streams[streamKey] = audio
        audioMeta[type] = meta
        return linkedMapOf(
            "type" to type,
            "dataPort" to dataPort,
            "controlPort" to controlPort,
            "streamConnectionID" to unsignedPlistInteger(connectionId ?: 0L),
        )
    }

    override fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? {
        val uuid = (stream["clientTypeUUID"] as? String)?.uppercase() ?: return null
        if (session.videoInCar) videoDataStream(session, uuid, stream)?.let { return it }
        if (ultra != null && uuid == UltraUiSync.DATASTREAM_UUID && session.themeUiSyncOn) {
            return openUltraTunnel(session, stream, uiSync = true)
        }
        if (ultra != null &&
            (uuid == UltraVehicleState.DATASTREAM_UUID || uuid == UltraVehicleState.HIGH_PRIORITY_DATASTREAM_UUID) &&
            session.themeVehicleStateOn
        ) {
            val lane = if (uuid == UltraVehicleState.HIGH_PRIORITY_DATASTREAM_UUID) {
                UltraVehicleState.LANE_HIGH
            } else {
                UltraVehicleState.LANE_NORMAL
            }
            return openUltraTunnel(session, stream, uiSync = false, lane = lane)
        }
        if (uuid != IAP_DATASTREAM_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        session.logDebug(
            "AirPlay iAP SETUP uuid=$uuid seed=$seed " +
                "streamConnectionID=${unsignedPlistDecimal(stream["streamConnectionID"]) ?: "none"}",
        )
        val key = AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
            DATASTREAM_OUTPUT_KEY.toByteArray(Charsets.US_ASCII),
            32,
        )
        val tunnel = IapTunnel(
            readKey = key,
            bindAddress = if (session.isWireless) {
                InetAddress.getByName("::")
            } else {
                session.localAddress
                    ?: when (session.remoteAddress) {
                        is Inet6Address -> InetAddress.getByName("::")
                        is Inet4Address -> InetAddress.getByName("0.0.0.0")
                        else -> InetAddress.getByName("0.0.0.0")
                    }
            },
        )
        val bridge = AirPlayIapTunnelStream(session, tunnel)
        val handler = iapTunnelHandler
        val port = try {
            if (handler != null) {
                val boundPort = bridge.listen()
                session.logDebug(
                    "AirPlay iAP tunnel listening address=" +
                        "${if (session.isWireless) "::" else session.localAddress?.hostAddress ?: "wildcard"} " +
                        "port=$boundPort",
                )
                replacePendingIapTunnel(session, PendingIapTunnel(bridge, handler))
                boundPort
            } else {
                tunnel.listen(
                    object : IapTunnel.Listener {
                        override fun onIap(bytes: ByteArray) = sink.onIapMessage(bytes)

                        override fun onClosed(cause: Throwable?) {
                            Log.w(
                                TAG,
                                "iAP tunnel ended reason=${cause?.message ?: "peer EOF"}",
                            )
                            session.close()
                        }
                    },
                )
            }
        } catch (error: Throwable) {
            bridge.close()
            throw error
        }
        streams[StreamKey(session, STREAM_TYPE_DATA)] = if (handler != null) bridge else tunnel
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to 1L, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    /**
     * Video in car: the settings channel gets its own encrypted socket; the remote control sessions that
     * carry playback have none (controlType 1), their messages arrive as commands with X-Apple-StreamID.
     */
    private fun videoDataStream(session: AirPlaySession, uuid: String, stream: Map<String, Any?>): Map<String, Any?>? {
        if (uuid in VideoInCar.REMOTE_CONTROL_UUIDS && (stream["controlType"] as? Number)?.toInt() == 1) {
            val streamId = nextRemoteControlStreamId++
            session.logTrace("video remote-control stream accepted uuid=$uuid streamID=$streamId")
            return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to streamId)
        }
        if (uuid != VideoInCar.SETTINGS_CHANNEL_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        fun key(label: String) = AirPlayCrypto.hkdfSha512(
            shared, "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII), label.toByteArray(Charsets.US_ASCII), 32,
        )
        val channel = VideoSettingsChannel(key(DATASTREAM_OUTPUT_KEY), key(DATASTREAM_INPUT_KEY)) { session.logDebug(it) }
        val port = channel.listen(session.localAddress ?: InetAddress.getByName("::"))
        videoSettingsChannels.put(session, channel)?.close()
        session.logTrace("video settings stream listening port=$port")
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to VIDEO_SETTINGS_STREAM_ID, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    /** CarPlay Ultra theme DataStream: encrypted full-duplex tunnel for uiSync / vehicle state. */
    private fun openUltraTunnel(
        session: AirPlaySession,
        stream: Map<String, Any?>,
        uiSync: Boolean,
        lane: String = UltraVehicleState.LANE_NORMAL,
    ): Map<String, Any?>? {
        val runtime = ultra ?: return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"])
            ?: unsignedPlistDecimal(stream["streamConnectionID"])
            ?: return null
        fun key(label: String) = AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
            label.toByteArray(Charsets.US_ASCII),
            32,
        )
        val bind = if (session.isWireless) {
            InetAddress.getByName("::")
        } else {
            session.localAddress ?: when (session.remoteAddress) {
                is Inet6Address -> InetAddress.getByName("::")
                is Inet4Address -> InetAddress.getByName("0.0.0.0")
                else -> InetAddress.getByName("0.0.0.0")
            }
        }
        val channel = if (uiSync) null else lane
        lateinit var tunnel: UltraDuplexTunnel
        tunnel = UltraDuplexTunnel(
            readKey = key(DATASTREAM_OUTPUT_KEY),
            writeKey = key(DATASTREAM_INPUT_KEY),
            bindAddress = bind,
            onMessage = { message ->
                for (answer in runtime.receiveChannel(channel, tunnel, message)) tunnel.send(answer)
            },
            onConnectionChanged = { connected ->
                runtime.channelConnection(channel, tunnel, if (connected) tunnel::send else null)
            },
            log = { message -> session.logDebug(message) },
        )
        val port = tunnel.listen()
        synchronized(ultraTunnels) {
            if (session.isClosed) {
                tunnel.close()
                return null
            }
            ultraTunnels.getOrPut(session) { arrayListOf() }.add(tunnel)
            runtime.bindChannel(session, channel, tunnel) { message -> tunnel.send(message) }
        }
        val streamId = nextUltraStreamId.getAndIncrement()
        session.logDebug(
            "airplay ultra ${if (uiSync) "uiSync" else "vehicleState($lane)"} stream listening " +
                "port=$port streamID=$streamId",
        )
        return linkedMapOf<String, Any?>(
            "type" to STREAM_TYPE_DATA,
            "streamID" to streamId,
            "dataPort" to port,
        ).apply {
            stream["streamConnectionID"]?.let { connectionId ->
                this["streamConnectionID"] = unsignedPlistInteger(connectionId)
            }
        }
    }

    override fun vehicleStateInfo(): Map<String, Any?>? = ultra?.vehicleStateInfo()

    override fun onNowPlaying(session: AirPlaySession, state: com.hpplay.iap2.message.Iap2NowPlayingState?, artwork: ByteArray?) {
        ultra?.onNowPlaying(session, state, artwork)
    }

    override fun onSetupResponseSent(session: AirPlaySession) {
        pendingMicrophone.forEach { (key, config) ->
            if (key.session === session && startedMicrophone.add(key)) {
                sink.onMicrophoneStarted(key.type, config)
            }
        }
        val pending = pendingIapTunnels.remove(session) ?: return
        val attached = try {
            pending.handler(pending.bridge)
        } catch (error: Throwable) {
            Log.w(TAG, "iAP tunnel relay attachment failed", error)
            false
        }
        if (!attached) {
            Log.w(TAG, "iAP tunnel relay attachment was rejected after SETUP")
            pending.bridge.close()
            session.close()
        }
    }

    override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
        ultra?.onFeedback(session)
        val active = audioMeta.values.toList()
        if (active.isEmpty()) return null
        val streams = active.map { meta ->
            val entry = linkedMapOf<String, Any?>(
                "type" to meta.type,
                "sampleRate" to meta.format.sampleRate,
            )
            val firstSample = meta.firstSample
            val originNs = meta.originNs
            if (firstSample != null && originNs != null) {
                val nowNs = System.nanoTime()
                val elapsedSec = Math.max(
                    0.0,
                    (nowNs - originNs) / 1e9 - meta.playoutLatencyMs / 1000.0,
                )
                val firstUnsigned = firstSample.toLong() and 0xffff_ffffL
                val sampleTime = (firstUnsigned + Math.round(elapsedSec * meta.format.sampleRate)) and
                    0xffff_ffffL
                entry["streamConnectionID"] = unsignedPlistInteger(meta.connectionId ?: 0L)
                entry["timestamp"] = session.syncedNtp()
                entry["timestampRawNs"] = nowNs
                entry["sampleTime"] = sampleTime
            }
            entry
        }
        return linkedMapOf("streams" to streams)
    }

    override fun onTeardown(session: AirPlaySession, type: Int) {
        if (isScreenStreamType(type)) {
            releaseScreen(StreamKey(session, type))?.close()
            return
        }
        if (type == STREAM_TYPE_DATA) clearPendingIapTunnel(session)
        stopMicrophone(StreamKey(session, type))
        audioMeta.remove(type)
        audioCaptures.remove(type)?.close()
        sink.onAudioStopped(type)
        streams.remove(StreamKey(session, type))?.close()
    }

    override fun onSessionClosed(session: AirPlaySession) {
        clearPendingIapTunnel(session)
        videoSettingsChannels.remove(session)?.close()
        val closedUltra = synchronized(ultraTunnels) {
            ultra?.releaseChannels(session)
            ultraTunnels.remove(session)
        }
        if (!closedUltra.isNullOrEmpty()) {
            closedUltra.forEach { it.close() }
            session.logDebug("airplay ultra tunnels closed (${closedUltra.size})")
        }
        pendingMicrophone.keys.filter { it.session === session }.forEach(::stopMicrophone)
        val sessionStreams = synchronized(screenLock) { streams.keys.filter { it.session === session } }
        sessionStreams.forEach {
            val stream = if (isScreenStreamType(it.type)) releaseScreen(it) else streams.remove(it)
            stream?.close()
        }
        sessionStreams.filter { it.type in STREAM_TYPE_MAIN_AUDIO..STREAM_TYPE_MAIN_HIGH_AUDIO }
            .forEach { sink.onAudioStopped(it.type) }
        audioMeta.clear()
        audioCaptures.values.forEach(AudioPacketCapture::close)
        audioCaptures.clear()
    }

    private fun replacePendingIapTunnel(session: AirPlaySession, next: PendingIapTunnel) {
        val previous = pendingIapTunnels.put(session, next)
        previous?.bridge?.close()
    }

    private fun clearPendingIapTunnel(session: AirPlaySession? = null) {
        if (session == null) {
            val pending = pendingIapTunnels.values.toList()
            pendingIapTunnels.clear()
            pending.forEach { it.bridge.close() }
            return
        }
        pendingIapTunnels.remove(session)?.bridge?.close()
    }

    private fun outputKey(session: AirPlaySession, stream: Map<String, Any?>): ByteArray? {
        return dataStreamKey(session, stream, DATASTREAM_OUTPUT_KEY)
    }

    private fun stopMicrophone(key: StreamKey) {
        pendingMicrophone.remove(key)
        if (startedMicrophone.remove(key)) {
            key.session.logDebug("Audio: microphone stop type=${key.type}")
            sink.onMicrophoneStopped(key.type)
        }
    }

    private fun microphoneConfig(
        session: AirPlaySession,
        type: Int,
        stream: Map<String, Any?>,
        format: AudioFormat,
    ): MicrophoneConfig? {
        val port = requestedMicrophonePort(microphoneEnabled, type, stream) ?: return null
        if (format.codec == AudioCodecKind.AAC_LC) {
            Log.w(TAG, "microphone input requested with unsupported AAC-LC format")
            return null
        }
        val host = session.remoteAddress ?: return null
        val key = dataStreamKey(session, stream, DATASTREAM_INPUT_KEY) ?: return null
        val formatBits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        val micRate = if (format.codec == AudioCodecKind.OPUS) {
            AudioStreamCodec.opusCaptureRate(formatBits)
        } else {
            format.sampleRate
        }
        val framesPerPacket = (stream["framesPerPacket"] as? Number)?.toInt() ?: 0
        val frameMillis = if (format.codec == AudioCodecKind.OPUS) {
            20
        } else if (framesPerPacket > 0) {
            Math.round(framesPerPacket * 1000.0 / micRate).toInt().coerceIn(5, 60)
        } else {
            20
        }
        val opusBitrate = if (micRate <= 24_000) 48_000 else 96_000
        return MicrophoneConfig(
            audioType = format.audioType,
            sampleRate = micRate,
            channels = if (format.codec == AudioCodecKind.OPUS) 1 else format.channels,
            payloadType = type,
            frameMillis = frameMillis,
            host = host,
            port = port,
            key = key,
            codec = format.codec,
            bitrate = if (format.codec == AudioCodecKind.OPUS) opusBitrate else null,
        )
    }

    private fun dataStreamKey(
        session: AirPlaySession,
        stream: Map<String, Any?>,
        label: String,
    ): ByteArray? {
        val shared = session.sharedSecret ?: return null
        val connectionId = unsignedPlistDecimal(stream["streamConnectionID"]) ?: return null
        return AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
            label.toByteArray(Charsets.US_ASCII),
            32,
        )
    }

    private fun isScreenStreamType(type: Int): Boolean =
        type == STREAM_TYPE_MAIN_SCREEN || type == STREAM_TYPE_ALT_SCREEN

    private companion object {
        const val TAG = "hplay-usb"
        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130
        const val DATASTREAM_OUTPUT_KEY = "DataStream-Output-Encryption-Key"
        const val DATASTREAM_INPUT_KEY = "DataStream-Input-Encryption-Key"
        const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"
        const val VIDEO_SETTINGS_STREAM_ID = 2L
        const val FIRST_REMOTE_CONTROL_STREAM_ID = 3L
    }
}

/**
 * True when a decoded plist flag is set. The AirPlay bplist decoder yields a [Boolean], but accept
 * the numeric and string spellings too so a differently parsed stream never silently disables the
 * microphone.
 */
internal fun Map<String, Any?>.plistBoolean(key: String): Boolean = when (val value = this[key]) {
    is Boolean -> value
    is Number -> value.toLong() != 0L
    is String -> value.equals("true", ignoreCase = true) || value == "1"
    else -> false
}

/**
 * The `input` flag marks a microphone stream, and the speech-recognition/telephony categories are
 * microphone by definition (iOS sometimes omits `input` for them). A playback SETUP can carry a
 * dataPort too, so the port alone never identifies a microphone; [stream]'s port is where the
 * phone listens for the head unit's audio, so it still has to be a valid UDP port.
 */
internal fun requestedMicrophonePort(
    microphoneEnabled: Boolean,
    type: Int,
    stream: Map<String, Any?>,
): Int? {
    if (!microphoneEnabled || type != 100) return null
    val audioType = stream["audioType"]?.toString()?.lowercase() ?: "default"
    val wantsMicrophone = when (audioType) {
        "telephony", "speechrecognition" -> true
        else -> stream.plistBoolean("input")
    }
    if (!wantsMicrophone) return null
    return (stream["dataPort"] as? Number)?.toLong()?.takeIf { it in 1..65535 }?.toInt()
}

internal fun unsignedPlistDecimal(value: Any?): String? = when (value) {
    is Long -> java.lang.Long.toUnsignedString(value)
    is Int -> Integer.toUnsignedString(value)
    is Short -> (value.toInt() and 0xffff).toString()
    is Byte -> (value.toInt() and 0xff).toString()
    is BigInteger -> if (value.signum() >= 0) value.toString() else null
    else -> (value as? Number)?.toLong()?.let(java.lang.Long::toUnsignedString)
}

internal fun unsignedPlistInteger(value: Any?): Any = when (value) {
    is Long -> if (value < 0) BigInteger(java.lang.Long.toUnsignedString(value)) else value
    is Int -> if (value < 0) BigInteger(Integer.toUnsignedString(value)) else value
    else -> value ?: 0L
}

/** AirPlaySender carEndpoint_forceKeyFrame defaults to the primary stream with empty params. */
internal fun mainScreenKeyFrameCommand(): Map<String, Any?> =
    linkedMapOf("type" to "forceKeyFrame", "params" to emptyMap<String, Any?>())

/** showUI selects the scene shown on the instrument cluster display (type 111). */
internal fun clusterShowUiCommand(
    uuid: String = AirPlayInfoPlist.ALT_UUID,
    url: String = "maps:/car/instrumentcluster",
): Map<String, Any?> = linkedMapOf(
    "type" to "showUI",
    "params" to linkedMapOf(
        "uuid" to uuid,
        "url" to url,
    ),
)
