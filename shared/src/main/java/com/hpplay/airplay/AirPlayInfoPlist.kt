package com.hpplay.airplay

/**
 * Builds the /info response the phone reads before it requests media streams.
 *
 * The declaration is complete on purpose: it must carry the display, audio formats/latencies,
 * CarPlay resource modes, and the HID input devices, otherwise the phone aborts the session.
 */
object AirPlayInfoPlist {
    const val MAIN_UUID = "b7e6c5a0-1111-4000-8000-000000000001"
    const val ALT_UUID = "b7e6c5a0-2222-4000-8000-000000000002"

    /**
     * viewAreaStatusBarEdge values, as CarPlay Simulator's StatusBarEdge (automatic, bottom, driver)
     * and as seen on a head unit with iOS: 1 puts the dock at the bottom, 2 on the driver's side.
     */
    const val DOCK_EDGE_BOTTOM = 1
    const val DOCK_EDGE_DRIVER_SIDE = 2

    private const val VIEW_AREA_ANIMATION_MILLIS = 300

    private const val APPEARANCE_SETTING_USER = 1
    private const val THEME_CENTER_UUID = "Center_Display"
    private const val THEME_CLUSTER_UUID = "Cluster_Display"
    private const val STREAM_TYPE_MAIN_SCREEN = 110
    private const val STREAM_TYPE_ALT_SCREEN = 111
    private const val DISPLAY_FEATURE_KNOBS = 0x02
    private const val DISPLAY_FEATURE_HIGH_FIDELITY_TOUCH = 0x08
    private const val CARPLAY_FEATURES = 0x615653aee2L
    private const val CARPLAY_AUDIO_FEATURES = 0x10004540a00L
    private val CARPLAY_FEATURES_NO_AUDIO = CARPLAY_FEATURES and CARPLAY_AUDIO_FEATURES.inv()

    private const val RESOURCE_SCREEN = 1
    private const val RESOURCE_AUDIO = 2
    private const val TRANSFER_TAKE = 1
    private const val PRIORITY_NICE_TO_HAVE = 100
    private const val CONSTRAINT_ANYTIME = 100

    fun build(
        config: AirPlayConfig,
        uiSyncOn: Boolean = false,
        vehicleStateOn: Boolean = false,
        vehicleStateInfo: Map<String, Any?>? = null,
        // null 是 SETUP 前的能力查询；false 表示手机没有同时接受两项显示能力。
        uiContextOn: Boolean? = null,
    ): Map<String, Any?> {
        val theme = config.theme
        val mainUuid = theme?.mainDisplayUuid ?: MAIN_UUID
        val clusterUuid = config.clusterVideoUuid
        val ordinary = config.ordinaryMain
        val alt = config.cluster?.takeUnless { ordinary && uiContextOn == false }
        val hasPanels = alt != null && (!ordinary || uiContextOn == null || uiSyncOn)
        val displays = arrayListOf(
            displayEntry(config.main, STREAM_TYPE_MAIN_SCREEN, mainUuid, theme != null, config.nightMode,
                indexed = ordinary && uiContextOn == true && uiSyncOn),
        )
        alt?.let {
            displays.add(displayEntry(it, STREAM_TYPE_ALT_SCREEN, clusterUuid, theme != null, config.nightMode,
                areaId = theme?.clusterDisplayUuid ?: clusterUuid))
        }

        val info = linkedMapOf<String, Any?>(
            "sourceVersion" to config.sourceVersion,
            "features" to if (config.disableAudioOutput) CARPLAY_FEATURES_NO_AUDIO else CARPLAY_FEATURES,
            "statusFlags" to 4L,
            "model" to config.model,
            "manufacturer" to config.manufacturer,
            "deviceID" to config.deviceId,
            "bluetoothIDs" to listOf(config.btMac),
            "name" to config.deviceName,
            "rightHandDrive" to config.rightHandDrive,
            "keepAliveLowPower" to false,
            "keepAliveSendStatsAsBody" to false,
            "modes" to modes(),
        )
        if (!config.disableAudioOutput) {
            info["audioLatencies"] = audioLatencies()
            info["audioFormats"] = audioFormats(
                config.entertainmentSampleRate,
                config.microphone,
                config.wirelessAudio,
            )
        }
        // Keep the legacy feature list stable. Ultra capabilities are negotiated in SETUP and
        // described by a later /info; advertising them here makes some CarKit versions reject the
        // initial display tree before Ultra negotiation has even happened.
        info["extendedFeatures"] = listOf("vocoderInfo", "enhancedRequestCarUI")
        info["displays"] = displays
        // 参考 xcertplay iAP2-rewrite 662e9c13：主屏不挂主题插件，只有仪表插件管理 111。
        if (theme != null && hasPanels) {
            info["displayPanels"] = listOf(
                panelEntry(displays[0], config.mainPanelUid, ordinary, pluginUid = null),
                panelEntry(displays[1], clusterUuid, ordinary, pluginUid = theme.clusterDisplayUuid),
            )
        }
        if (ordinary && uiContextOn == true) {
            info["uiContextLastOnDisplayURLs"] = emptyList<String>()
            info["uiContextNowOnDisplayURLs"] = listOfNotNull(config.main.initialUrl)
        }
        val hidDevices = arrayListOf(
            AirPlayHid.touchHidDevice(config.main.widthPixels, config.main.heightPixels, mainUuid),
            AirPlayHid.knobHidDevice(mainUuid),
            AirPlayHid.mediaHidDevice(mainUuid),
            AirPlayHid.telephonyHidDevice(mainUuid),
        )
        if (theme != null && hasPanels && config.ultraThemeProtocol) {
            hidDevices.add(AirPlayHid.clusterKnobHidDevice(clusterUuid))
        }
        info["hidDevices"] = hidDevices
        if (theme != null) {
            if (uiSyncOn && (!ordinary || hasPanels)) info["uiSyncInfo"] = emptyMap<String, Any?>()
            if (vehicleStateOn && vehicleStateInfo != null) {
                info["vehicleStateProtocolInfo"] = vehicleStateInfo
            }
        }
        if (config.icons.isNotEmpty()) {
            info["oemIconVisible"] = true
            info["oemIconLabel"] = config.oemLabel
            info["oemIcons"] = config.icons.map { icon ->
                linkedMapOf(
                    "imageData" to icon.data,
                    "widthPixels" to icon.widthPixels,
                    "heightPixels" to icon.heightPixels,
                    "prerendered" to true,
                )
            }
        }
        if (config.hevc) info["hevcInfo"] = emptyMap<String, Any?>()
        if (config.videoInCar) {
            // The iPhone tears down a session that enables videoPlayback without this key.
            info["videoPlaybackInfo"] = VideoInCar.info(features(config), VideoInCar.allowed)
        }
        return info
    }

