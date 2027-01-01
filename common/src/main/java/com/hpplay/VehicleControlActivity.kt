package com.hpplay

import android.os.Bundle
import android.widget.FrameLayout
import com.hpplay.rail.StatusRailEdge
import com.hpplay.rail.StatusRailView

/** 车厂入口只显示本地面板；不解析手机传来的 Intent，也不自动执行任何车控。 */
class VehicleControlActivity : LanguageAwareActivity() {
    private var panel: StatusRailView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x88000000.toInt())
            setOnClickListener { finish() }
        }
        setContentView(root)
        root.post {
            if (isFinishing || isDestroyed || !root.isAttachedToWindow) return@post
            val scale = (minOf(root.width / 960f, root.height / 840f) / resources.displayMetrics.density).coerceAtMost(1f)
            if (scale <= 0f) return@post finish()
            val vehicle = StatusRailView(this, SettingsPalette.of(true), StatusRailEdge.OFF, scale)
            panel = vehicle
            vehicle.openVehicle(root) { finish() }
        }
    }

    override fun onPause() {
        panel?.dispose()
        panel = null
        if (!isFinishing) finish()
        super.onPause()
    }
}
