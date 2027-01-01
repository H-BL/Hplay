package com.hpplay.rail

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.shapes.PathShape
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.hpplay.SettingsPalette
import com.hpplay.cluster.ClusterClimate
import com.hpplay.cluster.HvacCommand
import com.hpplay.cluster.SgmwClimateService
import com.hpplay.host.R
import com.hpplay.cluster.CabinCommand
import com.hpplay.cluster.CabinPreset
import com.hpplay.cluster.CabinSetting
import com.hpplay.cluster.ClusterMediaFeed
import com.hpplay.cluster.ClusterTelemetrySnapshot
import com.hpplay.cluster.SgmwCabinService
import com.hpplay.cluster.WulingHubClusterTelemetrySource
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The edge band from the dock design: a full-bleed strip on the chosen edge that reserves its own
 * space (the projected picture is inset, never covered). Status chips sit on one side, quick
 * controls on the other, and an expand panel holds the full car controls.
 *
 * Every value renders together with its `status`: a reading that is not `ok`/`stale` shows `--`
 * instead of a made-up zero, and controls are disabled while the car is moving.
 */
class StatusRailView(
    context: Context,
    @Suppress("UNUSED_PARAMETER") palette: SettingsPalette,
    private val edge: StatusRailEdge,
    private val contentScale: Float = 1f,
    private val slim: Boolean = false,
    private val climateService: SgmwClimateService? = null,
) : LinearLayout(context) {
    private val oem = climateService ?: com.hpplay.cluster.SgmwClimateReader(context.applicationContext)

    private val cabin = oem as? SgmwCabinService
    private val hub = WulingHubClusterTelemetrySource(timeoutMs = 250)
    private var vehicle = ClusterTelemetrySnapshot()
    private var generation = 0L
    private var panelBody: FrameLayout? = null
    private var vehiclePage = false
    private var vehicleSummary: VehicleOverviewView? = null
    private var carLayers: F510CarLayers? = null
    private var layersRequested = false
    private var driveSummary: TextView? = null
    private val settingChips = linkedMapOf<CabinSetting, TextView>()
    private val presetChips = linkedMapOf<CabinPreset, TextView>()

    private companion object {
        const val AMBER = 0xFFFFB454.toInt()
        const val RED = 0xFFFF6B5E.toInt()
        const val REFRESH_MS = 1000L
        val DIRECTIONS = listOf("吹面", "吹脚", "面和脚", "脚和风挡")
    }

    private val horizontal = StatusRailSettings.isHorizontal(edge)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "status-band").apply { isDaemon = true } }

    private val components = StatusRailSettings.loadComponents(context)
    private val order = StatusRailSettings.loadOrder(context)

    private val style = StatusRailSettings.loadBandStyle(context)
    /** DAY/NIGHT force the surface; FOLLOW resolves from `display.nightMode` each poll. */
    private val forcedNight: Boolean? = when (StatusRailSettings.loadThemeMode(context)) {
        ThemeMode.DAY -> false
        ThemeMode.NIGHT -> true
        ThemeMode.FOLLOW -> null
    }
    private var nightNow: Boolean = forcedNight ?: palette.dark
    private val nightBand: Boolean get() = nightNow
    private val initialNight = when (style) {
        BandStyle.LIGHT -> false
        BandStyle.DARK -> true
        BandStyle.BLUE -> true
        BandStyle.GREEN -> true
        BandStyle.AUTO -> palette.dark
    }
    private var cBandTop: Int = 0
    private var cBandBottom: Int = 0
    private var cText: Int = 0
    private var cDim: Int = 0
    private var cLine: Int = 0
    private var cAccent: Int = 0
    private var cAccent2: Int = 0
    /** Icon/text colour that sits on top of the active gradient fill (dark, for contrast). */
    private val cOnIcon: Int = 0xFF071018.toInt()
    private var cPanelTop: Int = 0xFF1A2230.toInt()
    private var cPanelBottom: Int = 0xFF0D121B.toInt()
    private var cPanelStroke: Int = 0x33FFFFFF
    private var cChipBg: Int = 0x12FFFFFF
    private var cHairline: Int = 0x24FFFFFF

    init {
        resolvePalette()
    }

    /** Recomputes every surface colour; called once and again whenever day/night flips. */
    private fun resolvePalette() {
        val night = when (style) {
            BandStyle.LIGHT -> false
            BandStyle.DARK -> true
            BandStyle.BLUE -> true
            BandStyle.GREEN -> true
            BandStyle.AUTO -> nightNow
        }
        nightNow = night
        when {
            style == BandStyle.LIGHT || (style == BandStyle.AUTO && !night) -> {
                cBandTop = 0xF7FAFBFE.toInt(); cBandBottom = 0xF0EDF1F6.toInt()
                cText = 0xFF1B2430.toInt(); cDim = 0xFF6B7686.toInt()
                cLine = 0x1F000000; cAccent = 0xFF0B8F7E.toInt(); cAccent2 = 0xFF0A7BD4.toInt()
                cPanelTop = 0xFFFAFBFE.toInt(); cPanelBottom = 0xFFEFF2F6.toInt()
            }
            style == BandStyle.BLUE -> {
                cBandTop = 0xF50E2033.toInt(); cBandBottom = 0xF508111E.toInt()
                cText = 0xFFDCEBFF.toInt(); cDim = 0xFF7FA0C0.toInt()
                cLine = 0x332E5A8A; cAccent = 0xFF4FC3FF.toInt(); cAccent2 = 0xFF2E8BFF.toInt()
                cPanelTop = 0xFF0E2036.toInt(); cPanelBottom = 0xFF091426.toInt()
            }
            style == BandStyle.GREEN -> {
                cBandTop = 0xF50E271C.toInt(); cBandBottom = 0xF5081712.toInt()
                cText = 0xFFDCF5E6.toInt(); cDim = 0xFF7FA890.toInt()
                cLine = 0x332E8A5A; cAccent = 0xFF3DDC97.toInt(); cAccent2 = 0xFF27B489.toInt()
                cPanelTop = 0xFF0E271C.toInt(); cPanelBottom = 0xFF091812.toInt()
            }
            else -> {
                cBandTop = 0xF5181F2A.toInt(); cBandBottom = 0xF50C111A.toInt()
                cText = 0xFFE8ECF2.toInt(); cDim = 0xFF8B95A6.toInt()
                cLine = 0x29FFFFFF; cAccent = 0xFF38E1C6.toInt(); cAccent2 = 0xFF2EA8FF.toInt()
                cPanelTop = 0xFF1A2230.toInt(); cPanelBottom = 0xFF0D121B.toInt()
            }
        }
        cPanelStroke = if (night) cLine else 0x1F000000
        cChipBg = if (night) 0x12FFFFFF else 0x0F000000
        cHairline = if (night) 0x24FFFFFF else 0x1F000000
        (background as? GradientDrawable)?.apply {
            setColors(intArrayOf(cBandTop, cBandBottom))
        }
    }

    // ------------------------------------------------------------------ scheme helpers

    /** The band surface: a deep-space vertical gradient instead of a flat colour. */
    private fun bandBackground(): GradientDrawable = GradientDrawable().apply {
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setColors(intArrayOf(cBandTop, cBandBottom))
    }

    /** The one coloured accent of the scheme: a cyan→blue light along the docked edge. */
    private fun edgeGlow(): GradientDrawable = GradientDrawable().apply {
        orientation = if (horizontal) GradientDrawable.Orientation.LEFT_RIGHT
        else GradientDrawable.Orientation.TOP_BOTTOM
        setColors(
            intArrayOf(
                cAccent and 0x00FFFFFF,
                cAccent,
                cAccent2,
                cAccent2 and 0x00FFFFFF,
            ),
        )
        cornerRadius = d(1).toFloat()
    }

    /** Cyan→teal gradient used by every active control. */
    private fun gradFill(radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setColors(intArrayOf(cAccent, shade(cAccent, 0.72f)))
        cornerRadius = d(radiusDp).toFloat()
    }

    private fun shade(color: Int, factor: Float): Int {
        val r = ((color shr 16 and 0xFF) * factor).toInt().coerceIn(0, 255)
        val g = ((color shr 8 and 0xFF) * factor).toInt().coerceIn(0, 255)
        val b = ((color and 0xFF) * factor).toInt().coerceIn(0, 255)
        return (color and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    private fun accentStroke(): Int = (cAccent and 0x00FFFFFF) or 0x8A000000.toInt()

    private fun accentSoft(alpha: Int, color: Int = cAccent): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    /** Popup panel surface: the same deep-space gradient, slightly lighter than the band. */
    private fun panelBackground(): GradientDrawable = GradientDrawable().apply {
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setColors(intArrayOf(cPanelTop, cPanelBottom))
        cornerRadius = d(30).toFloat()
        setStroke(d(1), cPanelStroke)
    }

    private fun d(v: Int): Int = (v * contentScale * resources.displayMetrics.density).toInt()
    private fun sf(v: Float): Float = v * contentScale

    private class Chip(val icon: ImageView?, val badge: TextView?, val text: TextView, val label: TextView?)

    private val chips = LinkedHashMap<String, Chip>()
    private val controls = LinkedHashMap<String, View>()
    private lateinit var expandButton: View
    private lateinit var contentRow: LinearLayout
    private var acLabel: TextView? = null
    private var driveLabel: TextView? = null
    private var sceneLabel: TextView? = null
    private var panel: PopupWindow? = null

    private var running = false
    private var refreshing = false
    private var climate: com.hpplay.cluster.ClusterClimate? = null
    private val hvacSteps = HvacSteps()
    private var chipFrontDefrost: TextView? = null
    private val chipDirections = ArrayList<TextView>()

    private var climateTitle: TextView? = null
    private var tempValue: TextView? = null
    private var fanValue: TextView? = null
    private var chipPower: TextView? = null
    private var actionStatus: TextView? = null
    private var chipRecirc: TextView? = null
    private var chipAc: TextView? = null
    private var chipAuto: TextView? = null
    private var chipRearDefrost: TextView? = null
    private val fanLevels = ArrayList<TextView>()
    private val parkedKeys = ArrayList<TextView>()
    private var panelScale = 1f
    private var feedbackUntil = 0L
    private val panelWarning get() = if (nightBand) AMBER else 0xFF9A4900.toInt()
    private val panelAccent get() = if (nightBand) cAccent else shade(cAccent, 0.78f)

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, REFRESH_MS)
        }
    }

    init {
        // Root runs along the dock axis; the glow line hugs the docked edge and everything else is
        // the content row carrying the safety padding.
        orientation = if (horizontal) VERTICAL else HORIZONTAL
        background = bandBackground()
        val glow = View(context).apply { background = edgeGlow() }
        val glowLp = if (horizontal) {
            LinearLayout.LayoutParams(MATCH_PARENT, d(3))
        } else {
            LinearLayout.LayoutParams(d(3), MATCH_PARENT)
        }
        contentRow = LinearLayout(context).apply {
            orientation = if (horizontal) HORIZONTAL else VERTICAL
            gravity = if (horizontal) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
            if (horizontal) {
                setPadding(d(if (slim) 46 else 66), 0, d(if (slim) 46 else 66), 0)
            } else {
                setPadding(0, d(if (slim) 24 else 40), 0, d(if (slim) 24 else 40))
            }
        }
        val rowLp = if (horizontal) {
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
        }
        when (edge) {
            StatusRailEdge.TOP, StatusRailEdge.LEFT -> {
                addView(glow, glowLp)
                addView(contentRow, rowLp)
            }
            else -> {
                addView(contentRow, rowLp)
                addView(glow, glowLp)
            }
        }
        buildBand()
    }

    // ------------------------------------------------------------------ band

    private fun buildBand() {
        // 窄条重做：更紧凑但不挤，芯片 46dp、间距 12/9、圆角 12，数值 16.5sp。
        val gapMain = d(if (slim) 12 else 22)
        val gapCross = d(if (slim) 9 else 16)
        var first = true
        // One list: readouts and controls render in the same user-defined order.
        order.filter { it in components }.forEach { id ->
            if (StatusRailSettings.isControl(id)) {
                val button = buildControl(id)
                controls[id] = button
                contentRow.addView(button, controlParams(id, first, gapMain, gapCross))
            } else {
                contentRow.addView(buildChip(id), chipParams(first, gapMain, gapCross))
            }
            first = false
        }
        expandButton = buildExpand()
        val expandLp = if (horizontal) {
            LinearLayout.LayoutParams(d(if (slim) 40 else 48), d(if (slim) 40 else 48))
        } else {
            LinearLayout.LayoutParams(MATCH_PARENT, d(if (slim) 46 else 48))
        }
        if (!first) {
            if (horizontal) expandLp.marginStart = gapMain else expandLp.topMargin = gapCross
        }
        contentRow.addView(expandButton, expandLp)
    }

    /** Uniform rhythm: every element on the band shares the same gap to its neighbour. */
    private fun chipParams(first: Boolean, gapMain: Int, gapCross: Int): LinearLayout.LayoutParams {
        val lp = if (horizontal) LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        if (!first) {
            if (horizontal) lp.marginStart = gapMain else lp.topMargin = gapCross
        }
        return lp
    }

    private fun controlParams(id: String, first: Boolean, gapMain: Int, gapCross: Int): LinearLayout.LayoutParams {
        val pill = id == "ac" || id == "drive" || id == "scene"
        val size = d(if (slim) 40 else 52)
        val lp = when {
            horizontal && pill -> LinearLayout.LayoutParams(WRAP_CONTENT, size)
            horizontal -> LinearLayout.LayoutParams(size, size)
            else -> LinearLayout.LayoutParams(MATCH_PARENT, d(if (slim) 46 else 48))
        }
        if (!first) {
            if (horizontal) lp.marginStart = gapMain else lp.topMargin = gapCross
        }
        return lp
    }

    // ------------------------------------------------------------------ chips

    private fun buildChip(id: String): View {
        val holder = LinearLayout(context).apply {
            orientation = if (horizontal) HORIZONTAL else VERTICAL
            gravity = Gravity.CENTER
        }
        val baseSize = d(if (slim) 30 else 40)
        var icon: ImageView? = null
        var badge: TextView? = null
        if (id == "gear") {
            // The gear letter itself is the icon: a P badge on the shared gradient base.
            badge = TextView(context).apply {
                textSize = sf(if (slim) 13f else 17f)
                setTextColor(cAccent)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                gravity = Gravity.CENTER
                includeFontPadding = false
                background = GradientDrawable().apply {
                    cornerRadius = d(if (slim) 12 else 12).toFloat()
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    setColors(intArrayOf(accentSoft(0x52), accentSoft(0x33, cAccent2)))
                    setStroke(d(1), accentStroke())
                }
            }
        } else {
            icon = ImageView(context).apply {
                setImageResource(iconFor(id))
                setColorFilter(cAccent)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
        }
        val base = if (badge != null) {
            badge!!.apply { tag = "badge" }
        } else {
            FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = d(if (slim) 12 else 12).toFloat()
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    setColors(intArrayOf(accentSoft(0x45), accentSoft(0x2B, cAccent2)))
                }
                addView(icon, FrameLayout.LayoutParams(
                    (baseSize * 0.55f).toInt(), (baseSize * 0.55f).toInt(), Gravity.CENTER,
                ))
            }
        }
        val baseLp = LinearLayout.LayoutParams(baseSize, baseSize).apply {
            if (horizontal) marginEnd = d(10) else { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = d(6) }
        }
        holder.addView(base, baseLp)

        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = if (horizontal) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
        }
        val text = TextView(context).apply {
            textSize = sf(when {
                horizontal && slim -> 15f
                horizontal -> 21f
                else -> 13f
            })
            setTextColor(cText)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = d(if (horizontal) 200 else 120)
            gravity = if (horizontal) Gravity.CENTER_VERTICAL else Gravity.CENTER
        }
        column.addView(text, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val label = TextView(context).apply {
            this.text = labelFor(id)
            textSize = sf(when {
                horizontal && slim -> 9f
                horizontal -> 10.5f
                else -> 9f
            })
            setTextColor(cDim)
            includeFontPadding = false
            isSingleLine = true
            if (slim) visibility = View.GONE
            gravity = Gravity.CENTER
        }
        column.addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = d(if (horizontal) 2 else 3)
        })
        holder.addView(column, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        chips[id] = Chip(icon, badge, text, label)
        return holder
    }

    private fun labelFor(id: String): String = when (id) {
        "soc" -> "电量"
        "range" -> "续航"
        "gear" -> "档位"
        "speed" -> "车速"
        "climate" -> "空调"
        "doors" -> "车门"
        "sentry" -> "哨兵"
        "power" -> "功率"
        "charging" -> "充电状态"
        "trip" -> "里程"
        "media" -> "媒体"
        else -> ""
    }

    private fun iconFor(id: String): Int = when (id) {
        "soc" -> R.drawable.ic_chip_battery
        "speed" -> R.drawable.ic_chip_speed
        "location" -> R.drawable.ic_ctl_drive
        "climate" -> R.drawable.ic_dock_snow
        "range" -> R.drawable.ic_chip_range
        "doors" -> R.drawable.ic_chip_door
        "charging", "power" -> R.drawable.ic_dock_bolt
        "sentry" -> R.drawable.ic_dock_shield
        "temp" -> R.drawable.ic_dock_snow
        else -> R.drawable.ic_chip_door
    }

    // ------------------------------------------------------------------ controls

    private fun buildControl(id: String): View {
        if (id == "ac") return buildAcControl()
        if (id == "drive") return buildModeControl("drive")
        if (id == "scene") return buildModeControl("scene")
        return FrameLayout(context).apply {
        background = controlBackground(false)
        isClickable = true
        isFocusable = true
        pressFeedback(this)
        addView(ImageView(context).apply {
            setImageResource(
                when (id) {
                    "ac" -> R.drawable.ic_ctl_ac
                    "seat" -> R.drawable.ic_ctl_seat
                    "fog" -> R.drawable.ic_ctl_fog
                    "tailgate" -> R.drawable.ic_ctl_tailgate
                    else -> R.drawable.ic_ctl_drive
                },
            )
            setColorFilter(cText)
            layoutParams = FrameLayout.LayoutParams(d(if (slim) 18 else 26), d(if (slim) 18 else 26), Gravity.CENTER)
        })
        if (slim) visibility = View.GONE
        contentDescription = if (id == "fog") "灯光状态与设置" else "车门状态"
        setOnClickListener { showPanel() }
        }
    }

    /** 点击只打开面板，不循环切换车辆模式。 */
    private fun buildModeControl(kind: String): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = controlBackground(false)
        isClickable = true
        isFocusable = true
        pressFeedback(this)
        setPadding(d(14), 0, d(16), 0)
        val label = TextView(context).apply {
            text = if (kind == "drive") "驾驶 --" else "场景 --"
            textSize = sf(if (horizontal) 18f else 14f)
            setTextColor(cText)
            includeFontPadding = false
            isSingleLine = true
        }
        if (kind == "drive") driveLabel = label else sceneLabel = label
        addView(label)
        setOnClickListener { showPanel() }
    }

    /** 电源、压缩机、目标温度和风量独立显示，不从 A/C 开关推断制热。 */
    private fun buildAcControl(): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = controlBackground(false)
        isClickable = true
        isFocusable = true
        pressFeedback(this)
        setPadding(d(12), 0, d(16), 0)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_dock_snow)
            setColorFilter(cText)
            layoutParams = LinearLayout.LayoutParams(d(24), d(24)).apply { marginEnd = d(10) }
        })
        acLabel = TextView(context).apply {
            text = "空调 --"
            textSize = sf(if (horizontal) 18f else 14f)
            setTextColor(cText)
            includeFontPadding = false
            isSingleLine = true
        }
        addView(acLabel)
        setOnClickListener { showAcPanel() }
    }

    /** A quick press highlight; the persistent on/off look is applied by [controlBackground]. */
    private fun pressFeedback(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    (v.background as? GradientDrawable)?.setColor(accentSoft(0x5A))
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(70).start()
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(70).start()
                    refreshControlTint(v)
                }
            }
            false
        }
    }

    private fun refreshControlTint(view: View) {
        if (view === expandButton) {
            view.background = gradFill(if (slim) 13 else 16)
            return
        }
        val id = controls.entries.firstOrNull { it.value === view }?.key ?: return
        val on = when (id) {
            "ac" -> climate?.hvacOn == true
            "fog" -> vehicle.rearFogOn == true || vehicle.frontFogOn == true
            "tailgate" -> vehicle.tailgateOpen == true
            else -> false
        }
        view.background = controlBackground(on)
        (view as? FrameLayout)?.getChildAt(0)?.let { (it as? ImageView)?.setColorFilter(if (on) cOnIcon else cText) }
    }

    private fun controlBackground(active: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = d(if (slim) 13 else 16).toFloat()
        if (active) {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            setColors(intArrayOf(cAccent, shade(cAccent, 0.72f)))
        } else {
            setColor(cChipBg)
            setStroke(d(1), cLine)
        }
    }

    private fun buildExpand(): View = FrameLayout(context).apply {
        background = gradFill(if (slim) 13 else 16)
        isClickable = true
        pressFeedback(this)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_ctl_expand_up)
            setColorFilter(cOnIcon)
            layoutParams = FrameLayout.LayoutParams(d(if (slim) 18 else 24), d(if (slim) 18 else 24), Gravity.CENTER)
        })
        setOnClickListener { showPanel() }
    }

    // ------------------------------------------------------------------ expand panel

    private fun showPanel() = openPanel(expandButton, true)
    private fun showAcPanel() = openClimate(controls["ac"] ?: expandButton)

    /** 全屏车控不占用投影视区，切换两个页面不重建 CarPlay 会话。 */
    internal fun openClimate(anchor: View) = openPanel(anchor, false)

    internal fun openVehicle(anchor: View, onClose: () -> Unit) = openPanel(anchor, true, onClose)

    private fun openPanel(anchor: View, vehicleFirst: Boolean, onClose: (() -> Unit)? = null) {
        if (panel?.isShowing == true || !anchor.isAttachedToWindow) return
        val standalone = edge == StatusRailEdge.OFF
        if (standalone) start()
        // The rail and the full-screen gesture use different density factors. Fit both pages
        // to the visible window instead, using one 1280 × 720 coordinate system for type and hits.
        val window = anchor.rootView
        val visible = Rect().also { window.getWindowVisibleDisplayFrame(it) }
        val w = minOf(window.width, visible.width().takeIf { it > 0 } ?: window.width)
        val h = minOf(window.height, visible.height().takeIf { it > 0 } ?: window.height)
        panelScale = minOf(w / 1280f, h / 720f)
        val body = FrameLayout(context).apply {
            isClickable = true
            background = panelBackground().apply { cornerRadius = p(30).toFloat() }
        }
        panelBody = body
        val content = FrameLayout(context).apply {
            setBackgroundColor(0x78030A14)
            setOnClickListener { panel?.dismiss() }
            addView(body, FrameLayout.LayoutParams(p(1120), p(632), Gravity.CENTER))
        }
        val popup = PopupWindow(content, MATCH_PARENT, MATCH_PARENT, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        panel = popup
        popup.setOnDismissListener {
            if (panel === popup) {
                clearPanel()
                if (standalone) stop()
                onClose?.invoke()
            }
        }
        switchPanel(vehicleFirst)
        popup.showAtLocation(anchor, Gravity.CENTER, 0, 0)
    }

    private fun clearPanel() {
        ++hvacRequest
        hvacSteps.reset()
        panel = null
        panelBody = null
        actionStatus = null
        vehiclePage = false
        parkedKeys.clear()
        fanLevels.clear()
        chipDirections.clear()
        settingChips.clear()
        presetChips.clear()
        climateTitle = null; tempValue = null; fanValue = null
        chipPower = null; chipAc = null; chipAuto = null; chipRecirc = null
        chipFrontDefrost = null; chipRearDefrost = null
        driveSummary = null; vehicleSummary = null
    }

    private fun switchPanel(vehicleFirst: Boolean) {
        val body = panelBody ?: return
        vehiclePage = vehicleFirst
        ++hvacRequest
        hvacSteps.reset()
        feedbackUntil = 0L
        climate = oem.current()
        body.removeAllViews()
        val next = if (vehicleFirst) buildPanel() else buildAcPanel()
        body.addView(next, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (vehicleFirst) renderVehiclePanel() else renderClimatePanel()
    }

    private fun p(units: Int) = (units * panelScale + 0.5f).toInt()

    private fun panelColumn() = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(p(32), p(20), p(32), p(16))
    }

    private fun LinearLayout.row(height: Int, gap: Int = 0) = LinearLayout(context).also { row ->
        row.gravity = Gravity.CENTER_VERTICAL
        row.isBaselineAligned = false
        addView(row, LinearLayout.LayoutParams(MATCH_PARENT, p(height)).apply { topMargin = p(gap) })
    }

    private fun LinearLayout.cell(view: View?, width: Int = 0, gap: Int = 12) {
        addView(view, LinearLayout.LayoutParams(p(width), MATCH_PARENT, if (width == 0) 1f else 0f).apply {
            if (childCount > 0) marginStart = p(gap)
        })
    }

    private fun panelText(label: String, size: Int, color: Int = cText) = TextView(context).apply {
        text = label
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size * panelScale)
        setTextColor(color)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun panelKey(label: String, size: Int = 21, primary: Boolean = false, click: () -> Unit) =
        panelText(label, size).apply {
            gravity = Gravity.CENTER
            isFocusable = true
            val selected = intArrayOf(android.R.attr.state_selected)
            val normal = intArrayOf()
            val ink = if (nightBand) cOnIcon else android.graphics.Color.WHITE
            setTextColor(ColorStateList(arrayOf(selected, normal), intArrayOf(ink, cText)))
            fun face(active: Boolean) = GradientDrawable().apply {
                cornerRadius = p(if (primary) 22 else 16).toFloat()
                setColor(when {
                    active -> panelAccent
                    primary -> accentSoft(0x18)
                    else -> cChipBg
                })
                if (!active && primary) setStroke(p(2), accentStroke())
            }
            val states = StateListDrawable().apply {
                addState(selected, face(true))
                addState(normal, face(false))
            }
            background = RippleDrawable(ColorStateList.valueOf(accentSoft(0x58)), states, null)
            setOnClickListener { click() }
        }

    private fun climateKey(label: String, size: Int = 21, primary: Boolean = false, click: () -> Unit): TextView {
        val key = panelKey(label, size, primary) { if (climateReady()) click() }
        parkedKeys.add(key)
        return key
    }

    /** Same seated figure for the four outlets. The windscreen arrow is not front defrost. */
    private fun climateSymbol(direction: Int? = null): ShapeDrawable {
        val path = Path().apply {
            if (direction == null) {
                addArc(5f, 6f, 43f, 44f, -52f, 284f)
                moveTo(24f, 3f); lineTo(24f, 22f)
            } else {
                addCircle(36f, 8f, 5f, Path.Direction.CW)
                moveTo(35f, 18f); lineTo(32f, 31f); lineTo(19f, 31f); lineTo(13f, 44f)
                if (direction == 1 || direction == 3) {
                    moveTo(3f, 15f); lineTo(24f, 15f)
                    moveTo(18f, 9f); lineTo(24f, 15f); lineTo(18f, 21f)
                }
                if (direction != 1) {
                    moveTo(3f, 26f); lineTo(12f, 34f)
                    moveTo(4f, 35f); lineTo(12f, 34f); lineTo(12f, 26f)
                }
                if (direction == 4) {
                    moveTo(3f, 18f); lineTo(10f, 3f)
                    moveTo(20f, 22f); lineTo(20f, 6f)
                    moveTo(15f, 12f); lineTo(20f, 6f); lineTo(25f, 12f)
                }
            }
        }
        return ShapeDrawable(PathShape(path, 48f, 48f)).apply {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (direction == null) 4f else 3.5f
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
        }
    }

    private fun TextView.symbol(icon: android.graphics.drawable.Drawable, size: Int) {
        icon.setBounds(0, 0, p(size), p(size))
        icon.setTintList(textColors)
        setCompoundDrawables(null, icon, null, null)
        setPadding(0, p(if (size == 46) 18 else 10), 0, p(5))
        compoundDrawablePadding = p(5)
    }

    private fun buildAcPanel(): View {
        parkedKeys.clear()
        val root = panelColumn()
        val heading = root.row(56)
        heading.cell(panelText("原车空调", 29).apply { typeface = Typeface.DEFAULT_BOLD }, 136)
        climateTitle = panelText("", 18)
        heading.cell(climateTitle)
        heading.cell(panelKey("车控  ›") { switchPanel(true) }, 138)
        heading.cell(panelKey("×", 32) { panel?.dismiss() }.apply { contentDescription = "关闭面板" }, 62)

        val mainRow = root.row(144, 18)
        chipPower = climateKey("空调电源", 24, primary = true) { toggleAc() }.apply {
            symbol(climateSymbol(), 46)
        }
        chipAc = climateKey("A/C", 24) {
            val current = oem.current()
            if (climate.canSetAc() && current.canSetAc()) {
                selectSwitch("A/C", current?.compressorOn, HvacCommand::Compressor)
            } else openOemPanel()
        }.apply { context.getDrawable(R.drawable.ic_dock_snow)?.mutate()?.let { symbol(it, 46) } }
        mainRow.cell(chipPower, 220)
        mainRow.cell(chipAc, 220)
        mainRow.cell(climateKey("−", 44) { adjustTemperature(-HvacCommand.STEP_C) }.apply {
            contentDescription = "降低温度 0.5℃"
            setTextColor(if (nightBand) 0xFF83C9FF.toInt() else cAccent2)
        }, 100, 24)
        tempValue = climateKey("", 56) { chooseTemperature() }
        mainRow.cell(tempValue)
        mainRow.cell(climateKey("+", 42) { adjustTemperature(HvacCommand.STEP_C) }.apply {
            contentDescription = "升高温度 0.5℃"
            setTextColor(if (nightBand) 0xFFFFB28B.toInt() else 0xFFB24A1D.toInt())
        }, 100)

        val fan = root.row(78, 20)
        fanValue = panelText("风速", 21).apply { gravity = Gravity.CENTER }
        fan.cell(fanValue, 92)
        fan.cell(climateKey("−", 32) { changeFan(-1) }.apply { contentDescription = "降低风速" })
        fanLevels.clear()
        for (level in 0..HvacCommand.MAX_FAN) {
            val key = climateKey("$level", 25) { setFanLevel(level) }.apply {
                contentDescription = if (level == 0) "0 档，关闭空调" else "风速 $level 档"
            }
            fanLevels.add(key)
            fan.cell(key, gap = 8)
        }
        fan.cell(climateKey("+", 32) { changeFan(1) }.apply { contentDescription = "提高风速" }, gap = 8)

        val outlets = root.row(92, 14)
        outlets.cell(panelText("风向", 21).apply { gravity = Gravity.CENTER }, 92)
        chipDirections.clear()
        for (direction in HvacCommand.directions) {
            val key = climateKey(DIRECTIONS[direction - 1]) { setFanDirection(direction) }
            key.symbol(climateSymbol(direction), 42)
            chipDirections.add(key)
            outlets.cell(key)
        }

        val extra = root.row(90, 20)
        chipRecirc = climateKey("循环模式") { toggleRecirculation() }
        chipAuto = climateKey("AUTO") {
            val current = oem.current()
            when {
                !climate.hasAutoControl() || !current.hasAutoControl() -> openOemPanel()
                current?.autoClimateOn == true || climate?.autoClimateOn == true ->
                    feedback(context.getString(R.string.hvac_manual_auto_exit))
                // 状态未知时也允许下发：原车只有“开启请求”，重复请求无害。
                else -> sendHvac(HvacCommand.EnableAuto, "开启 AUTO")
            }
        }
        chipFrontDefrost = climateKey("前除霜") { toggleFrontDefrost() }
        chipRearDefrost = climateKey("后除霜") {
            val current = oem.current()
            if (climate.canSetRear() && current.canSetRear()) {
                selectSwitch("后除霜", current?.rearDefrostOn, HvacCommand::RearDefrost)
            } else openOemPanel()
        }
        extra.cell(chipRecirc); extra.cell(chipAuto); extra.cell(chipFrontDefrost); extra.cell(chipRearDefrost)

        val footer = root.row(44, 16)
        actionStatus = panelText("", 18, cDim).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        footer.cell(actionStatus)
        footer.cell(panelText("0 档关闭空调", 17, cDim).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }, 160)
        return root
    }

    private fun changeFan(delta: Int) {
        val level = oem.current()?.fanLevel
        val target = hvacSteps.fanTarget(level, delta)
        if (target != null) setFanLevel(target)
        else feedback(if (level == null) "请直接选择风速档位" else "已到风速调节范围边界", panelWarning)
    }

    private fun setFanLevel(level: Int) {
        if (HvacCommand.fanLevel(level) == null) return
        hvacSteps.setFanTarget(level)
        sendHvac(HvacCommand.Fan(level), if (level == 0) "0 档（关闭空调）" else "风速 $level 档")
    }

    private fun buildPanel(): View {
        val root = panelColumn()
        val header = root.row(56)
        driveSummary = panelText("车辆状态", 25).apply { typeface = Typeface.DEFAULT_BOLD }
        header.cell(driveSummary)
        header.cell(panelKey("‹  空调") { switchPanel(false) }, 138)
        header.cell(panelKey("×", 32) { panel?.dismiss() }.apply { contentDescription = "关闭面板" }, 62)
        val scenes = StatusRailSettings.showSceneSection(context)
        val body = root.row(460, 18)
        vehicleSummary = VehicleOverviewView(context, cText, cDim, panelAccent, panelWarning, cChipBg)
        body.cell(vehicleSummary, 480)
        val actions = LinearLayout(context).apply { orientation = VERTICAL }
        body.cell(actions, gap = 28)
        if (!layersRequested && !worker.isShutdown) {
            layersRequested = true
            val app = context.applicationContext
            worker.execute {
                val car = F510CarLayers.load(app)
                main.post {
                    carLayers = car
                    if (running && vehiclePage) vehicleSummary?.update(vehicle, car)
                }
            }
        }
        presetChips.clear()
        if (scenes) {
            actions.row(28, 4).cell(panelText("原车空调预设", 18, cDim))
            val presets = actions.row(68, 8)
            for (mode in listOf(CabinPreset.COOL, CabinPreset.WARM, CabinPreset.OFF)) {
                val chip = panelKey(mode.label) { confirmCabin(CabinCommand.Preset(mode), mode.label) }
                presetChips[mode] = chip
                presets.cell(chip)
            }
        }
        actions.row(28, if (scenes) 20 else 4).cell(panelText("照明与提示", 18, cDim))
        settingChips.clear()
        for (pair in CabinSetting.entries.chunked(2)) {
            val line = actions.row(if (scenes) 74 else 94, 10)
            for (key in pair) {
                val chip = panelKey(key.label, 20) { selectSetting(key) }
                settingChips[key] = chip
                line.cell(chip)
            }
        }
        actions.row(28, 18).cell(panelText("原车入口", 18, cDim))
        val buttons = actions.row(if (scenes) 68 else 86, 8)
        parkedKeys.clear()
        buttons.cell(panelKey("原车空调  ›") { openOemPanel() })
        buttons.cell(panelKey("车辆设置  ›") {
            if (!running || !vehiclePage || panel?.isShowing != true) return@panelKey
            if (InterfaceProbe.openVehicleSettings(context)) panel?.dismiss()
            else actionStatus?.text = "原车设置不可用，请从车机桌面打开"
        })
        actionStatus = panelText("", 18, cDim)
        root.row(40, 12).cell(actionStatus)
        return root
    }

    private fun showParkingState(parked: Boolean) {
        for (key in parkedKeys) {
            key.isEnabled = parked
            key.alpha = if (parked) 1f else 0.52f
        }
    }

    private fun renderVehiclePanel() {
        val current = cabin?.cabin()
        val ready = oem.canAdjust()
        val parked = (oem as? com.hpplay.cluster.SgmwClimateReader)?.parkedNow() == true
        showParkingState(ready)
        driveSummary?.text = if (ready) "车控 · 可调节" else "车控 · 等待实时车况"
        driveSummary?.setTextColor(if (ready) cText else panelWarning)
        vehicleSummary?.update(vehicle, carLayers)
        for ((mode, chip) in presetChips) {
            val active = mode == current?.preset && mode != CabinPreset.OFF
            chip.isSelected = active
            chip.isEnabled = ready && mode.allowedFrom(current?.preset)
            chip.alpha = if (ready && (active || chip.isEnabled)) 1f else 0.5f
        }
        for ((key, chip) in settingChips) {
            val reading = current?.settings?.get(key)
            val value = reading?.let { key.options.getOrNull(it.code - 1) }
            chip.text = "${key.label} · ${value ?: "暂无回读"}"
            chip.isEnabled = parked && reading?.writable == true
            chip.alpha = if (chip.isEnabled) 1f else 0.6f
        }
        if (actionStatus?.text.isNullOrEmpty()) {
            actionStatus?.text = "空调预设可随时调节；照明与提示需驻车。寻车、锁车仅设置提示方式。"
        }
    }

    private fun selectSetting(key: CabinSetting) {
        val current = cabin?.cabin()?.settings?.get(key) ?: return
        if ((oem as? com.hpplay.cluster.SgmwClimateReader)?.parkedNow() != true || !current.writable) return
        val owner = actionStatus
        AlertDialog.Builder(context).setTitle(key.label).setItems(key.options.toTypedArray()) { _, index ->
            if (owner !== actionStatus || !vehiclePage || index + 1 == current.code) return@setItems
            confirmCabin(CabinCommand.Setting(key, index + 1), "${key.label} · ${key.options[index]}")
        }.show()
    }

    private fun confirmCabin(command: CabinCommand, label: String) {
        val service = cabin ?: return
        val before = service.cabin() ?: return
        val owner = panel ?: return
        val status = actionStatus ?: return
        fun allowed() = if (command is CabinCommand.Setting) {
            (oem as? com.hpplay.cluster.SgmwClimateReader)?.parkedNow() == true
        } else oem.canAdjust()
        if (!running || !vehiclePage || !allowed() || !before.allows(command)) return
        val detail = when (command) {
            is CabinCommand.Preset -> if (command.target == CabinPreset.OFF) "将关闭当前空调预设。" else "由原车调整温度、风向和风量，风量可能升至最高档。"
            is CabinCommand.Setting -> "只修改原车偏好，以车辆回读为准。"
        }
        AlertDialog.Builder(context).setTitle(label).setMessage(detail).setNegativeButton("取消", null)
            .setPositiveButton("确认") { _, _ ->
                if (!running || !vehiclePage || owner !== panel || !owner.isShowing || status !== actionStatus) return@setPositiveButton
                if (!allowed() || service.cabin() != before) {
                    status.text = "车况已变化，请重新选择"
                    return@setPositiveButton
                }
                val request = ++hvacRequest
                status.text = "$label · 请求中"
                service.sendCabin(command) { sent ->
                    main.post {
                        if (!running || status !== actionStatus || request != hvacRequest) return@post
                        status.text = if (sent) "$label · 已发给原车，以回读为准" else "$label · 未确认，请查看原车设置"
                        status.setTextColor(if (sent) cAccent else RED)
                    }
                }
            }.show()
    }

    // ------------------------------------------------------------------ data

    fun start() {
        if (running) return
        running = true
        if (climateService == null) oem.start()
        generation++
        main.post(poll)
    }

    fun stop() {
        running = false
        if (climateService == null) oem.stop()
        climate = null
        vehicle = ClusterTelemetrySnapshot()
        generation++
        main.removeCallbacks(poll)
        val popup = panel
        clearPanel()
        popup?.dismiss()
    }

    internal fun dispose() {
        stop()
        if (climateService == null) oem.close()
        worker.shutdown()
    }

    override fun onDetachedFromWindow() {
        if (climateService == null) stop()
        super.onDetachedFromWindow()
    }

    private fun refresh() {
        if (!running) return
        climate = oem.current()
        if (vehiclePage) renderVehiclePanel() else renderClimatePanel()
        if (refreshing || (edge == StatusRailEdge.OFF && !vehiclePage)) return
        refreshing = true
        val owner = generation
        val app = context.applicationContext
        val readSentry = edge != StatusRailEdge.OFF && "sentry" in components
        worker.execute {
            val snapshot = runCatching {
                val raw = hub.read()
                (oem as? com.hpplay.cluster.SgmwClimateReader)?.correctDoorPositions(raw) ?: raw
            }.getOrElse { ClusterTelemetrySnapshot() }
            main.post {
                refreshing = false
                if (running && generation == owner) applyReadings(snapshot)
            }
            if (readSentry) {
                val recording = runCatching { SentryState.readRecording(app) }.getOrNull()
                main.post { if (running && generation == owner) renderSentry(recording) }
            }
        }
    }

    var onDataReady: (() -> Unit)? = null
    private var dataReadyFired = false

    private fun applyReadings(readings: ClusterTelemetrySnapshot) {
        vehicle = readings
        if (!dataReadyFired && (readings.hasDisplayFields || climate != null || ClusterMediaFeed.current?.hasTrack == true)) {
            dataReadyFired = true
            onDataReady?.invoke()
        }
        chips["soc"]?.let { chip ->
            val soc = readings.socPercent
            val charging = readings.charging == true
            chip.text.text = if (soc == null) "--" else "$soc%"
            chip.label?.text = if (charging) "充电中" else "电量"
            val color = when {
                charging -> AMBER
                soc == null -> cText
                soc < 20 -> RED
                soc < 40 -> AMBER
                else -> cAccent
            }
            chip.text.setTextColor(color)
            chip.icon?.setColorFilter(color)
        }
        chips["range"]?.let { chip ->
            val range = readings.combinedRangeKm
            chip.text.text = if (range == null) "--" else "$range km"
            val color = when {
                range == null -> cText
                range < 30 -> RED
                range < 80 -> AMBER
                else -> cAccent
            }
            chip.text.setTextColor(color)
            chip.icon?.setColorFilter(color)
        }
        chips["gear"]?.let { chip ->
            val gear = readings.gear
            chip.badge?.visibility = if (gear == null) View.GONE else View.VISIBLE
            chip.badge?.text = gear.orEmpty()
            chip.text.text = if (gear == "P" && readings.speedKmh == 0) "驻车" else gear ?: "--"
        }
        chips["speed"]?.let { chip ->
            chip.text.text = readings.speedKmh?.let { "$it km/h" } ?: "--"
            chip.icon?.setColorFilter(cText)
        }
        val hvac = oem.current()
        climate = hvac
        val power = hvac?.hvacOn
        val on = power == true
        val temp = hvac?.targetTemperatureC
        val level = hvac?.fanLevel
        acLabel?.let { label ->
            label.text = when {
                power == false -> if (horizontal) "空调 关" else "关"
                !horizontal -> temp?.let { "${format(it, 1)}℃" } ?: if (on) "开" else "--"
                else -> buildString {
                    append(if (on) "空调 开" else "空调 --")
                    if (hvac?.compressorOn == true) append(" · A/C")
                    temp?.let { append(" ${format(it, 1)}℃") }
                    level?.let { append(" · ${it}档") }
                }
            }
            label.setTextColor(if (on) cOnIcon else cText)
            val container = label.parent as? View
            container?.background = controlBackground(on)
            (container as? LinearLayout)?.getChildAt(0)?.let {
                (it as? ImageView)?.setColorFilter(if (on) cOnIcon else cText)
            }
        }
        chips["climate"]?.let { chip ->
            chip.text.text = when {
                power == false -> "空调 · 关"
                temp != null && level != null -> "${format(temp, 1)}℃ · ${level}档"
                temp != null -> "${format(temp, 1)}℃"
                on -> "空调 · 开"
                else -> "--"
            }
            val color = if (on) cAccent else cText
            chip.text.setTextColor(color)
            chip.icon?.setColorFilter(color)
        }
        chips["doors"]?.let { chip ->
            val warn = readings.doorsOpen == true || readings.openDoors.isNotEmpty()
            chip.text.text = VehicleRailText.doors(readings)
            chip.text.setTextColor(if (warn) AMBER else cText)
            chip.icon?.setColorFilter(if (warn) AMBER else cText)
        }
        chips["power"]?.text?.text = readings.powerKw?.let { "${format(it.toDouble(), 1)} kW" } ?: "--"
        chips["charging"]?.text?.text = VehicleRailText.charge(readings)
        chips["trip"]?.text?.text = readings.tripKm?.let { "${format(it, 1)} km" } ?: "--"
        chips["media"]?.text?.text = ClusterMediaFeed.current?.title ?: "--"
        driveLabel?.text = "驾驶 ${VehicleRailText.drive(readings)}"
        sceneLabel?.text = when (val scene = cabin?.cabin()?.preset) {
            null -> "预设 --"
            CabinPreset.OFF -> "预设 关"
            else -> scene.label
        }
        if (vehiclePage) renderVehiclePanel() else renderClimatePanel()
        controls["fog"]?.let(::refreshControlTint)
        controls["tailgate"]?.let(::refreshControlTint)
        controls["ac"]?.let { view ->
            view.background = controlBackground(on)
            (view as? FrameLayout)?.getChildAt(0)?.let { (it as? ImageView)?.setColorFilter(if (on) cOnIcon else cText) }
        }
    }

    private fun ClusterClimate?.canSetAc() = this?.compressorWritable == true && compressorOn != null
    // 本车写过一次属性后读不回状态：仍允许操作，后除霜由选择器显式选开/关，AUTO 只有开启请求。
    private fun ClusterClimate?.canSetRear() = this?.rearDefrostWritable == true
    private fun ClusterClimate?.hasAutoControl() = this?.autoEnableSupported == true && autoClimateOn != true

    private fun TextView.readout(title: String, detail: String) {
        val label = "$title\n$detail"
        if (TextUtils.equals(text, label)) return
        maxLines = 2
        setLineSpacing(p(3).toFloat(), 1f)
        text = android.text.SpannableString(label).apply {
            setSpan(android.text.style.AbsoluteSizeSpan(p(17)), title.length + 1, length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun renderClimatePanel() {
        if (panelBody == null || vehiclePage) return
        val state = climate
        val ready = oem.supported && oem.canAdjust()
        if (!ready) {
            closeChoices()
            hvacSteps.reset()
        }
        showParkingState(ready)
        climateTitle?.text = when {
            !oem.supported -> "当前版本不支持直连，请使用原车空调"
            !ready && state == null -> "暂无回读 · 等待实时车况"
            !ready -> "等待实时车况，暂不可调"
            else -> "可调节"
        }
        climateTitle?.setTextColor(if (ready) panelAccent else panelWarning)
        if (android.os.SystemClock.elapsedRealtime() >= feedbackUntil) {
            actionStatus?.text = "显示原车回读  ·  -- 表示暂无回读"
            actionStatus?.setTextColor(cDim)
        }

        // Only reported values drive the large numbers and selected states, never HvacSteps.
        val temp = state?.targetTemperatureC?.let { format(it, 1) } ?: "--"
        tempValue?.readout("$temp ℃", "目标温度 · 点按选择")
        val level = state?.fanLevel
        fanValue?.readout("风速", level?.let { "$it 档" } ?: if (state?.fanAuto == true) "AUTO" else "--")
        fanLevels.forEachIndexed { index, key -> key.isSelected = level == index }
        chipDirections.forEachIndexed { index, key -> key.isSelected = state?.fanDirection == index + 1 }

        fun toggle(key: TextView?, title: String, value: Boolean?, direct: Boolean = true) {
            val actual = when (value) { true -> "开"; false -> "关"; null -> "--" }
            val detail = when {
                !direct -> "$actual · 原车 ›"
                key === chipAuto && value == true -> "开 · 手动退出"
                else -> actual
            }
            key?.readout(title, detail)
            key?.isSelected = value == true
        }
        toggle(chipPower, "空调电源", state?.hvacOn)
        toggle(chipAc, "A/C", state?.compressorOn, state.canSetAc())
        toggle(chipAuto, "AUTO", state?.autoClimateOn, state.hasAutoControl())
        toggle(chipRearDefrost, "后除霜", state?.rearDefrostOn, state.canSetRear())
        toggle(chipFrontDefrost, "前除霜", state?.frontDefrostOn)
        chipRecirc?.readout("循环模式", when (state?.recirculationOn) {
            true -> "内循环"; false -> "外循环"; null -> "--"
        })
        chipRecirc?.isSelected = state?.recirculationOn == true
    }

    // ------------------------------------------------------------------ actions

    private fun feedback(message: String, color: Int = cText) {
        feedbackUntil = android.os.SystemClock.elapsedRealtime() + 4_000L
        actionStatus?.text = message
        actionStatus?.setTextColor(color)
    }

    private fun climateReady(): Boolean {
        if (!running || vehiclePage || panel?.isShowing != true) return false
        if (oem.supported && oem.canAdjust()) return true
        climate = oem.current()
        renderClimatePanel()
        feedback("未操作 · 等待实时车况", panelWarning)
        return false
    }

    private fun openOemPanel() {
        if (!running || panel?.isShowing != true) return
        when {
            !oem.supported -> feedback("当前版本不支持直连", panelWarning)
            oem.openPanel(context) -> panel?.dismiss()
            else -> feedback("无法打开原车空调，请从车机桌面打开", panelWarning)
        }
    }

    private fun toggleAc() = selectSwitch("空调电源", oem.current()?.hvacOn, HvacCommand::Power)

    /** 没有可靠回读时让用户明确选择目标，不能把未知状态当成关闭。 */
    private fun selectSwitch(title: String, value: Boolean?, command: (Boolean) -> HvacCommand) {
        fun applyTarget(on: Boolean) = sendHvac(command(on), "$title · ${if (on) "开启" else "关闭"}")
        if (value != null) applyTarget(!value)
        else showChoices(title, listOf("开启", "关闭"), 2) { applyTarget(it == 0) }
    }

    private fun renderSentry(recording: Boolean?) {
        val chip = chips["sentry"] ?: return
        chip.text.text = when (recording) {
            true -> if (slim) "REC" else "录制中"
            false -> "待机"
            null -> "--"
        }
        val color = if (recording == true) cAccent else cDim
        chip.text.setTextColor(color)
        chip.icon?.setColorFilter(color)
    }

    private fun toggleFrontDefrost() = selectSwitch("前除霜", oem.current()?.frontDefrostOn, HvacCommand::FrontDefrost)

    private fun setFanDirection(direction: Int) {
        sendHvac(HvacCommand.Direction(direction), DIRECTIONS[direction - 1])
    }

    private fun toggleRecirculation() {
        val labels = listOf("内循环", "外循环")
        showChoices("循环模式", labels, 2) { index ->
            sendHvac(HvacCommand.Recirculation(index == 0), labels[index])
        }
    }

    private fun adjustTemperature(delta: Double) {
        val actual = oem.current()?.targetTemperatureC
        val target = hvacSteps.temperatureTarget(actual, delta)
        when {
            target != null -> setTemperature(target)
            actual == null -> chooseTemperature()
            else -> feedback("温度可调范围为 17–33 ℃", panelWarning)
        }
    }

    private fun chooseTemperature() {
        val count = ((HvacCommand.MAX_C - HvacCommand.MIN_C) / HvacCommand.STEP_C).toInt() + 1
        val choices = List(count) { HvacCommand.MIN_C + it * HvacCommand.STEP_C }
        showChoices("选择目标温度", choices.map { "${format(it, 1)}℃" }, 11) { setTemperature(choices[it]) }
    }

    /** Each choice is explicit. Keep the picker inside this popup, including when parking is lost. */
    private fun showChoices(title: String, labels: List<String>, columns: Int, select: (Int) -> Unit) {
        val body = panelBody ?: return
        if (body.childCount != 1 || !climateReady()) return
        val picker = panelColumn()
        val heading = picker.row(60)
        heading.cell(panelText(title, 28).apply { typeface = Typeface.DEFAULT_BOLD })
        heading.cell(panelText("点按即发送", 18, cDim), 120)
        heading.cell(panelKey("取消") { closeChoices() }, 138)
        val rows = labels.chunked(columns)
        rows.forEachIndexed { line, group ->
            val row = picker.row(144, when {
                rows.size == 1 -> 150
                line == 0 -> 36
                else -> 14
            })
            group.forEachIndexed { column, label ->
                row.cell(panelKey(label, if (columns == 2) 28 else 22) {
                    if (picker.parent !== body || !climateReady()) return@panelKey
                    closeChoices()
                    select(line * columns + column)
                }, gap = 8)
            }
        }
        body.getChildAt(0).visibility = View.GONE
        body.addView(picker, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun closeChoices() {
        val body = panelBody ?: return
        if (body.childCount == 2) {
            body.removeViewAt(1)
            body.getChildAt(0).visibility = View.VISIBLE
        }
    }

    private fun setTemperature(target: Double) {
        if (HvacCommand.temperatureC(target) == null) return
        hvacSteps.setTemperatureTarget(target)
        sendHvac(HvacCommand.Temperature(target), "设定 ${format(target, 1)}℃")
    }

    private var hvacRequest = 0L

    private fun sendHvac(command: HvacCommand, label: String) {
        if (!climateReady()) return
        if (command is HvacCommand.Property && oem.current()?.supports(command) != true) {
            feedback("原车状态已变化，请重新选择", panelWarning)
            return
        }
        val request = ++hvacRequest
        val status = actionStatus ?: return
        feedback("$label · 请求中")
        oem.sendAsync(command) { sent ->
            main.post {
                if (!running || request != hvacRequest || status !== actionStatus) return@post
                if (!sent) hvacSteps.reset()
                if (sent) feedback("$label · 已发送，待原车确认", panelAccent)
                else feedback("$label · 未确认，请查看原车空调", panelWarning)
            }
        }
    }

    private fun format(value: Double, decimals: Int): String =
        if (decimals == 0 && value == Math.floor(value) && !value.isInfinite()) {
            value.toLong().toString()
        } else {
            String.format(Locale.US, "%.${decimals}f", value)
        }
}
