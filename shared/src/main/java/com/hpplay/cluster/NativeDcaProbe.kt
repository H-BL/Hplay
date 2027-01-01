package com.hpplay.cluster

import com.hpplay.ultra.UltraThemeCatalog
import com.hpplay.ultra.UltraThemeRuntime

/** 只统计实际送往基座的 Zone1 内部像素。没有截图、曲名或车况；有对比度也不等于内容正确。 */
internal class NativeDcaProbe(private val width: Int, private val height: Int) {
    private var component: String? = null
    private var nextSampleMs = 0L
    private var samples = 0

    fun sample(scene: UltraThemeRuntime.Scene?, rgba: ByteArray, nowMs: Long): String? {
        if (component != scene?.component) {
            component = scene?.component
            samples = 0
            nextSampleMs = nowMs
        }
        val page = scene?.nativePage ?: return null
        if (scene.layoutId == UltraThemeCatalog.MAPS_MEDIA || scene.popovers.isNotEmpty() ||
            samples >= 3 || nowMs < nextSampleMs || width < 64 || height < 48 || rgba.size != width * height * 4
        ) return null
        val zone = UltraThemeCatalog.dynamicCard
        var dark = 0
        var bright = 0
        var low = 255
        var high = 0
        for (row in 0 until 24) for (col in 0 until 30) {
            val x = (zone.x + 10 + col * 20) * width / 1920
            val y = (zone.y + 10 + row * 20) * height / 720
            val i = (y * width + x) * 4
            val luma = ((rgba[i].toInt() and 255) * 3 + (rgba[i + 1].toInt() and 255) * 6 +
                (rgba[i + 2].toInt() and 255)) / 10
            if (luma < 12) dark++
            if (luma > 80) bright++
            low = minOf(low, luma)
            high = maxOf(high, luma)
        }
        samples++
        nextSampleMs = nowMs + if (samples == 1) 700L else 1_500L
        return "DCA page=$page sample=$samples dark=$dark/720 bright=$bright/720 span=${high - low}"
    }
}
