package com.hpplay.airplay

/** Display insets in pixels, used for CarPlay viewArea and safeArea declarations. */
data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

/**
 * One CarPlay view area within a display's pixel canvas. [dockEdge] maps to the /info
 * `viewAreaStatusBarEdge` value and decides where CarPlay draws its dock (app shortcuts, clock,
 * status): 1 = bottom, 2 = driver's side. Null leaves the edge to the iPhone (automatic).
 */
data class AirPlayViewArea(
    val widthPixels: Int,
    val heightPixels: Int,
    val originXPixels: Int = 0,
    val originYPixels: Int = 0,
    val dockEdge: Int? = null,
)

/** One display advertised to the phone in /info. */
data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,
    /**
     * Multiple view areas let CarPlay move between them (another dock edge) without reconnecting.
     * When null or empty, a single full-panel area is advertised exactly as before.
     */
    val viewAreas: List<AirPlayViewArea>? = null,
    val initialViewArea: Int = 0,
)

/** One OEM homescreen icon. */
data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

/**
 * CarPlay Ultra instrument theme advertised to the iPhone: the phone draws the native cluster
 * gauges for this theme, driven by the uiSync layout channel and the vehicle-state protocol.
 */
data class AirPlayThemeConfig(
    val assetIdentifier: String = ASSET_985,
    /** Video/HID target. The signed physical panel name is independent of this stream ID. */
    val mainDisplayUuid: String = "Center_Display",
    val clusterDisplayUuid: String = "Cluster_Display",
    val layoutId: String = "8BC9ABB1-CB20-595E-92BF-D8F099BF3515",
    val paletteId: String = "green",
    /**
     * zone id -> component id of the layout, as the theme package declares them (full UUIDs).
     *
     * Only the map zone is requested from the iPhone: its type 111 stream carries the live map
     * card, while the ring gauges around it are rendered by the head unit itself (the theme's
     * signed scene cannot be composited by the phone alone). This matches the reference Ultra
     * implementations, which send just the DCA_Map zone in `requestLayout`.
     */
    val activeComponents: Map<String, String> = mapOf(
        "BC653D68-76F1-5FC2-B2D5-2F1B78E72C90" to "5B5182A0-F0F6-5A8E-B108-D625D0FDC01B", // Zone1: DCA_Map
    ),
    /** 主题及兼容模式的中控面板名。普通主屏不绑定此主题面板。 */
    val mainPanelUid: String = "Center_Display",
) {
    companion object {
        const val ASSET_985 = "44C9FA31EC:985:19.0"
    }
}

/** Immutable accessory configuration consumed by the AirPlay session server. */
data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    val btMac: String,
    val sourceVersion: String,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    val rightHandDrive: Boolean = false,
    val port: Int = 7000,
    val entertainmentSampleRate: Int = 48000,
    val hevc: Boolean = false,
    val disableAudioOutput: Boolean = false,
    val microphone: Boolean = false,
    val wirelessAudio: Boolean = false,
    /** iOS 26/27 video in car ("CarPlay with AirPlay video"): the iPhone hands the car media to play. */
    val videoInCar: Boolean = false,
    val manufacturer: String = "Hplay",
    val model: String = "Hplay",
    val oemLabel: String = "Hplay",
    val icons: List<AirPlayIcon> = emptyList(),
    /** Non-null switches the cluster advertisement to the CarPlay Ultra native theme. */
    val theme: AirPlayThemeConfig? = null,
    /**
     * Whether the Ultra theme protocol (uiSync + vehicleStateProtocol) may be negotiated in SETUP.
     * When false but [theme] and [cluster] are set, the panel tree / display plugins are still
     * advertised (so the iPhone streams type 111) while the session stays in the classic
     * map-projection fallback: the phone draws its navigation map and the head unit overlays HUD.
     */
    val ultraThemeProtocol: Boolean = true,
    /**
     * Current head-unit night state, reported per display as `uiAppearanceMode` /
     * `mapAppearanceMode` (0 day, 1 night) alongside `uiAppearanceSetting` (=1, user-controlled),
     * matching LIVI's `livi-cp/src/info.rs`. Later changes go through the AirPlay night-mode event.
     */
    val nightMode: Boolean = false,
    /** Local index only; the wire declaration uses main.viewAreas and initialViewArea. */
    val mainWindowAreaIndex: Int? = null,
    /** Explicit experiment, never inferred from a plain 110 UUID or a previous transition. */
    val requestOrdinaryMain: Boolean = false,
    /** 只供下一次匹配的连接在首次显示协商时领取，不改变控制器的默认画布。 */
    val ultraRetry: UltraMainRetry? = null,
) {
    val ordinaryMain: Boolean get() = requestOrdinaryMain && ultraThemeProtocol && cluster != null &&
        mainWindowAreaIndex == null && theme?.mainDisplayUuid == AirPlayInfoPlist.MAIN_UUID &&
        theme.mainPanelUid == "Center_Display" && theme.clusterDisplayUuid == "Cluster_Display"

    // 普通主屏模式中，视频和 HID 用逻辑 UUID，只有 uiSync 的仪表插件用主题名。
    val mainPanelUid: String get() = if (ordinaryMain) AirPlayInfoPlist.MAIN_UUID
        else theme?.mainPanelUid ?: AirPlayInfoPlist.MAIN_UUID
    val clusterVideoUuid: String get() = if (ordinaryMain) AirPlayInfoPlist.ALT_UUID
        else theme?.clusterDisplayUuid ?: AirPlayInfoPlist.ALT_UUID

    /** Opt-in experiment. Keep the original full-window preset(s) and selected dock edge.
     * Append a theme-shaped starting area, then target the original preset on 110 only. */
    fun withMainWindowTransition(): AirPlayConfig {
        val panel = cluster ?: return this
        if (requestOrdinaryMain || !ultraThemeProtocol || theme?.mainDisplayUuid != AirPlayInfoPlist.MAIN_UUID ||
            theme.mainPanelUid != "Center_Display" || theme.clusterDisplayUuid != "Cluster_Display" ||
            mainWindowAreaIndex != null || main.viewArea != null ||
            (main.safeArea ?: AirPlayInsets()) != AirPlayInsets()
        ) return this
        val w = main.widthPixels
        val h = main.heightPixels
        if (w <= 0 || h <= 0 || panel.widthPixels <= 0 || panel.heightPixels <= 0) return this
        val start = AirPlayWindowAdaptation.fit(
            AirPlayWindowSize(panel.widthPixels, panel.heightPixels), AirPlayWindowSize(w, h),
        )
        if (start.width != w || h - start.height < 16 || start.height % 2 != 0) return this
        val full = main.viewAreas?.takeIf { it.isNotEmpty() } ?: listOf(AirPlayViewArea(w, h))
        val selected = full.getOrNull(main.initialViewArea) ?: return this
        if (full.any { it.widthPixels != w || it.heightPixels != h || it.originXPixels != 0 || it.originYPixels != 0 }) return this
        return copy(
            main = main.copy(viewAreas = full + selected.copy(heightPixels = start.height), initialViewArea = full.size),
            mainWindowAreaIndex = main.initialViewArea,
        )
    }
}
