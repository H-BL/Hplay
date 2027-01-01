package com.hpplay.cluster

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import androidx.core.graphics.withClip
import com.hpplay.ultra.UltraRemoteRegion
import com.hpplay.ultra.UltraThemeCatalog
import com.hpplay.ultra.UltraThemeCatalog.Layout as ClusterSceneStyle
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 按 iPhone 报告的 985 布局适配车端表盘，原生地图和分页由 111 提供。
 * 关闭表盘适配或遇到未知布局时仅保留安全读数。动态内容区不合成本地卡片。
 *
 *   Cobranded        thick labelled ring band (branded classic dials)
 *   DigiRing         fine tick ring + accent sweep + labels
 *   DigiBand         bold rounded arc band, no ticks
 *   DigiBandWithTicks bold arc band + outer tick marks
 *   Modular          two rounded cards with horizontal bars (Apple "Modular" face style)
 *   MapsMedia        full-screen map with a transparent vehicle readouts (speed / range / power)
 *
 * Layout geometry mirrors the theme package's 1920x720 reference canvas scaled by 2/3 onto the
 * 1280x480 panel. Colours follow the palette the phone reports over uiSync.
 */
internal class ClusterHudOverlayRenderer(
    private val width: Int, private val height: Int,
    private val modeProvider: () -> ClusterProjectionMode = { ClusterProjectionMode.ULTRA },
    private val sceneProvider: () -> com.hpplay.ultra.UltraThemeRuntime.Scene? = { null },
    private val log: (String) -> Unit = {},
    private val themeGauges: Boolean = true,
) : AutoCloseable {
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)

    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        letterSpacing = -0.02f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDA0B0F15.toInt() }
    private val alertPlate = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6151A1F.toInt() }
    private val rect = RectF()
    private val iconPath = Path()
    private val wedgePath = Path()
    private var texture = 0
    private val punchOut = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    private val popoverMatrix = Matrix()

    private data class RenderKey(
        val mode: ClusterProjectionMode,
        val content: ClusterHudOverlayContent,
        val scene: ClusterTelemetrySnapshot? = null,
        val style: ClusterSceneStyle? = null,
        val palette: String? = null,
        val popovers: List<UltraRemoteRegion> = emptyList(),
    )
    private var lastDrawn: RenderKey? = null
    private var lastOutput: Int? = null
    fun upload(snapshot: ClusterTelemetrySnapshot): Int? {
        val mode = modeProvider()
        val ultra = mode == ClusterProjectionMode.ULTRA
        val selection = if (ultra && themeGauges) sceneProvider() else null
        val style = UltraThemeCatalog.layout(selection?.layoutId)
        val paletteName = selection?.palette?.takeIf { it.isNotBlank() } ?: style?.defaultPalette
        val popovers = selection?.popovers.orEmpty()
        val previous = lastDrawn
        if (ultra && previous?.mode == mode && previous.popovers == popovers &&
            previous.style == style && previous.palette == paletteName && previous.scene != null
        ) {
            val same = if (style == null) ClusterHudOverlayPolicy.sameSafety(previous.scene, snapshot)
                else ClusterHudOverlayPolicy.sameGauges(previous.scene, snapshot)
            if (same) {
                if (previous.scene !== snapshot) lastDrawn = previous.copy(scene = snapshot)
                return lastOutput
            }
        }

        val content = ClusterHudOverlayPolicy.content(mode, snapshot)
        val hasScene = ultra && if (style == null) snapshot.hasSafetyFields else snapshot.hasSceneFields
        val key = RenderKey(mode, content, if (ultra) snapshot else null, style, paletteName, popovers)
        if (key == previous) return lastOutput
        if (ultra && (previous?.style != style || previous?.palette != paletteName)) {
            log("scene style=${style ?: "safety"} palette=$paletteName dca=phone layout=${selection?.layoutId}")
        }
        lastDrawn = key
        lastOutput = null
        if (content.isEmpty && !hasScene) return null
        canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        if (ultra) {
            if (hasScene) {
                canvas.save()
                canvas.scale(width / BASE_WIDTH, height / BASE_HEIGHT)
                if (style == null) drawSafetyReadouts(snapshot)
                else {
                    drawScene(style, snapshot, paletteFor(style, paletteName))
                    if (popovers.isNotEmpty()) revealPhonePopovers(popovers, snapshot)
                    if (style != ClusterSceneStyle.MAPS_MEDIA) drawSceneHeader(snapshot)
                }
                canvas.restore()
            }
            if (content.alerts.isNotEmpty()) drawAlertBadges(content.alerts)
        } else {
            val telemetry = content.telemetry
            if (telemetry != null) drawChips(telemetry)
            if (content.alerts.isNotEmpty()) drawAlerts(content.alerts, if (telemetry != null) 68f else 16f)
        }
        if (texture == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            check(ids[0] != 0) { "overlay glGenTextures failed" }
            texture = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        } else {
            // 画布尺寸固定，更新像素即可，不重新分配纹理或设置采样参数。
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        lastOutput = texture
        return texture
    }

    // ---------------------------------------------------------------- scene dispatch

    private val ClusterTelemetrySnapshot.hasSafetyFields: Boolean
        get() = speedKmh != null || !gear.isNullOrBlank() || charging == true || hazardsOn == true ||
            lampWord1 != null || lampWord2 != null || autoHighBeamOn == true || hdcOn == true || brakeWarningOn == true

    private val ClusterTelemetrySnapshot.hasSceneFields: Boolean
        get() = hasSafetyFields || socPercent != null || rangeKm != null || evRangeKm != null ||
            fuelRangeKm != null || fuelBars != null || powerKw != null || powerPct != null || odoKm != null

    /** 仅用左侧空位补充安全读数，不画底板、刻度、页脚，也不填充未知数值。 */
    private fun drawSafetyReadouts(snapshot: ClusterTelemetrySnapshot) = withContrast {
        fillPaint.shader = null
        strokePaint.shader = null
        drawTellTales(snapshot, cy = 135f, centerX = LEFT_CX)
        snapshot.speedKmh?.let { speed ->
            numberPaint.textAlign = Paint.Align.CENTER
            numberPaint.color = PRIMARY
            numberPaint.textSize = 80f
            canvas.drawText(speed.toString(), 190f, 232f, numberPaint)
            labelPaint.textAlign = Paint.Align.CENTER
            labelPaint.color = PRIMARY
            labelPaint.textSize = 24f
            canvas.drawText("km/h", 190f, 267f, labelPaint)
        }
        snapshot.gear?.takeIf { it.isNotBlank() }?.let { gear ->
            labelPaint.textAlign = Paint.Align.CENTER
            labelPaint.color = PRIMARY
            labelPaint.textSize = 42f
            canvas.drawText(gearLetter(gear), 330f, 222f, labelPaint)
        }
    }

    private fun drawScene(style: ClusterSceneStyle, snapshot: ClusterTelemetrySnapshot, palette: ScenePalette) {
        when (style) {
            ClusterSceneStyle.COBRANDED -> {
                drawCobrandedDial(
                    LEFT_CX, DIAL_CY, palette, maxValue = SPEED_MAX, labelStep = 20f, minorStep = 5f,
                    fraction = snapshot.speedKmh?.let { (it.coerceIn(0, SPEED_MAX.toInt()) / SPEED_MAX) },
                    fillColor = palette.accent, multicolor = palette.multicolor,
                    centerValue = snapshot.speedKmh?.toString() ?: "--", centerCaption = "km/h",
                    bottomText = rangeText(snapshot), bottomIcon = IconKind.BATTERY,
                    levelFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f },
                )
                val pct = snapshot.powerPct
                drawCobrandedDial(
                    RIGHT_CX, DIAL_CY, palette, maxValue = POWER_MAX, labelStep = 30f, minorStep = 6f,
                    fraction = pct?.let { (abs(it).coerceAtMost(POWER_MAX.toInt()) / POWER_MAX) },
                    fillColor = if (pct != null && pct < 0) REGEN else palette.accent,
                    multicolor = palette.multicolor && (pct == null || pct >= 0),
                    centerValue = gearLetter(snapshot.gear), centerCaption = powerCaption(snapshot),
                    bottomText = powerText(snapshot.powerKw), bottomIcon = IconKind.BOLT,
                    levelFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f },
                    redFrom = POWER_REDLINE, rimCaption = "POWER %",
                )
            }
            ClusterSceneStyle.DIGI_RING -> {
                drawDigiRingDial(
                    LEFT_CX, DIAL_CY, palette, SPEED_MAX, labelStep = 20f, minorStep = 5f,
                    fraction = snapshot.speedKmh?.let {
                        it.coerceIn(0, SPEED_MAX.toInt()) / SPEED_MAX
                    },
                    fillColor = palette.accent, multicolor = palette.multicolor,
                    centerValue = snapshot.speedKmh?.toString() ?: "--", centerCaption = "km/h",
                    bottomText = rangeText(snapshot), bottomIcon = IconKind.BATTERY,
                    levelFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f },
                )
                val pct = snapshot.powerPct
                drawDigiRingDial(
                    RIGHT_CX, DIAL_CY, palette, POWER_MAX, labelStep = 30f, minorStep = 6f,
                    fraction = pct?.let {
                        abs(it).coerceAtMost(POWER_MAX.toInt()) / POWER_MAX
                    },
                    fillColor = if (pct != null && pct < 0) REGEN else palette.accent,
                    multicolor = palette.multicolor && (pct == null || pct >= 0),
                    centerValue = gearLetter(snapshot.gear), centerCaption = powerCaption(snapshot),
                    bottomText = powerText(snapshot.powerKw), bottomIcon = IconKind.BOLT,
                    levelFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f },
                    redFrom = POWER_REDLINE, rimCaption = "POWER %",
                )
            }
            ClusterSceneStyle.DIGI_BAND, ClusterSceneStyle.DIGI_BAND_TICKS -> {
                val ticks = style == ClusterSceneStyle.DIGI_BAND_TICKS
                drawDigiBandDial(
                    LEFT_CX, DIAL_CY, palette, fraction = snapshot.speedKmh?.let {
                        it.coerceIn(0, SPEED_MAX.toInt()) / SPEED_MAX
                    },
                    fillColor = palette.accent, multicolor = palette.multicolor,
                    centerValue = snapshot.speedKmh?.toString() ?: "--", centerCaption = "km/h",
                    bottomText = rangeText(snapshot), bottomIcon = IconKind.BATTERY,
                    levelFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f }, ticks = ticks,
                )
                val pct = snapshot.powerPct
                drawDigiBandDial(
                    RIGHT_CX, DIAL_CY, palette, fraction = pct?.let {
                        abs(it).coerceAtMost(POWER_MAX.toInt()) / POWER_MAX
                    },
                    fillColor = if (pct != null && pct < 0) REGEN else palette.accent,
                    multicolor = palette.multicolor && (pct == null || pct >= 0),
                    centerValue = gearLetter(snapshot.gear), centerCaption = powerCaption(snapshot),
                    bottomText = powerText(snapshot.powerKw), bottomIcon = IconKind.BOLT,
                    levelFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f }, ticks = ticks,
                )
            }
            ClusterSceneStyle.MODULAR -> drawModularScene(snapshot, palette)
            ClusterSceneStyle.MAPS_MEDIA -> drawMapsMediaReadouts(snapshot, palette)
        }
        if (style != ClusterSceneStyle.MAPS_MEDIA && style != ClusterSceneStyle.MODULAR) drawSceneFooter(snapshot)
    }

    /** 只擦除车端纹理，绝不重画视频。以原包的区域为硬边界，变换不能侵入车速和安全灯。 */
    private fun revealPhonePopovers(popovers: List<UltraRemoteRegion>, snapshot: ClusterTelemetrySnapshot) {
        canvas.save()
        canvas.scale(SCALE, SCALE)
        var gearCovered = false
        for (item in popovers) {
            val zone = item.zone
            val t = item.transform
            popoverMatrix.setValues(floatArrayOf(t[0], t[2], t[4], t[1], t[3], t[5], 0f, 0f, 1f))
            canvas.withClip(zone.x, zone.y, zone.x + zone.width, zone.y + zone.height) {
                concat(popoverMatrix)
                punchOut.alpha = (item.opacity * 255).roundToInt()
                rect.set(item.x, item.y, item.x + item.width, item.y + item.height)
                drawRoundRect(rect, item.radius, item.radius, punchOut)
            }
            if (zone == UltraThemeCatalog.rightDial) {
                popoverMatrix.mapRect(rect)
                if (rect.intersects(1437f, 241.5f, 1743f, 418.5f)) gearCovered = true
            }
        }
        canvas.restore()
        // 五菱挡位在右侧表盘，手机通知占用该位置时，在左表上方保留真实挡位。
        if (gearCovered && !snapshot.gear.isNullOrBlank()) withContrast {
            labelPaint.color = PRIMARY
            labelPaint.textSize = 28f
            labelPaint.textAlign = Paint.Align.CENTER
            drawCenteredText(gearLetter(snapshot.gear), LEFT_CX, DIAL_CY - 88f, labelPaint)
        }
    }

    private fun drawDialReadouts(
        slots: UltraThemeCatalog.DialSlots, cx: Float, cy: Float, value: String, caption: String,
        icon: IconKind, detail: String,
    ) {
        // 表盘共用 306×177 的中心槽。按实际 Android 字宽收缩三位数，避免超出槽位。
        numberPaint.color = PRIMARY
        numberPaint.textAlign = Paint.Align.CENTER
        numberPaint.textSize = slots.numberSize * SCALE
        val width = numberPaint.measureText(value)
        if (width > 306f * SCALE) numberPaint.textSize *= 306f * SCALE / width
        drawCenteredText(value, cx, cy, numberPaint)
        bodyPaint.color = SECONDARY
        bodyPaint.textAlign = Paint.Align.CENTER
        bodyPaint.textSize = 36f * SCALE
        drawCenteredText(caption, cx, cy + (slots.captionY - 300f) * SCALE, bodyPaint)
        val rowY = (slots.rangeY - 300f) * SCALE
        val inner = (300f - slots.trackInset - slots.trackWidth) * SCALE - 3f
        val maxWidth = 2f * kotlin.math.sqrt(inner * inner - (rowY + 12f) * (rowY + 12f))
        drawIconRow(cx, cy + rowY + 7f, icon, detail, maxWidth)
    }

    // ---------------------------------------------------------------- Cobranded: labelled ring band

    private fun drawCobrandedDial(
        cx: Float, cy: Float, palette: ScenePalette,
        maxValue: Float, labelStep: Float, minorStep: Float,
        fraction: Float?, fillColor: Int, multicolor: Boolean,
        centerValue: String, centerCaption: String,
        bottomText: String, bottomIcon: IconKind, levelFraction: Float?,
        redFrom: Float? = null, rimCaption: String? = null,
    ) {
        val rOuter = 196f
        val rInner = 120f
        val rBand = (rOuter + rInner) / 2f
        val bandWidth = rOuter - rInner
        // Track band
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = bandWidth
        strokePaint.color = TRACK_BAND
        rect.set(cx - rBand, cy - rBand, cx + rBand, cy + rBand)
        canvas.drawArc(rect, ARC_START, SWEEP_DEGREES, false, strokePaint)
        // Accent fill
        val clampedFraction = fraction?.coerceIn(0f, 1f)
        if (clampedFraction != null && clampedFraction > 0f) {
            prepareAccent(strokePaint, fillColor, multicolor, cx, cy)
            canvas.drawArc(rect, ARC_START, SWEEP_DEGREES * clampedFraction, false, strokePaint)
            strokePaint.shader = null
        }
        // Ticks
        val minorCount = (maxValue / minorStep).roundToInt()
        val majorEvery = (labelStep / minorStep).roundToInt().coerceAtLeast(1)
        strokePaint.strokeCap = Paint.Cap.ROUND
        for (i in 0..minorCount) {
            val value = i * minorStep
            val angle = ARC_START + SWEEP_DEGREES * (value / maxValue)
            val major = i % majorEvery == 0
            val filled = clampedFraction != null && value / maxValue <= clampedFraction + 0.0001f
            val redline = redFrom != null && value >= redFrom
            val color = when {
                filled -> ON_ACCENT
                redline -> RED
                else -> TICK
            }
            strokePaint.shader = null
            strokePaint.color = color
            strokePaint.strokeWidth = if (major) 3f else 1.7f
            val inner = if (major) rOuter - 19f else rOuter - 11f
            drawRadialTick(cx, cy, angle, inner, rOuter - 2f)
        }
        // Labels sit inside the band
        val labelRadius = rBand - 2f
        labelPaint.textAlign = Paint.Align.CENTER
        var value = 0f
        while (value <= maxValue + 0.01f) {
            val angle = ARC_START + SWEEP_DEGREES * (value / maxValue)
            val filled = clampedFraction != null && value / maxValue <= clampedFraction + 0.0001f
            val redline = redFrom != null && value >= redFrom
            labelPaint.color = when {
                filled -> ON_ACCENT
                redline -> RED
                else -> PRIMARY
            }
            labelPaint.textSize = 20f
            val p = arcPoint(cx, cy, labelRadius, angle)
            drawCenteredText(value.roundToInt().toString(), p.first, p.second, labelPaint)
            value += labelStep
        }
        // Inner disc + accent hairline
        fillPaint.shader = null
        fillPaint.color = INNER_DISC
        canvas.drawCircle(cx, cy, rInner - 3f, fillPaint)
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = 2.5f
        strokePaint.color = withAlpha(palette.ui, 0xCC)
        canvas.drawCircle(cx, cy, rInner - 4f, strokePaint)
        drawDialReadouts(UltraThemeCatalog.cobrandedSlots, cx, cy, centerValue, centerCaption, bottomIcon, bottomText)
        // Thin level arc wrapping under the dial (battery level)
        drawLevelArc(cx, cy, UltraThemeCatalog.cobrandedSlots, levelFraction, palette.ui)
        // Small caption along the lower-left rim (e.g. "POWER %")
        if (rimCaption != null) {
            val angle = 157f
            val p = arcPoint(cx, cy, 207f, angle)
            canvas.save()
            canvas.rotate(angle - 90f, p.first, p.second)
            labelPaint.color = TERTIARY
            labelPaint.textSize = 13f
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(rimCaption, p.first, p.second, labelPaint)
            canvas.restore()
        }
    }

    // ---------------------------------------------------------------- DigiRing: fine tick ring + sweep

    private fun drawDigiRingDial(
        cx: Float, cy: Float, palette: ScenePalette, maxValue: Float,
        labelStep: Float, minorStep: Float,
        fraction: Float?, fillColor: Int, multicolor: Boolean,
        centerValue: String, centerCaption: String, bottomText: String, bottomIcon: IconKind,
        levelFraction: Float?, redFrom: Float? = null, rimCaption: String? = null,
    ) {
        val rTick = 197f
        val rArc = 148f
        val rDisc = 126f
        // Subtle outer bezel
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = 1.5f
        strokePaint.color = 0x1AFFFFFF
        canvas.drawCircle(cx, cy, 197f, strokePaint)
        // Tick ring: minor ticks + longer ticks at each label
        val minorCount = (maxValue / minorStep).roundToInt()
        val majorEvery = (labelStep / minorStep).roundToInt().coerceAtLeast(1)
        val clampedFraction = fraction?.coerceIn(0f, 1f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        for (i in 0..minorCount) {
            val value = i * minorStep
            val angle = ARC_START + SWEEP_DEGREES * (value / maxValue)
            val major = i % majorEvery == 0
            val redline = redFrom != null && value >= redFrom
            strokePaint.shader = null
            strokePaint.color = when {
                redline -> withAlpha(RED, 0xCC)
                major -> withAlpha(PRIMARY, 0xE6)
                else -> withAlpha(PRIMARY, 0x66)
            }
            strokePaint.strokeWidth = if (major) 2.4f else 1.4f
            drawRadialTick(cx, cy, angle, if (major) 183f else 188f, rTick)
        }
        // Soft sector fill from the inner disc to the tick ring (Apple's DigiRing wedge look)
        if (clampedFraction != null && clampedFraction > 0f) {
            val wedgeOuter = rTick - 7f
            val wedgeInner = rDisc + 3f
            val wedgeSweep = SWEEP_DEGREES * clampedFraction
            wedgePath.reset()
            rect.set(cx - wedgeOuter, cy - wedgeOuter, cx + wedgeOuter, cy + wedgeOuter)
            wedgePath.arcTo(rect, ARC_START, wedgeSweep, true)
            rect.set(cx - wedgeInner, cy - wedgeInner, cx + wedgeInner, cy + wedgeInner)
            wedgePath.arcTo(rect, ARC_START + wedgeSweep, -wedgeSweep, false)
            wedgePath.close()
            fillPaint.shader = if (multicolor) SweepGradient(cx, cy, MULTICOLOR_STOPS, null) else null
            fillPaint.color = withAlpha(fillColor, 0x33)
            canvas.drawPath(wedgePath, fillPaint)
            fillPaint.shader = null
        }
        // Sweep track + fill
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = 10f
        strokePaint.color = 0x24FFFFFF
        rect.set(cx - rArc, cy - rArc, cx + rArc, cy + rArc)
        canvas.drawArc(rect, ARC_START, SWEEP_DEGREES, false, strokePaint)
        if (clampedFraction != null && clampedFraction > 0f) {
            prepareAccent(strokePaint, fillColor, multicolor, cx, cy)
            canvas.drawArc(rect, ARC_START, SWEEP_DEGREES * clampedFraction, false, strokePaint)
            strokePaint.shader = null
        }
        // Labels inside the tick ring
        labelPaint.textAlign = Paint.Align.CENTER
        labelPaint.textSize = 17f
        var value = 0f
        while (value <= maxValue + 0.01f) {
            val angle = ARC_START + SWEEP_DEGREES * (value / maxValue)
            val redline = redFrom != null && value >= redFrom
            labelPaint.color = if (redline) withAlpha(RED, 0xDD) else SECONDARY
            val p = arcPoint(cx, cy, 170f, angle)
            drawCenteredText(value.roundToInt().toString(), p.first, p.second, labelPaint)
            value += labelStep
        }
        // Inner disc
        fillPaint.shader = null
        fillPaint.color = INNER_DISC
        canvas.drawCircle(cx, cy, rDisc, fillPaint)
        drawDialReadouts(UltraThemeCatalog.digiRingSlots, cx, cy, centerValue, centerCaption, bottomIcon, bottomText)
        drawLevelArc(cx, cy, UltraThemeCatalog.digiRingSlots, levelFraction, palette.ui)
        if (rimCaption != null) {
            val angle = 157f
            val p = arcPoint(cx, cy, 207f, angle)
            canvas.save()
            canvas.rotate(angle - 90f, p.first, p.second)
            labelPaint.color = TERTIARY
            labelPaint.textSize = 13f
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(rimCaption, p.first, p.second, labelPaint)
            canvas.restore()
        }
    }

    // ---------------------------------------------------------------- DigiBand (+ ticks): bold arc band

    private fun drawDigiBandDial(
        cx: Float, cy: Float, palette: ScenePalette,
        fraction: Float?, fillColor: Int, multicolor: Boolean,
        centerValue: String, centerCaption: String,
        bottomText: String, bottomIcon: IconKind, levelFraction: Float?, ticks: Boolean,
    ) {
        val rBand = 170f
        val bandWidth = 16f
        val clampedFraction = fraction?.coerceIn(0f, 1f)
        if (ticks) {
            strokePaint.shader = null
            strokePaint.strokeCap = Paint.Cap.ROUND
            for (i in 0..48) {
                val angle = ARC_START + SWEEP_DEGREES * (i / 48f)
                val major = i % 4 == 0
                strokePaint.color = withAlpha(PRIMARY, if (major) 0x99 else 0x42)
                strokePaint.strokeWidth = if (major) 2.2f else 1.3f
                drawRadialTick(cx, cy, angle, 183f, if (major) 195f else 190f)
            }
        }
        // Ring track + fill (rounded caps)
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = bandWidth
        rect.set(cx - rBand, cy - rBand, cx + rBand, cy + rBand)
        strokePaint.shader = null
        strokePaint.color = withAlpha(palette.ui, 0x30)
        canvas.drawArc(rect, ARC_START, SWEEP_DEGREES, false, strokePaint)
        if (clampedFraction != null && clampedFraction > 0f) {
            prepareAccent(strokePaint, fillColor, multicolor, cx, cy)
            canvas.drawArc(rect, ARC_START, SWEEP_DEGREES * clampedFraction, false, strokePaint)
            strokePaint.shader = null
        }
        // Inner disc
        fillPaint.shader = null
        fillPaint.color = INNER_DISC
        canvas.drawCircle(cx, cy, 138f, fillPaint)
        drawDialReadouts(UltraThemeCatalog.digiBandSlots, cx, cy, centerValue, centerCaption, bottomIcon, bottomText)
        drawLevelArc(cx, cy, UltraThemeCatalog.digiBandSlots, levelFraction, palette.ui)
    }

    // ---------------------------------------------------------------- Modular: two rounded cards

    private fun drawModularScene(snapshot: ClusterTelemetrySnapshot, palette: ScenePalette) {
        drawModularCardBackground(LEFT_CARD)
        drawModularCardBackground(RIGHT_CARD)
        val ui = palette.ui
        // ---- left card: speed + range + battery ----
        val l = LEFT_CARD.left + 34f
        val lr = LEFT_CARD.right - 34f
        val t = LEFT_CARD.top
        val speedText = snapshot.speedKmh?.toString() ?: "--"
        numberPaint.color = PRIMARY
        numberPaint.textAlign = Paint.Align.LEFT
        numberPaint.textSize = 104f
        canvas.drawText(speedText, l - 2f, t + 152f, numberPaint)
        val speedWidth = numberPaint.measureText(speedText)
        bodyPaint.color = SECONDARY
        bodyPaint.textAlign = Paint.Align.LEFT
        bodyPaint.textSize = 23f
        canvas.drawText("km/h", l + speedWidth + 10f, t + 152f, bodyPaint)
        // speed bar
        val speedFraction = snapshot.speedKmh?.let { it.coerceIn(0, SPEED_MAX.toInt()) / SPEED_MAX }
        val speedBar = MODULAR_SPEED_BAR
        drawBar(LEFT_CARD.left + speedBar.left, t + speedBar.top, LEFT_CARD.left + speedBar.right,
            t + speedBar.bottom, radius = speedBar.height() / 2f, fillColor = palette.accent,
            multicolor = palette.multicolor, fraction = speedFraction)
        // range + SOC row
        val rangeRowY = t + 246f
        val socFraction = snapshot.socPercent?.let { it.coerceIn(0, 100) / 100f }
        drawIcon(IconKind.BATTERY, l + 11f, rangeRowY - 7f, 20f, SECONDARY, level = socFraction)
        labelPaint.color = PRIMARY
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.textSize = 23f
        canvas.drawText(rangeText(snapshot), l + 32f, rangeRowY, labelPaint)
        if (snapshot.socPercent != null) {
            labelPaint.color = PRIMARY
            labelPaint.textAlign = Paint.Align.RIGHT
            labelPaint.textSize = 23f
            canvas.drawText("${snapshot.socPercent}%", lr, rangeRowY, labelPaint)
        }
        val socColor = when {
            snapshot.charging == true -> REGEN
            else -> palette.accent
        }
        drawBar(l, t + 264f, lr, t + 274f, radius = 5f, fillColor = socColor,
            multicolor = palette.multicolor && snapshot.charging != true, fraction = socFraction)
        // hairline divider
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = 1f
        strokePaint.color = 0x16FFFFFF
        canvas.drawLine(l, t + 302f, lr, t + 302f, strokePaint)
        // gear row + drive mode
        drawGearRow(snapshot.gear, l + 10f, t + 343f, ui, Paint.Align.LEFT, step = 46f)
        val modeText = snapshot.driveMode?.let { driveModeLabel(it) }.orEmpty()
        if (modeText.isNotEmpty()) {
            bodyPaint.color = SECONDARY
            bodyPaint.textAlign = Paint.Align.RIGHT
            bodyPaint.textSize = 20f
            canvas.drawText(modeText, lr, t + 343f, bodyPaint)
        }
        // ---- right card: power + energy ----
        val r = RIGHT_CARD.left + 34f
        val rr = RIGHT_CARD.right - 34f
        val rt = RIGHT_CARD.top
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = ui
        labelPaint.textSize = 19f
        canvas.drawText("功率", r, rt + 56f, labelPaint)
        if (snapshot.charging == true) {
            labelPaint.textAlign = Paint.Align.RIGHT
            labelPaint.color = REGEN
            labelPaint.textSize = 19f
            canvas.drawText("充电中", rr, rt + 56f, labelPaint)
        }
        val kw = snapshot.powerKw
        val kwText = when {
            kw != null -> if (kw > 0) "+$kw" else "$kw"
            else -> "--"
        }
        numberPaint.color = PRIMARY
        numberPaint.textAlign = Paint.Align.LEFT
        numberPaint.textSize = 82f
        canvas.drawText(kwText, r - 2f, rt + 150f, numberPaint)
        val kwWidth = numberPaint.measureText(kwText)
        bodyPaint.color = SECONDARY
        bodyPaint.textAlign = Paint.Align.LEFT
        bodyPaint.textSize = 23f
        canvas.drawText("kW", r + kwWidth + 10f, rt + 150f, bodyPaint)
        // symmetric power bar, zero in the middle
        val barLeft = RIGHT_CARD.left + speedBar.left
        val barRight = RIGHT_CARD.left + speedBar.right
        val barTop = rt + speedBar.top
        val barBottom = rt + speedBar.bottom
        val centerX = (barLeft + barRight) / 2f
        val half = (barRight - barLeft) / 2f
        rect.set(barLeft, barTop, barRight, barBottom)
        fillPaint.shader = null
        fillPaint.color = 0x24FFFFFF
        canvas.drawRoundRect(rect, 6f, 6f, fillPaint)
        val pct = snapshot.powerPct
        if (pct != null) {
            val clamped = pct.coerceIn(-100, 100) / 100f
            fillPaint.shader = null
            fillPaint.color = if (pct < 0) REGEN else ui
            if (clamped >= 0f) {
                rect.set(centerX, barTop, centerX + half * clamped, barBottom)
            } else {
                rect.set(centerX + half * clamped, barTop, centerX, barBottom)
            }
            if (abs(clamped) > 0.005f) canvas.drawRoundRect(rect, 6f, 6f, fillPaint)
        }
        // zero notch
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = 2f
        strokePaint.color = 0x66FFFFFF
        canvas.drawLine(centerX, barTop - 3f, centerX, barBottom + 3f, strokePaint)
        // energy / range summary
        val hybrid = snapshot.isHybrid
        val energyText = buildList {
            snapshot.socPercent?.let { add("电量 $it%") }
            if (hybrid) {
                snapshot.fuelRangeKm?.let { add("燃油 $it km") }
                snapshot.fuelPercent?.let { add("油量 $it%") }
            } else {
                (snapshot.evRangeKm ?: snapshot.rangeKm)?.let { add("续航 $it km") }
            }
        }.joinToString(" · ").ifEmpty { "--" }
        bodyPaint.color = SECONDARY
        bodyPaint.textAlign = Paint.Align.LEFT
        bodyPaint.textSize = if (hybrid) 17f else 21f
        canvas.drawText(energyText, r, rt + 246f, bodyPaint)
        drawBar(r, rt + 264f, rr, rt + 274f, radius = 5f, fillColor = socColor,
            multicolor = palette.multicolor && snapshot.charging != true, fraction = socFraction)
        if (hybrid) {
            drawBar(r, rt + 282f, rr, rt + 290f, radius = 4f,
                fillColor = if (snapshot.fuelLow) FUEL_LOW_COLOR else FUEL_COLOR,
                multicolor = false, fraction = fuelFraction(snapshot))
        }
        // odometer + powertrain
        val odoText = snapshot.odoKm?.let { "总里程 $it km" }.orEmpty()
        bodyPaint.color = TERTIARY
        bodyPaint.textAlign = Paint.Align.LEFT
        bodyPaint.textSize = 18f
        if (odoText.isNotEmpty()) canvas.drawText(odoText, r, rt + 343f, bodyPaint)
        val powerTrain = snapshot.powertrainLabel
        if (!powerTrain.isNullOrEmpty()) {
            bodyPaint.textAlign = Paint.Align.RIGHT
            bodyPaint.textSize = 18f
            val state = if (hybrid) snapshot.hybridLabel else null
            canvas.drawText(if (state != null) "$powerTrain $state" else powerTrain, rr, rt + 343f, bodyPaint)
        }
    }

    private fun drawModularCardBackground(bounds: RectF) {
        rect.set(bounds)
        fillPaint.shader = null
        fillPaint.color = CARD_SURFACE
        canvas.drawRoundRect(rect, CARD_RADIUS, CARD_RADIUS, fillPaint)
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = 1.5f
        strokePaint.color = 0x16FFFFFF
        canvas.drawRoundRect(rect, CARD_RADIUS, CARD_RADIUS, strokePaint)
    }

    private fun drawBar(
        left: Float, top: Float, right: Float, bottom: Float, radius: Float,
        fillColor: Int, multicolor: Boolean, fraction: Float?,
    ) {
        // No track for unavailable data. A real zero still draws the empty track.
        if (fraction == null) return
        rect.set(left, top, right, bottom)
        fillPaint.shader = null
        fillPaint.color = 0x24FFFFFF
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        val clamped = fraction.coerceIn(0f, 1f)
        if (clamped <= 0f) return
        val width = (right - left) * clamped
        rect.set(left, top, left + width, bottom)
        fillPaint.shader = if (multicolor) {
            LinearGradient(left, top, right, bottom, MULTICOLOR_STOPS, null, Shader.TileMode.CLAMP)
        } else {
            null
        }
        fillPaint.color = fillColor
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        fillPaint.shader = null
    }

    // ---------------------------------------------------------------- MapsMedia: transparent vehicle readouts

    private val contrastPaints = arrayOf(numberPaint, labelPaint, bodyPaint, strokePaint, fillPaint)

    private inline fun withContrast(draw: () -> Unit) {
        for (paint in contrastPaints) paint.setShadowLayer(3f, 0f, 1f, 0xFF000000.toInt())
        try {
            draw()
        } finally {
            for (paint in contrastPaints) paint.clearShadowLayer()
        }
    }

    private fun drawMapsMediaReadouts(snapshot: ClusterTelemetrySnapshot, palette: ScenePalette) = withContrast {
        val ui = palette.ui
        val soc = snapshot.socPercent?.coerceIn(0, 100)
        val pct = snapshot.powerPct
        // ---- left: range + charge level (PHEV also shows fuel range & fuel bars) ----
        val leftX = 44f
        val hybrid = snapshot.isHybrid
        if (hybrid) {
            val evText = snapshot.evRangeKm?.let { "电 $it km" } ?: "电 --"
            val fuelText = snapshot.fuelRangeKm?.let { "油 $it km" } ?: "油 --"
            drawIcon(IconKind.BATTERY, leftX + 8f, 380f, 15f, SECONDARY, level = soc?.let { it / 100f })
            labelPaint.color = PRIMARY
            labelPaint.textAlign = Paint.Align.LEFT
            labelPaint.textSize = 18f
            canvas.drawText(evText, leftX + 22f, 385f, labelPaint)
            drawBar(leftX, 390f, leftX + 250f, 396f, radius = 3.5f, fillColor = ui,
                multicolor = palette.multicolor, fraction = soc?.let { it / 100f })
            drawIcon(IconKind.FUEL, leftX + 8f, 411f, 15f,
                if (snapshot.fuelIndicator == 2 || snapshot.fuelLow) FUEL_LOW_COLOR else FUEL_COLOR,
                level = fuelFraction(snapshot))
            labelPaint.color = PRIMARY
            canvas.drawText(fuelText, leftX + 22f, 416f, labelPaint)
            drawBar(leftX, 421f, leftX + 250f, 427f, radius = 3.5f,
                fillColor = if (snapshot.fuelLow) FUEL_LOW_COLOR else FUEL_COLOR,
                multicolor = false, fraction = fuelFraction(snapshot))
            bodyPaint.color = SECONDARY
            bodyPaint.textAlign = Paint.Align.LEFT
            bodyPaint.textSize = 15f
            val fuelLevelText = fuelCaption(snapshot)
            val socCaption = soc?.let { "电量 $it%" } ?: "电量 --"
            canvas.drawText("$socCaption · $fuelLevelText", leftX, 444f, bodyPaint)
        } else {
            drawIcon(IconKind.BATTERY, leftX + 11f, 383f, 20f, SECONDARY, level = soc?.let { it / 100f })
            labelPaint.color = PRIMARY
            labelPaint.textAlign = Paint.Align.LEFT
            labelPaint.textSize = 23f
            canvas.drawText(rangeText(snapshot), leftX + 32f, 390f, labelPaint)
            drawBar(leftX, 398f, leftX + 250f, 406f, radius = 4f, fillColor = ui,
                multicolor = palette.multicolor, fraction = soc?.let { it / 100f })
            bodyPaint.color = SECONDARY
            bodyPaint.textAlign = Paint.Align.LEFT
            bodyPaint.textSize = 16f
            val socCaption = soc?.let { "电量 $it%" } ?: "电量 --"
            val evCaption = snapshot.powertrainLabel?.let { " · $it" }.orEmpty()
            canvas.drawText("$socCaption$evCaption", leftX, 434f, bodyPaint)
        }

        snapshot.clockText?.let { clock ->
            labelPaint.color = SECONDARY
            labelPaint.textAlign = Paint.Align.RIGHT
            labelPaint.textSize = 15f
            canvas.drawText(clock, BASE_WIDTH - 44f, 361f, labelPaint)
        }

        // 以地图读数槽居中排版，不占导航安全区。仅突出实际挡位，为三位数车速留足空间。
        val mid = BASE_WIDTH / 2f
        val baseline = MAPS_BAR_TOP + (BASE_HEIGHT - MAPS_BAR_TOP) * 0.55f
        val speedText = snapshot.speedKmh?.toString() ?: "--"
        numberPaint.color = PRIMARY
        numberPaint.textAlign = Paint.Align.CENTER
        numberPaint.textSize = 68f
        canvas.drawText(speedText, mid, baseline, numberPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        labelPaint.textSize = 35f
        labelPaint.color = ui
        canvas.drawText(gearLetter(snapshot.gear), mid - 113f, baseline - 5f, labelPaint)
        bodyPaint.textAlign = Paint.Align.LEFT
        bodyPaint.textSize = 22f
        bodyPaint.color = PRIMARY
        canvas.drawText("km/h", mid + 74f, baseline - 4f, bodyPaint)
        drawTellTales(snapshot, cy = baseline + 32f, centerX = mid)

        // ---- right: drive mode + powertrain state + power ----
        val rightX = BASE_WIDTH - 44f
        val powertrainTag = buildList {
            snapshot.powertrainLabel?.let { add(it) }
            if (snapshot.isHybrid) snapshot.hybridLabel?.let { add(it) }
        }.joinToString(" ")
        val modeText = when {
            snapshot.charging == true -> "充电中"
            snapshot.driveMode != null -> listOfNotNull(driveModeLabel(snapshot.driveMode), powertrainTag.ifEmpty { null })
                .joinToString(" · ")
            powertrainTag.isNotEmpty() -> powertrainTag
            else -> "—"
        }
        labelPaint.color = if (snapshot.charging == true) REGEN else PRIMARY
        labelPaint.textAlign = Paint.Align.RIGHT
        labelPaint.textSize = 23f
        canvas.drawText(modeText, rightX, 390f, labelPaint)
        val barLeft = rightX - 250f
        val barRight = rightX
        val powerBarTop = 398f
        val powerBarBottom = 406f
        rect.set(barLeft, powerBarTop, barRight, powerBarBottom)
        fillPaint.shader = null
        fillPaint.color = 0x33FFFFFF
        canvas.drawRoundRect(rect, 4f, 4f, fillPaint)
        if (pct != null) {
            val clamped = pct.coerceIn(-100, 100) / 100f
            val center = (barLeft + barRight) / 2f
            val half = (barRight - barLeft) / 2f
            fillPaint.shader = null
            fillPaint.color = if (pct < 0) REGEN else ui
            if (clamped >= 0f) rect.set(center, powerBarTop, center + half * clamped, powerBarBottom)
            else rect.set(center + half * clamped, powerBarTop, center, powerBarBottom)
            if (abs(clamped) > 0.005f) canvas.drawRoundRect(rect, 4f, 4f, fillPaint)
            strokePaint.shader = null
            strokePaint.strokeCap = Paint.Cap.BUTT
            strokePaint.strokeWidth = 1.5f
            strokePaint.color = 0x66FFFFFF
            canvas.drawLine(center, powerBarTop - 3f, center, powerBarBottom + 3f, strokePaint)
        }
        bodyPaint.textAlign = Paint.Align.RIGHT
        bodyPaint.textSize = 16f
        bodyPaint.color = SECONDARY
        canvas.drawText("功率 ${powerText(snapshot.powerKw)}", rightX, 430f, bodyPaint)
        val odoText = snapshot.odoKm?.let { "总里程 $it km" } ?: "总里程 --"
        bodyPaint.textAlign = Paint.Align.RIGHT
        bodyPaint.textSize = 16f
        bodyPaint.color = TERTIARY
        canvas.drawText(odoText, rightX, 452f, bodyPaint)
    }

    // ---------------------------------------------------------------- header, footer, icons

    private fun drawSceneHeader(snapshot: ClusterTelemetrySnapshot) {
        snapshot.clockText?.let { clock ->
            labelPaint.textAlign = Paint.Align.RIGHT
            labelPaint.color = SECONDARY
            labelPaint.textSize = 17f
            canvas.drawText(clock, 1240f, 28f, labelPaint)
        }
        drawTellTales(snapshot)
    }

    // ---------------------------------------------------------------- local tell-tales
    // CarPlay's vehicleState indicators accessory only publishes turn/proximity/lane-keep
    // signals. The remaining real lamp bits have no native characteristic, so the Ultra scene
    // draws them as compact Apple-style icons (no status bar / pill background).

    private enum class TellTale { READY, HV, CHARGE, MARKER, LOW_BEAM, HIGH_BEAM, FRONT_FOG, REAR_FOG, HAZARD, BRAKE, HDC, AUTO_HIGH }

    private fun drawTellTales(
        s: ClusterTelemetrySnapshot,
        startX: Float = 34f,
        cy: Float = 27f,
        centerX: Float? = null,
    ) {
        val green = 0xFF30D158.toInt()
        val blue = 0xFF0A84FF.toInt()
        val amber = 0xFFFFD60A.toInt()
        val red = 0xFFFF453A.toInt()
        val active = ArrayList<Pair<TellTale, Int>>()
        s.readyOn?.takeIf { it }?.let { active.add(TellTale.READY to green) }
        s.hvOn?.takeIf { it }?.let { active.add(TellTale.HV to green) }
        if (s.charging == true) active.add(TellTale.CHARGE to green)
        s.sideMarkerOn?.takeIf { it }?.let { active.add(TellTale.MARKER to green) }
        s.lowBeamOn?.takeIf { it }?.let { active.add(TellTale.LOW_BEAM to green) }
        s.highBeamOn?.takeIf { it }?.let { active.add(TellTale.HIGH_BEAM to blue) }
        s.frontFogOn?.takeIf { it }?.let { active.add(TellTale.FRONT_FOG to green) }
        s.rearFogOn?.takeIf { it }?.let { active.add(TellTale.REAR_FOG to amber) }
        s.hazardsOn?.takeIf { it }?.let { active.add(TellTale.HAZARD to amber) }
        s.brakeWarningOn?.takeIf { it }?.let { active.add(TellTale.BRAKE to red) }
        s.hdcState?.takeIf { it in 1..3 }?.let { active.add(TellTale.HDC to if (it == 3) red else amber) }
        s.autoHighBeamOn?.takeIf { it }?.let { active.add(TellTale.AUTO_HIGH to blue) }
        if (active.isEmpty()) return
        var x = if (centerX != null) {
            val total = active.sumOf { tellTaleWidth(it.first).toDouble() }.toFloat() +
                9f * (active.size - 1)
            centerX - total / 2f
        } else {
            startX
        }
        for ((kind, color) in active) {
            val width = drawTellTale(kind, x, cy, color)
            x += width + 9f
        }
    }

    private fun tellTaleWidth(kind: TellTale): Float {
        val previousSize = labelPaint.textSize
        val previousTypeface = labelPaint.typeface
        labelPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        val width = when (kind) {
            TellTale.READY -> {
                labelPaint.textSize = 13f
                labelPaint.measureText("READY")
            }
            TellTale.HDC -> {
                labelPaint.textSize = 12f
                labelPaint.measureText("HDC")
            }
            TellTale.AUTO_HIGH -> 34f
            else -> 18f
        }
        labelPaint.textSize = previousSize
        labelPaint.typeface = previousTypeface
        return width
    }

    private fun drawTellTale(kind: TellTale, left: Float, cy: Float, color: Int): Float {
        val size = 18f
        val cx = left + size / 2f
        strokePaint.style = Paint.Style.STROKE
        // 地图功率条和告警会使用平头线段，灯语不应继承上一页的笔触。
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = 1.7f
        strokePaint.color = color
        fillPaint.color = color
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = color
        when (kind) {
            TellTale.READY -> {
                labelPaint.textSize = 13f
                labelPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                canvas.drawText("READY", left, cy + 4.5f, labelPaint)
                labelPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                return labelPaint.measureText("READY")
            }
            TellTale.HDC -> {
                labelPaint.textSize = 12f
                labelPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                canvas.drawText("HDC", left, cy + 4f, labelPaint)
                labelPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                return labelPaint.measureText("HDC")
            }
            TellTale.AUTO_HIGH -> {
                labelPaint.textSize = 12f
                labelPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                canvas.drawText("A", left, cy + 4f, labelPaint)
                labelPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                drawLampGlyph(left + 13f, cy, color, highBeam = true)
                return 34f
            }
            TellTale.HV -> {
                iconPath.reset()
                iconPath.moveTo(cx + 2f, cy - 9f)
                iconPath.lineTo(cx - 5f, cy + 1f)
                iconPath.lineTo(cx, cy + 1f)
                iconPath.lineTo(cx - 2f, cy + 9f)
                iconPath.lineTo(cx + 6f, cy - 2f)
                iconPath.lineTo(cx + 1f, cy - 2f)
                iconPath.close()
                canvas.drawPath(iconPath, fillPaint)
            }
            TellTale.CHARGE -> {
                strokePaint.style = Paint.Style.STROKE
                canvas.drawRoundRect(RectF(left + 2f, cy - 6f, left + 13f, cy + 6f), 2f, 2f, strokePaint)
                canvas.drawLine(left + 13f, cy - 2f, left + 17f, cy - 2f, strokePaint)
                canvas.drawLine(left + 13f, cy + 2f, left + 17f, cy + 2f, strokePaint)
                canvas.drawLine(left + 5f, cy - 9f, left + 5f, cy - 6f, strokePaint)
                canvas.drawLine(left + 10f, cy - 9f, left + 10f, cy - 6f, strokePaint)
            }
            TellTale.MARKER -> {
                canvas.drawLine(left + 2f, cy - 6f, left + 7f, cy - 6f, strokePaint)
                canvas.drawLine(left + 11f, cy - 6f, left + 16f, cy - 6f, strokePaint)
                canvas.drawLine(left + 2f, cy + 6f, left + 7f, cy + 6f, strokePaint)
                canvas.drawLine(left + 11f, cy + 6f, left + 16f, cy + 6f, strokePaint)
            }
            TellTale.LOW_BEAM, TellTale.HIGH_BEAM, TellTale.FRONT_FOG, TellTale.REAR_FOG -> {
                drawLampGlyph(left, cy, color, kind == TellTale.HIGH_BEAM)
                if (kind == TellTale.FRONT_FOG || kind == TellTale.REAR_FOG) {
                    iconPath.reset()
                    val x = left + 15f
                    iconPath.moveTo(x, cy - 7f)
                    iconPath.cubicTo(x + 4f, cy - 3f, x - 4f, cy + 3f, x, cy + 7f)
                    canvas.drawPath(iconPath, strokePaint)
                }
            }
            TellTale.HAZARD -> {
                iconPath.reset()
                iconPath.moveTo(left + 1f, cy - 6f); iconPath.lineTo(left + 8f, cy); iconPath.lineTo(left + 1f, cy + 6f); iconPath.close()
                canvas.drawPath(iconPath, strokePaint)
                iconPath.reset()
                iconPath.moveTo(left + 17f, cy - 6f); iconPath.lineTo(left + 10f, cy); iconPath.lineTo(left + 17f, cy + 6f); iconPath.close()
                canvas.drawPath(iconPath, strokePaint)
            }
            TellTale.BRAKE -> {
                canvas.drawCircle(cx, cy, 8f, strokePaint)
                labelPaint.textAlign = Paint.Align.CENTER
                labelPaint.textSize = 13f
                labelPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                canvas.drawText("!", cx, cy + 4.5f, labelPaint)
                labelPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        }
        return size
    }

    private fun drawLampGlyph(left: Float, cy: Float, color: Int, highBeam: Boolean) {
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeWidth = 1.7f
        strokePaint.color = color
        // Headlamp shell opening to the right.
        iconPath.reset()
        iconPath.moveTo(left + 1f, cy - 6f)
        iconPath.cubicTo(left + 8f, cy - 6f, left + 10f, cy - 3f, left + 10f, cy)
        iconPath.cubicTo(left + 10f, cy + 3f, left + 8f, cy + 6f, left + 1f, cy + 6f)
        canvas.drawPath(iconPath, strokePaint)
        val start = left + 13f
        val y = if (highBeam) cy else cy + 2f
        canvas.drawLine(start, y - 3f, left + 18f, y - (if (highBeam) 6f else 4f), strokePaint)
        canvas.drawLine(start, y, left + 18f, y, strokePaint)
        canvas.drawLine(start, y + 3f, left + 18f, y + (if (highBeam) 6f else 4f), strokePaint)
    }

    private fun drawSceneFooter(snapshot: ClusterTelemetrySnapshot) {
        val parts = buildList {
            snapshot.odoKm?.let { add("$it km") }
            snapshot.powertrainLabel?.let { label ->
                val state = if (snapshot.isHybrid) snapshot.hybridLabel else null
                add(if (state != null) "$label $state" else label)
            }
            if (snapshot.isHybrid) {
                snapshot.fuelPercent?.let { add("油量 $it%") }
            }
        }
        if (parts.isEmpty()) return
        val text = parts.joinToString(" · ")
        bodyPaint.textAlign = Paint.Align.CENTER
        bodyPaint.color = TERTIARY
        bodyPaint.textSize = 17f
        canvas.drawText(text, 640f, 462f, bodyPaint)
    }

    private fun rangeText(snapshot: ClusterTelemetrySnapshot): String = when {
        snapshot.isHybrid -> {
            val ev = snapshot.evRangeKm?.let { "电 $it" }
            val fuel = snapshot.fuelRangeKm?.let { "油 $it" }
            when {
                ev != null && fuel != null -> "$ev · $fuel km"
                ev != null -> "$ev km"
                fuel != null -> "$fuel km"
                else -> "-- km"
            }
        }
        else -> (snapshot.evRangeKm ?: snapshot.rangeKm)?.let { "$it km" } ?: "-- km"
    }

    private fun fuelFraction(snapshot: ClusterTelemetrySnapshot): Float? =
        snapshot.fuelFraction

    private fun fuelCaption(snapshot: ClusterTelemetrySnapshot): String =
        snapshot.fuelPercent?.let { "油量 $it%" } ?: "油量 --"

    private fun powerText(kw: Int?): String =
        if (kw != null) (if (kw > 0) "+$kw kW" else "$kw kW") else "-- kW"

    private fun powerCaption(snapshot: ClusterTelemetrySnapshot): String = when {
        snapshot.charging == true -> "充电中"
        snapshot.driveMode != null -> driveModeLabel(snapshot.driveMode)
        else -> snapshot.powertrainLabel.orEmpty()
    }

    private fun gearLetter(gear: String?): String =
        gear?.trim()?.uppercase()?.firstOrNull()?.toString() ?: "--"

    private enum class IconKind { BATTERY, BOLT, FUEL }

    private fun drawIconRow(cx: Float, baseline: Float, kind: IconKind, text: String, maxWidth: Float) {
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.textSize = 21f
        val iconSize = 20f
        val gap = 7f
        val available = maxWidth - iconSize - gap
        val measured = labelPaint.measureText(text)
        if (measured > available) labelPaint.textSize *= available / measured
        val total = iconSize + gap + labelPaint.measureText(text)
        val startX = cx - total / 2f
        labelPaint.color = SECONDARY
        drawIcon(kind, startX + iconSize / 2f, baseline - 7f, iconSize, SECONDARY, level = null)
        labelPaint.color = 0xFFDCE3E9.toInt()
        canvas.drawText(text, startX + iconSize + gap, baseline, labelPaint)
    }

    private fun drawIcon(kind: IconKind, cx: Float, cy: Float, size: Float, color: Int, level: Float?) {
        when (kind) {
            IconKind.BATTERY -> {
                val w = size
                val h = size * 0.52f
                val left = cx - w / 2f - 1f
                val top = cy - h / 2f
                strokePaint.shader = null
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeWidth = 1.7f
                strokePaint.color = color
                rect.set(left, top, left + w - 2f, top + h)
                canvas.drawRoundRect(rect, 2.5f, 2.5f, strokePaint)
                fillPaint.shader = null
                fillPaint.color = color
                rect.set(left + w - 2f, cy - h * 0.22f, left + w, cy + h * 0.22f)
                canvas.drawRoundRect(rect, 1f, 1f, fillPaint)
                val lv = level?.coerceIn(0f, 1f)
                if (lv != null && lv > 0f) {
                    rect.set(left + 2f, top + 2f, left + 2f + (w - 6f) * lv, top + h - 2f)
                    canvas.drawRoundRect(rect, 1.2f, 1.2f, fillPaint)
                }
            }
            IconKind.BOLT -> {
                val s = size / 22f
                iconPath.reset()
                iconPath.moveTo(cx + 3f * s, cy - 11f * s)
                iconPath.lineTo(cx - 6f * s, cy + 1f * s)
                iconPath.lineTo(cx - 0.5f * s, cy + 1f * s)
                iconPath.lineTo(cx - 3f * s, cy + 11f * s)
                iconPath.lineTo(cx + 6f * s, cy - 2f * s)
                iconPath.lineTo(cx + 0.5f * s, cy - 2f * s)
                iconPath.close()
                fillPaint.shader = null
                fillPaint.color = color
                canvas.drawPath(iconPath, fillPaint)
            }
            IconKind.FUEL -> {
                // Simple fuel pump: body + filler nozzle + level fill.
                val s = size / 16f
                strokePaint.shader = null
                strokePaint.style = Paint.Style.STROKE
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeWidth = 1.5f
                strokePaint.color = color
                rect.set(cx - 6f * s, cy - 8f * s, cx + 3f * s, cy + 8f * s)
                canvas.drawRoundRect(rect, 1.5f * s, 1.5f * s, strokePaint)
                canvas.drawLine(cx - 3f * s, cy - 10f * s, cx + 1f * s, cy - 10f * s, strokePaint)
                canvas.drawLine(cx + 3f * s, cy - 3f * s, cx + 6f * s, cy - 1f * s, strokePaint)
                canvas.drawLine(cx + 6f * s, cy - 1f * s, cx + 6f * s, cy + 4f * s, strokePaint)
                val lv = level?.coerceIn(0f, 1f)
                if (lv != null && lv > 0f) {
                    fillPaint.shader = null
                    fillPaint.color = color
                    val bottom = cy + 7f * s
                    val h = 13f * s * lv
                    rect.set(cx - 4.5f * s, bottom - h, cx + 1.5f * s, bottom)
                    canvas.drawRoundRect(rect, 1f * s, 1f * s, fillPaint)
                }
                strokePaint.style = Paint.Style.STROKE
            }
        }
    }

    private fun drawLevelArc(cx: Float, cy: Float, slots: UltraThemeCatalog.DialSlots, fraction: Float?, color: Int) {
        val start = slots.trackStartDegrees
        val sweep = 180f - 2f * start
        val radius = (300f - slots.trackInset - slots.trackWidth / 2f) * SCALE
        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = slots.trackWidth * SCALE
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        strokePaint.color = withAlpha(PRIMARY, 0x26)
        canvas.drawArc(rect, start, sweep, false, strokePaint)
        val level = fraction?.coerceIn(0f, 1f)
        if (level != null && level > 0f) {
            strokePaint.color = withAlpha(color, 0xB8)
            canvas.drawArc(rect, start, sweep * level, false, strokePaint)
        }
    }

    private fun drawGearRow(
        gear: String?, startX: Float, baseline: Float, accent: Int, align: Paint.Align, step: Float,
    ) {
        val gears = listOf("P", "R", "N", "D")
        val active = gear?.trim()?.uppercase()?.firstOrNull()?.toString()
        labelPaint.textAlign = align
        for ((i, g) in gears.withIndex()) {
            val on = g == active
            labelPaint.color = if (on) accent else withAlpha(PRIMARY, 0x59)
            labelPaint.textSize = if (on) 29f else 23f
            canvas.drawText(g, startX + step * i, baseline, labelPaint)
        }
    }

    private fun drawRadialTick(cx: Float, cy: Float, angle: Float, r0: Float, r1: Float) {
        val p0 = arcPoint(cx, cy, r0, angle)
        val p1 = arcPoint(cx, cy, r1, angle)
        canvas.drawLine(p0.first, p0.second, p1.first, p1.second, strokePaint)
    }

    private fun arcPoint(cx: Float, cy: Float, radius: Float, degrees: Float): Pair<Float, Float> {
        val rad = Math.toRadians(degrees.toDouble())
        return Pair(cx + (radius * cos(rad)).toFloat(), cy + (radius * sin(rad)).toFloat())
    }

    private fun drawCenteredText(text: String, cx: Float, cy: Float, paint: Paint) {
        val fm = paint.fontMetrics
        canvas.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, paint)
    }

    private fun prepareAccent(paint: Paint, color: Int, multicolor: Boolean, cx: Float, cy: Float) {
        paint.shader = if (multicolor) SweepGradient(cx, cy, MULTICOLOR_STOPS, null) else null
        paint.color = color
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    private fun driveModeLabel(mode: String): String = when (mode.trim().uppercase()) {
        "N", "NORMAL" -> "标准"
        "E", "ECO" -> "经济"
        "EP", "ECO+" -> "经济+"
        "S", "SPORT" -> "运动"
        else -> mode.trim()
    }

    private data class ScenePalette(val accent: Int, val multicolor: Boolean = false) {
        /** Colour used for text / thin accents; multicolor resolves to a warm highlight. */
        val ui: Int get() = if (multicolor) 0xFFFFC15C.toInt() else accent
    }

    private fun paletteFor(style: ClusterSceneStyle, name: String?) = ScenePalette(
        UltraThemeCatalog.primaryActive(style, name) ?: PRIMARY,
        multicolor = name.equals("multicolor", ignoreCase = true),
    )

    // ---------------------------------------------------------------- alerts & legacy chips

    /** Compact caution/critical icon badges (no telemetry bars, no invented values). */
    private fun drawAlertBadges(alerts: List<ClusterAlert>) {
        labelPaint.textSize = 17f
        val iconSize = 20f
        val padStart = 9f
        val padEnd = 13f
        val gap = 8f
        val widths = alerts.map { padStart + iconSize + 7f + labelPaint.measureText(it.text) + padEnd }
        val total = widths.sum() + gap * (alerts.size - 1)
        var x = width / 2f - total / 2f
        val top = 10f
        val heightPx = 34f
        for ((index, alert) in alerts.withIndex()) {
            val color = when (alert.severity) {
                ClusterAlertSeverity.INFO -> INFO
                ClusterAlertSeverity.CAUTION -> CAUTION
                ClusterAlertSeverity.CRITICAL -> CRITICAL
            }
            rect.set(x, top, x + widths[index], top + heightPx)
            fillPaint.shader = null
            fillPaint.color = alertPlate.color
            canvas.drawRoundRect(rect, heightPx / 2f, heightPx / 2f, fillPaint)
            strokePaint.shader = null
            strokePaint.strokeCap = Paint.Cap.BUTT
            strokePaint.strokeWidth = 1.2f
            strokePaint.color = withAlpha(color, 0x99)
            canvas.drawRoundRect(rect, heightPx / 2f, heightPx / 2f, strokePaint)
            val iconCx = x + padStart + iconSize / 2f
            val iconCy = top + heightPx / 2f
            fillPaint.color = color
            canvas.drawCircle(iconCx, iconCy, iconSize / 2f, fillPaint)
            labelPaint.textAlign = Paint.Align.CENTER
            labelPaint.color = ON_ACCENT
            labelPaint.textSize = 17f
            drawCenteredText("!", iconCx, iconCy, labelPaint)
            labelPaint.textAlign = Paint.Align.LEFT
            labelPaint.textSize = 17f
            labelPaint.color = PRIMARY
            canvas.drawText(alert.text, x + padStart + iconSize + 7f, top + 22f, labelPaint)
            x += widths[index] + gap
        }
    }

    private fun drawChips(snapshot: ClusterTelemetrySnapshot) {
        data class Chip(val text: String, val color: Int)
        val chips = buildList {
            snapshot.gear?.let { add(Chip(it, ACCENT)) }
            snapshot.speedKmh?.let { add(Chip("$it km/h", PRIMARY)) }
            snapshot.socPercent?.let {
                add(Chip("$it%", when {
                    it < 20 -> CRITICAL
                    it < 40 -> CAUTION
                    else -> PRIMARY
                }))
            }
            snapshot.rangeKm?.let {
                add(Chip("${it} km", when {
                    it < 30 -> CRITICAL
                    it < 80 -> CAUTION
                    else -> PRIMARY
                }))
            }
        }
        if (chips.isEmpty()) return
        labelPaint.textSize = 25f
        val left = 16f
        val top = 14f
        val plateHeight = 44f
        val gap = 24f
        val chipWidths = chips.map { labelPaint.measureText(it.text) }
        val total = 22f * 2 + chipWidths.sum() + gap * (chips.size - 1)
        rect.set(left, top, left + total, top + plateHeight)
        canvas.drawRoundRect(rect, 11f, 11f, plate)
        var x = left + 22f
        val baseline = top + 31f
        for (i in chips.indices) {
            labelPaint.color = chips[i].color
            canvas.drawText(chips[i].text, x, baseline, labelPaint)
            x += chipWidths[i] + gap
        }
    }

    private fun drawAlerts(alerts: List<ClusterAlert>, startY: Float) {
        labelPaint.textSize = 24f
        var y = startY
        for (alert in alerts) {
            val color = when (alert.severity) {
                ClusterAlertSeverity.INFO -> INFO
                ClusterAlertSeverity.CAUTION -> CAUTION
                ClusterAlertSeverity.CRITICAL -> CRITICAL
            }
            val textWidth = labelPaint.measureText(alert.text)
            rect.set(16f, y, 16f + 24f + textWidth + 22f, y + 38f)
            fillPaint.shader = null
            fillPaint.color = alertPlate.color
            canvas.drawRoundRect(rect, 9f, 9f, fillPaint)
            fillPaint.color = color
            canvas.drawRoundRect(RectF(16f, y, 22f, y + 38f), 3f, 3f, fillPaint)
            labelPaint.color = color
            canvas.drawText(alert.text, 16f + 18f, y + 28f, labelPaint)
            y += 44f
        }
    }

    override fun close() {
        if (texture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            texture = 0
        }
        if (!bitmap.isRecycled) bitmap.recycle()
        lastDrawn = null
    }

    companion object {
        private const val BASE_WIDTH = 1280f
        private const val BASE_HEIGHT = 480f
        // 只换算一次，表盘、卡片和地图均以同一张 985 参考画布为准。
        private const val SCALE = BASE_WIDTH / ClusterHudSpec.THEME_REFERENCE_WIDTH
        private fun UltraThemeCatalog.Zone.bounds() = RectF(
            x * SCALE, y * SCALE, (x + width) * SCALE, (y + height) * SCALE,
        )
        private val LEFT_CX = UltraThemeCatalog.leftDial.bounds().centerX()
        private val RIGHT_CX = UltraThemeCatalog.rightDial.bounds().centerX()
        private val DIAL_CY = UltraThemeCatalog.leftDial.bounds().centerY()
        private val LEFT_CARD = UltraThemeCatalog.leftModule.bounds()
        private val RIGHT_CARD = UltraThemeCatalog.rightModule.bounds()
        private val MODULAR_SPEED_BAR = UltraThemeCatalog.modularSpeedBar.bounds()
        private const val CARD_RADIUS = UltraThemeCatalog.CARD_RADIUS * SCALE
        private val MAPS_BAR_TOP = UltraThemeCatalog.mapReadouts.bounds().top
        // Arc sweep: 270 degrees clockwise from lower-left to lower-right.
        private const val ARC_START = 135f
        private const val SWEEP_DEGREES = 270f
        private const val SPEED_MAX = 220f
        private const val POWER_MAX = 150f
        private const val POWER_REDLINE = 120f

        private val PRIMARY = 0xFFF2F5F7.toInt()
        private val SECONDARY = 0xFF9EA9B4.toInt()
        private val TERTIARY = 0xFF7C8794.toInt()
        private val TICK = 0xD9FFFFFF.toInt()
        private val ON_ACCENT = 0xFF0A0F13.toInt()
        private val TRACK_BAND = 0xFF0B1B17.toInt()
        private val INNER_DISC = 0xFF0B0D0F.toInt()
        private val CARD_SURFACE = 0xE612161A.toInt()
        private val ACCENT = 0xFF55D6FF.toInt()
        private val REGEN = 0xFF4FD8C8.toInt()
        private val FUEL_COLOR = 0xFFFFA53D.toInt()
        private val FUEL_LOW_COLOR = 0xFFFF453A.toInt()
        private val INFO = 0xFF50D8B0.toInt()
        private val CAUTION = 0xFFFFB454.toInt()
        private val RED = 0xFFFF5A4F.toInt()
        private val CRITICAL = 0xFFFF6B6E.toInt()
        private val MULTICOLOR_STOPS = intArrayOf(
            0xFFF6D24B.toInt(), 0xFFFF7A59.toInt(), 0xFFE8557E.toInt(),
            0xFF7E8CF0.toInt(), 0xFF4FC8D8.toInt(), 0xFF6FCF8B.toInt(), 0xFFF6D24B.toInt(),
        )
    }
}
