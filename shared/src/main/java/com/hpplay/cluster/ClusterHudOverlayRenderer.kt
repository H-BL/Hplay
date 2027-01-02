package com.hpplay.cluster

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import androidx.core.graphics.withClip
import com.hpplay.ultra.UltraRemoteRegion
import com.hpplay.ultra.UltraThemeCatalog
import com.hpplay.ultra.UltraThemeCatalog.Layout as ClusterSceneStyle
import kotlin.math.abs
import kotlin.math.roundToInt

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

    private val digitTypeface = Typeface.create(
        "sans-serif-medium", Typeface.NORMAL
    )

    private val auxiliaryTypeface = Typeface.create(
        "sans-serif-medium", Typeface.NORMAL
    )

    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = digitTypeface
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
        letterSpacing = 0f
        isSubpixelText = true
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = auxiliaryTypeface
        textAlign = Paint.Align.LEFT
        fontFeatureSettings = "tnum"
        letterSpacing = 0f
        isSubpixelText = true
    }

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = auxiliaryTypeface
        textAlign = Paint.Align.LEFT
        fontFeatureSettings = "tnum"
        letterSpacing = 0f
        isSubpixelText = true
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val fuelIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDA0B0F15.toInt()
    }

    private val alertPlate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6151A1F.toInt()
    }

    private val rect = RectF()
    private val textBounds = android.graphics.Rect()
    private val energyPath = Path()

    private var contrastEnabled = false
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
            val saveCount = canvas.save()
            try {
                canvas.scale(width / BASE_WIDTH, height / BASE_HEIGHT)

                val hasAlerts = content.alerts.isNotEmpty()

                if (hasScene) {
                    if (style == null) {
                        drawSafetyReadouts(snapshot)
                    } else {
                        drawScene(
                            style = style,
                            snapshot = snapshot,
                            palette = paletteFor(style, paletteName),
                            hasAlerts = hasAlerts,
                        )

                        if (popovers.isNotEmpty()) {
                            revealPhonePopovers(
                                popovers = popovers,
                                snapshot = snapshot,
                                style = style,
                            )
                        }
                    }
                }

                if (hasAlerts) {
                    drawAlertBadges(content.alerts)
                }
            } finally {
                canvas.restoreToCount(saveCount)
            }
        } else {
            labelPaint.textAlign = Paint.Align.LEFT
            labelPaint.typeface = auxiliaryTypeface
            labelPaint.textScaleX = 1f
            labelPaint.shader = null
            labelPaint.clearShadowLayer()

            val telemetry = content.telemetry
            if (telemetry != null) drawChips(telemetry)

            if (content.alerts.isNotEmpty()) {
                drawAlerts(
                    content.alerts,
                    if (telemetry != null) 68f else 16f,
                )
            }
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

    // ----------------------------------------------------------------
    // 985 scene dispatch
    // ----------------------------------------------------------------

    private val ClusterTelemetrySnapshot.hasSafetyFields: Boolean
        get() = speedKmh != null ||
            !gear.isNullOrBlank() ||
            readyOn == true ||
            leftTurnOn == true ||
            rightTurnOn == true ||
            lowBeamOn == true ||
            highBeamOn == true ||
            frontFogOn == true ||
            rearFogOn == true ||
            sideMarkerOn == true ||
            hvOn == true ||
            charging == true ||
            brakeWarningOn == true ||
            hdcOn == true ||
            autoHighBeamOn == true

    private val ClusterTelemetrySnapshot.hasSceneFields: Boolean
        get() = hasSafetyFields ||
            socPercent != null ||
            evRangeKm != null ||
            fuelRangeKm != null ||
            fuelBars != null ||
            powerKw != null ||
            powerPct != null ||
            hybridMode != null ||
            !powertrain.isNullOrBlank() ||
            !driveMode.isNullOrBlank()

    private data class ScenePalette(
        val accent: Int,
        val multicolor: Boolean = false,
    ) {
        val ui: Int
            get() = if (multicolor) 0xFFFFC15C.toInt() else accent
    }

    private fun paletteFor(
        style: ClusterSceneStyle,
        name: String?,
    ): ScenePalette = ScenePalette(
        accent = UltraThemeCatalog.primaryActive(style, name) ?: PRIMARY,
        multicolor = name.equals("multicolor", ignoreCase = true),
    )

    private data class DialGeometry(
        val numberSize: Float,
        val subtitleDy: Float,
        val miniY: Float,
        val miniGap: Float,
        val radius: Float,
        val trackWidth: Float,
        val barDy: Float = 0f,
        val barLength: Float = 0f,
        val ticks: Boolean = false,
    ) {
        val isArc: Boolean
            get() = radius > 0f
    }

    private val cobrandedGeom = DialGeometry(
        numberSize = 150f,
        subtitleDy = 102f,
        miniY = 352f,
        miniGap = 36f,
        radius = 297f,
        trackWidth = 6f,
    )

    private val digiRingGeom = DialGeometry(
        numberSize = 170f,
        subtitleDy = 102f,
        miniY = 360f,
        miniGap = 36f,
        radius = 265f,
        trackWidth = 10f,
    )

    private val digiBandGeom = DialGeometry(
        numberSize = 170f,
        subtitleDy = 102f,
        miniY = 384f,
        miniGap = 34f,
        radius = 0f,
        trackWidth = 10f,
        barDy = 165f,
        barLength = 510f,
    )

    private val digiBandTicksGeom = digiBandGeom.copy(ticks = true)

    private fun drawScene(
        style: ClusterSceneStyle,
        snapshot: ClusterTelemetrySnapshot,
        palette: ScenePalette,
        hasAlerts: Boolean,
    ) {
        when (style) {
            ClusterSceneStyle.COBRANDED -> {
                drawDigitalScene(
                    snapshot, palette, cobrandedGeom, hasAlerts
                )
            }

            ClusterSceneStyle.DIGI_RING -> {
                drawDigitalScene(
                    snapshot, palette, digiRingGeom, hasAlerts
                )
            }

            ClusterSceneStyle.DIGI_BAND -> {
                drawDigitalScene(
                    snapshot, palette, digiBandGeom, hasAlerts
                )
            }

            ClusterSceneStyle.DIGI_BAND_TICKS -> {
                drawDigitalScene(
                    snapshot, palette, digiBandTicksGeom, hasAlerts
                )
            }

            ClusterSceneStyle.MODULAR -> {
                drawModularScene(snapshot, palette, hasAlerts)
            }

            ClusterSceneStyle.MAPS_MEDIA -> {
                drawMapsMediaScene(snapshot, palette)
            }
        }
    }

    // ----------------------------------------------------------------
    // Vehicle semantics
    // ----------------------------------------------------------------

    private enum class VehicleKind {
        EV,
        HYBRID,
        UNKNOWN,
    }

    private data class DriveState(
        val text: String,
        val color: Int,
    )

    private fun reportedHybridMode(
        s: ClusterTelemetrySnapshot,
    ): Int? {
        s.hybridMode?.let { return it }

        val word = s.lampWord2
            ?.takeIf { it in 0L..0xffffffffL }
            ?: return null

        return ((word ushr 17) and 7L).toInt()
    }

    private fun vehicleKind(
        s: ClusterTelemetrySnapshot,
    ): VehicleKind {
        when (s.powertrain?.trim()?.uppercase()) {
            "EV", "BEV" -> return VehicleKind.EV
            "PHEV", "HEV" -> return VehicleKind.HYBRID
        }

        val mode = reportedHybridMode(s)

        if (mode != null && mode in 1..3) {
            return VehicleKind.HYBRID
        }

        if ((s.fuelRangeKm ?: 0) > 0) {
            return VehicleKind.HYBRID
        }

        if (s.fuelBars?.let { it in 8..100 } == true) {
            return VehicleKind.HYBRID
        }

        if (s.fuelIndicator?.let { it in 1..2 } == true) {
            return VehicleKind.HYBRID
        }

        if (s.evRangeKm != null || s.socPercent != null) {
            return VehicleKind.UNKNOWN
        }

        return VehicleKind.UNKNOWN
    }

    private fun isEvVehicle(
        s: ClusterTelemetrySnapshot,
    ): Boolean = vehicleKind(s) == VehicleKind.EV

    private fun driveState(
        s: ClusterTelemetrySnapshot,
    ): DriveState? {
        if (isEvVehicle(s)) {
            return DriveState("EV", EV_GREEN)
        }

        return when (reportedHybridMode(s)) {
            1 -> DriveState("EV", EV_GREEN)
            2 -> DriveState("HEV", LAMP_AMBER)
            3 -> DriveState("EV", EV_BLUE)
            else -> null
        }
    }

    private fun driveModeEn(mode: String?): String? =
        when (mode?.trim()?.uppercase()) {
            "EP", "ECO+", "ECO_PLUS" -> "ECO+"
            "E", "ECO" -> "ECO"
            "N", "NORMAL", "NORM" -> "NORM"
            "S", "SPORT" -> "SPORT"
            "P", "CUSTOM", "PERSONAL" -> "CUSTOM"
            else -> null
        }

    private fun gearLetter(gear: String?): String? =
        when (val value = gear?.trim()?.uppercase()) {
            "P", "R", "N", "D", "B", "L", "S", "M" -> value
            "PARK" -> "P"
            "REVERSE" -> "R"
            "NEUTRAL" -> "N"
            "DRIVE" -> "D"
            else -> null
        }

    private fun speedValue(
        s: ClusterTelemetrySnapshot,
    ): Int? = s.speedKmh?.takeIf { it >= 0 }

    private fun speedFraction(
        s: ClusterTelemetrySnapshot,
    ): Float? = speedValue(s)?.let {
        (it.toFloat() / SPEED_MAX).coerceIn(0f, 1f)
    }

    private fun signedPowerFraction(
        s: ClusterTelemetrySnapshot,
    ): Float? {
        val kw = s.powerKw

        if (kw != null) {
            return (kw.toFloat() / POWER_MAX_KW)
                .coerceIn(-1f, 1f)
        }

        return s.powerPct?.let {
            (it.toFloat() / 100f).coerceIn(-1f, 1f)
        }
    }

    private fun powerLabel(kw: Int?): String? =
        when {
            kw == null -> null
            kw > 0 -> "+$kw kW"
            kw < 0 -> "−${abs(kw.toLong())} kW"
            else -> "0 kW"
        }

    private fun powerLine(
        s: ClusterTelemetrySnapshot,
    ): String? {
        val mode = driveModeEn(s.driveMode)
        val power = powerLabel(s.powerKw)

        return when {
            mode != null && power != null -> "$mode  $power"
            mode != null -> mode
            power != null -> power
            else -> null
        }
    }

    // ----------------------------------------------------------------
    // Paint setup
    // ----------------------------------------------------------------

    private fun setupText(
        paint: Paint,
        size: Float,
        color: Int,
        align: Paint.Align = Paint.Align.CENTER,
    ) {
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.strokeWidth = 0f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.typeface = if (paint === numberPaint) {
            digitTypeface
        } else {
            auxiliaryTypeface
        }
        paint.textSize = size
        paint.textScaleX = 1f
        paint.textSkewX = 0f
        paint.letterSpacing = 0f
        paint.fontFeatureSettings = "tnum"
        paint.textAlign = align
        paint.isFakeBoldText = false
        paint.color = color
        paint.clearShadowLayer()
    }

    private fun setupStroke(
        color: Int,
        lineWidth: Float,
        cap: Paint.Cap = Paint.Cap.ROUND,
    ) {
        strokePaint.shader = null
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = cap
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.strokeWidth = lineWidth
        strokePaint.color = color
        strokePaint.clearShadowLayer()

        if (contrastEnabled) {
            strokePaint.setShadowLayer(
                2f, 0f, 1f, SHADOW_COLOR
            )
        }
    }

    private fun setupFill(color: Int) {
        fillPaint.shader = null
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = color
        fillPaint.clearShadowLayer()

        if (contrastEnabled) {
            fillPaint.setShadowLayer(
                2f, 0f, 1f, SHADOW_COLOR
            )
        }
    }

    private inline fun withContrast(draw: () -> Unit) {
        val previous = contrastEnabled
        contrastEnabled = true

        try {
            draw()
        } finally {
            contrastEnabled = previous

            if (!previous) {
                numberPaint.clearShadowLayer()
                labelPaint.clearShadowLayer()
                bodyPaint.clearShadowLayer()
                outlinePaint.clearShadowLayer()
                strokePaint.clearShadowLayer()
                fillPaint.clearShadowLayer()
                fuelIconPaint.clearShadowLayer()
                lampStroke.clearShadowLayer()
                lampFill.clearShadowLayer()
            }
        }
    }

    private fun drawAlignedText(
        text: String,
        x: Float,
        cy: Float,
        paint: Paint,
        align: Paint.Align,
    ) {
        if (text.isEmpty()) return

        val previousAlign = paint.textAlign
        paint.textAlign = align

        try {
            paint.getTextBounds(text, 0, text.length, textBounds)

            val baseline = if (textBounds.isEmpty) {
                val fm = paint.fontMetrics
                cy - (fm.ascent + fm.descent) * 0.5f
            } else {
                cy - (textBounds.top + textBounds.bottom) * 0.5f
            }

            if (contrastEnabled) {
                outlinePaint.set(paint)
                outlinePaint.shader = null
                outlinePaint.style = Paint.Style.STROKE
                outlinePaint.strokeJoin = Paint.Join.ROUND
                outlinePaint.strokeCap = Paint.Cap.ROUND
                outlinePaint.strokeWidth =
                    if (paint === numberPaint) 1.4f else 1.2f
                outlinePaint.color = 0xB8000000.toInt()
                outlinePaint.setShadowLayer(
                    3.5f, 0f, 1.5f, 0x99000000.toInt()
                )

                canvas.drawText(
                    text, x, baseline, outlinePaint
                )
                paint.setShadowLayer(
                    3f, 0f, 1f, 0x80000000.toInt()
                )
            }

            canvas.drawText(text, x, baseline, paint)
        } finally {
            paint.textAlign = previousAlign
        }
    }

    private fun drawLeftText(
        text: String,
        x: Float,
        cy: Float,
        paint: Paint,
    ) {
        drawAlignedText(
            text, x, cy, paint, Paint.Align.LEFT
        )
    }

    private fun drawRightText(
        text: String,
        x: Float,
        cy: Float,
        paint: Paint,
    ) {
        drawAlignedText(
            text, x, cy, paint, Paint.Align.RIGHT
        )
    }

    private fun drawCenteredText(
        text: String,
        cx: Float,
        cy: Float,
        paint: Paint,
    ) {
        drawAlignedText(
            text, cx, cy, paint, Paint.Align.CENTER
        )
    }

    private fun drawMainValue(
        value: String?,
        cx: Float,
        cy: Float,
        size: Float,
        maxWidth: Float,
    ) {
        if (value.isNullOrEmpty()) return

        setupText(
            numberPaint,
            size,
            PRIMARY,
            Paint.Align.CENTER,
        )

        val measured = numberPaint.measureText(value)

        if (measured > maxWidth && measured > 0f) {
            numberPaint.textSize = size * maxWidth / measured
        }

        drawCenteredText(value, cx, cy, numberPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00ffffff) or
            (alpha.coerceIn(0, 255) shl 24)

    // ----------------------------------------------------------------
    // Digital dials
    // ----------------------------------------------------------------

    private fun drawDigitalScene(
        s: ClusterTelemetrySnapshot,
        palette: ScenePalette,
        geom: DialGeometry,
        hasAlerts: Boolean,
    ) {
        val speed = speedValue(s)
        val signedPower = signedPowerFraction(s)

        drawValueDial(
            cx = LEFT_CX,
            cy = DIAL_CY,
            geom = geom,
            palette = palette,
            value = speed?.toString(),
            subtitle = if (speed != null) "km/h" else null,
            fraction = speedFraction(s),
            isPower = false,
        )

        drawValueDial(
            cx = RIGHT_CX,
            cy = DIAL_CY,
            geom = geom,
            palette = palette,
            value = gearLetter(s.gear),
            subtitle = powerLine(s),
            fraction = signedPower,
            isPower = true,
        )

        drawEnergyBars(
            s = s,
            cx = RIGHT_CX,
            y = geom.miniY,
            width = 230f,
            rowGap = geom.miniGap,
            textSize = MINI_TEXT,
            mapsMedia = false,
        )

        drawStatusStrip(
            s = s,
            cx = 640f,
            cy = if (hasAlerts) 59f else 42f,
            size = 34f,
        )

    }

    private fun drawValueDial(
        cx: Float,
        cy: Float,
        geom: DialGeometry,
        palette: ScenePalette,
        value: String?,
        subtitle: String?,
        fraction: Float?,
        isPower: Boolean,
    ) {
        val trackWidth = geom.trackWidth * SCALE

        val regen = isPower && (fraction ?: 0f) < 0f

        val activeColor = if (regen) {
            REGEN
        } else {
            palette.ui
        }

        if (fraction != null) {
            if (geom.isArc) {
                drawArcTrack(
                    cx = cx,
                    cy = cy,
                    radius = geom.radius * SCALE,
                    lineWidth = trackWidth,
                    fraction = fraction,
                    isPower = isPower,
                    color = activeColor,
                )
            } else {
                drawBandTrack(
                    cx = cx,
                    cy = cy + geom.barDy * SCALE,
                    length = geom.barLength * SCALE,
                    lineWidth = trackWidth,
                    fraction = fraction,
                    isPower = isPower,
                    ticks = geom.ticks,
                    color = activeColor,
                )
            }
        }

        drawMainValue(
            value = value,
            cx = cx,
            cy = cy,
            size = geom.numberSize * SCALE,
            maxWidth = 306f * SCALE,
        )

        if (!subtitle.isNullOrEmpty()) {
            setupText(
                bodyPaint,
                AUX_TEXT,
                activeColor,
            )

            val subtitleWidth = bodyPaint.measureText(subtitle)

            if (subtitleWidth > 320f) {
                bodyPaint.textScaleX = 320f / subtitleWidth
            }

            drawCenteredText(
                subtitle,
                cx,
                cy + geom.subtitleDy * SCALE,
                bodyPaint,
            )
        }
    }

    private fun drawArcTrack(
        cx: Float,
        cy: Float,
        radius: Float,
        lineWidth: Float,
        fraction: Float,
        isPower: Boolean,
        color: Int,
    ) {
        rect.set(
            cx - radius,
            cy - radius,
            cx + radius,
            cy + radius,
        )

        setupStroke(
            color = TRACK_COLOR,
            lineWidth = lineWidth,
        )

        canvas.drawArc(
            rect,
            ARC_START_OPEN,
            SWEEP_DEGREES_OPEN,
            false,
            strokePaint,
        )

        val normalized = if (isPower) {
            fraction.coerceIn(-1f, 1f)
        } else {
            fraction.coerceIn(0f, 1f)
        }

        if (normalized == 0f) return

        setupStroke(
            color = color,
            lineWidth = lineWidth,
        )

        if (isPower) {
            canvas.drawArc(
                rect,
                POWER_ZERO_ANGLE,
                POWER_SIDE_SWEEP * normalized,
                false,
                strokePaint,
            )
        } else {
            canvas.drawArc(
                rect,
                ARC_START_OPEN,
                SWEEP_DEGREES_OPEN * normalized,
                false,
                strokePaint,
            )
        }
    }

    private fun drawBandTrack(
        cx: Float,
        cy: Float,
        length: Float,
        lineWidth: Float,
        fraction: Float,
        isPower: Boolean,
        ticks: Boolean,
        color: Int,
    ) {
        val half = length * 0.5f
        val left = cx - half
        val right = cx + half

        if (ticks) {
            setupStroke(
                color = BAND_TICK_COLOR,
                lineWidth = 1.75f,
                cap = Paint.Cap.BUTT,
            )

            val tickBottom = cy - lineWidth * 0.5f - 8f

            for (i in 0..12) {
                val x = left + length * i / 12f
                val h = if (i % 3 == 0) 9f else 5f

                canvas.drawLine(
                    x,
                    tickBottom - h,
                    x,
                    tickBottom,
                    strokePaint,
                )
            }
        }

        setupStroke(
            color = TRACK_COLOR,
            lineWidth = lineWidth,
        )

        canvas.drawLine(
            left, cy, right, cy, strokePaint
        )

        val normalized = if (isPower) {
            fraction.coerceIn(-1f, 1f)
        } else {
            fraction.coerceIn(0f, 1f)
        }

        if (normalized == 0f) return

        setupStroke(
            color = color,
            lineWidth = lineWidth,
        )

        if (isPower) {
            canvas.drawLine(
                cx,
                cy,
                cx + half * normalized,
                cy,
                strokePaint,
            )
        } else {
            canvas.drawLine(
                left,
                cy,
                left + length * normalized,
                cy,
                strokePaint,
            )
        }
    }

    // ----------------------------------------------------------------
    // Modular
    // ----------------------------------------------------------------

    private fun drawModularScene(
        s: ClusterTelemetrySnapshot,
        palette: ScenePalette,
        hasAlerts: Boolean,
    ) {
        drawModularCardBackground(LEFT_CARD)
        drawModularCardBackground(RIGHT_CARD)

        val speed = speedValue(s)

        drawMainValue(
            value = speed?.toString(),
            cx = LEFT_CX,
            cy = 142f,
            size = 120f,
            maxWidth = 340f,
        )

        if (speed != null) {
            setupText(bodyPaint, AUX_TEXT, palette.ui)

            drawCenteredText(
                "km/h", LEFT_CX, 262f, bodyPaint
            )

            val bar = MODULAR_SPEED_BAR

            drawBar(
                left = bar.left,
                top = bar.top,
                right = bar.right,
                bottom = bar.bottom,
                fraction = speedFraction(s),
                color = palette.ui,
                trackColor = TRACK_COLOR,
            )
        }

        drawMainValue(
            value = gearLetter(s.gear),
            cx = RIGHT_CX,
            cy = 142f,
            size = 120f,
            maxWidth = 340f,
        )

        val power = powerLine(s)
        val regen = (signedPowerFraction(s) ?: 0f) < 0f

        if (power != null) {
            setupText(
                bodyPaint,
                AUX_TEXT,
                if (regen) REGEN else palette.ui,
            )

            val measured = bodyPaint.measureText(power)

            if (measured > 340f) {
                bodyPaint.textScaleX = 340f / measured
            }

            drawCenteredText(
                power, RIGHT_CX, 236f, bodyPaint
            )
        }

        drawEnergyBars(
            s = s,
            cx = RIGHT_CX,
            y = 296f,
            width = 230f,
            rowGap = 34f,
            textSize = AUX_TEXT,
            mapsMedia = false,
        )

        drawStatusStrip(
            s = s,
            cx = 640f,
            cy = if (hasAlerts) 59f else 40f,
            size = 34f,
        )

    }

    private fun drawModularCardBackground(bounds: RectF) {
        setupFill(CARD_SURFACE)

        canvas.drawRoundRect(
            bounds,
            CARD_RADIUS,
            CARD_RADIUS,
            fillPaint,
        )

        setupStroke(
            color = CARD_BORDER,
            lineWidth = 1.5f,
            cap = Paint.Cap.BUTT,
        )

        canvas.drawRoundRect(
            bounds,
            CARD_RADIUS,
            CARD_RADIUS,
            strokePaint,
        )
    }

    private fun drawBar(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        fraction: Float?,
        color: Int,
        trackColor: Int,
    ) {
        if (fraction == null) return
        if (right <= left || bottom <= top) return

        val h = bottom - top
        val radius = h * 0.5f

        rect.set(left, top, right, bottom)

        setupFill(trackColor)
        fillPaint.clearShadowLayer()

        canvas.drawRoundRect(
            rect, radius, radius, fillPaint
        )

        val normalized = fraction.coerceIn(0f, 1f)

        if (normalized <= 0f) return

        val activeWidth = (right - left) * normalized
        val activeRadius = minOf(
            radius,
            activeWidth * 0.5f,
        )

        rect.set(
            left,
            top,
            left + activeWidth,
            bottom,
        )

        setupFill(color)
        fillPaint.clearShadowLayer()

        canvas.drawRoundRect(
            rect,
            activeRadius,
            activeRadius,
            fillPaint,
        )
    }

    // ----------------------------------------------------------------
    // MapsMedia
    // ----------------------------------------------------------------

    private fun drawMapsMediaScene(
        s: ClusterTelemetrySnapshot,
        palette: ScenePalette,
    ) = withContrast {
        val lamps = litLamps(s)

        val topSave = canvas.save()
        try {
            canvas.clipRect(0f, 0f, BASE_WIDTH, 60f)

            lamps.forEachIndexed { index, item ->
                val x = 64f + index * 44f

                val lampSave = canvas.save()
                try {
                    canvas.clipRect(
                        x - 3f,
                        21f,
                        x + 37f,
                        60f,
                    )

                    drawLampGlyph(
                        kind = item.first,
                        x = x,
                        y = 24f,
                        size = 34f,
                        color = item.second,
                    )
                } finally {
                    canvas.restoreToCount(lampSave)
                }
            }

        } finally {
            canvas.restoreToCount(topSave)
        }

        val bottomSave = canvas.save()
        try {
            canvas.clipRect(
                0f,
                MAPS_BOTTOM_TOP,
                BASE_WIDTH,
                BASE_HEIGHT,
            )

            driveState(s)?.let { state ->
                setupText(
                    bodyPaint,
                    MAP_TEXT,
                    state.color,
                    Paint.Align.LEFT,
                )

                drawLeftText(
                    state.text,
                    64f,
                    384f,
                    bodyPaint,
                )
            }

            driveModeEn(s.driveMode)?.let { mode ->
                setupText(
                    bodyPaint,
                    MAP_TEXT,
                    palette.ui,
                    Paint.Align.LEFT,
                )

                drawLeftText(
                    mode,
                    64f,
                    436f,
                    bodyPaint,
                )
            }

            val speed = speedValue(s)

            if (speed != null) {
                drawMainValue(
                    value = speed.toString(),
                    cx = 640f,
                    cy = 382f,
                    size = 150f * SCALE,
                    maxWidth = 180f,
                )

                setupText(
                    bodyPaint,
                    AUX_TEXT,
                    palette.ui,
                )

                drawCenteredText(
                    "km/h",
                    762f,
                    404f,
                    bodyPaint,
                )
            }

            drawMapsReadyGear(s)

            drawEnergyBars(
                s = s,
                cx = RIGHT_CX,
                y = 372f,
                width = 230f,
                rowGap = 70f,
                textSize = MAP_TEXT,
                mapsMedia = true,
            )
        } finally {
            canvas.restoreToCount(bottomSave)
        }
    }

    private fun drawMapsReadyGear(
        s: ClusterTelemetrySnapshot,
    ) {
        val ready = s.readyOn == true
        val gear = gearLetter(s.gear)

        if (!ready && gear == null) return

        setupText(
            bodyPaint,
            MAP_TEXT,
            PRIMARY,
            Paint.Align.LEFT,
        )

        val readyWidth = if (ready) {
            bodyPaint.measureText("READY")
        } else {
            0f
        }

        val gearWidth = if (gear != null) {
            bodyPaint.measureText(gear)
        } else {
            0f
        }

        val gap = if (ready && gear != null) 26f else 0f

        var x = 640f - (
            readyWidth + gap + gearWidth
        ) * 0.5f

        if (ready) {
            bodyPaint.color = LAMP_GREEN

            drawLeftText(
                "READY", x, 458f, bodyPaint
            )

            x += readyWidth + gap
        }

        if (gear != null) {
            bodyPaint.color = PRIMARY

            drawLeftText(
                gear, x, 458f, bodyPaint
            )
        }
    }

    // ----------------------------------------------------------------
    // 24 x 24 approved lamp glyphs
    // ----------------------------------------------------------------

    private enum class LampKind {
        TURN_L,
        TURN_R,
        LOW,
        HIGH,
        FOG_F,
        FOG_R,
    }

    private val lampFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val lampStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.3f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val lampPath = Path()

    private fun lampHousing() {
        lampPath.reset()

        lampPath.moveTo(9.4f, 5.6f)

        lampPath.cubicTo(
            6.2f, 5.6f,
            4.2f, 8.2f,
            4.2f, 12f,
        )

        lampPath.cubicTo(
            4.2f, 15.8f,
            6.2f, 18.4f,
            9.4f, 18.4f,
        )

        lampPath.close()

        canvas.drawPath(lampPath, lampFill)
    }

    private fun lampBeam(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    ) {
        canvas.drawLine(
            x1, y1, x2, y2, lampStroke
        )
    }

    private fun drawLampGlyph(
        kind: LampKind,
        x: Float,
        y: Float,
        size: Float,
        color: Int,
    ) {
        val k = size / 24f
        val saveCount = canvas.save()

        try {
            canvas.translate(x, y)
            canvas.scale(k, k)

            lampFill.shader = null
            lampFill.style = Paint.Style.FILL
            lampFill.color = color
            lampFill.clearShadowLayer()

            lampStroke.shader = null
            lampStroke.style = Paint.Style.STROKE
            lampStroke.strokeWidth = 2.3f
            lampStroke.strokeCap = Paint.Cap.ROUND
            lampStroke.strokeJoin = Paint.Join.ROUND
            lampStroke.color = color
            lampStroke.clearShadowLayer()

            if (contrastEnabled) {
                lampFill.setShadowLayer(
                    1.8f, 0f, 0.7f, SHADOW_COLOR
                )

                lampStroke.setShadowLayer(
                    1.8f, 0f, 0.7f, SHADOW_COLOR
                )
            }

            when (kind) {
                LampKind.TURN_R,
                LampKind.TURN_L -> {
                    val sgn = if (
                        kind == LampKind.TURN_R
                    ) 1f else -1f

                    lampPath.reset()

                    lampPath.moveTo(
                        12f + sgn * 9.4f, 12f
                    )

                    lampPath.lineTo(
                        12f + sgn * 2.2f, 5.9f
                    )

                    lampPath.lineTo(
                        12f + sgn * 2.2f, 9.2f
                    )

                    lampPath.lineTo(
                        12f - sgn * 8.8f, 9.2f
                    )

                    lampPath.lineTo(
                        12f - sgn * 8.8f, 14.8f
                    )

                    lampPath.lineTo(
                        12f + sgn * 2.2f, 14.8f
                    )

                    lampPath.lineTo(
                        12f + sgn * 2.2f, 18.1f
                    )

                    lampPath.close()

                    canvas.drawPath(
                        lampPath, lampFill
                    )
                }

                LampKind.HIGH -> {
                    lampHousing()

                    lampBeam(
                        13.2f, 8.0f, 18.6f, 8.0f
                    )

                    lampBeam(
                        13.2f, 12f, 19.6f, 12f
                    )

                    lampBeam(
                        13.2f, 16.0f, 18.6f, 16.0f
                    )
                }

                LampKind.LOW -> {
                    lampHousing()

                    lampBeam(
                        13.2f, 7.4f, 17.6f, 9.6f
                    )

                    lampBeam(
                        13.2f, 11.2f, 18.4f, 13.6f
                    )

                    lampBeam(
                        13.2f, 15.0f, 17.6f, 17.2f
                    )
                }

                LampKind.FOG_F -> {
                    lampHousing()

                    lampBeam(
                        13.2f, 7.4f, 17.4f, 9.4f
                    )

                    lampBeam(
                        13.2f, 11.2f, 18f, 13.4f
                    )

                    lampBeam(
                        13.2f, 15.0f, 17.4f, 17.0f
                    )

                    lampStroke.strokeWidth = 1.9f

                    lampBeam(
                        14.8f, 19.8f, 18.4f, 10.6f
                    )

                    lampStroke.strokeWidth = 2.3f
                }

                LampKind.FOG_R -> {
                    lampHousing()

                    lampBeam(
                        13.2f, 8.0f, 18.4f, 8.0f
                    )

                    lampBeam(
                        13.2f, 12f, 19.4f, 12f
                    )

                    lampBeam(
                        13.2f, 16.0f, 18.4f, 16.0f
                    )

                    lampStroke.strokeWidth = 1.9f

                    lampBeam(
                        16.2f, 6.8f, 16.2f, 17.2f
                    )

                    lampStroke.strokeWidth = 2.3f
                }
            }
        } finally {
            lampStroke.strokeWidth = 2.3f
            lampStroke.clearShadowLayer()
            lampFill.clearShadowLayer()

            canvas.restoreToCount(saveCount)
        }
    }

    private fun litLamps(
        s: ClusterTelemetrySnapshot,
    ): List<Pair<LampKind, Int>> {
        val out = ArrayList<Pair<LampKind, Int>>(6)

        if (s.leftTurnOn == true) {
            out.add(LampKind.TURN_L to LAMP_AMBER)
        }

        if (s.rightTurnOn == true) {
            out.add(LampKind.TURN_R to LAMP_AMBER)
        }

        if (s.lowBeamOn == true) {
            out.add(LampKind.LOW to LAMP_GREEN)
        }

        if (s.highBeamOn == true) {
            out.add(LampKind.HIGH to LAMP_BLUE)
        }

        if (s.frontFogOn == true) {
            out.add(LampKind.FOG_F to LAMP_AMBER)
        }

        if (s.rearFogOn == true) {
            out.add(LampKind.FOG_R to LAMP_AMBER)
        }

        return out
    }

    // ----------------------------------------------------------------
    // Top strip
    // ----------------------------------------------------------------

    private fun drawStatusStrip(
        s: ClusterTelemetrySnapshot,
        cx: Float,
        cy: Float,
        size: Float,
        includeDrive: Boolean = true,
    ) {
        val lamps = litLamps(s)
        val ready = s.readyOn == true

        val state = if (includeDrive) {
            driveState(s)
        } else {
            null
        }

        if (lamps.isEmpty() && !ready && state == null) {
            return
        }

        setupText(
            bodyPaint,
            AUX_TEXT,
            PRIMARY,
            Paint.Align.LEFT,
        )

        val lampStep = maxOf(40f, size + 8f)

        val lampWidth = if (lamps.isEmpty()) {
            0f
        } else {
            (lamps.size - 1) * lampStep + size
        }

        val readyWidth = if (ready) {
            bodyPaint.measureText("READY")
        } else {
            0f
        }

        val stateWidth = if (state != null) {
            bodyPaint.measureText(state.text)
        } else {
            0f
        }

        val lampPad = if (
            lamps.isNotEmpty() && (ready || state != null)
        ) {
            size * 0.46f
        } else {
            0f
        }

        val textPad = if (ready && state != null) {
            size * 0.46f
        } else {
            0f
        }

        val total = lampWidth +
            lampPad +
            readyWidth +
            textPad +
            stateWidth

        var x = cx - total * 0.5f

        lamps.forEachIndexed { index, item ->
            drawLampGlyph(
                kind = item.first,
                x = x + index * lampStep,
                y = cy - size * 0.5f,
                size = size,
                color = item.second,
            )
        }

        x += lampWidth + lampPad

        if (ready) {
            bodyPaint.color = LAMP_GREEN

            drawLeftText(
                "READY", x, cy, bodyPaint
            )

            x += readyWidth + textPad
        }

        if (state != null) {
            bodyPaint.color = state.color

            drawLeftText(
                state.text, x, cy, bodyPaint
            )
        }
    }

    // Energy rows    // ----------------------------------------------------------------
    // Energy rows
    // ----------------------------------------------------------------

    private data class EnergyRow(
        val y: Float,
        val fuel: Boolean,
        val fraction: Float?,
        val text: String?,
        val color: Int,
    )

    private fun rangeLabel(km: Int?): String? =
        km?.takeIf { it >= 0 }?.let { "$it km" }

    private fun drawEnergyBars(
        s: ClusterTelemetrySnapshot,
        cx: Float,
        y: Float,
        width: Float,
        rowGap: Float,
        textSize: Float,
        mapsMedia: Boolean,
    ) {
        val hybrid = vehicleKind(s) == VehicleKind.HYBRID

        val soc = s.socPercent
            ?.takeIf { it in 0..100 }
            ?.let { it / 100f }

        val fuel = if (hybrid) {
            s.fuelFraction?.coerceIn(0f, 1f)
        } else {
            null
        }

        val evText = rangeLabel(s.evRangeKm)

        val fuelText = if (hybrid) {
            rangeLabel(s.fuelRangeKm)
        } else {
            null
        }

        val rows = ArrayList<EnergyRow>(2)

        if (soc != null || evText != null) {
            rows.add(
                EnergyRow(
                    y = when {
                        hybrid -> y
                        mapsMedia -> 406f
                        else -> y + rowGap * 0.5f
                    },
                    fuel = false,
                    fraction = soc,
                    text = evText,
                    color = LAMP_GREEN,
                )
            )
        }

        if (hybrid && (fuel != null || fuelText != null)) {
            rows.add(
                EnergyRow(
                    y = y + rowGap,
                    fuel = true,
                    fraction = fuel,
                    text = fuelText,
                    color = if (s.fuelLow == true) RED else LAMP_AMBER,
                )
            )
        }

        if (rows.isEmpty()) return

        setupText(
            bodyPaint,
            textSize,
            PRIMARY,
            Paint.Align.RIGHT,
        )

        val left = cx - width * 0.5f

        val numberRight = if (mapsMedia) {
            1216f
        } else {
            cx + width * 0.5f
        }

        val barLeft = if (mapsMedia) {
            1032f
        } else {
            left + 22f + 8f
        }

        val barHeight = if (mapsMedia) 8f else 7f

        val numberGap = if (mapsMedia) 12f else 10f

        var maxTextWidth = 0f

        for (row in rows) {
            val text = row.text ?: "— km"

            maxTextWidth = maxOf(
                maxTextWidth,
                bodyPaint.measureText(text),
            )
        }

        val maxNumberWidth = if (mapsMedia) {
            1216f - 1140f
        } else {
            numberRight - barLeft - numberGap - 72f
        }

        if (
            maxTextWidth > maxNumberWidth &&
            maxTextWidth > 0f
        ) {
            bodyPaint.textScaleX =
                maxNumberWidth / maxTextWidth
        }

        var fittedWidth = 0f

        for (row in rows) {
            fittedWidth = maxOf(
                fittedWidth,
                bodyPaint.measureText(row.text ?: "— km"),
            )
        }

        val barRight = if (mapsMedia) {
            1128f
        } else {
            numberRight - fittedWidth - numberGap
        }

        for (row in rows) {
            val iconX = when {
                mapsMedia && row.fuel -> 998f
                mapsMedia -> 1000f
                row.fuel -> left - 1f
                else -> left
            }

            if (row.fuel) {
                drawMiniFuelIcon(
                    x = iconX,
                    y = row.y - 10f,
                    h = 20f,
                    color = row.color,
                )
            } else {
                drawMiniBoltIcon(
                    x = iconX,
                    y = row.y - 11f,
                    h = 22f,
                    color = row.color,
                )
            }

            if (row.fraction != null) {
                drawBar(
                    left = barLeft,
                    top = row.y - barHeight * 0.5f,
                    right = barRight,
                    bottom = row.y + barHeight * 0.5f,
                    fraction = row.fraction,
                    color = row.color,
                    trackColor = if (mapsMedia) MAPS_ENERGY_TRACK else ENERGY_TRACK_COLOR,
                )
            }

            bodyPaint.color = PRIMARY

            drawRightText(
                text = row.text ?: "— km",
                x = numberRight,
                cy = row.y,
                paint = bodyPaint,
            )
        }

        bodyPaint.textScaleX = 1f
    }

    private fun drawMiniBoltIcon(
        x: Float,
        y: Float,
        h: Float,
        color: Int,
    ) {
        val w = h * 0.62f

        energyPath.reset()

        energyPath.moveTo(
            x + w * 0.55f, y
        )

        energyPath.lineTo(
            x, y + h * 0.58f
        )

        energyPath.lineTo(
            x + w * 0.46f, y + h * 0.58f
        )

        energyPath.lineTo(
            x + w * 0.3f, y + h
        )

        energyPath.lineTo(
            x + w, y + h * 0.4f
        )

        energyPath.lineTo(
            x + w * 0.53f, y + h * 0.4f
        )

        energyPath.close()

        setupFill(color)

        canvas.drawPath(
            energyPath, fillPaint
        )
    }

    private fun drawMiniFuelIcon(
        x: Float,
        y: Float,
        h: Float,
        color: Int,
    ) {
        val w = h * 0.7f

        fuelIconPaint.shader = null
        fuelIconPaint.style = Paint.Style.STROKE
        fuelIconPaint.strokeWidth = h * 0.1f
        fuelIconPaint.strokeJoin = Paint.Join.ROUND
        fuelIconPaint.strokeCap = Paint.Cap.ROUND
        fuelIconPaint.color = color
        fuelIconPaint.clearShadowLayer()

        if (contrastEnabled) {
            fuelIconPaint.setShadowLayer(
                2f, 0f, 1f, SHADOW_COLOR
            )
        }

        rect.set(
            x,
            y + h * 0.18f,
            x + w,
            y + h,
        )

        canvas.drawRect(rect, fuelIconPaint)

        canvas.drawLine(
            x + w * 0.2f,
            y + h * 0.18f,
            x + w * 0.2f,
            y,
            fuelIconPaint,
        )

        canvas.drawLine(
            x + w * 0.2f,
            y,
            x + w * 0.8f,
            y,
            fuelIconPaint,
        )

        canvas.drawLine(
            x + w * 0.8f,
            y,
            x + w * 0.8f,
            y + h * 0.18f,
            fuelIconPaint,
        )

        canvas.drawLine(
            x + w,
            y + h * 0.34f,
            x + w * 1.22f,
            y + h * 0.34f,
            fuelIconPaint,
        )

        canvas.drawLine(
            x + w * 1.22f,
            y + h * 0.34f,
            x + w * 1.22f,
            y + h * 0.74f,
            fuelIconPaint,
        )

        fuelIconPaint.clearShadowLayer()
    }

    // ----------------------------------------------------------------
    // Safety-only fallback
    // ----------------------------------------------------------------

    private fun drawSafetyReadouts(
        s: ClusterTelemetrySnapshot,
    ) = withContrast {
        drawStatusStrip(
            s = s,
            cx = LEFT_CX,
            cy = 126f,
            size = 34f,
            includeDrive = false,
        )

        val speed = speedValue(s)

        if (speed != null) {
            drawMainValue(
                value = speed.toString(),
                cx = 180f,
                cy = 213f,
                size = 90f,
                maxWidth = 206f,
            )

            setupText(
                bodyPaint,
                AUX_TEXT,
                PRIMARY,
            )

            drawCenteredText(
                "km/h", 180f, 274f, bodyPaint
            )
        }

        gearLetter(s.gear)?.let { gear ->
            setupText(
                bodyPaint,
                AUX_TEXT,
                PRIMARY,
            )

            drawCenteredText(
                gear, 332f, 213f, bodyPaint
            )
        }

    }

    // ----------------------------------------------------------------
    // Native phone popovers
    // ----------------------------------------------------------------

    private fun revealPhonePopovers(
        popovers: List<UltraRemoteRegion>,
        snapshot: ClusterTelemetrySnapshot,
        style: ClusterSceneStyle,
    ) {
        val saveCount = canvas.save()

        var gearCovered = false
        var fallbackCovered = false

        val modular = style == ClusterSceneStyle.MODULAR

        val gearCenterY = if (modular) {
            142f / SCALE
        } else {
            DIAL_CY / SCALE
        }

        val gearCenterX = RIGHT_CX / SCALE

        val fallbackY = if (modular) 334f else 132f

        val fallbackXRef = LEFT_CX / SCALE
        val fallbackYRef = fallbackY / SCALE

        try {
            canvas.scale(SCALE, SCALE)

            for (item in popovers) {
                val zone = item.zone
                val t = item.transform

                val opacity = item.opacity.coerceIn(0f, 1f)

                if (opacity <= 0f) continue

                popoverMatrix.setValues(
                    floatArrayOf(
                        t[0], t[2], t[4],
                        t[1], t[3], t[5],
                        0f, 0f, 1f,
                    )
                )

                rect.set(
                    item.x,
                    item.y,
                    item.x + item.width,
                    item.y + item.height,
                )

                canvas.withClip(
                    zone.x,
                    zone.y,
                    zone.x + zone.width,
                    zone.y + zone.height,
                ) {
                    concat(popoverMatrix)

                    punchOut.alpha =
                        (opacity * 255f).roundToInt()

                    drawRoundRect(
                        rect,
                        item.radius,
                        item.radius,
                        punchOut,
                    )
                }

                popoverMatrix.mapRect(rect)

                if (!rect.intersect(
                        zone.x.toFloat(),
                        zone.y.toFloat(),
                        (zone.x + zone.width).toFloat(),
                        (zone.y + zone.height).toFloat(),
                    )
                ) {
                    continue
                }

                if (rect.intersects(
                        gearCenterX - 153f,
                        gearCenterY - 88.5f,
                        gearCenterX + 153f,
                        gearCenterY + 88.5f,
                    )
                ) {
                    gearCovered = true
                }

                if (rect.intersects(
                        fallbackXRef - 60f,
                        fallbackYRef - 32f,
                        fallbackXRef + 60f,
                        fallbackYRef + 32f,
                    )
                ) {
                    fallbackCovered = true
                }
            }
        } finally {
            punchOut.alpha = 255
            canvas.restoreToCount(saveCount)
        }

        if (style == ClusterSceneStyle.MAPS_MEDIA) {
            return
        }

        val gear = gearLetter(snapshot.gear) ?: return

        if (gearCovered && !fallbackCovered) {
            withContrast {
                setupText(
                    labelPaint,
                    AUX_TEXT,
                    PRIMARY,
                )

                drawCenteredText(
                    gear,
                    LEFT_CX,
                    fallbackY,
                    labelPaint,
                )
            }
        }
    }

    // ----------------------------------------------------------------
    // Ultra alert badges
    // ----------------------------------------------------------------

    private fun alertLabel(alert: ClusterAlert): String =
        when (alert.code) {
            "door_open" -> "DOOR OPEN"
            "low_soc" -> "LOW BATTERY"
            "low_range" -> "LOW RANGE"
            "charging" -> "CHARGING"
            else -> "WARNING"
        }

    private fun drawAlertBadges(
        alerts: List<ClusterAlert>,
    ) {
        if (alerts.isEmpty()) return

        val visible = alerts.take(3)

        setupText(
            labelPaint,
            MAP_TEXT,
            PRIMARY,
            Paint.Align.LEFT,
        )

        val texts = visible.map { alertLabel(it) }

        val padLeft = 12f
        val padRight = 12f
        val gap = 8f
        val iconSize = 18f
        val iconGap = 7f

        val iconAndPadding =
            padLeft + iconSize + iconGap + padRight

        var textWidth = 0f

        for (text in texts) {
            textWidth += labelPaint.measureText(text)
        }

        val fixedWidth =
            iconAndPadding * texts.size +
                gap * (texts.size - 1)

        val maxTotalWidth = 600f

        if (
            textWidth > 0f &&
            textWidth + fixedWidth > maxTotalWidth
        ) {
            labelPaint.textScaleX =
                (maxTotalWidth - fixedWidth) / textWidth
        }

        val widths = texts.map {
            iconAndPadding + labelPaint.measureText(it)
        }

        val total = widths.sum() +
            gap * (widths.size - 1)

        var x = BASE_WIDTH * 0.5f - total * 0.5f

        val top = 4f
        val bottom = 36f
        val cy = (top + bottom) * 0.5f

        for (index in visible.indices) {
            val alert = visible[index]

            val color = when (alert.severity) {
                ClusterAlertSeverity.INFO -> INFO
                ClusterAlertSeverity.CAUTION -> CAUTION
                ClusterAlertSeverity.CRITICAL -> CRITICAL
            }

            val badgeWidth = widths[index]

            rect.set(
                x,
                top,
                x + badgeWidth,
                bottom,
            )

            setupFill(alertPlate.color)

            canvas.drawRoundRect(
                rect, 16f, 16f, fillPaint
            )

            setupStroke(
                color = withAlpha(color, 0x99),
                lineWidth = 1.2f,
                cap = Paint.Cap.BUTT,
            )

            canvas.drawRoundRect(
                rect, 16f, 16f, strokePaint
            )

            val iconCx = x + padLeft + iconSize * 0.5f

            setupFill(color)

            canvas.drawCircle(
                iconCx,
                cy,
                iconSize * 0.5f,
                fillPaint,
            )

            setupStroke(
                color = ON_ACCENT,
                lineWidth = 2.2f,
            )

            canvas.drawLine(
                iconCx,
                cy - 4.8f,
                iconCx,
                cy + 0.8f,
                strokePaint,
            )

            setupFill(ON_ACCENT)

            canvas.drawCircle(
                iconCx,
                cy + 4.2f,
                1.25f,
                fillPaint,
            )

            labelPaint.color = PRIMARY

            drawLeftText(
                texts[index],
                x + padLeft + iconSize + iconGap,
                cy,
                labelPaint,
            )

            x += badgeWidth + gap
        }

        labelPaint.textScaleX = 1f
        labelPaint.textAlign = Paint.Align.LEFT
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

        private const val SCALE =
            BASE_WIDTH / ClusterHudSpec.THEME_REFERENCE_WIDTH

        private fun UltraThemeCatalog.Zone.bounds() = RectF(
            x * SCALE,
            y * SCALE,
            (x + width) * SCALE,
            (y + height) * SCALE,
        )

        private val LEFT_CX =
            UltraThemeCatalog.leftDial.bounds().centerX()

        private val RIGHT_CX =
            UltraThemeCatalog.rightDial.bounds().centerX()

        private val DIAL_CY =
            UltraThemeCatalog.leftDial.bounds().centerY()

        // Approved Modular geometry in panel pixels.

        private val LEFT_CARD = RectF(
            20f, 30.7f, 420f, 399.7f
        )

        private val RIGHT_CARD = RectF(
            860f, 30.7f, 1260f, 399.7f
        )

        private val MODULAR_SPEED_BAR = RectF(
            28.7f,
            209.3f,
            371.4f,
            224f,
        )

        private const val CARD_RADIUS = 18f

        private const val ARC_START_OPEN = 150f
        private const val SWEEP_DEGREES_OPEN = 240f

        private const val POWER_ZERO_ANGLE = 270f
        private const val POWER_SIDE_SWEEP = 120f

        private const val SPEED_MAX = 180f
        private const val POWER_MAX_KW = 150f

        private const val AUX_TEXT = 36f * SCALE
        private const val MAP_TEXT = 34f * SCALE
        private const val MINI_TEXT = 26f * SCALE

        private const val MAPS_BOTTOM_TOP = 343f

        private val PRIMARY = 0xFFF2F5F7.toInt()

        private val EV_GREEN = 0xFF46E47A.toInt()
        private val EV_BLUE = 0xFF5CA7FF.toInt()

        private val LAMP_AMBER = 0xFFFFB454.toInt()
        private val LAMP_GREEN = 0xFF69ED96.toInt()
        private val LAMP_BLUE = 0xFF5AA9FF.toInt()

        private val REGEN = 0xFF69ED96.toInt()

        private val TRACK_COLOR = 0x1AFFFFFF
        private val ENERGY_TRACK_COLOR = 0x29F2F5F7
        private val MAPS_ENERGY_TRACK = 0x38000000
        private val BAND_TICK_COLOR = 0x57FFFFFF

        private val CARD_SURFACE = 0xFF0D1115.toInt()
        private val CARD_BORDER = 0x12FFFFFF

        private val OUTLINE_COLOR = 0xD9000000.toInt()
        private val SHADOW_COLOR = 0xE6000000.toInt()

        private val ON_ACCENT = 0xFF0A0F13.toInt()
        private val ACCENT = 0xFF55D6FF.toInt()

        private val INFO = 0xFF50D8B0.toInt()
        private val CAUTION = 0xFFFFB454.toInt()
        private val RED = 0xFFFF5A4F.toInt()
        private val CRITICAL = 0xFFFF6B6E.toInt()
    }
}
