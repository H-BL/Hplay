package com.hpplay.airplay

import android.util.Log
import com.hpplay.NANOS_PER_MILLISECOND
import com.hpplay.airplay.mfi4.Mfi4Session
import com.hpplay.airplay.mfi4.Mfi4SignerAdapter
import com.hpplay.airplay.mfi4.MfiSigner
import com.hpplay.mfi.MfiAuthenticator
import com.hpplay.transport.BlockingDuplexByteStream
import com.hpplay.ultra.UltraUiSync
import com.hpplay.ultra.UltraVehicleState
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

data class AirPlayDeviceInfo(
    val name: String,
    val deviceId: String,
    val wifiMac: String,
    val model: String,
)

/** Session lifecycle and command callbacks for the driver/UI layer. */
interface AirPlaySessionListener {
    fun onSessionActive(session: AirPlaySession) {}
    fun onSessionEnded(session: AirPlaySession) {}
    fun onTransportError(message: String) {}
    fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {}
    fun onHostUiRequested(session: AirPlaySession) {}
    fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {}
    /** Video in car: a playback message on a remote control session (X-Apple-StreamID). */
    fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) {}
    /** Video in car: requestUI "videoplayback:", the iPhone asks the car to show its video player. */
    fun onVideoPlaybackUiRequested(session: AirPlaySession) {}
    fun onDebugLog(message: String) {}
}

/** Stream transport seam; media decode/render is supplied by a later layer. */
interface AirPlayMediaHandler {
    fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? = null
    fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onFeedback(session: AirPlaySession): Map<String, Any?>? = null
    fun onTeardown(session: AirPlaySession, type: Int) {}
    fun onSessionClosed(session: AirPlaySession) {}
    fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {}
    fun onSetupResponseSent(session: AirPlaySession) {}
    /** The vehicleStateProtocolInfo dictionary of the Ultra theme, once negotiated. */
    fun vehicleStateInfo(): Map<String, Any?>? = null
    fun onNowPlaying(session: AirPlaySession, state: com.hpplay.iap2.message.Iap2NowPlayingState?, artwork: ByteArray?) {}
}

/**
 * One CarPlay AirPlay control connection.
 *
 * It owns the RTSP framing, pairing/auth/info routing, the encrypted event channel used for HID
 * input, stream SETUP/TEARDOWN routing, the NTP timing exchange, and the keep-alive socket.
 */
