package com.hpplay

import com.hpplay.airplay.AirPlayWindowSize
import com.hpplay.airplay.ScreenViewArea
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UltraStartupLogTest {
    @get:Rule val folder = TemporaryFolder()
    private val direct = Executor { it.run() }
    private val full = AirPlayWindowSize(1920, 1080)
    private val panel = AirPlayWindowSize(1920, 720)
    private val main = ScreenViewArea(full, 0, 0, full)
    private val cluster = ScreenViewArea(panel, 0, 0, panel)

    @Test fun retentionOffKeepsOnlyBoundedInMemoryDiagnostics() {
        val dir = folder.newFolder()
        val log = UltraStartupLog(dir, direct)
        repeat(40) { log.record(it.toLong(), UltraStartupLog.Event.START, window = full) }
        assertTrue(dir.list()!!.isEmpty())
        assertEquals(24, log.summary().lines().size)
        assertTrue(log.summary().contains("run=39 "))
        log.persist = true
        log.record(40, UltraStartupLog.Event.REFRESH, attempt = 1)
        log.persist = false
        log.record(41, UltraStartupLog.Event.QUALIFIED)
        assertEquals(1, File(dir, "ultra-startup.log").readLines().size)
        assertTrue(log.summary().contains("run=41 "))
    }

    @Test fun separatesBlankRecoveryFromFallbackAndKeepsNoArbitraryText() {
        val dir = folder.newFolder()
        val log = UltraStartupLog(dir, direct).apply { persist = true }
        log.record(1, UltraStartupLog.Event.START, window = full, requested = full, displayId = 0, ordinary = true)
        log.record(1, UltraStartupLog.Event.REFRESH, main = main, cluster = cluster, attempt = 1, sent = true)
        log.record(1, UltraStartupLog.Event.QUALIFIED, main = main, cluster = cluster, content = true, ready = true)
        log.record(2, UltraStartupLog.Event.FALLBACK, main = main, cluster = cluster, reason = "Ultra main texture is blank")
        log.record(3, UltraStartupLog.Event.START, window = full, requested = panel, ordinary = false,
            reason = "private data\nforged event")
        UltraStartupLog(dir, direct).apply { persist = true }.record(4, UltraStartupLog.Event.START,
            window = full, requested = full, ordinary = true)
        val lines = File(dir, "ultra-startup.log").readLines()
        assertEquals(6, lines.size)
        assertTrue(lines[0].contains("display=0 window=1920x1080 requested=1920x1080 ordinary=true"))
        assertTrue(lines[1].contains("110=[coded=1920x1080 viewArea=1920x1080@0,0]"))
        assertTrue(lines[1].contains("111=[coded=1920x720 viewArea=1920x720@0,0]"))
        assertTrue(lines[2].contains("mainContent=true"))
        assertTrue(lines[3].endsWith("reason=blank_110"))
        assertTrue(lines[4].endsWith("requested=1920x720 ordinary=false reason=other"))
        assertFalse(lines.any { it.contains("private") || it.contains("forged") })
        assertTrue(lines[5].endsWith("requested=1920x1080 ordinary=true"))
    }

    @Test fun rotatesTwoSmallFilesAndNeverThrowsOnUnwritablePath() {
        val dir = folder.newFolder()
        val log = UltraStartupLog(dir, direct).apply { persist = true }
        repeat(700) { log.record(it.toLong(), UltraStartupLog.Event.REFRESH, main = main, cluster = cluster, attempt = 2, sent = false) }
        assertEquals(setOf("ultra-startup.previous", "ultra-startup.log"), dir.list()!!.toSet())
        assertTrue(dir.listFiles()!!.all { it.length() in 1L..32768L })
        assertTrue(File(dir, "ultra-startup.log").readLines().last().contains("run=699 "))
        UltraStartupLog(folder.newFile(), direct).apply { persist = true }.record(1, UltraStartupLog.Event.ACTIVE)
    }
}
