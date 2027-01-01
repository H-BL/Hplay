package com.hpplay.airplay

import kotlin.math.abs

/** A panel or window size in pixels. */
data class AirPlayWindowSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "Window dimensions must be positive" }
    }
}

/** Session-scoped. A command write or a 200 response is not proof of a changed video area. */
internal class MainWindowTransition(private val config: AirPlayConfig) {
    private val main = config.main
    private val target = config.mainWindowAreaIndex
    private val areas = main.viewAreas.orEmpty()
    private val initial = areas.getOrNull(main.initialViewArea)
    val enabled = target != null && target != main.initialViewArea && initial != null &&
        config.ultraThemeProtocol && config.cluster != null && config.theme?.mainDisplayUuid == AirPlayInfoPlist.MAIN_UUID &&
        areas.getOrNull(target) == AirPlayViewArea(main.widthPixels, main.heightPixels, dockEdge = initial.dockEdge)
    @Volatile var attempted = false
        private set
    @Volatile private var pendingCseq: Int? = null

    fun fullWindow(area: ScreenViewArea?): Boolean = area != null && area.fullFrame &&
        area.content.width == main.widthPixels && area.content.height == main.heightPixels

    @Synchronized fun claim(area: ScreenViewArea?, ready: Boolean, nextCseq: Int): Map<String, Any?>? {
        if (!enabled || !ready || attempted || initial == null || target == null || area == null ||
            area.content.width != initial.widthPixels || area.content.height != initial.heightPixels ||
            area.x != initial.originXPixels || area.y != initial.originYPixels ||
            area.coded.width != main.widthPixels || area.coded.height != main.heightPixels
        ) return null
        attempted = true
        pendingCseq = nextCseq
        return AirPlayInfoPlist.viewAreaCommand(target, areas.size)
    }

    @Synchronized fun response(message: RtspMessage.Request): Int? {
        val seq = pendingCseq ?: return null
        if (message.headers["cseq"]?.toIntOrNull() != seq ||
            !(message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/"))
        ) return null
        val status = message.path.toIntOrNull()?.takeIf { it in 200..599 } ?: return null
        pendingCseq = null
        return status
    }
}

/** Decoder fallback dimensions come from the same per-stream declaration as /info. */
class CarPlayVideoSizes(config: AirPlayConfig) {
    private fun pixels(display: AirPlayDisplayConfig) = AirPlayWindowSize(display.widthPixels, display.heightPixels)
    private val main = pixels(config.main)
    private val cluster = config.cluster?.let(::pixels)
    fun forStream(type: Int): AirPlayWindowSize = if (type == 111) cluster ?: main else main
}

/**
 * How the CarPlay handshake size should follow the current window.
 *
 * @param displaySize pixels to advertise in `/info` for the next handshake.
 * @param reconnect whether the running session must be rebuilt to adopt [displaySize].
 * @param multiWindow whether [displaySize] describes a window smaller than the panel.
 */
data class AirPlayWindowDecision(
    val displaySize: AirPlayWindowSize,
    val reconnect: Boolean,
    val multiWindow: Boolean,
)

/**
 * Matches the advertised CarPlay display to the window the video is rendered into.
 *
 * The receiver renders exactly one display and that display is the app window: a full-screen window
 * negotiates the panel size, while a shrunken window (desktop picture-in-picture, split screen,
 * freeform) negotiates the window size. Keeping that mapping explicit lets the host treat "the
 * window shrank" differently from "the panel changed".
 */
object AirPlayWindowAdaptation {
    /** Window sizes within this fraction of the panel count as full screen. */
    const val FULL_SCREEN_TOLERANCE = 0.02

    fun isFullScreen(panel: AirPlayWindowSize, window: AirPlayWindowSize): Boolean =
        withinTolerance(panel.width, window.width) && withinTolerance(panel.height, window.height)

    /**
     * @param adaptive whether multi-window adaptation is enabled at all.
     * @param reconnectOnResize whether a resize may restart the session; when false the stream is
     *   kept and scaled to the window instead.
     */
    fun decide(
        panel: AirPlayWindowSize,
        window: AirPlayWindowSize,
        adaptive: Boolean,
        reconnectOnResize: Boolean,
    ): AirPlayWindowDecision {
        if (!adaptive) {
            return AirPlayWindowDecision(window, reconnect = false, multiWindow = false)
        }
        if (isFullScreen(panel, window)) {
            return AirPlayWindowDecision(window, reconnect = false, multiWindow = false)
        }
        return AirPlayWindowDecision(window, reconnect = reconnectOnResize, multiWindow = true)
    }

    /** In legacy shared-surface mode either stream can be the picture. A dedicated 111 cannot. */
    fun mainPictureReady(separateCluster: Boolean, activeStreams: Set<Int>, mainOutput: Boolean): Boolean =
        if (separateCluster) 110 in activeStreams && mainOutput else activeStreams.isNotEmpty()

    /** Reuse a larger live 110 for a proportional floating window, then restore it without
     * tearing down 111. Never enlarge a stream negotiated for a smaller window. */
    fun canReuseMain(
        negotiatedPane: AirPlayWindowSize,
        next: AirPlayWindowSize,
        decoded: AirPlayWindowSize?,
        area: ScreenViewArea?,
    ): Boolean {
        if (decoded == null || next.width > negotiatedPane.width || next.height > negotiatedPane.height) return false
        if (area != null && !area.fullFrame && area.content != decoded) return false
        fun fills(source: AirPlayWindowSize): Boolean {
            val fit = fit(source, next)
            return next.width - fit.width <= 1 && next.height - fit.height <= 1
        }
        return fills(negotiatedPane) && fills(decoded)
    }

    /** Detect the theme's 8:3 canvas even when returned as the whole frame or scaled. */
    fun fixedMainForWindow(
        window: AirPlayWindowSize,
        reference: AirPlayWindowSize,
        area: ScreenViewArea?,
        decoded: AirPlayWindowSize?,
    ): Boolean {
        val fitted = fit(reference, window)
        if (window.width - fitted.width < 16 && window.height - fitted.height < 16) return false
        val content = area?.content ?: decoded ?: return false
        if (area?.fixedCenterInLargerFrame(reference) == true) return true
        if (area != null && !area.fullFrame) {
            // An arbitrary inset is not proof of a fixed panel. Only full-width top/centred content.
            if (area.x != 0 || content.width != area.coded.width) return false
            if (area.y != 0 && abs(2 * area.y + content.height - area.coded.height) > 1) return false
        }
        return abs(content.width.toLong() * reference.height - content.height.toLong() * reference.width) <= reference.width
    }

    /** Largest uncropped video rectangle. Both the texture and touch layer use this size. */
    fun fit(source: AirPlayWindowSize, pane: AirPlayWindowSize): AirPlayWindowSize {
        val w = pane.width.toLong() * source.height
        val h = pane.height.toLong() * source.width
        return if (w <= h) {
            AirPlayWindowSize(pane.width, ((w + source.width / 2) / source.width).toInt().coerceAtLeast(1))
        } else {
            AirPlayWindowSize(((h + source.height / 2) / source.height).toInt().coerceAtLeast(1), pane.height)
        }
    }

    private fun withinTolerance(reference: Int, value: Int): Boolean =
        abs(value - reference).toDouble() / reference <= FULL_SCREEN_TOLERANCE
}
