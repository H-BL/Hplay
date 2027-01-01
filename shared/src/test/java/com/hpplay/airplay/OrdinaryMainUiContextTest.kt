package com.hpplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrdinaryMainUiContextTest {
    private val config = AirPlayConfig(
        "test", "02:00:00:00:00:02", "02:00:00:00:00:01", "950.7.1",
        main = AirPlayDisplayConfig(1920, 1080), cluster = AirPlayDisplayConfig(1920, 720),
        theme = AirPlayThemeConfig(mainDisplayUuid = AirPlayInfoPlist.MAIN_UUID), requestOrdinaryMain = true,
    )
    private val requested = listOf("uiContext", "viewAreas", "altScreen", "uiSync", "vehicleStateProtocol")
    private val alt = "maps:/car/instrumentcluster/map"
    private val home = "carplay:/home"
    private val music = "carplay:/nowplaying"

    @Test fun partialProposalsCannotAdvertiseAnUnboundClusterAfterSetup() {
        for (features in listOf(emptyList(), listOf("uiContext"), listOf("altScreen"), requested)) {
            val context = OrdinaryMainUiContext()
            assertNull(context.enabled)
            val accepted = features == requested
            assertEquals(accepted, context.negotiate(features))
            val info = AirPlayInfoPlist.build(config, uiSyncOn = accepted, uiContextOn = context.enabled)
            assertEquals(if (accepted) 2 else 1, (info["displays"] as List<*>).size)
            assertEquals(if (accepted) 5 else 4, (info["hidDevices"] as List<*>).size)
            for (key in listOf("uiSyncInfo", "displayPanels", "uiContextLastOnDisplayURLs", "uiContextNowOnDisplayURLs")) {
                assertEquals(key, accepted, key in info)
            }
            assertFalse("altScreenURLs" in info)
            assertFalse("uiContextURLs" in info)
        }
        val noSync = AirPlayInfoPlist.build(config, uiContextOn = true)
        assertFalse("displayPanels" in noSync)
        assertFalse("uiSyncInfo" in noSync)
        val legacy = AirPlayInfoPlist.build(config.copy(requestOrdinaryMain = false), uiContextOn = false)
        assertEquals(2, (legacy["displays"] as List<*>).size)
        assertFalse("uiContextNowOnDisplayURLs" in legacy)
    }

    @Test fun pendingMainSelectionWaitsForTheStreamAndOnlySendsTheLatestOnReady() {
        val context = OrdinaryMainUiContext()
        context.info(mapOf("altScreenURLs" to listOf(alt), "uiContextNowOnDisplayURLs" to listOf(alt, home)))
        context.flush { error("未协商") }
        assertTrue(context.negotiate(requested))
        context.flush { error("无主屏流") }
        context.mainStreamReady()
        context.flush { false }
        context.receive("changeUIContext", mapOf("url" to music))
        val sent = mutableListOf<Map<String, Any?>>()
        context.flush { sent.add(it) }
        context.flush { sent.add(it) }
        assertEquals(listOf(mapOf("type" to "showUI", "params" to
            mapOf("uuid" to AirPlayInfoPlist.MAIN_UUID, "url" to music))), sent)
    }

    @Test fun mainContextDoesNotUseTheFirstAltOrReplayPhoneOnlyLists() {
        val context = OrdinaryMainUiContext()
        context.negotiate(requested)
        context.mainStreamReady()
        context.info(mapOf("altScreenURLs" to listOf(alt, "vendor:/alt"), "uiContextURLs" to listOf(home),
            "uiContextLastOnDisplayURLs" to listOf(music)))
        for (id in listOf(AirPlayInfoPlist.ALT_UUID, "Cluster_Display", "other")) {
            context.receive("suggestUI", mapOf("displayUUID" to id, "urls" to listOf(home)))
        }
        context.receive("changeUIContext", mapOf("uuid" to AirPlayInfoPlist.ALT_UUID, "url" to music))
        context.receive("suggestUI", mapOf("urls" to listOf(alt, "vendor:/alt", "maps:/car/instrumentcluster", " ", 2)))
        context.receive("changeUIContext", mapOf("url" to "bad\nurl"))
        context.receive("requestUI", mapOf("url" to home))
        context.flush { error("不能向主屏转发仪表或未知目标") }
        context.receive("suggestUI", mapOf("urls" to listOf(alt, home, music)))
        val sent = mutableListOf<Map<String, Any?>>()
        context.flush { sent.add(it) }
        assertEquals(home, (sent.single()["params"] as Map<*, *>)["url"])
        context.info(mapOf("uiContextNowOnDisplayURLs" to listOf(home)))
        context.flush { error("不能循环请求同一界面") }
    }

    @Test fun mainSelectionIsNotCarriedIntoANewStreamOrRejectedNegotiation() {
        val context = OrdinaryMainUiContext()
        context.negotiate(requested)
        context.mainStreamReady()
        context.receive("changeUIContext", mapOf("url" to home))
        context.mainStreamClosed()
        context.mainStreamReady()
        context.flush { error("过期选择") }
        context.receive("suggestUI", mapOf("urls" to listOf(home)))
        assertFalse(context.negotiate(emptyList<Any>()))
        context.receive("changeUIContext", mapOf("url" to music))
        context.negotiate(requested)
        context.mainStreamReady()
        context.flush { error("不应补发未协商的请求") }
    }
}