class AirPlaySession(
    private val socket: Socket,
    config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val mfi: MfiAuthenticator?,
    private val listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,
) : Closeable {
    internal val pairSetup = PairSetup(identity, pairings)
    internal val pairVerify = PairVerify(identity, pairings)
    private var mfi4Session: Mfi4Session? = null
    private val mfi4Signer: MfiSigner? by lazy { mfi?.let { Mfi4SignerAdapter(it) } }
    internal var cipher: ControlCipher? = null
    internal var encBuf = ByteArray(0)
    internal var deviceBtMac = ""
    internal val activeStreams = linkedSetOf<Int>()

    private val closed = AtomicBoolean(false)
    internal val isClosed: Boolean get() = closed.get()
    /**
     * Monotonic timestamp of the last byte read from the phone on the control or event
     * connection. iOS keeps sending periodic feedback/keep-alive traffic even while the screen
     * is static, so a long idle window here means the link itself died (the phone left Wi-Fi or
     * dropped CarPlay) rather than "nothing on screen changed".
     */
    @Volatile private var lastInboundNs = System.nanoTime()
    @Volatile private var lastKeepAliveNs = 0L
    private val notified = AtomicBoolean(false)
    private var eventServer: ServerSocket? = null
    private var eventSocket: Socket? = null
    private var eventCipher: ControlCipher? = null
    private var eventCseq = 0
    /** iOS 26/27 video in car: retains the parked decision until SETUP + event channel are ready. */
    private val videoPlaybackAvailability = VideoPlaybackAvailability { allowed ->
        sendCommandLocked(
            linkedMapOf(
                "type" to "setVideoPlaybackAllowed",
                "params" to linkedMapOf("videoPlaybackAllowed" to allowed),
            ),
        )
    }
    private var pendingNightMode: Boolean? = null
    private val firstTouchSendLogged = AtomicBoolean(false)
    private val touchSendFailureLogged = AtomicBoolean(false)
    private val ntp = NtpClock()
    private var keepAliveSocket: DatagramSocket? = null
    private var keepAliveThread: Thread? = null
    private val eventWriteLock = Any()
    private val eventThreads = CopyOnWriteArrayList<Thread>()

    val host: String = socket.inetAddress?.hostAddress ?: ""
    val localAddress: InetAddress? = socket.localAddress
    internal val isWireless: Boolean = config.wirelessAudio
    private val peerAddress: InetAddress? = socket.inetAddress
    internal val remoteAddress: InetAddress?
        get() = (socket.remoteSocketAddress as? InetSocketAddress)?.address
    val controllerId: String? get() = pairVerify.verifiedControllerId
    val sharedSecret: ByteArray? get() = pairVerify.shared?.copyOf()

    // 不能在构造时或配对阶段消费兼容机会，首个 SETUP 或 /info 才选择一次画布。
    private val controllerConfig = config
    private val config by lazy {
        controllerConfig.ultraRetry?.select(controllerConfig, controllerId) ?: controllerConfig
    }
    val ultraFallbackReason: String? get() = if (config !== controllerConfig) controllerConfig.ultraRetry?.reason else null
    val advertisedMainSize: AirPlayWindowSize get() = AirPlayWindowSize(config.main.widthPixels, config.main.heightPixels)

    /** Whether this session offered iOS 26/27 video in car. */
    internal val videoInCar: Boolean get() = controllerConfig.videoInCar

    /** CarPlay Ultra theme: the iPhone proposed and SETUP enabled uiSync / vehicleStateProtocol. */
    @Volatile internal var themeUiSyncOn: Boolean = false
        private set
    @Volatile internal var themeVehicleStateOn: Boolean = false
        private set
    internal val clusterDisplayUuid: String get() = config.clusterVideoUuid
    private val mainUi by lazy { if (this.config.ordinaryMain) OrdinaryMainUiContext() else null }

    @Volatile var mainViewArea: ScreenViewArea? = null
        internal set

    @Volatile var clusterViewArea: ScreenViewArea? = null
        internal set
    @Volatile private var lastMainInputNs = 0L
    @Volatile private var lastClusterInputNs = 0L
    val ordinaryMain: Boolean get() = config.ordinaryMain
    val ultraFeaturesReady: Boolean get() = themeUiSyncOn && themeVehicleStateOn &&
        (!ordinaryMain || mainUi?.enabled == true)
    fun fullClusterOutput(decoded: AirPlayWindowSize?): Boolean {
        val area = clusterViewArea ?: return false
        val expected = config.cluster ?: return false
        return area.fullFrame && decoded == area.content && area.content.width == expected.widthPixels &&
            area.content.height == expected.heightPixels
    }

    internal fun recordScreenInput(type: Int, atNs: Long = System.nanoTime()) {
        if (type == 110) lastMainInputNs = atNs else if (type == 111) lastClusterInputNs = atNs
    }

    fun inputDiagnostics(): String {
        val now = System.nanoTime()
        fun age(value: Long): Long? = if (value == 0L) null else (now - value) / 1_000_000L
        return "mainInputAgeMs=${age(lastMainInputNs)} clusterInputAgeMs=${age(lastClusterInputNs)}"
    }

    private val mainTransition by lazy { MainWindowTransition(this.config) }
    @Volatile private var phoneViewAreas = false
    val mainTransitionEnabled: Boolean get() = mainTransition.enabled
    val mainTransitionAttempted: Boolean get() = mainTransition.attempted
    val mainTransitionSupported: Boolean get() = phoneViewAreas && themeUiSyncOn && themeVehicleStateOn
    fun hasFullMainWindow(area: ScreenViewArea?): Boolean = mainTransition.fullWindow(area)

    /** 本会话已收到过画面输入。静帧时 iPhone 可暂停编码，首帧事实比 3 秒时效更可靠。 */
    val hasMainScreenInput: Boolean get() = lastMainInputNs > 0L
    val hasClusterScreenInput: Boolean get() = lastClusterInputNs > 0L

    private val mainRefreshRequests = mutableMapOf<Int, String>()

    /** 仅用于启动阶段的有界空白恢复。重新声明 110，不能切换 111 的场景。 */
    fun refreshOrdinaryMain(): Boolean = synchronized(eventWriteLock) {
        if (isClosed || !ordinaryMain || !ultraFeaturesReady || !hasFullMainWindow(mainViewArea)) return false
        for (command in AirPlayInfoPlist.mainRecoveryCommands(config, phoneViewAreas)) {
            if (!sendCommandLocked(command)) return false
            val type = command.getValue("type") as String
            mainRefreshRequests[eventCseq] = type
            debugLog("Ultra main refresh type=$type cseq=$eventCseq")
        }
        true
    }

    /** Called off the UI thread, after both decoders and the Ultra layout are live. */
    fun requestMainWindow(expected: ScreenViewArea) = synchronized(eventWriteLock) {
        if (isClosed || mainViewArea !== expected || eventSocket == null || eventCipher == null) return@synchronized
        val command = mainTransition.claim(expected, mainTransitionSupported, eventCseq + 1) ?: return@synchronized
        val sent = sendCommandLocked(command)
        debugLog("Ultra main updateViewArea index=${config.mainWindowAreaIndex} written=$sent cseq=$eventCseq")
    }

    internal val ultraRequested: Boolean
        get() = config.cluster != null && config.theme != null && config.ultraThemeProtocol

    /** True once the iPhone drives the native CarPlay Ultra cluster theme via uiSync. */
    val ultraThemeDriven: Boolean
        get() = config.theme != null && themeUiSyncOn

    fun syncedNtp(): BigInteger = ntp.syncedNtp()

    /** Milliseconds since the phone last sent any control/event traffic. */
    fun inboundIdleMillis(): Long =
        (System.nanoTime() - lastInboundNs) / 1_000_000L

    /** Milliseconds since the phone's low-power UDP keep-alive, or null when not negotiated/seen. */
    fun keepAliveIdleMillis(): Long? =
        if (lastKeepAliveNs > 0L) (System.nanoTime() - lastKeepAliveNs) / 1_000_000L else null

    internal fun logDebug(message: String) = debugLog(message)

    internal fun logTrace(message: String) = trace(message)

    fun start() {
        Thread(::runControl, "airplay-control").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        safeClose(socket)
        try {
            media.onSessionClosed(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay media stream teardown failed", error)
        }
        teardown()
        if (notified.compareAndSet(false, true)) listener.onSessionEnded(this)
    }

    fun sendCommand(command: Map<String, Any?>): Boolean = synchronized(eventWriteLock) {
        sendCommandLocked(command)
    }

    /**
     * A message on a video in car remote control session, framed like the iPhone's own: POST /command
     * with X-Apple-StreamID and {params: {data: bplist(message)}}.
     */
    fun sendRemoteControlMessage(streamId: Long, message: Map<String, Any?>): Boolean =
        synchronized(eventWriteLock) {
            sendCommandLocked(
                linkedMapOf("params" to linkedMapOf("data" to BplistCodec.encode(message))),
                "X-Apple-StreamID: $streamId\r\n",
            )
        }

    /**
     * Video in car: retains whether video may play now and sends the latest value once SETUP has
     * enabled video and the event channel is ready. An iPhone without the feature gets no command.
     */
    internal fun setVideoPlaybackAllowed(allowed: Boolean): VideoPlaybackDelivery =
        videoPlaybackAvailability.setDesired(allowed)

    private fun sendCommandLocked(command: Map<String, Any?>, extraHeaders: String = ""): Boolean {
        val socket = eventSocket ?: return false
        val cipher = eventCipher ?: return false
        eventCseq++
        val body = BplistCodec.encode(command)
        val head = "POST /command RTSP/1.0\r\n" + extraHeaders +
            "Content-Type: $PLIST_CONTENT_TYPE\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "CSeq: $eventCseq\r\n\r\n"
        if (command["type"] == "showUI") trace("airplay event tx showUI cseq=$eventCseq bytes=${body.size}")
        else trace("airplay event tx headers=$head bodyHex=${body.toHex()}")
        return try {
            val bytes = cipher.encrypt(head.toByteArray(Charsets.US_ASCII) + body)
            val output = socket.getOutputStream()
            output.write(bytes)
            output.flush()
            true
        } catch (error: Exception) {
            Log.w(TAG, "airplay event command failed type=${command["type"]}", error)
            close()
            false
        }
    }

    fun sendTouch(contacts: List<AirPlayContact>): Boolean {
        val scaled = contacts.map {
            it.copy(x = it.x * config.main.widthPixels, y = it.y * config.main.heightPixels)
        }
        val report = AirPlayHid.touchReport(scaled)
        val sent = sendHidReport(AirPlayHid.TOUCH_HID_UID, report)
        if (sent && firstTouchSendLogged.compareAndSet(false, true)) {
            val first = scaled.firstOrNull()
            Log.i(
                TAG,
                "airplay touch report sent contacts=${scaled.size} first=" +
                    "(${first?.x},${first?.y},down=${first?.down}) report=${report.toHexString()}",
            )
        } else if (!sent && touchSendFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "airplay touch dropped: event channel is not ready")
        }
        return sent
    }

    fun sendKnob(state: AirPlayKnobState, momentary: Boolean = true) {
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(state))
        if (momentary) sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState()))
    }

    /**
     * Steering-wheel page key -> CarPlay Ultra cluster-knob HID report. The iPhone consumes a
     * non-zero wheel axis as "switch the cluster centre content" and expects a rest report after.
     */
    fun sendClusterKnobTurn(direction: Int): Boolean {
        val turn = if (direction < 0) -1 else 1
        val sent = sendHidReport(
            AirPlayHid.CLUSTER_KNOB_HID_UID,
            AirPlayHid.knobReport(AirPlayKnobState(wheel = turn)),
        )
        val rest = sendHidReport(
            AirPlayHid.CLUSTER_KNOB_HID_UID,
            AirPlayHid.knobReport(AirPlayKnobState()),
        )
        Log.i(TAG, "airplay cluster knob turn=$turn sent=$sent rest=$rest")
        return sent && rest
    }

    fun sendKnobSelect(down: Boolean) =
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState(select = down)))

    fun sendMedia(index: Int) {
        sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(index))
        sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(0))
    }

    fun sendTelephony(index: Int) {
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(index))
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(0))
    }

    fun invokeSiri() {
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 2)))
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 3)))
    }

    fun sendIapMessage(data: ByteArray, timeoutMillis: Long = 0L): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val command = linkedMapOf<String, Any?>(
            "type" to "iAPSendMessage",
            "params" to linkedMapOf("data" to data),
        )
        if (timeoutMillis == 0L) return sendCommand(command)

        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        while (true) {
            val sent = synchronized(eventWriteLock) {
                if (eventSocket == null || eventCipher == null) {
                    null
                } else {
                    sendCommandLocked(command)
                }
            }
            if (sent != null) return sent
            if (closed.get()) return false

            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) return false
            val sleepMillis = minOf(
                EVENT_READY_POLL_MILLIS,
                (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
            ).coerceAtLeast(1)
            try {
                Thread.sleep(sleepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun setNightMode(night: Boolean): Boolean = synchronized(eventWriteLock) {
        pendingNightMode = night
        sendPendingNightModeLocked()
    }

    private fun sendPendingNightModeLocked(): Boolean {
        val night = pendingNightMode ?: return true
        val sent = sendCommandLocked(
            linkedMapOf("type" to "setNightMode", "params" to linkedMapOf("nightMode" to night)),
        )
        if (sent) pendingNightMode = null
        return sent
    }

    private fun sendHidReport(uid: Int, report: ByteArray): Boolean =
        sendCommand(
            linkedMapOf(
                "type" to "hidSendReport",
                "uuid" to uid.toString(16),
                "hidReport" to report,
            ),
        )

    private fun runControl() {
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        var accumulated = ByteArray(0)
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var closeReason = "session closed"
        try {
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) {
                    closeReason = "peer EOF"
                    break
                }
                lastInboundNs = System.nanoTime()
                var plaintext = buffer.copyOf(count)
                val activeCipher = cipher
                if (activeCipher != null) {
                    encBuf += plaintext
                    val decrypted = try {
                        activeCipher.decrypt(encBuf)
                    } catch (error: Exception) {
                        closeReason = "control decrypt failed: ${error.message ?: error.javaClass.simpleName}"
                        Log.e(TAG, "airplay $closeReason encrypted=${encBuf.size}", error)
                        break
                    }
                    encBuf = decrypted.rest
                    plaintext = decrypted.data
                }
                accumulated += plaintext
                val parsed = RtspMessage.parseMessages(accumulated)
                accumulated = parsed.rest
                for (request in parsed.messages) {
                    val cseq = request.headers["cseq"] ?: "-"
                    val path = request.path.lowercase()
                    val showInDebugOverlay =
                        !path.endsWith("/feedback") &&
                            !(request.method == "POST" && path.endsWith("/command"))
                    debugLog(
                        "airplay rx ${request.method} ${request.path} cseq=$cseq body=${request.body.size}",
                        showInDebugOverlay,
                    )
                    if (!controllerConfig.ordinaryMain || (!path.endsWith("/info") && !request.isCommand())) {
                        trace("airplay control rx headers=${request.headers} bodyHex=${request.body.toHex()}")
                    }
                    val response = try {
                        handle(request)
                    } catch (error: Exception) {
                        Log.e(
                            TAG,
                            "airplay handler failed ${request.method} ${request.path} cseq=$cseq",
                            error,
                        )
                        RtspMessage.Response(status = 500)
                    }
                    debugLog(
                        "airplay tx status=${response.status ?: 200} cseq=$cseq body=${response.body.size}",
                        showInDebugOverlay,
                    )
                    val wire = RtspMessage.buildResponse(request, response)
                    trace("airplay control tx wireHex=${wire.toHex()}")
                    output.write(cipher?.encrypt(wire) ?: wire)
                    if (cipher == null && pairVerify.controlKeys != null) {
                        val keys = pairVerify.controlKeys!!
                        cipher = ControlCipher(keys.readKey, keys.writeKey)
                        debugLog("airplay control encryption enabled")
                    }
                }
                output.flush()
                notifySetupResponseSent()
            }
        } catch (error: Exception) {
            closeReason = "control I/O failed: ${error.message ?: error.javaClass.simpleName}"
            if (!closed.get()) Log.e(TAG, "airplay $closeReason", error)
        } finally {
            debugLog("airplay control closing reason=$closeReason activeStreams=$activeStreams")
            close()
        }
    }

    private fun handle(request: RtspMessage.Request): RtspMessage.Response {
        when (request.method) {
            "SETUP" -> return handleSetup(request)
            "RECORD" -> {
                listener.onSessionActive(this)
                return RtspMessage.Response(status = 200)
            }
            "TEARDOWN" -> return handleTeardown(request)
        }

        val path = request.path.lowercase()
        return when {
            path.endsWith("/pair-setup") -> handlePairSetup(request)
            path.endsWith("/pair-verify") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairVerify.handle(request.body),
            )
            path.endsWith("/auth-setup") -> handleAuthSetup(request)
            path.endsWith("/info") -> {
                val info = AirPlayInfoPlist.build(
                    config,
                    uiSyncOn = themeUiSyncOn,
                    vehicleStateOn = themeVehicleStateOn,
                    vehicleStateInfo = if (themeVehicleStateOn) media.vehicleStateInfo() else null,
                    uiContextOn = mainUi?.enabled,
                )
                if (request.body.isNotEmpty()) {
                    val requestInfo = runCatching { asMap(BplistCodec.decode(request.body)) }.getOrNull()
                    if (requestInfo != null) mainUi?.info(requestInfo)
                    debugLog("airplay /info request keys=${requestInfo?.keys} uiContext=${mainUi?.enabled}")
                }
                Log.i(
                    TAG,
                    "airplay /info features=${info["features"]} " +
                        "audioFormats=${(info["audioFormats"] as? List<*>)?.size ?: 0} " +
                        "audioLatencies=${(info["audioLatencies"] as? List<*>)?.size ?: 0}",
                )
                debugLog(
                    "airplay /info audio=${if (config.wirelessAudio) "wireless PCM+Opus" else "wired PCM"} " +
                        "microphone=${config.microphone}",
                )
                debugLog(
                    "airplay /info ultra theme=${config.theme != null} uiSync=$themeUiSyncOn " +
                        "vehicleState=$themeVehicleStateOn panels=${info.containsKey("displayPanels")}",
                )
                debugLog("airplay /info displays=${info["displays"]}")
                RtspMessage.Response(
                    headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                    body = BplistCodec.encode(info),
                )
            }
            request.isCommand() -> handleCommand(request)
            request.method == "POST" && path.endsWith("/feedback") -> {
                val body = media.onFeedback(this)
                if (body == null) {
                    RtspMessage.Response(status = 200)
                } else {
                    RtspMessage.Response(
                        headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                        body = BplistCodec.encode(body),
                    )
                }
            }
            else -> RtspMessage.Response(status = 200)
        }
    }

    private fun handlePairSetup(request: RtspMessage.Request): RtspMessage.Response {
        val session = mfi4Session
        val signer = mfi4Signer
        // After MFi4 auth-setup the phone may tunnel pair-setup through MFi4 frames; plain TLV8
        // bodies still go to the regular pair-setup responder.
        if (session == null || signer == null || com.hpplay.airplay.mfi4.Mfi4Wire.peek(request.body) == null) {
            return RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairSetup.handle(request.body),
            )
        }
        val body = session.handle(request.body, signer) { data -> pairSetup.handle(data) }
        debugLog("airplay mfi4 pair-setup rx=${request.body.size} tx=${body?.size ?: 0}")
        return if (body == null) RtspMessage.Response(status = 400)
        else RtspMessage.Response(headers = mapOf("Content-Type" to OCTET_CONTENT_TYPE), body = body)
    }

    private fun handleAuthSetup(request: RtspMessage.Request): RtspMessage.Response {
        val appleAt = parseHeaderNumber(request.headers["x-apple-at"])
        if (appleAt == MFI4_AUTH_TYPE) {
            val signer = mfi4Signer
            if (signer == null) {
                Log.w(TAG, "airplay mfi4 auth-setup ignored: no MFi authenticator")
                return RtspMessage.Response(status = 400)
            }
            val session = mfi4Session ?: Mfi4Session().also { mfi4Session = it }
            val transcript = parseHeaderNumber(request.headers["x-apple-pairingtranscript"])
            if (transcript != null && transcript != 0L) session.bindsPairing = true
            val tunnel: (ByteArray) -> ByteArray? = { shown ->
                val proofs = pairVerify.transcriptProofs()
                if (proofs == null || shown.size < proofs.first.size ||
                    !shown.copyOfRange(0, proofs.first.size).contentEquals(proofs.first)
                ) {
                    null
                } else {
                    proofs.second
                }
            }
            val body = session.handle(request.body, signer, tunnel)
            debugLog(
                "airplay mfi4 auth-setup rx=${request.body.size} tx=${body?.size ?: 0} " +
                    "bind=${session.bindsPairing}",
            )
            return if (body == null) RtspMessage.Response(status = 400)
            else RtspMessage.Response(headers = mapOf("Content-Type" to OCTET_CONTENT_TYPE), body = body)
        }
        val body = mfi?.let { MfiSapAuthSetup.handle(request.body, it) }
        return if (body == null) RtspMessage.Response(status = 400)
        else RtspMessage.Response(headers = mapOf("Content-Type" to OCTET_CONTENT_TYPE), body = body)
    }

    private fun parseHeaderNumber(value: String?): Long? {
        val text = value?.trim() ?: return null
        return if (text.startsWith("0x", ignoreCase = true)) {
            text.substring(2).toLongOrNull(16)
        } else {
            text.toLongOrNull()
        }
    }

    private fun flushMainUi() {
        val context = mainUi ?: return
        synchronized(eventWriteLock) {
            if (isClosed || eventCipher == null || eventSocket == null) return
            context.flush { command ->
                val sent = sendCommandLocked(command)
                debugLog("airplay uiContext showUI type=110 sent=$sent cseq=$eventCseq")
                sent
            }
        }
    }

    private fun notifySetupResponseSent() {
        try {
            if (STREAM_TYPE_MAIN_SCREEN in activeStreams) {
                mainUi?.mainStreamReady()
                flushMainUi()
            }
            media.onSetupResponseSent(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay SETUP response callback failed", error)
        }
    }

    private fun debugLog(message: String, uiVisible: Boolean = true) {
        Log.i(TAG, message)
        if (!uiVisible) return
        try {
            listener.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(TAG, "debug log callback failed", error)
        }
    }

    private fun trace(message: String) {
        try {
            listener.onDebugLog("TRACE $message")
        } catch (error: Exception) {
            Log.w(TAG, "trace log callback failed", error)
        }
    }

    private fun handleSetup(request: RtspMessage.Request): RtspMessage.Response {
        val dict = try {
            asMap(BplistCodec.decode(request.body)) ?: return RtspMessage.Response(status = 400)
        } catch (error: Exception) {
            Log.e(TAG, "airplay SETUP plist decode failed body=${request.body.size}", error)
            return RtspMessage.Response(status = 400)
        }
        debugLog("airplay SETUP keys=${dict.keys.sorted()}")
        val streams = dict["streams"] as? List<*>
        if (streams != null) {
            val responseStreams = handleStreams(streams)
            debugLog("airplay SETUP response streams=$responseStreams")
            val body = BplistCodec.encode(linkedMapOf("streams" to responseStreams))
            trace("airplay SETUP response bplistHex=${body.toHex()}")
            return RtspMessage.Response(headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE), body = body)
        }

        val name = string(dict["name"])
        val deviceId = string(dict["deviceID"])
        val wifiMac = string(dict["macAddress"]).lowercase()
        val model = string(dict["model"])
        if (deviceId.isNotEmpty()) deviceBtMac = deviceId
        if (name.isNotEmpty() || deviceId.isNotEmpty() || wifiMac.isNotEmpty()) {
            listener.onDeviceInfo(this, AirPlayDeviceInfo(name, deviceId, wifiMac, model))
        }

        val peerTimingPort = long(dict["timingPort"])?.toInt() ?: 0
        val response = linkedMapOf<String, Any?>(
            "timingPort" to openTiming(peerTimingPort),
            "eventPort" to openEvent(),
        )
        if (dict["keepAliveLowPower"] == true || dict["keepAliveLowPower"] == 1L) {
            response["keepAlivePort"] = openKeepAlive()
        }
        val features = mutableListOf<String>()
        if (config.hevc) features.add("hevc")
        features.add("iAPChannel")
        features.add("viewAreas")
        val proposed = dict["features"] as? List<*>
        // 只在普通中控 + Ultra 下配套协商。兼容主题与经典地图仍使用原有能力集合。
        val altScreen = mainUi?.negotiate(proposed.orEmpty()) ?: (config.cluster != null)
        if (altScreen) features.add(OrdinaryMainUiContext.ALT_SCREEN)
        if (mainUi?.enabled == true) features.add(OrdinaryMainUiContext.FEATURE)
        phoneViewAreas = proposed.orEmpty().contains("viewAreas")
        if (config.videoInCar && proposed.orEmpty().contains(VideoInCar.FEATURE)) features.add(VideoInCar.FEATURE)
        val videoPlaybackEnabled = VideoInCar.FEATURE in features
        val videoDelivery = videoPlaybackAvailability.setFeatureEnabled(videoPlaybackEnabled)
        debugLog("airplay video playback negotiated=$videoPlaybackEnabled availability=$videoDelivery")
        if (config.theme != null && config.ultraThemeProtocol) {
            // CarPlay Ultra desktop: only enable what the iPhone itself proposes; /info then
            // carries uiSyncInfo / vehicleStateProtocolInfo and the theme display plugins.
            themeVehicleStateOn = proposed.orEmpty().contains(UltraVehicleState.FEATURE)
            themeUiSyncOn = altScreen && proposed.orEmpty().contains(UltraUiSync.FEATURE)
            if (themeVehicleStateOn) features.add(UltraVehicleState.FEATURE)
            if (themeUiSyncOn) features.add(UltraUiSync.FEATURE)
            debugLog(
                "airplay ultra theme uiSync=$themeUiSyncOn vehicleState=$themeVehicleStateOn " +
                    "uiContext=${mainUi?.enabled} altScreen=$altScreen " +
                    "proposed=${proposed.orEmpty().joinToString(",")}",
            )
        }
        response["enabledFeatures"] = features
        debugLog(
            "airplay SETUP tx local=${localAddress?.hostAddress} timing=${response["timingPort"]} " +
                "event=${response["eventPort"]} keepAlive=${response["keepAlivePort"]} " +
                "peerTiming=$peerTimingPort bind=${bindAddress().hostAddress} features=${features.joinToString(",")}",
        )
        return RtspMessage.Response(
            headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
            body = BplistCodec.encode(response),
        )
    }

    private fun handleStreams(streams: List<*>): List<Any?> {
        val result = arrayListOf<Any?>()
        for (entry in streams) {
            val stream = asMap(entry) ?: continue
            val type = long(stream["type"])?.toInt() ?: continue
            debugLog("airplay SETUP stream type=$type payload=$stream")
            when (type) {
                STREAM_TYPE_MAIN_SCREEN, STREAM_TYPE_ALT_SCREEN -> {
                    if (ordinaryMain) {
                        if (type == STREAM_TYPE_ALT_SCREEN && mainUi?.enabled != true) continue
                        val expected = if (type == STREAM_TYPE_MAIN_SCREEN) AirPlayInfoPlist.MAIN_UUID else clusterDisplayUuid
                        if (stream.containsKey("uuid") && !expected.equals(stream["uuid"] as? String, ignoreCase = true)) {
                            debugLog("airplay ignored mismatched display UUID type=$type")
                            continue
                        }
                    }
                    val port = media.onScreen(this, type, stream)
                    debugLog("airplay screen stream type=$type dataPort=${port ?: "rejected"}")
                    if (port != null) {
                        activeStreams.add(type)
                        result.add(linkedMapOf("type" to type, "dataPort" to port))
                    }
                }
                STREAM_TYPE_MAIN_AUDIO, STREAM_TYPE_ALT_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO -> {
                    val streamResponse = media.onAudio(this, type, stream)
                    debugLog(
                        "airplay audio stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"} " +
                            "controlPort=${streamResponse?.get("controlPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                STREAM_TYPE_DATA -> {
                    val streamResponse = media.onDataStream(this, stream)
                    debugLog(
                        "airplay data stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                else -> debugLog("airplay unsupported stream type=$type")
            }
        }
        return result
    }

    private fun RtspMessage.Request.isCommand(): Boolean =
        method == "POST" && path.substringBefore('?').endsWith("/command", ignoreCase = true)

    /** 手机可以从事件通道发来主屏建议。先回当前 CSeq，再向手机请求显示。 */
    internal fun handleEventRequest(request: RtspMessage.Request, reply: (ByteArray) -> Unit) {
        val command = request.isCommand()
        val response = if (command) handleCommand(request) else RtspMessage.Response(status = 200)
        reply(RtspMessage.buildResponse(request, response))
        if (command) flushMainUi()
    }

    private fun handleCommand(request: RtspMessage.Request): RtspMessage.Response {
        val body = try {
            asMap(BplistCodec.decode(request.body)) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap<String, Any?>()
        }
        val type = string(body["type"])
        val params = asMap(body["params"]) ?: emptyMap()
        debugLog("airplay command type=$type keys=${params.keys.sorted()}")
        // Video in car: a playback message on a remote control session, {params: {data: bplist}}.
        val streamId = request.headers["x-apple-streamid"]?.toLongOrNull()
        val data = params["data"] as? ByteArray
        if (streamId != null && data != null) {
            runCatching { asMap(BplistCodec.decode(data)) }.getOrNull()
                ?.let { listener.onRemoteControlMessage(this, streamId, it) }
            return RtspMessage.Response(status = 200)
        }
        if (type == "requestUI" && string(params["url"]) == VideoInCar.UI_URL) {
            listener.onVideoPlaybackUiRequested(this)
        } else if (type == "requestUI") {
            listener.onHostUiRequested(this)
        }
        if (type == "modesChanged") {
            val resources = (params["resources"] as? List<*>)
                ?.mapNotNull(::asMap)
                ?.sortedBy { long(it["resourceID"]) ?: Long.MAX_VALUE }
                ?.joinToString { resource ->
                    "id=${long(resource["resourceID"])} owner=${long(resource["entity"])} " +
                        "permanent=${long(resource["permanentEntity"])}"
                }
            debugLog("airplay modesChanged resources=${resources ?: "missing"}")
        }
        if (type == "suggestUI" || type == "changeUIContext") mainUi?.receive(type, params)
        listener.onCommand(this, type, params)
        return RtspMessage.Response(status = 200)
    }

    private fun handleTeardown(request: RtspMessage.Request): RtspMessage.Response {
        var decodedBody: Any? = null
        val types = try {
            val decoded = BplistCodec.decode(request.body)
            decodedBody = decoded
            val dict = asMap(decoded)
            (dict?.get("streams") as? List<*>)
                ?.mapNotNull { entry -> long(asMap(entry)?.get("type"))?.toInt() }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        debugLog(
            "airplay TEARDOWN types=$types activeBefore=$activeStreams " +
                "body=${request.body.size} bytes payload=$decodedBody",
        )
        trace("airplay TEARDOWN raw${request.body.size}Hex=${request.body.toHex()}")

        if (types.isEmpty() || STREAM_TYPE_MAIN_SCREEN in types) mainUi?.mainStreamClosed()
        if (types.isEmpty()) {
            activeStreams.toList().forEach { media.onTeardown(this, it) }
            activeStreams.clear()
        } else {
            types.forEach { type -> if (activeStreams.remove(type)) media.onTeardown(this, type) }
        }
        return RtspMessage.Response(status = 200)
    }

    private fun openTiming(peerPort: Int): Int {
        val port = ntp.listen()
        if (peerPort > 0) peerAddress?.let { ntp.start(it, peerPort) }
        return port
    }

    /**
     * 与会话控制连接同族的监听地址。手机走 NCM 的 IPv4（192.168.43.x），UDP 上绑定 `::` 在部分
     * Android 9 HAL 上只会收到 IPv4-mapped 之前就被丢弃，心跳/时间同步会静默失败。
     * 与 CarPlayMediaEngine 一致：本地是 IPv4 就绑 0.0.0.0，否则绑 `::`。
     */
    private fun bindAddress(): InetAddress = when (localAddress) {
        is Inet4Address -> InetAddress.getByName("0.0.0.0")
        else -> InetAddress.getByName("::")
    }

    private fun openKeepAlive(): Int {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(bindAddress(), 0))
        keepAliveSocket = socket
        keepAliveThread = Thread({ runKeepAlive(socket) }, "airplay-keepalive").apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    private fun runKeepAlive(socket: DatagramSocket) {
        val buffer = ByteArray(512)
        while (!closed.get()) {
            try {
                socket.receive(DatagramPacket(buffer, buffer.size))
                // Low-power keep-alive datagrams are the phone's 5-second liveness heartbeat.
                // Track them separately: a live UDP heartbeat proves the radio path is alive,
                // while control/event idleness still detects a wedged CarPlay session.
                lastKeepAliveNs = System.nanoTime()
            } catch (_: Exception) {
                if (closed.get()) return
            }
        }
    }

    private fun openEvent(): Int {
        val server = ServerSocket(0, 50, bindAddress())
        eventServer = server
        spawnEvent("airplay-event-accept") { acceptEvent(server) }
        return server.localPort
    }

    private fun teardown() {
        videoPlaybackAvailability.setEventReady(false)
        videoPlaybackAvailability.setFeatureEnabled(false)
        ntp.close()
        safeClose(keepAliveSocket)
        keepAliveSocket = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        safeClose(eventServer)
        eventServer = null
        safeClose(eventSocket)
        eventSocket = null
        eventCipher = null
        eventThreads.forEach { it.interrupt() }
        eventThreads.clear()
    }

    private fun acceptEvent(server: ServerSocket) {
        try {
            val socket = server.accept()
            socket.setSoLinger(true, 0)
            debugLog("airplay event connection accepted from ${socket.remoteSocketAddress}")
            eventSocket = socket
            val shared = pairVerify.shared
            if (shared == null) {
                Log.e(TAG, "airplay event rejected: pair-verify shared secret unavailable")
                safeClose(socket)
                close()
                return
            }
            val writeKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Write-Encryption-Key".asciiBytes(),
                32,
            )
            val readKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Read-Encryption-Key".asciiBytes(),
                32,
            )
            eventCipher = ControlCipher(readKey, writeKey)
            synchronized(eventWriteLock) {
                sendPendingNightModeLocked()
            }
            flushMainUi()
            val videoDelivery = videoPlaybackAvailability.setEventReady(true)
            debugLog("airplay video event ready availability=$videoDelivery")
            runEventRead(socket)
        } catch (error: Exception) {
            if (!closed.get()) {
                Log.e(TAG, "airplay event accept failed", error)
                close()
            }
        }
    }

    private fun runEventRead(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            var encrypted = ByteArray(0)
            var plaintext = ByteArray(0)
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                lastInboundNs = System.nanoTime()
                val cipher = eventCipher ?: break
                encrypted += buffer.copyOf(count)
                val decrypted = try {
                    cipher.decrypt(encrypted)
                } catch (error: Exception) {
                    Log.e(TAG, "airplay event decrypt failed encrypted=${encrypted.size}", error)
                    break
                }
                encrypted = decrypted.rest
                plaintext += decrypted.data
                val parsed = RtspMessage.parseMessages(plaintext)
                plaintext = parsed.rest
                for (message in parsed.messages) {
                    if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) {
                        if (ordinaryMain) message.headers["cseq"]?.toIntOrNull()?.let { seq ->
                            val type = synchronized(eventWriteLock) { mainRefreshRequests.remove(seq) }
                            if (type != null) debugLog("Ultra main refresh type=$type response=${message.path.toIntOrNull()} cseq=$seq")
                        }
                        if (mainTransition.attempted) mainTransition.response(message)?.let { status ->
                            debugLog("Ultra main updateViewArea response=$status cseq=${message.headers["cseq"]}")
                        }
                        continue
                    }
                    debugLog(
                        "airplay event rx ${message.method} command=${message.isCommand()} " +
                            "cseq=${message.headers["cseq"] ?: "-"} body=${message.body.size}",
                    )
                    handleEventRequest(message) { response ->
                        synchronized(eventWriteLock) {
                            output.write(cipher.encrypt(response))
                            output.flush()
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) Log.e(TAG, "airplay event read failed", error)
        } finally {
            debugLog("airplay event connection closed")
            videoPlaybackAvailability.setEventReady(false)
            if (eventSocket === socket) eventSocket = null
            eventCipher = null
            safeClose(socket)
            if (!closed.get()) close()
        }
    }

    private fun spawnEvent(name: String, body: () -> Unit) {
        val thread = Thread(body, name).apply { isDaemon = true }
        eventThreads.add(thread)
        thread.start()
    }

    private companion object {
        const val TAG = "hplay-usb"
        const val PLIST_CONTENT_TYPE = "application/x-apple-binary-plist"
        const val PAIRING_CONTENT_TYPE = "application/pairing+tlv8"
        const val OCTET_CONTENT_TYPE = "application/octet-stream"
        const val MFI4_AUTH_TYPE = 0x20L

        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_ALT_AUDIO = 101
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130

        const val READ_CHUNK_BYTES = 16 * 1024
        const val EVENT_READY_POLL_MILLIS = 25L
    }
}

internal fun safeClose(closeable: Closeable?) {
    try {
        closeable?.close()
    } catch (_: Exception) {
        // Best-effort close.
    }
}

private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun asMap(value: Any?): Map<String, Any?>? {
    val map = value as? Map<*, *> ?: return null
    val result = LinkedHashMap<String, Any?>(map.size)
    for ((key, entry) in map) result[key.toString()] = entry
    return result
}

private fun string(value: Any?): String = value as? String ?: ""

private fun long(value: Any?): Long? = (value as? Number)?.toLong()