    /** The legacy AirPlay feature bitfield advertised in /info. */
    fun features(config: AirPlayConfig): Long =
        if (config.disableAudioOutput) CARPLAY_FEATURES_NO_AUDIO else CARPLAY_FEATURES

    private fun resource(resourceId: Int): Map<String, Any?> = linkedMapOf(
        "resourceID" to resourceId,
        "transferType" to TRANSFER_TAKE,
        "transferPriority" to PRIORITY_NICE_TO_HAVE,
        "takeConstraint" to CONSTRAINT_ANYTIME,
        "borrowConstraint" to CONSTRAINT_ANYTIME,
        "unborrowConstraint" to CONSTRAINT_ANYTIME,
    )

    private fun modes(): Map<String, Any?> = linkedMapOf(
        "resources" to listOf(resource(RESOURCE_SCREEN), resource(RESOURCE_AUDIO)),
        "appStates" to listOf(
            linkedMapOf("appStateID" to 2, "state" to false),
            linkedMapOf("appStateID" to 1, "speechMode" to -1),
            linkedMapOf("appStateID" to 3, "state" to false),
        ),
    )

    private fun audioLatencies(): List<Map<String, Any?>> {
        fun base(type: Int, audioType: String? = null): Map<String, Any?> {
            val entry = linkedMapOf<String, Any?>(
                "type" to type,
                "inputLatencyMicros" to 0L,
                "outputLatencyMicros" to 0L,
            )
            if (audioType != null) entry["audioType"] = audioType
            return entry
        }
        return listOf(
            base(100), base(100, "default"), base(100, "media"), base(100, "telephony"),
            base(100, "speechRecognition"), base(100, "alert"), base(101), base(101, "default"),
            base(102, "default"),
        )
    }

    private fun audioFormats(
        entertainmentRate: Int,
        microphone: Boolean,
        wirelessAudio: Boolean,
    ): List<Map<String, Any?>> {
        fun format(type: Int, audioType: String, outputFormats: Int, inputFormats: Int? = null): Map<String, Any?> {
            val entry = linkedMapOf<String, Any?>(
                "type" to type,
                "audioType" to audioType,
                "audioOutputFormats" to outputFormats,
            )
            if (inputFormats != null) entry["audioInputFormats"] = inputFormats
            return entry
        }

        val is48 = entertainmentRate == 48000
        val pcmVoice = 0x3fc
        val pcm = pcmVoice or (if (is48) 0xc000 else 0xc00)
        val pcmMono = 0x154 or (if (is48) 0x4000 else 0x400)
        // Wired CarPlay uses PCM for the low-latency streams. Keep Opus for wireless sessions.
        val opus = if (wirelessAudio) 0x70000000 else 0
        val aacLc = if (is48) 0x800000 else 0x400000
        val pcmInput = if (microphone) pcmMono else null
        val input = if (microphone) pcmMono or opus else null

        return listOf(
            format(100, "compatibility", pcm, pcmInput),
            format(101, "compatibility", pcm),
            format(100, "default", pcm or opus, input),
            format(100, "alert", pcm or opus),
            format(100, "media", pcm),
            format(100, "telephony", pcmMono or opus, input),
            format(100, "speechRecognition", pcmMono or opus, input),
            format(101, "default", pcm or opus),
            format(102, "media", aacLc),
        )
    }

