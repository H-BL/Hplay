package com.hpplay.ultra

import com.hpplay.airplay.AirPlayThemeConfig
import com.hpplay.cluster.HvacCommand

/**
 * Holds the per-app CarPlay Ultra theme protocol state (uiSync + vehicleStateProtocol) and keeps
 * the vehicle-state plugin subscribed to the head unit telemetry bus. One runtime is shared by all
 * AirPlay sessions of the process.
 */
class UltraThemeRuntime(
    val theme: AirPlayThemeConfig,
    log: (String) -> Unit = {},
    minimalVehicleCatalog: Boolean = false,
    vehicleControl: ((HvacCommand) -> Boolean)? = null,
    pinLayout: Boolean = false,
    private val rememberScene: (Scene) -> Unit = {},
) : AutoCloseable {
    data class Scene(
        val layoutId: String,
        val palette: String,
        val popovers: List<UltraRemoteRegion> = emptyList(),
        val component: String? = null,
    ) {
        val nativePage: NativePage? get() = when (component?.substringAfter(".component.", "")) {
            "App_com.apple.CarRadio" -> NativePage.MEDIA
            "App_com.apple.CarTirePressure_com.apple.tires" -> NativePage.TIRES
            else -> null
        }
    }

    enum class NativePage { MEDIA, TIRES }

    // One immutable choice per rendered frame, including during a palette transition.
    private val initialPalette = theme.paletteId.ifBlank {
        UltraThemeCatalog.layout(theme.layoutId)?.defaultPalette ?: "green"
    }
    @Volatile var scene = Scene(theme.layoutId, initialPalette)
        private set
    @Volatile var refreshScene: (() -> Unit)? = null
    private val pendingPage = java.util.concurrent.atomic.AtomicReference<NativePage?>()

    val uiSync = UltraUiSync(
        log = log,
        onScene = { layout, palette, popovers, component ->
            val previous = scene
            val next = Scene(layout, palette, popovers, component)
            if (next != previous) {
                scene = next
                if (previous.component != component) pendingPage.set(next.nativePage)
                if ((layout != previous.layoutId || palette != previous.palette) && UltraThemeCatalog.phoneLayout(layout) != null) {
                    rememberScene(Scene(layout, palette))
                }
                refreshScene?.invoke()
            }
        },
        lockedLayoutId = theme.layoutId.takeIf { pinLayout },
        clusterLayoutsOnly = true,
        useV2Handshake = theme.assetIdentifier == AirPlayThemeConfig.ASSET_985,
    )
    val vehicleState = UltraVehicleState(
        log, minimalVehicleCatalog,
        use985VehicleLayout = theme.assetIdentifier == AirPlayThemeConfig.ASSET_985,
        vehicleControl = vehicleControl,
    )

    init {
        UltraTelemetryBus.attach(vehicleState)
        // Seed once. Rebinding a channel must not replace the user's most recent selection.
        selectDefaultLayout()
    }

    /** Queues the cluster layout the iPhone should draw once uiSync completes its reset. */
    fun selectDefaultLayout() {
        uiSync.select(
            UltraUiSync.Layout(
                id = theme.layoutId,
                palette = initialPalette,
                active = theme.activeComponents.map { it.key to it.value },
            ),
        )
    }

    fun vehicleStateInfo(): Map<String, Any?> = vehicleState.infoPlist()

    // The runtime outlives an RTSP session. A delayed close or packet from its predecessor
    // must not reset the new session's handshake or redirect vehicle updates.
    private var channelOwner: Any? = null
    private val channels = mutableMapOf<String?, Any>() // null = uiSync, otherwise vehicle lane

    @Synchronized
    internal fun bindChannel(owner: Any, lane: String?, token: Any, send: (ByteArray) -> Boolean) {
        if (lane != null && lane != UltraVehicleState.LANE_NORMAL && lane != UltraVehicleState.LANE_HIGH) return
        if (channelOwner !== owner) {
            resetChannels()
            channelOwner = owner
        }
        channels[lane] = token
        if (lane == null) uiSync.reopen()
        channelConnection(lane, token, send)
    }

    /** 保留 SETUP 归属以便原端口重连，只撤销此次连接的状态。 */
    @Synchronized
    internal fun channelConnection(lane: String?, token: Any, send: ((ByteArray) -> Boolean)?) {
        if (channels[lane] !== token) return
        if (lane == null) {
            if (send == null) uiSync.reopen()
            uiSync.sender = send
        } else if (send == null) {
            vehicleState.setSender(lane, null)
        } else {
            vehicleState.bindSender(lane, token, send)
        }
    }

    internal fun receiveChannel(lane: String?, token: Any, message: ByteArray): List<ByteArray> {
        // 车况通道自行校验 token，等待原车服务时不能占住仪表布局和视频时钟共用的锁。
        if (lane != null) return vehicleState.handle(lane, token, message)
        synchronized(this) {
            if (channels[null] !== token || uiSync.sender == null) return emptyList()
            return uiSync.handle(message)
        }
    }

    @Synchronized
    internal fun onNowPlaying(owner: Any, state: com.hpplay.iap2.message.Iap2NowPlayingState?, artwork: ByteArray?) {
        if (channelOwner === owner) vehicleState.onNowPlaying(state, artwork)
    }

    /** 复用当前 RTSP 会话的反馈节拍，旧连接不得重发新连接的握手包。 */
    @Synchronized
    internal fun onFeedback(owner: Any, nowNs: Long = System.nanoTime()) {
        if (channelOwner !== owner || !channels.containsKey(null)) return
        uiSync.retryHandshake(nowNs)
        // 静态曲目和胎压往往早于页面到达；确认切入后只补发一次已订阅字段，不在 GL 回调写通道。
        pendingPage.getAndSet(null)?.takeIf { it == scene.nativePage }?.let(vehicleState::refreshPage)
    }

    /** 仅用本会话已交给仪表 Surface 的手机帧推进时间线。 */
    @Synchronized
    internal fun onClusterVideoFrame(owner: Any, senderPtsUs: Long) {
        if (channelOwner === owner && channels.containsKey(null)) uiSync.onClusterVideoFrame(senderPtsUs)
    }

    @Synchronized
    internal fun releaseChannels(owner: Any) {
        if (channelOwner === owner) resetChannels()
    }

    private fun resetChannels() {
        channelOwner = null
        channels.clear()
        uiSync.sender = null
        uiSync.reopen()
        vehicleState.clearSenders()
        vehicleState.onNowPlaying(null, null)
    }

    override fun close() {
        refreshScene = null
        UltraTelemetryBus.detach(vehicleState)
        synchronized(this) { resetChannels() }
    }
}
