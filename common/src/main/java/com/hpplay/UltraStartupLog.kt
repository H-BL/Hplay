package com.hpplay

import com.hpplay.airplay.AirPlayWindowSize
import com.hpplay.airplay.ScreenViewArea
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 仅记录双屏启动状态，不进入普通会话日志、上传包或系统备份。 */
internal class UltraStartupLog(
    directory: File,
    private val writer: Executor = worker,
) {
    enum class Event { START, ACTIVE, OUTPUT, REFRESH, QUALIFIED, FALLBACK, FAILED, ENDED }

    private val current = File(directory, "ultra-startup.log")
    private val previous = File(directory, "ultra-startup.previous")
    private val recent = ArrayDeque<String>()
    @Volatile var persist = false

    fun summary(): String = synchronized(recent) { recent.joinToString("\n") }

    fun record(
        run: Long, event: Event, window: AirPlayWindowSize? = null, requested: AirPlayWindowSize? = null,
        main: ScreenViewArea? = null, cluster: ScreenViewArea? = null, attempt: Int? = null,
        ordinary: Boolean? = null, content: Boolean? = null, ready: Boolean? = null, sent: Boolean? = null,
        displayId: Int? = null, reason: String? = null,
    ) {
        val time = System.currentTimeMillis()
        val entry = buildString {
            append("run=$run event=$event")
            displayId?.let { append(" display=$it") }
            window?.let { append(" window=${it.width}x${it.height}") }
            requested?.let { append(" requested=${it.width}x${it.height}") }
            ordinary?.let { append(" ordinary=$it") }
            main?.let { append(" 110=[$it]") }
            cluster?.let { append(" 111=[$it]") }
            attempt?.let { append(" refresh=$it") }
            ready?.let { append(" ready=$it") }
            content?.let { append(" mainContent=$it") }
            sent?.let { append(" sent=$it") }
            reason?.let { append(" reason=${failureCode(it)}") }
        }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(time))
        val line = "$stamp $entry"
        synchronized(recent) {
            if (recent.size >= 24) recent.removeFirst()
            recent.addLast(line)
        }
        if (!persist) return
        writer.execute {
            // 诊断不可影响连接或解码；只保留当前和上一份，每份最多 32 KiB。
            if (!persist) return@execute
            runCatching {
                val bytes = "$line\n".toByteArray(Charsets.UTF_8)
                if (current.length() + bytes.size > MAX_BYTES && !current.renameTo(previous)) return@runCatching
                current.appendBytes(bytes)
            }
        }
    }

    private fun failureCode(reason: String): String = when (reason) {
        "Ultra main texture is blank" -> "blank_110"
        "Ultra main texture unavailable" -> "unreadable_110"
        "Ultra main stream has no recent decoded output" -> "no_frame_110"
        "Ultra main view area is still the fixed center panel" -> "fixed_area_110"
        "Ultra main full window not confirmed" -> "incomplete_area_110"
        "Ultra cluster full window not confirmed" -> "incomplete_area_111"
        "Ultra protocols or layout not ready" -> "protocol_not_ready"
        "Ultra uiSync ready but cluster stream produced no frames" -> "no_frame_111"
        "Ultra uiSync did not become ready" -> "uisync_not_ready"
        else -> "other"
    }

    private companion object {
        const val MAX_BYTES = 32 * 1024
        val worker = ThreadPoolExecutor(
            0, 1, 10L, TimeUnit.SECONDS, ArrayBlockingQueue(64),
            { r -> Thread(r, "ultra-startup-log").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy(),
        )
    }
}