    private fun displayEntry(
        display: AirPlayDisplayConfig,
        type: Int,
        uuid: String,
        themed: Boolean = false,
        night: Boolean = false,
        areaId: String = uuid,
        indexed: Boolean = false,
    ): Map<String, Any?> {
        val widthPhysical = AirPlayDisplaySettings.sanitizeReportedPhysicalMm(
            display.widthPhysicalMm ?: AirPlayDisplaySettings.DEFAULT_WIDTH_PHYSICAL_MM,
        )
        val heightPhysical = AirPlayDisplaySettings.sanitizeReportedPhysicalMm(
            display.heightPhysicalMm
                ?: Math.round(
                    widthPhysical * display.heightPixels.toDouble() / display.widthPixels,
                ).toInt(),
        )
        val fps = AirPlayDisplaySettings.sanitizeFps(display.fps)

        val entry = linkedMapOf<String, Any?>(
            "uuid" to uuid,
            "type" to type,
            "maxFPS" to fps,
            "widthPixels" to display.widthPixels,
            "heightPixels" to display.heightPixels,
            "widthPhysical" to widthPhysical,
            "heightPhysical" to heightPhysical,
            "features" to (DISPLAY_FEATURE_HIGH_FIDELITY_TOUCH or DISPLAY_FEATURE_KNOBS),
            "primaryInputDevice" to display.primaryInputDevice,
            // Apple's Ultra theme agent (44C9FA31EC) requires cornerMasks = false; sending true
            // or omitting the key can wedge the iOS Ultra UI agent and time out every reconnect.
            "cornerMasks" to false,
            "adjacentViewAreas" to emptyList<Any>(),
            // Initial day/night appearance per display (LIVI info.rs): mode 0 = day, 1 = night;
            // setting 1 = user (the head unit decides day/night and pushes later changes).
            "uiAppearanceMode" to if (night) 1 else 0,
            "uiAppearanceSetting" to APPEARANCE_SETTING_USER,
            "mapAppearanceMode" to if (night) 1 else 0,
            "mapAppearanceSetting" to APPEARANCE_SETTING_USER,
        )

        // Several areas let CarPlay move between them (another dock edge) with updateViewArea,
        // without reconnecting. A display with no custom areas advertises one full-panel area.
        val areas = display.viewAreas?.takeIf { it.isNotEmpty() }
        if (indexed) {
            entry["widthPixelsMax"] = display.widthPixels
            entry["heightPixelsMax"] = display.heightPixels
        }
        entry["viewAreas"] = (areas ?: listOf(null)).mapIndexed { index, area ->
            val view = areaDict(display, area, areaId, themed)
            if (!indexed) view else view + mapOf("viewAreaIndex" to index, "viewAreaStatusBarEdge" to (area?.dockEdge ?: 0))
        }
        entry["initialViewArea"] = if (areas == null) 0 else display.initialViewArea.coerceIn(0, areas.lastIndex)
        if (areas != null && areas.size > 1) entry["viewAreaTransitionControl"] = true
        if (display.initialUrl != null) entry["initialURL"] = display.initialUrl
        return entry
    }

    /** 已经解码出全尺寸纯色帧时，单独请求关键帧可能只会重复同一张空白画面。 */
    internal fun mainRecoveryCommands(config: AirPlayConfig, viewAreas: Boolean): List<Map<String, Any?>> {
        if (!config.ordinaryMain) return emptyList()
        if (!viewAreas) return listOf(mainScreenKeyFrameCommand())
        val display = displayEntry(config.main, STREAM_TYPE_MAIN_SCREEN, MAIN_UUID,
            themed = true, night = config.nightMode, indexed = true)
        val areas = display.getValue("viewAreas") as List<*>
        return listOf(
            linkedMapOf("type" to "updateDisplayInfo", "params" to display),
            viewAreaCommand(display.getValue("initialViewArea") as Int, areas.size),
            mainScreenKeyFrameCommand(),
        )
    }

