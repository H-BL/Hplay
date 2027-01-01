package com.hpplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayWindowAdaptationTest {
    private val panel = AirPlayWindowSize(1920, 1080)

    @Test
    fun fitNeverStretchesTheThemeOrCropsTheDock() {
        val theme = AirPlayWindowSize(1920, 720)
        assertEquals(theme, AirPlayWindowAdaptation.fit(theme, panel))
        assertEquals(panel, AirPlayWindowAdaptation.fit(panel, panel))
        assertEquals(panel, AirPlayWindowAdaptation.fit(AirPlayWindowSize(1280, 720), panel))
        assertEquals(AirPlayWindowSize(1280, 480), AirPlayWindowAdaptation.fit(theme, AirPlayWindowSize(1280, 720)))
        assertEquals(AirPlayWindowSize(960, 540), AirPlayWindowAdaptation.fit(panel, AirPlayWindowSize(960, 720)))
        assertEquals(AirPlayWindowSize(1280, 720), AirPlayWindowAdaptation.fit(panel, theme))
    }

    @Test fun proportionalFloatAndRestoreKeepBothStreamsButSplitRequiresRelayout() {
        val small = AirPlayWindowSize(960, 540)
        val split = AirPlayWindowSize(960, 720)
        val full = ScreenViewArea(panel, 0, 0, panel)
        for (next in listOf(small, AirPlayWindowSize(854, 480), panel)) {
            assertTrue(AirPlayWindowAdaptation.canReuseMain(panel, next, panel, full))
        }
        assertFalse(AirPlayWindowAdaptation.canReuseMain(panel, split, panel, full))
        assertFalse(AirPlayWindowAdaptation.canReuseMain(small, panel, small, null))
        assertFalse(AirPlayWindowAdaptation.canReuseMain(panel, small, null, null))
        assertFalse(AirPlayWindowAdaptation.canReuseMain(panel, small, panel,
            ScreenViewArea(panel, 0, 0, AirPlayWindowSize(1920, 720))))
    }

    @Test fun scaledAndStandaloneThemeAreNotNativeWindowLayouts() {
        val theme = AirPlayWindowSize(1920, 720)
        val small = AirPlayWindowSize(1280, 720)
        val scaled = AirPlayWindowSize(1280, 480)
        fun fixed(target: AirPlayWindowSize, area: ScreenViewArea?, decoder: AirPlayWindowSize?) =
            AirPlayWindowAdaptation.fixedMainForWindow(target, theme, area, decoder)
        assertTrue(fixed(panel, ScreenViewArea(theme, 0, 0, theme), theme))
        assertTrue(fixed(panel, null, theme))
        assertTrue(fixed(small, ScreenViewArea(small, 0, 0, scaled), small))
        assertTrue(fixed(panel, ScreenViewArea(panel, 0, 180, theme), panel))
        assertFalse(fixed(theme, null, theme))
        assertFalse(fixed(panel, ScreenViewArea(AirPlayWindowSize(1920, 1088), 0, 0, panel), panel))
        assertFalse(fixed(panel, ScreenViewArea(panel, 0, 48, theme), panel))
        assertFalse(fixed(panel, null, null))
    }

    @Test fun instrumentOrSetupAloneCannotRevealAnEmptyMainSurface() {
        fun ready(types: Set<Int>, output: Boolean) = AirPlayWindowAdaptation.mainPictureReady(true, types, output)
        assertFalse(ready(setOf(111), false))
        assertFalse(ready(setOf(111), true))
        assertFalse(ready(setOf(110, 111), false))
        assertTrue(ready(setOf(110, 111), true))
        assertTrue(ready(setOf(110), true))
        assertFalse(ready(emptySet(), true))
        assertTrue(AirPlayWindowAdaptation.mainPictureReady(false, setOf(111), false))
    }

    @Test
    fun windowAtPanelSizeIsFullScreen() {
        assertTrue(AirPlayWindowAdaptation.isFullScreen(panel, AirPlayWindowSize(1920, 1080)))
        assertTrue(AirPlayWindowAdaptation.isFullScreen(panel, AirPlayWindowSize(1920, 1080 - 12)))
        assertFalse(AirPlayWindowAdaptation.isFullScreen(panel, AirPlayWindowSize(960, 540)))
    }

    @Test
    fun disabledAdaptationNeverReconnects() {
        val decision = AirPlayWindowAdaptation.decide(
            panel = panel,
            window = AirPlayWindowSize(960, 540),
            adaptive = false,
            reconnectOnResize = true,
        )

        assertEquals(AirPlayWindowSize(960, 540), decision.displaySize)
        assertFalse(decision.reconnect)
        assertFalse(decision.multiWindow)
    }

    @Test
    fun enabledAdaptationAdvertisesTheWindowSize() {
        val decision = AirPlayWindowAdaptation.decide(
            panel = panel,
            window = AirPlayWindowSize(960, 540),
            adaptive = true,
            reconnectOnResize = false,
        )

        assertEquals(AirPlayWindowSize(960, 540), decision.displaySize)
        assertFalse(decision.reconnect)
        assertTrue(decision.multiWindow)
    }

    @Test
    fun enabledAdaptationReconnectsOnlyWhenTheUserAllowsIt() {
        val keepStream = AirPlayWindowAdaptation.decide(
            panel = panel,
            window = AirPlayWindowSize(960, 540),
            adaptive = true,
            reconnectOnResize = false,
        )
        val reconnect = AirPlayWindowAdaptation.decide(
            panel = panel,
            window = AirPlayWindowSize(960, 540),
            adaptive = true,
            reconnectOnResize = true,
        )

        assertFalse(keepStream.reconnect)
        assertTrue(reconnect.reconnect)
    }

    @Test
    fun fullScreenWindowNeverReconnects() {
        val decision = AirPlayWindowAdaptation.decide(
            panel = panel,
            window = AirPlayWindowSize(1920, 1080),
            adaptive = true,
            reconnectOnResize = true,
        )

        assertFalse(decision.reconnect)
        assertFalse(decision.multiWindow)
    }
}
