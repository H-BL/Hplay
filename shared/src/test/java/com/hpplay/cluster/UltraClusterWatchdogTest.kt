package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UltraClusterWatchdogTest {
    @Test fun ordinaryTrialNeedsBothFullFramesAndHandlesOneSidedStallEvenWithQuietControl() {
        val key = Any()
        val watch = UltraClusterWatchdog()
        fun poll(now: Long, cluster: Boolean = true, full: Boolean = true, main: Boolean = true) = watch.evaluate(
            nowMs = now, sessionKey = key, enabled = true, ultraMode = true, sessionActive = true,
            uiSyncReady = true, recentDecodedFrame = cluster, recentMainFrame = main, inboundIdleMs = 16_000L,
            clusterGeometryConfirmed = full, requireLivePair = true,
        )
        assertNull(poll(0))
        assertNull(poll(10_000, full = false))
        assertEquals(false, watch.qualified)
        assertEquals("Ultra cluster full window not confirmed", poll(15_000, full = false))
        assertEquals("Ultra uiSync ready but cluster stream produced no frames", poll(16_000, cluster = false))
        assertEquals("Ultra main stream has no recent decoded output", poll(17_000, main = false))
        assertNull(poll(18_000, main = false, cluster = false))
        assertNull(poll(19_000))
        assertEquals(true, watch.qualified)
    }

    @Test fun neitherMainNorClusterFirstBurstCanQualifyAdaptiveStartup() {
        for (stalledMain in listOf(true, false)) {
            val watchdog = UltraClusterWatchdog()
            val session = Any()
            fun poll(t: Long, main: Boolean, cluster: Boolean) =
                watchdog.evaluate(t, session, true, true, true, true, cluster, 10L, main)
            assertNull(poll(0, true, true))
            assertNull(poll(5_000, true, true))
            assertEquals(false, watchdog.qualified)
            assertNull(poll(10_000, !stalledMain, stalledMain))
            assertEquals(
                if (stalledMain) "Ultra main stream has no recent decoded output"
                else "Ultra uiSync ready but cluster stream produced no frames",
                poll(15_000, !stalledMain, stalledMain),
            )
        }
    }

    @Test fun fixedCenterCanRecoverBeforeTimeoutButCannotQualifyAsAdaptive() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, fixed: Boolean, idle: Long = 0) =
            watchdog.evaluate(t, session, true, true, true, true, true, idle, true, fixed)
        assertNull(poll(0, true))
        assertNull(poll(10_000, true))
        assertEquals(false, watchdog.qualified)
        // A quiet control channel cannot hide confirmed 8:3 output from two live decoders.
        assertEquals("Ultra main view area is still the fixed center panel", poll(15_000, true, 12_000))
        assertEquals("Ultra main view area is still the fixed center panel", poll(16_000, true))
        assertNull(poll(17_000, false))
        assertEquals(true, watchdog.qualified)
    }

    @Test fun quietLinkWithStalledDecoderIsNotMistakenForLiveFixedGeometry() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, control: Long, udp: Long) = watchdog.evaluate(
            t, session, true, true, true, true, false, control, true, true, keepAliveIdleMs = udp,
        )
        assertNull(poll(0, 0, 0))
        assertNull(poll(15_000, 12_000, 14_000))
        assertEquals("Ultra main view area is still the fixed center panel", poll(16_000, 100, 15_000))
        assertEquals("Ultra main view area is still the fixed center panel", poll(17_000, 13_000, 50))
    }

    @Test fun lateTransitionGetsOneFreshObservationIntervalNotAnEndlessExtension() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, sent: Boolean) = watchdog.evaluate(
            t, session, true, true, true, true, true, 0, true, true, transitionAttempted = sent,
        )
        assertNull(poll(0, false))
        assertNull(poll(14_000, true))
        assertNull(poll(15_000, true))
        assertNull(poll(28_999, true))
        assertEquals("Ultra main view area is still the fixed center panel", poll(29_000, true))
    }

    @Test fun transitionNeedsActualFullWindowNotJustACommandResponse() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, waiting: Boolean) = watchdog.evaluate(
            t, session, true, true, true, true, true, 10, true, awaitingWindow = waiting,
        )
        assertNull(poll(0, true))
        assertNull(poll(10_000, true))
        assertEquals(false, watchdog.qualified)
        assertEquals("Ultra main full window not confirmed", poll(15_000, true))
        assertNull(poll(16_000, false))
        assertEquals(true, watchdog.qualified)
    }

    @Test fun adaptiveDualOutputCanGoStaticOnceQualified() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, fresh: Boolean) = watchdog.evaluate(t, session, true, true, true, true, fresh, 0L, fresh)
        assertNull(poll(0, true))
        assertNull(poll(10_000, true))
        assertEquals(true, watchdog.qualified)
        assertNull(poll(90_000, false))
    }

    @Test fun staticScreenAfterFirstFramesQualifiesWithoutRecentOutput() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, recent: Boolean) = watchdog.evaluate(
            t, session, true, true, true, true, recent, 100L, recent,
            clusterGeometryConfirmed = true, requireLivePair = true,
            mainFrameSeen = true, clusterFrameSeen = true,
        )
        assertNull(poll(0, true))
        assertNull(poll(5_000, true))
        assertNull(poll(10_000, false))
        assertEquals(true, watchdog.qualified)
        assertNull(poll(60_000, false))
    }

    @Test fun blankDecoderOutputIsNotAPictureAndDoesNotQualifyAHealthyCluster() {
        val session = Any()
        for (solid in listOf(0xff000000.toInt(), 0xffffffff.toInt())) {
            val watch = UltraClusterWatchdog()
            val pixels = IntArray(16 * 9) { solid }
            fun poll(t: Long) = watch.evaluate(t, session, true, true, true, true, true, 50L, true,
                requireLivePair = true, mainFrameSeen = true, clusterFrameSeen = true,
                mainContent = UltraClusterWatchdog.hasContent(pixels))
            assertNull(poll(0))
            assertEquals(false, watch.claimMainRefresh(0))
            assertNull(poll(5_000))
            assertEquals(true, watch.claimMainRefresh(5_000))
            watch.finishMainRefresh(session, 5_000, true)
            assertNull(poll(10_000))
            assertEquals(true, watch.claimMainRefresh(10_000))
            watch.finishMainRefresh(session, 10_000, true)
            assertEquals(2, watch.refreshCount)
            assertEquals(false, watch.qualified)
            assertEquals("Ultra main texture is blank", poll(15_000))
            assertEquals(false, watch.claimMainRefresh(15_000))
            pixels[60] = 0xff6d98cb.toInt()
            assertNull(poll(16_000))
            assertEquals(true, watch.qualified)
        }
        assertNull(UltraClusterWatchdog.hasContent(IntArray(144)))
    }

    @Test fun ordinaryBlankGetsAnEarlyRefreshAndOnlyOneRetryWhileBothScreensAreReady() {
        val watch = UltraClusterWatchdog()
        val key = Any()
        fun poll(now: Long) = watch.evaluate(now, key, true, true, true, true, true, 25, false,
            mainFrameSeen = true, clusterFrameSeen = true, requireLivePair = true,
            mainContent = false, requireMainContent = true)
        assertNull(poll(0))
        assertNull(poll(2_999))
        assertEquals(false, watch.claimMainRefresh(2_999))
        assertNull(poll(3_000))
        assertEquals(true, watch.claimMainRefresh(3_000))
        watch.finishMainRefresh(key, 3_000, true)
        assertNull(poll(7_999))
        assertEquals(false, watch.claimMainRefresh(7_999))
        assertNull(poll(8_000))
        assertEquals(true, watch.claimMainRefresh(8_000))
        watch.finishMainRefresh(key, 8_000, true)
        assertNull(poll(14_000))
        assertEquals(false, watch.claimMainRefresh(14_000))
        assertEquals("Ultra main texture is blank", poll(15_000))
        assertEquals(false, watch.claimMainRefresh(15_000))
    }

    @Test fun phoneReflowAfterFirstRefreshDoesNotTriggerAnotherRefreshOrReconnect() {
        val watch = UltraClusterWatchdog()
        val key = Any()
        fun poll(now: Long, content: Boolean?, waiting: Boolean = false) =
            watch.evaluate(now, key, true, true, true, true, true, 50, false,
                mainFrameSeen = true, clusterFrameSeen = true, requireLivePair = true,
                mainContent = content, requireMainContent = true, awaitingWindow = waiting)
        assertNull(poll(0, false))
        assertNull(poll(3_000, false))
        assertEquals(true, watch.claimMainRefresh(3_000))
        watch.finishMainRefresh(key, 3_000, true)
        assertNull(poll(3_600, null, waiting = true))
        assertNull(poll(4_000, true))
        assertEquals(false, watch.claimMainRefresh(8_000))
        assertNull(poll(10_000, true))
        assertEquals(true, watch.qualified)
        assertNull(poll(35_000, false))
        assertEquals(false, watch.claimMainRefresh(35_000))
    }

    @Test fun briefLossOfReadinessOrVisibilityCannotBurnOrReplenishRefreshBudget() {
        val watch = UltraClusterWatchdog()
        val key = Any()
        fun poll(now: Long, ready: Boolean = true, cluster: Boolean = true, content: Boolean? = false, owner: Any = key) {
            watch.evaluate(now, owner, true, true, true, ready, true, 100L, true,
                mainFrameSeen = true, clusterFrameSeen = cluster, requireLivePair = true,
                mainContent = content, requireMainContent = true)
        }
        poll(0)
        poll(3_000, ready = false)
        assertEquals(false, watch.claimMainRefresh(3_000))
        poll(4_000, cluster = false)
        assertEquals(false, watch.claimMainRefresh(4_000))
        poll(5_000, content = null)
        assertEquals(false, watch.claimMainRefresh(5_000))
        poll(6_000)
        assertEquals(false, watch.claimMainRefresh(6_000))
        poll(9_000)
        assertEquals(true, watch.claimMainRefresh(9_000))
        watch.finishMainRefresh(key, 9_000, true)
        watch.suspendStartup()
        poll(60_000)
        assertEquals(false, watch.claimMainRefresh(60_000))
        poll(65_000)
        assertEquals(true, watch.claimMainRefresh(65_000))
        watch.finishMainRefresh(key, 65_000, true)
        watch.suspendStartup()
        poll(80_000)
        poll(85_000)
        assertEquals(false, watch.claimMainRefresh(85_000))
        val next = Any()
        poll(90_000, owner = next)
        poll(93_000, owner = next)
        assertEquals(true, watch.claimMainRefresh(93_000))
    }

    @Test fun blankTransitionNeedsConfirmationAndCannotLeakToAnotherSession() {
        val watch = UltraClusterWatchdog()
        val first = Any()
        val second = Any()
        fun poll(t: Long, key: Any, content: Boolean) = watch.evaluate(t, key, true, true, true, true,
            true, 50L, false, mainFrameSeen = true, clusterFrameSeen = true, requireLivePair = true, mainContent = content)
        assertNull(poll(0, first, false))
        assertNull(poll(10_000, first, false))
        assertNull(poll(11_000, second, false))
        assertNull(poll(21_000, second, false))
        assertNull(poll(22_000, second, true))
        assertEquals(true, watch.qualified)
        assertNull(poll(40_000, second, false))
    }

    @Test fun unreadableMainTextureCannotQualifyOrTriggerABlankKeyframe() {
        val watch = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long, content: Boolean?) = watch.evaluate(
            t, session, true, true, true, true, true, 50L, true,
            requireLivePair = true, mainFrameSeen = true, clusterFrameSeen = true,
            requireMainContent = true, mainContent = content,
        )
        assertNull(poll(0, null))
        assertNull(poll(10_000, null))
        assertEquals(false, watch.qualified)
        assertEquals(false, watch.claimMainRefresh(10_000))
        assertEquals("Ultra main texture unavailable", poll(15_000, null))
        assertNull(poll(16_000, true))
        assertEquals(true, watch.qualified)
    }

    @Test fun missingFirstFramesStillCannotQualify() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        assertNull(watchdog.evaluate(1_000, session, true, true, true, true, false, 100, false,
            mainFrameSeen = false, clusterFrameSeen = false))
        assertEquals("Ultra main stream has no recent decoded output",
            watchdog.evaluate(20_000, session, true, true, true, true, false, 100, false,
                mainFrameSeen = false, clusterFrameSeen = false))
    }

    @Test fun invisibleTimeDoesNotConsumeStartupGrace() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        fun poll(t: Long) = watchdog.evaluate(t, session, true, true, true, false, false, 0L, false)
        assertNull(poll(0))
        watchdog.suspendStartup()
        assertNull(poll(60_000))
        assertNull(poll(74_999))
        assertEquals("Ultra main stream has no recent decoded output", poll(75_000))
    }

    @Test fun waitsForStartupGraceBeforeFallingBack() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        assertNull(watchdog.evaluate(1_000L, session, true, true, true, false, false, 0L))
        assertEquals(
            "Ultra uiSync did not become ready",
            watchdog.evaluate(16_000L, session, true, true, true, false, false, 0L),
        )
    }

    @Test fun readyUiWithoutClusterFramesAlsoFallsBack() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        assertNull(watchdog.evaluate(1_000L, session, true, true, true, true, false, 100L))
        assertEquals(
            "Ultra uiSync ready but cluster stream produced no frames",
            watchdog.evaluate(20_000L, session, true, true, true, true, false, 100L),
        )
    }

    @Test fun healthySessionIsNotRestartedByLaterStaticFrames() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        assertNull(watchdog.evaluate(10_000L, session, true, true, true, true, true, 0L))
        assertNull(watchdog.evaluate(60_000L, session, true, true, true, true, false, 100L))
    }

    @Test fun deadLinkAndDisabledFallbackAreLeftToOtherWatchdogs() {
        val watchdog = UltraClusterWatchdog()
        val session = Any()
        assertNull(watchdog.evaluate(20_000L, session, true, true, true, false, false, 10_000L))
        assertNull(watchdog.evaluate(20_000L, session, false, true, true, false, false, 0L))
        assertNull(watchdog.evaluate(20_000L, session, true, false, true, false, false, 0L))
    }

    @Test fun queuedRefreshDoesNotOverlapAndRetryWaitsForActualCompletion() {
        val key = Any()
        val watch = UltraClusterWatchdog().bind(key, null)
        fun poll(now: Long) = watch.evaluate(now, key, true, true, true, true, true, 10, true,
            mainFrameSeen = true, clusterFrameSeen = true, requireLivePair = true,
            mainContent = false, requireMainContent = true)
        assertNull(poll(0))
        assertNull(poll(3_000))
        assertEquals(true, watch.claimMainRefresh(3_000))
        watch.finishMainRefresh(key, 3_100, attempted = false)
        assertEquals(0, watch.refreshCount)
        assertEquals(true, watch.claimMainRefresh(4_000))
        watch.finishMainRefresh(Any(), 5_000, attempted = true)
        assertNull(poll(10_000))
        assertEquals(false, watch.claimMainRefresh(10_000))
        watch.finishMainRefresh(key, 10_100, attempted = true)
        assertNull(poll(15_000))
        assertEquals(false, watch.claimMainRefresh(15_000))
        poll(15_100)
        assertEquals(true, watch.claimMainRefresh(15_100))
        watch.finishMainRefresh(key, 15_200, attempted = true)
        assertEquals(2, watch.refreshCount)
        assertNull(poll(20_199))
        assertEquals("Ultra main texture is blank", poll(20_200))
    }

    @Test fun fallbackIsOnlyForOneSessionAndSurvivesItsOwnActivityRebind() {
        val first = Any()
        val second = Any()
        val compatibility = UltraClusterWatchdog().bind(first, "Ultra main texture is blank")
        assertEquals("Ultra main texture is blank", compatibility.fallbackReason)
        compatibility.suspendStartup()
        assertEquals(true, compatibility === compatibility.bind(first, null))
        assertEquals(false, compatibility.claimMainRefresh(60_000))
        val fresh = compatibility.bind(second, null)
        assertNull(fresh.fallbackReason)
        assertEquals(true, fresh === fresh.bind(second, null))
        assertNull(fresh.evaluate(70_000, second, true, true, true, true, true, 1, true))
        assertNull(fresh.evaluate(80_000, second, true, true, true, true, true, 1, true))
        assertEquals(true, fresh.qualified)
    }

    @Test fun lateRefreshDoesNotFallBackMidAnimationOrRefreshAQuietLink() {
        val key = Any()
        val watch = UltraClusterWatchdog()
        fun poll(now: Long, blank: Boolean?, waiting: Boolean = false, quiet: Boolean = false) =
            watch.evaluate(now, key, true, true, true, true, !quiet, if (quiet) 15_000L else 5L, !quiet,
                mainFrameSeen = true, clusterFrameSeen = true, requireLivePair = true,
                mainContent = blank?.not(), requireMainContent = true, awaitingWindow = waiting)
        assertNull(poll(0, true, quiet = true))
        assertNull(poll(5_000, true, quiet = true))
        assertEquals(false, watch.claimMainRefresh(5_000))
        assertNull(poll(10_500, true))
        assertNull(poll(13_500, true))
        assertEquals(true, watch.claimMainRefresh(13_500))
        watch.finishMainRefresh(key, 13_600, true)
        assertNull(poll(15_000, null, waiting = true))
        assertEquals(false, watch.claimMainRefresh(15_000))
        assertNull(poll(16_000, false))
        assertEquals(true, watch.qualified)
    }

    @Test fun eachNewSessionGetsItsOwnStartupGrace() {
        val watchdog = UltraClusterWatchdog()
        val first = Any()
        assertNull(watchdog.evaluate(1_000L, first, true, true, true, false, false, 0L))
        assertEquals(
            "Ultra uiSync did not become ready",
            watchdog.evaluate(20_000L, first, true, true, true, false, false, 0L),
        )
        val second = Any()
        assertNull(watchdog.evaluate(21_000L, second, true, true, true, false, false, 0L))
    }
}