    private fun panelEntry(
        display: Map<String, Any?>, panelUid: String, ordinary: Boolean, pluginUid: String?,
    ): Map<String, Any?> {
        val uuid = display.getValue("uuid") as String
        val streams = listOf(linkedMapOf("originXPixels" to 0, "originYPixels" to 0, "uuid" to uuid, "zIndex" to 0))
        val properties = when {
            display["type"] == STREAM_TYPE_MAIN_SCREEN -> if (ordinary) listOf("CarPlay") else emptyList()
            ordinary -> listOf("Instrument Cluster", "Map", "showsInstruments")
            else -> listOf("showsInstruments")
        }
        return linkedMapOf<String, Any?>(
            "uid" to panelUid,
            "widthPixels" to display["widthPixels"],
            "heightPixels" to display["heightPixels"],
            "widthPhysical" to display["widthPhysical"],
            "heightPhysical" to display["heightPhysical"],
            "properties" to properties,
            "initialVideoStreams" to streams,
        ).apply {
            if (pluginUid != null) {
                // 保留兼容配置和地图直投已使用的 videoStreams 字符串数组。
                val binding = if (ordinary) "managedVideoStreams" to streams else "videoStreams" to listOf(uuid)
                put("displayPlugins", listOf(linkedMapOf("uid" to pluginUid, binding)))
            }
        }
    }

    /**
     * updateViewArea for the main screen: asks the iPhone to switch to view area [index]. Some iPhone
     * versions only act on it with an animation duration and the adjacent areas, which is what
     * CarPlaySDK's ViewAreaUpdate carries.
     */
    fun viewAreaCommand(index: Int, areaCount: Int): Map<String, Any?> = linkedMapOf(
        "type" to "updateViewArea",
        "params" to linkedMapOf(
            "uuid" to MAIN_UUID,
            "viewAreaIndex" to index,
            "animationDurationMillis" to VIEW_AREA_ANIMATION_MILLIS,
            "adjacentViewAreas" to (0 until areaCount).filter { it != index },
        ),
    )

    private fun areaDict(
        display: AirPlayDisplayConfig,
        area: AirPlayViewArea?,
        uuid: String,
        themed: Boolean,
    ): Map<String, Any?> {
        // The session SETUP response enables "viewAreas", so /info must always describe one.
        // A display without custom insets uses the full panel for both the view and safe areas; an
        // explicit area replaces the display's view insets and clips its safe area.
        val width = display.widthPixels
        val height = display.heightPixels
        val view = area?.let {
            AirPlayInsets(top = it.originYPixels, bottom = height - it.originYPixels - it.heightPixels,
                left = it.originXPixels, right = width - it.originXPixels - it.widthPixels)
        } ?: display.viewArea ?: AirPlayInsets()
        val result = linkedMapOf<String, Any?>(
            "widthPixels" to (width - view.left - view.right),
            "heightPixels" to (height - view.top - view.bottom),
            "originXPixels" to view.left,
            "originYPixels" to view.top,
        )
        area?.dockEdge?.let { result["viewAreaStatusBarEdge"] = it }
        // Canonical Ultra keys (LIVI info.rs): every view area declares both flags; the iPhone
        // Ultra agent expects them on the Center_Display / Cluster_Display panels.
        result["viewAreaTransitionControl"] = false
        result["viewAreaSupportsFocusTransfer"] = false
        val canonical = themed && (uuid == THEME_CENTER_UUID || uuid == THEME_CLUSTER_UUID)
        result["safeArea"] = if (canonical) {
            // Full-rectangle safe area without user insets, as LIVI reports: Center_Display adds
            // drawUIOutsideSafeArea = false, Cluster_Display omits the flag entirely.
            linkedMapOf<String, Any?>(
                "widthPixels" to width,
                "heightPixels" to height,
                "originXPixels" to 0,
                "originYPixels" to 0,
            ).apply {
                if (uuid == THEME_CENTER_UUID) this["drawUIOutsideSafeArea"] = false
            }
        } else {
            val displaySafe = display.safeArea ?: AirPlayInsets()
            val safe = if (area == null) displaySafe else AirPlayInsets(
                top = maxOf(displaySafe.top, view.top),
                bottom = maxOf(displaySafe.bottom, view.bottom),
                left = maxOf(displaySafe.left, view.left),
                right = maxOf(displaySafe.right, view.right),
            )
            linkedMapOf<String, Any?>(
                "widthPixels" to (width - safe.left - safe.right),
                "heightPixels" to (height - safe.top - safe.bottom),
                "originXPixels" to safe.left,
                "originYPixels" to safe.top,
                "drawUIOutsideSafeArea" to (display.safeAreaDrawOutside ?: true),
            )
        }
        return result
    }
}
