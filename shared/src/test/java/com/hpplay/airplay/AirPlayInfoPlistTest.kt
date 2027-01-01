package com.hpplay.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayInfoPlistTest {
    private fun adaptiveConfig() = AirPlayConfig(
        "test", "02:00:00:00:00:02", "02:00:00:00:00:01", "950.7.1",
        main = AirPlayDisplayConfig(1920, 1080), cluster = AirPlayDisplayConfig(1920, 720),
        theme = AirPlayThemeConfig(mainDisplayUuid = AirPlayInfoPlist.MAIN_UUID),
    )

    @Test fun ordinaryMainUsesWindowAndOnlyTheClusterOwnsAThemePlugin() {
        val main = AirPlayInfoPlist.MAIN_UUID
        val alt = AirPlayInfoPlist.ALT_UUID
        for ((w, h) in listOf(1920 to 1080, 960 to 720, 854 to 480)) {
            val config = adaptiveConfig().copy(main = AirPlayDisplayConfig(w, h), requestOrdinaryMain = true)
            assertTrue(config.ordinaryMain)
            assertTrue(config === config.withMainWindowTransition())
            val ordinary = AirPlayInfoPlist.build(config.copy(theme = null, cluster = null))
            for (ready in listOf(false, true)) {
                val info = AirPlayInfoPlist.build(config, ready, ready, emptyMap())
                val displays = info["displays"] as List<*>
                assertEquals((ordinary["displays"] as List<*>).single(), displays.first())
                assertEquals(listOf(main, alt), displays.map { (it as Map<*, *>)["uuid"] })
                val panels = info["displayPanels"] as List<*>
                assertEquals(listOf(main, alt), panels.map { (it as Map<*, *>)["uid"] })
                val center = panels.first() as Map<*, *>
                val cluster = panels.last() as Map<*, *>
                assertEquals(listOf("CarPlay"), center["properties"])
                assertFalse(center.containsKey("displayPlugins"))
                assertEquals(w, center["widthPixels"])
                assertEquals(h, center["heightPixels"])
                assertEquals(1920, cluster["widthPixels"])
                assertEquals(720, cluster["heightPixels"])
                assertEquals(listOf("Instrument Cluster", "Map", "showsInstruments"), cluster["properties"])
                for (panel in listOf(center, cluster)) {
                    assertEquals(listOf(mapOf("uuid" to panel["uid"], "originXPixels" to 0, "originYPixels" to 0,
                        "zIndex" to 0)), panel["initialVideoStreams"])
                }
                val plugin = (cluster["displayPlugins"] as List<*>).single() as Map<*, *>
                assertEquals("Cluster_Display", plugin["uid"])
                assertEquals(cluster["initialVideoStreams"], plugin["managedVideoStreams"])
                assertFalse(plugin.containsKey("videoStreams"))
                assertEquals(List(4) { main } + alt, (info["hidDevices"] as List<*>).map { (it as Map<*, *>)["displayUUID"] })
                assertEquals(ready, "uiSyncInfo" in info && "vehicleStateProtocolInfo" in info)
            }
        }
    }

    @Test fun negotiatedOrdinaryMainNamesItsFullWindowAndEverySelectableDock() {
        val base = adaptiveConfig().copy(requestOrdinaryMain = true)
        for (display in listOf(base.main, base.main.copy(initialViewArea = 1,
            viewAreas = listOf(1, 2).map { AirPlayViewArea(1920, 1080, dockEdge = it) }))) {
            val config = base.copy(main = display)
            val info = AirPlayInfoPlist.build(config, uiSyncOn = true, uiContextOn = true)
            val displays = info["displays"] as List<*>
            val main = displays[0] as Map<*, *>
            assertEquals(1920, main["widthPixelsMax"])
            assertEquals(1080, main["heightPixelsMax"])
            assertEquals(display.initialViewArea, main["initialViewArea"])
            val views = main["viewAreas"] as List<*>
            assertEquals(display.viewAreas?.size ?: 1, views.size)
            views.forEachIndexed { i, area ->
                val view = area as Map<*, *>
                assertEquals(i, view["viewAreaIndex"])
                assertEquals(1080, view["heightPixels"])
                assertEquals(1080, (view["safeArea"] as Map<*, *>)["heightPixels"])
                assertEquals(display.viewAreas?.get(i)?.dockEdge ?: 0, view["viewAreaStatusBarEdge"])
            }
            assertFalse("widthPixelsMax" in (displays[1] as Map<*, *>))
            val recovery = AirPlayInfoPlist.mainRecoveryCommands(config, true)
            assertEquals(listOf("updateDisplayInfo", "updateViewArea", "forceKeyFrame"), recovery.map { it["type"] })
            assertEquals(main, recovery.first()["params"])
            val params = recovery[1]["params"] as Map<*, *>
            assertEquals(AirPlayInfoPlist.MAIN_UUID, params["uuid"])
            assertEquals(display.initialViewArea, params["viewAreaIndex"])
            assertEquals(listOf(mainScreenKeyFrameCommand()), AirPlayInfoPlist.mainRecoveryCommands(config, false))
            assertTrue(AirPlayInfoPlist.mainRecoveryCommands(config.copy(requestOrdinaryMain = false), true).isEmpty())
            val legacy = AirPlayInfoPlist.build(config.copy(requestOrdinaryMain = false), uiSyncOn = true)
            assertFalse("widthPixelsMax" in ((legacy["displays"] as List<*>).first() as Map<*, *>))
        }
    }

    @Test fun signedVehicleLimitsAndHighBitTimestampsRemainIntegers() {
        for (value in listOf(-1L, -128L, Long.MIN_VALUE, Long.MIN_VALUE + 12345)) {
            val wire = BplistCodec.encode(value)
            assertEquals(0x13, wire[8].toInt())
            assertEquals(value, BplistCodec.decode(wire))
        }
        assertEquals(-1.0, BplistCodec.decode(BplistCodec.encode(-1.0)))
    }

    @Test fun ordinaryExperimentCannotLeakIntoLegacyOrTransitionConfigurations() {
        val base = adaptiveConfig()
        for (other in listOf(base.copy(cluster = null), base.copy(theme = null), base.copy(ultraThemeProtocol = false),
            base.copy(theme = AirPlayThemeConfig()), base.withMainWindowTransition())) {
            val trial = other.copy(requestOrdinaryMain = true)
            assertFalse(trial.ordinaryMain)
            assertArrayEquals(BplistCodec.encode(AirPlayInfoPlist.build(other)), BplistCodec.encode(AirPlayInfoPlist.build(trial)))
        }
    }

    @Test fun adaptiveMainAlreadyMatchesOrdinaryMainAndTransitionLeavesClusterUnchanged() {
        val base = adaptiveConfig()
        val ordinary = AirPlayInfoPlist.build(base.copy(theme = null, cluster = null))
        val adaptive = AirPlayInfoPlist.build(base)
        val experiment = AirPlayInfoPlist.build(base.withMainWindowTransition())
        fun displays(info: Map<String, Any?>) = info["displays"] as List<*>
        assertEquals(displays(ordinary).single(), displays(adaptive).first())
        assertEquals(displays(adaptive).last(), displays(experiment).last())
        assertEquals(adaptive["displayPanels"], experiment["displayPanels"])
        val main = displays(experiment).first() as Map<*, *>
        assertEquals(1, main["initialViewArea"])
        assertEquals(true, main["viewAreaTransitionControl"])
        val areas = main["viewAreas"] as List<*>
        assertEquals(2, areas.size)
        for ((i, height) in listOf(1080, 720).withIndex()) {
            val area = areas[i] as Map<*, *>
            assertEquals(1920, area["widthPixels"])
            assertEquals(height, area["heightPixels"])
            assertEquals(height, (area["safeArea"] as Map<*, *>)["heightPixels"])
        }
    }

    @Test fun transitionDoesNotAlterCompatibilityMapcastSingleOrCustomInsets() {
        val c = adaptiveConfig()
        for (other in listOf(c.copy(theme = null, cluster = null), c.copy(ultraThemeProtocol = false),
            c.copy(theme = AirPlayThemeConfig()), c.copy(main = c.main.copy(heightPixels = 720)),
            c.copy(main = c.main.copy(safeArea = AirPlayInsets(bottom = 40))),
            c.copy(main = c.main.copy(viewAreas = listOf(AirPlayViewArea(960, 720)))))) {
            assertTrue(other === other.withMainWindowTransition())
        }
    }

    @Test fun transitionTargetsSelectedDockExactlyOnceAndOnlyAfterConfirmedStartingArea() {
        val c = adaptiveConfig()
        val dock = listOf(1, 2).map { AirPlayViewArea(1920, 1080, dockEdge = it) }
        val config = c.copy(main = c.main.copy(viewAreas = dock, initialViewArea = 1)).withMainWindowTransition()
        assertEquals(2, config.main.initialViewArea)
        assertEquals(2, config.main.viewAreas!!.last().dockEdge)
        val transition = MainWindowTransition(config)
        val window = AirPlayWindowSize(1920, 1080)
        val start = ScreenViewArea(window, 0, 0, AirPlayWindowSize(1920, 720))
        val full = start.copy(content = window)
        assertFalse(MainWindowTransition(c).enabled)
        assertEquals(null, transition.claim(null, true, 1))
        assertEquals(null, transition.claim(full, true, 1))
        assertEquals(null, transition.claim(start, false, 1))
        assertEquals(null, transition.claim(start.copy(y = 180), true, 1))
        val params = transition.claim(start, true, 7)!!["params"] as Map<*, *>
        assertEquals(AirPlayInfoPlist.MAIN_UUID, params["uuid"])
        assertEquals(1, params["viewAreaIndex"])
        assertEquals(listOf(0, 2), params["adjacentViewAreas"])
        assertEquals(null, transition.claim(start, true, 8))
        fun response(seq: Int) = RtspMessage.parseMessages("RTSP/1.0 200 OK\r\nCSeq: $seq\r\n\r\n".toByteArray()).messages.single()
        assertEquals(null, transition.response(response(6)))
        assertEquals(200, transition.response(response(7)))
        assertEquals(null, transition.response(response(7)))
        assertFalse(transition.fullWindow(start))
        assertFalse(transition.fullWindow(null))
        assertTrue(transition.fullWindow(full))
    }

    @Test
    fun defaultDisplayIncludesFullViewAndSafeAreas() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
            ),
        )

        val display = (info["displays"] as List<*>).single() as Map<*, *>
        val view = (display["viewAreas"] as List<*>).single() as Map<*, *>
        val safe = view["safeArea"] as Map<*, *>
        assertEquals(0, display["initialViewArea"])
        assertEquals(1280, view["widthPixels"])
        assertEquals(720, view["heightPixels"])
        assertEquals(0, view["originXPixels"])
        assertEquals(0, view["originYPixels"])
        assertEquals(1, display["primaryInputDevice"])
        assertNotNull(safe)
        assertEquals(1280, safe["widthPixels"])
        assertEquals(720, safe["heightPixels"])
        assertEquals(true, safe["drawUIOutsideSafeArea"])
    }

    @Test
    fun hevcCapabilityIsAdvertisedOnlyWhenEnabled() {
        val base = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "366.0",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
        )

        assertFalse(AirPlayInfoPlist.build(base).containsKey("hevcInfo"))
        assertTrue(AirPlayInfoPlist.build(base.copy(hevc = true)).containsKey("hevcInfo"))
    }

    @Test
    fun drivingSideAndDisplayValuesAreAdvertised() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(
                    widthPixels = 1280,
                    heightPixels = 720,
                    fps = 37,
                    widthPhysicalMm = 125,
                ),
                rightHandDrive = true,
                manufacturer = "Example",
                model = "HeadUnit",
            ),
        )

        val display = (info["displays"] as List<*>).single() as Map<*, *>
        assertEquals(true, info["rightHandDrive"])
        assertEquals("Example", info["manufacturer"])
        assertEquals("HeadUnit", info["model"])
        assertEquals(35, display["maxFPS"])
        assertEquals(125, display["widthPhysical"])
        assertEquals(70, display["heightPhysical"])
    }

    @Test
    fun squareOemIconIsAdvertisedWithItsOriginalBytes() {
        val iconBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
                icons = listOf(AirPlayIcon(1, 1, iconBytes)),
                oemLabel = "Hplay",
            ),
        )

        val icon = (info["oemIcons"] as List<*>).single() as Map<*, *>
        assertEquals(true, info["oemIconVisible"])
        assertEquals("Hplay", info["oemIconLabel"])
        assertEquals(1, icon["widthPixels"])
        assertEquals(1, icon["heightPixels"])
        assertTrue((icon["imageData"] as ByteArray).contentEquals(iconBytes))
    }

    @Test
    fun safeAreaInsetsReachTheAirPlayViewArea() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(
                    widthPixels = 960,
                    heightPixels = 540,
                    safeArea = AirPlayInsets(top = 10, bottom = 15, left = 20, right = 25),
                    safeAreaDrawOutside = false,
                ),
            ),
        )

        val display = (info["displays"] as List<*>).single() as Map<*, *>
        val view = (display["viewAreas"] as List<*>).single() as Map<*, *>
        val safe = view["safeArea"] as Map<*, *>
        assertEquals(915, safe["widthPixels"])
        assertEquals(515, safe["heightPixels"])
        assertEquals(20, safe["originXPixels"])
        assertEquals(10, safe["originYPixels"])
        assertEquals(false, safe["drawUIOutsideSafeArea"])
    }

    @Test
    fun reportedSafeAreaUsesActivityMappingAndEvenAlignment() {
        val fullHdInsets = AirPlaySafeArea.toInsets(
            mapping = SafeAreaRect(left = 0, top = 0, right = 1920, bottom = 975),
            activityWidthPixels = 1920,
            activityHeightPixels = 1080,
            displayWidthPixels = 1920,
            displayHeightPixels = 1080,
        )
        val compactInsets = AirPlaySafeArea.toInsets(
            mapping = SafeAreaRect(left = 34, top = 75, right = 734, bottom = 725),
            activityWidthPixels = 768,
            activityHeightPixels = 800,
            displayWidthPixels = 768,
            displayHeightPixels = 800,
        )

        fun safeArea(
            widthPixels: Int,
            heightPixels: Int,
            insets: AirPlayInsets,
        ): Map<*, *> {
            val info = AirPlayInfoPlist.build(
                AirPlayConfig(
                    deviceName = "test",
                    deviceId = "02:00:00:00:00:02",
                    btMac = "02:00:00:00:00:02",
                    sourceVersion = "366.0",
                    main = AirPlayDisplayConfig(
                        widthPixels = widthPixels,
                        heightPixels = heightPixels,
                        safeArea = insets,
                    ),
                ),
            )
            val display = (info["displays"] as List<*>).single() as Map<*, *>
            val view = (display["viewAreas"] as List<*>).single() as Map<*, *>
            return view["safeArea"] as Map<*, *>
        }

        val fullHd = safeArea(1920, 1080, fullHdInsets)
        val compact = safeArea(768, 800, compactInsets)

        assertEquals(1920, fullHd["widthPixels"])
        assertEquals(976, fullHd["heightPixels"])
        assertEquals(700, compact["widthPixels"])
        assertEquals(650, compact["heightPixels"])
        assertEquals(34, compact["originXPixels"])
        assertEquals(75, compact["originYPixels"])
    }

    @Test
    fun microphoneInputsAreAdvertisedOnlyWhenEnabled() {
        val base = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "366.0",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
        )

        fun telephony(info: Map<String, Any?>): Map<*, *> =
            (info["audioFormats"] as List<*>)
                .map { it as Map<*, *> }
                .single { it["audioType"] == "telephony" }

        fun defaultAudio(info: Map<String, Any?>): Map<*, *> =
            (info["audioFormats"] as List<*>)
                .map { it as Map<*, *> }
                .single { it["type"] == 100 && it["audioType"] == "default" }

        assertFalse(telephony(AirPlayInfoPlist.build(base)).containsKey("audioInputFormats"))
        assertTrue(
            telephony(AirPlayInfoPlist.build(base.copy(microphone = true)))
                .containsKey("audioInputFormats"),
        )
        assertEquals(
            0x4154,
            defaultAudio(AirPlayInfoPlist.build(base.copy(microphone = true)))["audioInputFormats"],
        )
        assertEquals(
            0x4154,
            telephony(AirPlayInfoPlist.build(base.copy(microphone = true)))["audioInputFormats"],
        )
        assertEquals(
            0x70004154,
            defaultAudio(AirPlayInfoPlist.build(base.copy(microphone = true, wirelessAudio = true)))["audioInputFormats"],
        )
    }

    @Test
    fun wiredMainAudioAdvertisesOnlyPcmAndWirelessKeepsOpus() {
        val base = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "366.0",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
        )
        fun defaultOutput(config: AirPlayConfig): Int =
            (AirPlayInfoPlist.build(config)["audioFormats"] as List<*>)
                .map { it as Map<*, *> }
                .single { it["type"] == 100 && it["audioType"] == "default" }["audioOutputFormats"] as Int

        assertEquals(0xc3fc, defaultOutput(base))
        assertEquals(0x7000c3fc, defaultOutput(base.copy(wirelessAudio = true)))
    }

    @Test
    fun mainAltAndHighAudioStreamsAreDeclared() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
            ),
        )

        val types = (info["audioFormats"] as List<*>)
            .map { (it as Map<*, *>)["type"] }
            .toSet()
        assertEquals(setOf(100, 101, 102), types)
    }

    @Test
    fun fixedDockEdgeAdvertisesTwoFullScreenAreasWithStatusBarEdge() {
        val areas = listOf(
            AirPlayViewArea(1920, 1080, dockEdge = AirPlayInfoPlist.DOCK_EDGE_BOTTOM),
            AirPlayViewArea(1920, 1080, dockEdge = AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE),
        )
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(
                    widthPixels = 1920,
                    heightPixels = 1080,
                    viewAreas = areas,
                    initialViewArea = 0,
                ),
            ),
        )
        val display = (info["displays"] as List<*>).single() as Map<*, *>
        val viewAreas = display["viewAreas"] as List<*>
        assertEquals(2, viewAreas.size)
        assertEquals(0, display["initialViewArea"])
        assertEquals(true, display["viewAreaTransitionControl"])
        val bottom = viewAreas[0] as Map<*, *>
        val driver = viewAreas[1] as Map<*, *>
        assertEquals(AirPlayInfoPlist.DOCK_EDGE_BOTTOM, bottom["viewAreaStatusBarEdge"])
        assertEquals(AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE, driver["viewAreaStatusBarEdge"])
        assertEquals(1920, bottom["widthPixels"])
        assertEquals(1080, bottom["heightPixels"])
    }

    @Test
    fun automaticDockAdvertisesSingleAreaWithoutStatusBarEdge() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 1080, viewAreas = null),
            ),
        )
        val display = (info["displays"] as List<*>).single() as Map<*, *>
        val view = (display["viewAreas"] as List<*>).single() as Map<*, *>
        assertFalse(view.containsKey("viewAreaStatusBarEdge"))
        assertFalse(display.containsKey("viewAreaTransitionControl"))
    }

    @Test
    fun viewAreaCommandTargetsMainUuidAndAdjacentAreas() {
        val command = AirPlayInfoPlist.viewAreaCommand(index = 1, areaCount = 2)
        assertEquals("updateViewArea", command["type"])
        @Suppress("UNCHECKED_CAST")
        val params = command["params"] as Map<String, Any?>
        assertEquals(AirPlayInfoPlist.MAIN_UUID, params["uuid"])
        assertEquals(1, params["viewAreaIndex"])
        assertEquals(listOf(0), params["adjacentViewAreas"])
    }

    @Test
    fun wulingUltraClusterIsAdvertisedAsSecondType111Display() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720, fps = 60),
                cluster = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 480, fps = 30),
            ),
        )
        val displays = info["displays"] as List<*>
        assertEquals(2, displays.size)
        val main = displays[0] as Map<*, *>
        val cluster = displays[1] as Map<*, *>
        assertEquals(110, main["type"])
        assertEquals(AirPlayInfoPlist.MAIN_UUID, main["uuid"])
        assertEquals(111, cluster["type"])
        assertEquals(AirPlayInfoPlist.ALT_UUID, cluster["uuid"])
        assertEquals(1280, cluster["widthPixels"])
        assertEquals(480, cluster["heightPixels"])
        assertEquals(30, cluster["maxFPS"])
        val area = (cluster["viewAreas"] as List<*>).single() as Map<*, *>
        assertEquals(1280, area["widthPixels"])
        assertEquals(480, area["heightPixels"])
        assertEquals(null, info["displayPanels"])
        assertEquals(null, info["altScreenSuggestUIURLs"])
        assertEquals(listOf("vocoderInfo", "enhancedRequestCarUI"), info["extendedFeatures"])
    }

    @Test
    fun ultraThemeAdvertisesThemeDisplaysAndPlugins() {
        val theme = AirPlayThemeConfig()
        val config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "950.7.1",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720, fps = 60),
            cluster = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 480, fps = 30),
            theme = theme,
        )
        // The modern panel tree is part of the initial /info so CarKit sees the theme plugin
        // before deciding its SETUP features; capability descriptions wait for negotiation.
        val before = AirPlayInfoPlist.build(config)
        assertEquals(null, before["uiSyncInfo"])
        assertEquals(null, before["vehicleStateProtocolInfo"])
        assertNotNull(before["displayPanels"])
        assertEquals(null, before["altScreenSuggestUIURLs"])
        val displays = before["displays"] as List<*>
        val mainDisplay = displays[0] as Map<*, *>
        val clusterDisplay = displays[1] as Map<*, *>
        assertEquals("Center_Display", mainDisplay["uuid"])
        assertEquals("Cluster_Display", clusterDisplay["uuid"])
        assertFalse(mainDisplay.containsKey("uid"))
        assertFalse(clusterDisplay.containsKey("properties"))
        assertFalse(clusterDisplay.containsKey("displayPlugins"))
        assertEquals(listOf("vocoderInfo", "enhancedRequestCarUI"), before["extendedFeatures"])

        val uiSyncOnly = AirPlayInfoPlist.build(config, uiSyncOn = true)
        assertEquals(emptyMap<String, Any?>(), uiSyncOnly["uiSyncInfo"])
        assertNotNull(uiSyncOnly["displayPanels"])

        val after = AirPlayInfoPlist.build(
            config,
            uiSyncOn = true,
            vehicleStateOn = true,
            vehicleStateInfo = mapOf("protocolVersion" to "1.0"),
        )
        assertEquals(emptyMap<String, Any?>(), after["uiSyncInfo"])
        assertEquals("1.0", (after["vehicleStateProtocolInfo"] as Map<*, *>)["protocolVersion"])
        val panels = after["displayPanels"] as List<*>
        assertEquals(2, panels.size)
        val main = panels[0] as Map<*, *>
        val cluster = panels[1] as Map<*, *>
        assertEquals("Center_Display", main["uid"])
        assertEquals(emptyList<Any>(), main["properties"])
        assertFalse(main.containsKey("displayPlugins"))
        assertEquals("Cluster_Display", cluster["uid"])
        assertEquals(listOf("showsInstruments"), cluster["properties"])
        val streams = cluster["initialVideoStreams"] as List<*>
        assertEquals("Cluster_Display", (streams.single() as Map<*, *>)["uuid"])
        val plugin = (cluster["displayPlugins"] as List<*>).single() as Map<*, *>
        assertEquals("Cluster_Display", plugin["uid"])
        assertEquals(listOf("Cluster_Display"), plugin["videoStreams"])
        assertFalse(cluster.containsKey("viewAreas"))
        assertFalse(cluster.containsKey("type"))
    }

    @Test
    fun windowStreamKeepsSignedPanelNamesAndUltraCluster() {
        for ((w, h) in listOf(1920 to 1080, 1280 to 720, 960 to 720, 854 to 480, 1920 to 1080)) {
            val config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:02",
                sourceVersion = "950.7.1", main = AirPlayDisplayConfig(w, h),
                cluster = AirPlayDisplayConfig(1920, 720, fps = 30),
                theme = AirPlayThemeConfig(mainDisplayUuid = AirPlayInfoPlist.MAIN_UUID),
            )
            val video = CarPlayVideoSizes(config)
            assertEquals(AirPlayWindowSize(w, h), video.forStream(110))
            assertEquals(AirPlayWindowSize(1920, 720), video.forStream(111))
            for (ready in listOf(false, true)) {
                val info = AirPlayInfoPlist.build(config, ready, ready, mapOf("protocolVersion" to "1.0"))
                val displays = info["displays"] as List<*>
                val panels = info["displayPanels"] as List<*>
                val hid = (info["hidDevices"] as List<*>).map { (it as Map<*, *>)["displayUUID"] }
                assertEquals(List(4) { AirPlayInfoPlist.MAIN_UUID } + "Cluster_Display", hid)
                assertEquals(ready, info.containsKey("uiSyncInfo"))
                assertEquals(ready, info.containsKey("vehicleStateProtocolInfo"))
                for (i in 0..1) {
                    val display = displays[i] as Map<*, *>
                    val panel = panels[i] as Map<*, *>
                    val stream = (panel["initialVideoStreams"] as List<*>).single() as Map<*, *>
                    assertEquals(if (i == 0) "Center_Display" else "Cluster_Display", panel["uid"])
                    assertEquals(if (i == 0) AirPlayInfoPlist.MAIN_UUID else "Cluster_Display", display["uuid"])
                    assertEquals(display["uuid"], stream["uuid"])
                    assertEquals(110 + i, display["type"])
                    assertEquals(i == 1, panel.containsKey("displayPlugins"))
                    for (node in listOf(display, panel, (display["viewAreas"] as List<*>).single() as Map<*, *>)) {
                        assertEquals(if (i == 0) w else 1920, node["widthPixels"])
                        assertEquals(if (i == 0) h else 720, node["heightPixels"])
                    }
                }
            }
        }
    }

    @Test
    fun mapCastKeepsPanelTreeButDropsClusterKnobHid() {
        // 导航视频直投: theme panel tree is still advertised so the iPhone streams type 111,
        // but the Ultra theme protocol is off, so the cluster knob HID must not be declared.
        val config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "950.7.1",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720, fps = 60),
            cluster = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 480, fps = 30),
            theme = AirPlayThemeConfig(),
            ultraThemeProtocol = false,
        )
        val info = AirPlayInfoPlist.build(config)
        assertNotNull(info["displayPanels"])
        val hid = info["hidDevices"] as List<*>
        assertTrue(hid.none { (it as Map<*, *>)["uuid"] == "2a2a2a2e" })
        assertEquals(4, hid.size)

        val ultra = AirPlayInfoPlist.build(config.copy(ultraThemeProtocol = true))
        val ultraHid = ultra["hidDevices"] as List<*>
        assertTrue(ultraHid.any { (it as Map<*, *>)["uuid"] == "2a2a2a2e" })
    }

    @Test
    fun clusterCastModeParsesStorageValues() {
        assertEquals(com.hpplay.cluster.ClusterCastMode.OFF, com.hpplay.cluster.ClusterCastMode.fromStorage(null))
        assertEquals(com.hpplay.cluster.ClusterCastMode.OFF, com.hpplay.cluster.ClusterCastMode.fromStorage("bogus"))
        assertEquals(com.hpplay.cluster.ClusterCastMode.MAPCAST, com.hpplay.cluster.ClusterCastMode.fromStorage("mapcast"))
        assertEquals(com.hpplay.cluster.ClusterCastMode.ULTRA, com.hpplay.cluster.ClusterCastMode.fromStorage("ultra"))
        assertFalse(com.hpplay.cluster.ClusterCastMode.OFF.clusterEnabled)
        assertTrue(com.hpplay.cluster.ClusterCastMode.MAPCAST.clusterEnabled)
        assertFalse(com.hpplay.cluster.ClusterCastMode.MAPCAST.themeProtocol)
        assertTrue(com.hpplay.cluster.ClusterCastMode.ULTRA.themeProtocol)
    }

    @Test
    fun ultraThemeDisplaysFollowCanonicalCornerMasksAndSafeArea() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(
                    widthPixels = 1920,
                    heightPixels = 720,
                    safeArea = AirPlayInsets(top = 10, bottom = 10, left = 20, right = 20),
                ),
                cluster = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720, fps = 60),
                theme = AirPlayThemeConfig(),
            ),
        )
        val displays = info["displays"] as List<*>
        val center = displays[0] as Map<*, *>
        val cluster = displays[1] as Map<*, *>
        assertEquals(false, center["cornerMasks"])
        assertEquals(false, cluster["cornerMasks"])

        val centerArea = (center["viewAreas"] as List<*>).single() as Map<*, *>
        assertEquals(false, centerArea["viewAreaTransitionControl"])
        assertEquals(false, centerArea["viewAreaSupportsFocusTransfer"])
        val centerSafe = centerArea["safeArea"] as Map<*, *>
        assertEquals(1920, centerSafe["widthPixels"])
        assertEquals(720, centerSafe["heightPixels"])
        assertEquals(0, centerSafe["originXPixels"])
        assertEquals(0, centerSafe["originYPixels"])
        assertEquals(false, centerSafe["drawUIOutsideSafeArea"])

        val clusterArea = (cluster["viewAreas"] as List<*>).single() as Map<*, *>
        assertEquals(false, clusterArea["viewAreaTransitionControl"])
        assertEquals(false, clusterArea["viewAreaSupportsFocusTransfer"])
        val clusterSafe = clusterArea["safeArea"] as Map<*, *>
        assertEquals(1920, clusterSafe["widthPixels"])
        assertEquals(720, clusterSafe["heightPixels"])
        assertEquals(0, clusterSafe["originXPixels"])
        assertEquals(0, clusterSafe["originYPixels"])
        assertFalse(clusterSafe.containsKey("drawUIOutsideSafeArea"))
    }

    @Test
    fun hybridMainKeepsUserSafeAreaWhileThemeClusterStaysCanonical() {
        val info = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(
                    widthPixels = 1920,
                    heightPixels = 1080,
                    safeArea = AirPlayInsets(top = 0, bottom = 60, left = 0, right = 0),
                ),
                cluster = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720, fps = 60),
                theme = AirPlayThemeConfig(mainDisplayUuid = AirPlayInfoPlist.MAIN_UUID),
            ),
        )
        val main = (info["displays"] as List<*>)[0] as Map<*, *>
        val cluster = (info["displays"] as List<*>)[1] as Map<*, *>
        val mainSafe = ((main["viewAreas"] as List<*>).single() as Map<*, *>)["safeArea"] as Map<*, *>
        assertEquals(1020, mainSafe["heightPixels"])
        assertEquals(false, main["cornerMasks"])
        val clusterSafe = ((cluster["viewAreas"] as List<*>).single() as Map<*, *>)["safeArea"] as Map<*, *>
        assertEquals(720, clusterSafe["heightPixels"])
        assertFalse(clusterSafe.containsKey("drawUIOutsideSafeArea"))
    }


    @Test
    fun nightModeDrivesAppearanceFieldsOnEveryDisplay() {
        fun build(night: Boolean) = AirPlayInfoPlist.build(
            AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:02",
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 1080),
                cluster = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720),
                nightMode = night,
            ),
        )

        for (night in listOf(true, false)) {
            val displays = build(night)["displays"] as List<*>
            assertEquals(2, displays.size)
            val expected = if (night) 1 else 0
            for (raw in displays) {
                val display = raw as Map<*, *>
                assertEquals(expected, display["uiAppearanceMode"])
                assertEquals(1, display["uiAppearanceSetting"])
                assertEquals(expected, display["mapAppearanceMode"])
                assertEquals(1, display["mapAppearanceSetting"])
            }
        }
    }

}
