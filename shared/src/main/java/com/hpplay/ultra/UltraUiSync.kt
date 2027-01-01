package com.hpplay.ultra

import com.hpplay.airplay.AirPlayInfoPlist
import com.hpplay.airplay.BplistCodec

/**
 * Instrument theme UI sync ("uiSync") channel of the CarPlay Ultra theme protocol.
 *
 * The phone opens this encrypted DataStream (UUID below) and drives a tiny session state
 * machine: reset / reset-complete handshake, then the head unit may ask for a cluster layout
 * (layout id + palette + active components), send focus and follow palette / appearance choices.
 * Frame format: OPACK dict { <panel keys>, "data": bplist(header) }.
 */
class UltraUiSync(
    private val log: (String) -> Unit = {},
    /** 同一画面提交布局、颜色及原生弹窗遮罩，避免切页时读到上一帧的区域。 */
    private val onScene: ((layoutId: String, paletteId: String, popovers: List<UltraRemoteRegion>, component: String?) -> Unit)? = null,
    /**
     * When set, the cluster layout is pinned to this id: layout changes reported by the phone
     * are ignored (the head unit re-requests the pinned layout instead).
     */
    private var lockedLayoutId: String? = null,
    private val clusterLayoutsOnly: Boolean = false,
    /** 985 的车端会话上限为 V2，须在收到对端确认后才发送本端确认。 */
    private val useV2Handshake: Boolean = false,
) {
    @Synchronized
    fun pinCurrentLayout(enabled: Boolean) {
        lockedLayoutId = if (enabled) wanted?.id else null
        pinCorrectionSent = false
    }

    private var pinCorrectionSent = false
    private var currentLayout: String? = null
    private var reportedZone: Pair<String, String>? = null
    private data class PageTarget(val zone: Pair<String, String>, val endCommand: Long)
    private var targetZone: PageTarget? = null
    private var awaitingPage = false
    private var transitioning = false
    private var regions: Any? = null
    private var regionPtsUs: Long? = null

    // Track the phone immediately for protocol replies. Only publish a scene when its frame is due.
    private data class Presentation(
        val layout: Layout?, val component: String?, val awaiting: Boolean,
        val transitioning: Boolean, val regions: Any?,
    ) {
        val settledComponent: String? get() = if (awaiting || transitioning) null else component
    }

    private fun snapshot() = Presentation(wanted, reportedZone?.second, awaitingPage, transitioning, regions)
    private var visible: Presentation? = null
    private val timeline = UltraUiSyncTimeline<Presentation>(this) { state ->
        val previous = visible
        visible = state
        val layout = state.layout
        if (layout != null && (previous?.layout != layout || previous.regions !== state.regions ||
                previous.settledComponent != state.settledComponent)) {
            onScene?.invoke(layout.id, layout.palette, UltraRemoteRegion.parse(layout.id, state.regions), state.settledComponent)
        }
    }

    /** Original sender timestamp in microseconds, not local decoder time or frame arrival time. */
    @Synchronized
    fun onClusterVideoFrame(senderPtsUs: Long) {
        if (cluster.ready) timeline.onFrame(senderPtsUs)
    }

    /** 只转发旋钮方向。没有收到手机确认时，不用上次页码覆盖手机的新选择。 */
    @Synchronized
    fun turnClusterPage(direction: Int, enqueue: (Int) -> Boolean): Boolean {
        if (!cluster.ready || (direction != -1 && direction != 1) || !enqueue(direction)) return false
        clearPage()
        awaitingPage = true
        timeline.present(null, snapshot())
        return true
    }

    private fun clearPage() {
        reportedZone = null
        targetZone = null
        awaitingPage = false
        transitioning = false
        regions = null
        regionPtsUs = null
    }

    private fun resetCluster() {
        // A future, unpresented choice belongs to the old video session, not the next handshake.
        if (timeline.size > 0) wanted = visible?.layout ?: wanted
        timeline.reset()
        if (visible?.regions != null || visible?.component != null) {
            visible?.layout?.let { onScene?.invoke(it.id, it.palette, emptyList(), null) }
        }
        visible = null
        clearPage()
        pinCorrectionSent = false
        currentLayout = null
    }

    private fun activePage(id: String?, data: Map<*, *>?): Pair<String, String>? {
        val active = data?.get("activeComponents") as? Map<*, *> ?: return null
        if (id == null || id != currentLayout || id != wanted?.id) return null
        return UltraThemeCatalog.activeZone(id, active)
    }

    /** 只在已完成的旋钮翻页或跨主题切换落到无输入的 ADAS 槽时请求一次原生地图。 */
    private fun confirmPage(zone: Pair<String, String>, recoverAdas: Boolean = awaitingPage): Boolean {
        val restoreMap = recoverAdas && UltraThemeCatalog.isAdas(currentLayout, zone.second)
        reportedZone = zone
        targetZone = null
        awaitingPage = false
        log("[cpUiSync] phone active layout=$currentLayout component=${zone.second} restoreMap=$restoreMap")
        return restoreMap
    }

    data class Layout(
        val id: String,
        val palette: String,
        val active: List<Pair<String, String>>,
    )

    // 两块屏可在同一个 DataStream 上用相同的手机 ID 和序号独立握手。
    private class PanelSession(val label: String, val token: Long) {
        var session = 0L
        var nextTx = 0L
        var lastRx = 0L
        var lastAck = 0L
        var version = VERSION
        @Volatile var ready = false
        var hasFocus = true
        var phoneId: String? = null
        var panel: List<Pair<OVal, OVal>> = emptyList()
        var pendingReset: ByteArray? = null
        var lastResetNs = 0L
        var retries = 0
    }

    @Volatile private var cluster = PanelSession("111", CLUSTER_FOCUS_TOKEN)
    @Volatile private var main = PanelSession("110", MAIN_FOCUS_TOKEN)
    private var wanted: Layout? = null
    private var light = false
    @Volatile var mainNightMode = false

    @Volatile
    var sender: ((ByteArray) -> Boolean)? = null

    /** A fresh DataStream channel starts a new uiSync session but keeps the wanted layout. */
    @Synchronized
    fun reopen() {
        resetCluster()
        cluster = PanelSession("111", CLUSTER_FOCUS_TOKEN)
        main = PanelSession("110", MAIN_FOCUS_TOKEN)
        rejected = 0
    }

    @Synchronized
    fun select(layout: Layout) {
        clearPage()
        wanted = layout
        if (!cluster.ready) return
        timeline.present(null, snapshot())
        val send = sender ?: return
        val message = cluster.message(COMMAND, requestLayout(layout, appearance()))
        log("[cpUiSync] sent: layout=${layout.id} palette=${layout.palette} appearance=${appearance()}")
        send(message)
    }

    private var rejected = 0

    private fun reject(reason: String, display: String = "?"): List<ByteArray> {
        if (rejected < 8) {
            rejected++
            log("[cpUiSync] rejected display=$display reason=$reason")
        }
        return emptyList()
    }

    // 只重发原包，不递增 PSN，也不能用超时伪造 READY。
    @Synchronized
    internal fun retryHandshake(nowNs: Long) {
        val send = sender ?: return
        for (peer in listOf(cluster, main)) {
            val packet = peer.pendingReset ?: continue
            if (peer.ready || peer.retries >= 2 || nowNs - peer.lastResetNs < 2_000_000_000L) continue
            peer.lastResetNs = nowNs
            peer.retries++
            log("[cpUiSync] retry display=${peer.label} count=${peer.retries} sent=${send(packet)}")
        }
    }

    @Synchronized
    fun handle(message: ByteArray): List<ByteArray> {
        val frame = Opack.decode(message) as? OVal.Dict ?: return reject("carrier")
        val display = frame.get("displayUUID")
        val peer = when {
            display == null -> cluster // 兼容旧的单仪表通道
            display.asStr().equals("Cluster_Display", ignoreCase = true) ||
                display.asStr().equals(AirPlayInfoPlist.ALT_UUID, ignoreCase = true) -> cluster
            display.asStr().equals(AirPlayInfoPlist.MAIN_UUID, ignoreCase = true) ||
                display.asStr().equals("Center_Display", ignoreCase = true) -> main
            else -> return reject("unknown-panel")
        }
        val header = try {
            when (val data = frame.get("data")) {
                is OVal.Data -> BplistCodec.decode(data.value)
                is OVal.Dict -> data.toPlistValue()
                else -> null
            } as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return reject("header", peer.label)
        return peer.receive(header, frame.entries)
    }

    private fun PanelSession.receive(header: Map<*, *>, frame: List<Pair<OVal, OVal>>): List<ByteArray> {
        val type = header["type"] as? Long ?: return reject("type", label)
        val ssn = header["ssn"] as? Long ?: return reject("ssn", label)
        val optionalPsn = type == RESET || (type == RESET_COMPLETE && useV2Handshake)
        val psn = (header["psn"] ?: if (optionalPsn) 0L else null) as? Long ?: return reject("psn", label)
        val asn = (header["asn"] ?: lastAck) as? Long ?: return reject("asn", label)
        if (ssn < 0 || psn < 0 || asn < 0) return reject("negative-sequence", label)
        val id = header["id"]?.let { (it as? String)?.takeIf(String::isNotBlank) ?: return reject("id-type", label) }
        if (id != null && phoneId != null && id != phoneId) return reject("peer", label)
        val out = ArrayList<ByteArray>(3)
        if (type == RESET) {
            val first = nextTx == 0L
            if (!first && ssn <= session) return emptyList()
            val offered = peerVersion(header) ?: return reject("version", label)
            ready = false
            hasFocus = true
            if (this === cluster) resetCluster()
            phoneId = id ?: phoneId
            panel = frame.filter { it.first.asStr() != "data" }
            nextTx = 1
            lastRx = 0
            lastAck = 0
            if (useV2Handshake) {
                // 985 旧车机握手：PSN 1 只发 RESET。对端确认前不消费 PSN 2。
                session = ssn
                version = 2L
                out.add(message(RESET))
                version = minOf(version, offered)
            } else {
                if (first) {
                    session = 1L
                    version = VERSION
                    out.add(message(RESET))
                }
                if (session != ssn) nextTx = 1
                session = ssn
                lastRx = psn
                version = offered
                out.add(message(RESET_COMPLETE))
            }
            pendingReset = out.last()
            lastResetNs = System.nanoTime()
            retries = 0
            log("[cpUiSync] reset display=$label ssn=$session psn=$psn offered=$offered version=$version replies=${out.size}")
            return out
        }
        if (nextTx == 0L || ssn != session) return reject("session", label)
        if (asn !in lastAck until nextTx) return reject("ack-$asn-next-$nextTx", label)
        if (type == RESET_COMPLETE) {
            if (ready) return emptyList()
            if (psn < lastRx) return reject("stale-confirmation", label)
            version = minOf(version, peerVersion(header) ?: return reject("version", label))
            phoneId = id ?: phoneId
            lastRx = psn
            lastAck = asn
            pendingReset = null
            if (useV2Handshake) out.add(message(RESET_COMPLETE))
            ready = true
            if (this === cluster) {
                wanted?.let { out.add(message(COMMAND, requestLayout(it, appearance()))) }
                currentLayout = wanted?.id
                timeline.present(null, snapshot())
            } else {
                // 主屏没有本地布局，不指定 Wallpaper 或仪表分区。
                out.add(message(COMMAND, requestMainUI()))
            }
            out.add(message(COMMAND, allowLayoutChange()))
            // 985 LayoutController：本地没有可聚焦的 DCA 控件时，输入归手机；不改变主屏焦点。
            if (useV2Handshake && this === cluster && wanted != null) {
                out.add(message(COMMAND, giveFocus()))
            }
            log("[cpUiSync] ready display=$label version=$version localFocus=$hasFocus")
        } else if (ready && (type == COMMAND || type == COMMAND_ACK)) {
            // A retransmission still needs a cumulative ACK, never a second side effect.
            val fresh = psn > lastRx
            if (fresh) {
                lastRx = psn
                lastAck = asn
            }
            if (type == COMMAND) {
                if (header["noAck"] != true) out.add(message(COMMAND_ACK))
                if (fresh) followPhone(header)?.let { out.add(message(COMMAND, it)) }
            }
        }
        return out
    }

    private fun peerVersion(header: Map<*, *>): Long? =
        ((header["version"] ?: 1L) as? Long)?.takeIf { it > 0 }?.coerceAtMost(VERSION)

    private fun PanelSession.giveFocus(): Map<String, Any?> {
        hasFocus = false
        return mapOf("type" to GIVE_FOCUS, "data" to mapOf("tokenID" to token))
    }

    private fun PanelSession.followPhone(header: Map<*, *>): Map<String, Any?>? {
        val command = when (val raw = header["data"]) {
            is Map<*, *> -> raw
            is ByteArray -> runCatching { BplistCodec.decode(raw) as? Map<*, *> }.getOrNull() ?: return null
            else -> return null
        }
        val kind = command["type"] as? Long ?: return null
        val data = command["data"] as? Map<*, *>
        if (kind == REQUEST_FOCUS || kind == GIVE_FOCUS) {
            if (data?.get("tokenID") != token) return null
            if (kind == GIVE_FOCUS) {
                hasFocus = true
            } else if (hasFocus) {
                return giveFocus()
            }
            return null
        }
        // 手机可在握手完成后再次索取当前布局。只回本面板，保留已确认的原生页。
        if (kind == REQUEST_LAYOUT) {
            return if (this === cluster) wanted?.let { requestLayout(it, appearance()) } else requestMainUI()
        }
        // 普通主屏独立应答，不接管仪表的布局、颜色、分页或昼夜状态。
        if (this !== cluster || !followCluster(kind, data)) return null
        return wanted?.let { requestLayout(it, appearance()) }
    }

    /** Return true only for a synchronous layout correction, never for a video-frame callback. */
    private fun followCluster(kind: Long, data: Map<*, *>?): Boolean {
        val text = { k: String -> (data?.get(k) as? String)?.trim()?.takeIf { it.isNotEmpty() } }
        // Layouts from other panels must never replace the cluster's active map zone.
        val rawLayout = when (kind) {
            START_LAYOUT_TRANSITION, END_LAYOUT_TRANSITION -> text("layoutID")
            PALETTE_CHANGE -> text("layoutIdentifier")
            else -> null
        }
        val known = UltraThemeCatalog.phoneLayout(rawLayout)
        if (clusterLayoutsOnly && rawLayout != null && known == null && rawLayout != currentLayout) {
            log("[cpUiSync] ignored non-cluster layout type=$kind")
            return false
        }
        val pts = timeline.timestamp(data)
        val completing = targetZone?.takeIf { it.endCommand == kind }?.zone
        var relayout = false
        when (kind) {
            START_ZONE_TRANSITION -> {
                val id = currentLayout?.takeIf { it == wanted?.id } ?: return false
                val targets = data?.get("targetComponents") as? Map<*, *>
                targetZone = targets?.let { UltraThemeCatalog.activeZone(id, it) }?.let { PageTarget(it, END_ZONE_TRANSITION) }
                transitioning = true
                regionPtsUs = null
            }
            END_ZONE_TRANSITION -> {
                // 完成包若带实际组件，以它为准，不能再把被快速翻过的目标当作当前页。
                val page = if (data?.containsKey("activeComponents") == true) {
                    activePage(text("layoutID") ?: currentLayout, data)
                } else completing
                if (completing != null) targetZone = null
                page?.let { relayout = confirmPage(it) }
                transitioning = false
            }
            TRANSITION_DATA -> {
                if (pts != null && pts < (regionPtsUs ?: 0L)) return false
                if (data?.get("regions") !is List<*> && data?.get("regions") !is Map<*, *>) return false
            }
            METADATA_TRANSFER -> {
                transitioning = data?.get("isTransitioning") as? Boolean ?: return false
                if (!transitioning) regionPtsUs = null
            }
            END_LAYOUT_TRANSITION -> {
                // 0x06 也可能仅报告 regions，不能据此猜测页面，或把临时弹窗当成常驻页。
                if (rawLayout != null && (known ?: rawLayout) != currentLayout) return false
                // 部分 END 只有 regions。仅使用同一布局 START 已验证过的目标；显式上报优先。
                val page = if (data?.containsKey("activeComponents") == true) {
                    activePage(known ?: currentLayout?.takeIf { completing != null }, data)
                } else completing
                if (completing != null) targetZone = null
                page?.let { relayout = confirmPage(it, recoverAdas = awaitingPage || completing != null) }
                transitioning = false
            }
            START_LAYOUT_TRANSITION, PALETTE_CHANGE -> {
                // 手机可能只发新布局 ID。跨布局用默认色；仅改色或重复通知则保留当前选择。
                val defaultPalette = if (known != null && known != currentLayout && !lockedLayoutMismatch(known)) {
                    UltraThemeCatalog.layout(known)?.defaultPalette
                } else null
                val palette = text(if (kind == PALETTE_CHANGE) "paletteIdentifier" else "paletteID") ?: defaultPalette
                val layout = known ?: rawLayout ?: currentLayout
                if (lockedLayoutMismatch(layout)) {
                    if (pinCorrectionSent) return false
                    pinCorrectionSent = true
                    currentLayout = lockedLayoutId
                    adoptPhoneLayout(currentLayout, palette)
                    timeline.present(null, snapshot())
                    return true
                }
                if (rawLayout != null) pinCorrectionSent = false
                val layoutChanged = layout != currentLayout
                if (layoutChanged) clearPage()
                currentLayout = layout
                adoptPhoneLayout(layout, palette)
                if (kind == START_LAYOUT_TRANSITION) {
                    transitioning = true
                    targetZone = null
                    activePage(known, data)?.let { zone ->
                        if ((awaitingPage || layoutChanged) && UltraThemeCatalog.isAdas(layout, zone.second)) {
                            targetZone = PageTarget(zone, END_LAYOUT_TRANSITION)
                        } else confirmPage(zone)
                    }
                }
                log("[cpUiSync] phone layout=$layout palette=$palette")
            }
            APPEARANCE_PREFERENCE_CHANGE -> {
                // 0 automatic keeps the current appearance; 1 light; 2 dark.
                val wantLight = when (data?.get("preference")) {
                    APPEARANCE_LIGHT -> true
                    APPEARANCE_DARK -> false
                    else -> return false
                }
                if (wantLight == light) return false
                light = wantLight
                return true
            }
            else -> return false
        }
        // Keep regions opaque. They describe pixels, not the identity of a DCA page.
        val reported = data?.get("regions")
        if (reported is List<*> || reported is Map<*, *>) {
            regions = reported
            regionPtsUs = pts
        }
        timeline.present(pts, snapshot())
        return relayout
    }

    /** Keeps the layout we would re-request in sync with the phone's theme picker choice. */
    private fun adoptPhoneLayout(layoutId: String?, paletteId: String?) {
        val id = (lockedLayoutId ?: layoutId)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val palette = paletteId?.trim()?.takeIf { it.isNotEmpty() }
        val previous = wanted
        if (previous != null && id == previous.id) {
            wanted = previous.copy(palette = palette ?: previous.palette)
            return
        }
        val active = UltraThemeCatalog.mapZone(id)?.let { listOf(it) }
        wanted = Layout(
            id = id,
            palette = palette ?: previous?.palette ?: "green",
            active = active.orEmpty(),
        )
    }

    private fun lockedLayoutMismatch(phoneLayout: String?): Boolean {
        val locked = lockedLayoutId ?: return false
        return !phoneLayout.isNullOrBlank() && !phoneLayout.equals(locked, ignoreCase = true)
    }

    val isReady: Boolean get() = cluster.ready
    val isMainReady: Boolean get() = main.ready

    @Synchronized
    fun diagnostics(): Map<String, Any?> = mapOf(
        "phoneComponent" to visible?.component,
        "awaitingPage" to (visible?.awaiting ?: false),
        "transitioning" to (visible?.transitioning ?: false),
        "regions" to visible?.regions,
        "pendingFrames" to timeline.size,
        "ready" to cluster.ready,
        "mainReady" to main.ready,
        "session" to cluster.session,
        "version" to cluster.version,
        "mainVersion" to main.version,
        "hasFocus" to cluster.hasFocus,
        "mainHasFocus" to main.hasFocus,
        "lastRx" to cluster.lastRx,
        "nextTx" to cluster.nextTx,
        "light" to light,
        "layout" to (visible?.layout ?: wanted)?.id,
        "pinned" to (lockedLayoutId != null),
        "palette" to (visible?.layout ?: wanted)?.palette,
        "senderAttached" to (sender != null),
    )

    private fun appearance(): Long = if (light) LIGHT else DARK

    private fun PanelSession.message(kind: Long, data: Map<String, Any?>? = null): ByteArray {
        val header = LinkedHashMap<String, Any?>()
        header["type"] = kind
        header["ssn"] = session
        header["psn"] = nextTx
        header["asn"] = lastRx
        if (kind == RESET || kind == RESET_COMPLETE) {
            header["version"] = version
            if (version >= 2) phoneId?.let { header["id"] = it }
        }
        if (data != null) header["data"] = BplistCodec.encode(data)
        nextTx += 1
        val frame = ArrayList<Pair<OVal, OVal>>(panel)
        frame.add(OVal.Str("data") to OVal.Data(BplistCodec.encode(header)))
        return Opack.encode(OVal.Dict(frame))
    }

    private fun requestMainUI(): Map<String, Any?> = linkedMapOf(
        "type" to REQUEST_LAYOUT,
        "data" to linkedMapOf<String, Any?>(
            "appearanceMode" to if (mainNightMode) DARK else LIGHT,
            "fadeOutOldLayout" to false,
        ).apply { if (main.version < 3) put("fadeInNewLayout", false) },
    )

    private fun allowLayoutChange(): Map<String, Any?> = linkedMapOf(
        "type" to ALLOW_LAYOUT_CHANGE,
        "data" to linkedMapOf("allow" to true),
    )

    private fun requestLayout(layout: Layout, appearance: Long): Map<String, Any?> {
        val active = LinkedHashMap<String, Any?>()
        for ((zone, component) in layout.active) active[zone] = component
        // 首次启动仍用地图。旋钮切换过程中没有已确认页面时，让手机完成选择，不强制切回地图。
        UltraThemeCatalog.mapZone(layout.id)?.let { (zone, map) ->
            val selected = reportedZone?.takeIf { it.first == zone }?.second
            if (layout.id != UltraThemeCatalog.MAPS_MEDIA && (awaitingPage || targetZone != null)) {
                active.remove(zone)
            } else {
                active[zone] = selected?.takeUnless { UltraThemeCatalog.isAdas(layout.id, it) } ?: map
            }
        }
        return linkedMapOf(
            "type" to REQUEST_LAYOUT,
            "data" to linkedMapOf<String, Any?>(
                "layoutID" to layout.id,
                "paletteID" to layout.palette,
                "appearanceMode" to appearance,
                "fadeOutOldLayout" to true,
                "activeComponents" to active,
            ).apply { if (cluster.version < 3) put("fadeInNewLayout", true) },
        )
    }

    companion object {
        const val FEATURE = "uiSync"
        const val INFO_KEY = "uiSyncInfo"
        const val DATASTREAM_UUID = "07D9F906-8D64-4B54-A808-A20BCA2C51C2"

        private const val RESET = 0L
        private const val RESET_COMPLETE = 1L
        private const val COMMAND = 2L
        private const val COMMAND_ACK = 3L
        private const val VERSION = 3L

        private const val START_ZONE_TRANSITION = 0x01L
        private const val TRANSITION_DATA = 0x02L
        private const val START_LAYOUT_TRANSITION = 0x03L
        private const val END_ZONE_TRANSITION = 0x04L
        private const val REQUEST_LAYOUT = 0x05L
        private const val END_LAYOUT_TRANSITION = 0x06L
        private const val GIVE_FOCUS = 0x07L
        private const val REQUEST_FOCUS = 0x08L
        private const val METADATA_TRANSFER = 0x09L
        private const val PALETTE_CHANGE = 0x10L
        private const val ALLOW_LAYOUT_CHANGE = 0x11L
        private const val APPEARANCE_PREFERENCE_CHANGE = 0x13L
        private const val CLUSTER_FOCUS_TOKEN = 4711L
        private const val MAIN_FOCUS_TOKEN = 4712L
        private const val APPEARANCE_LIGHT = 1L
        private const val APPEARANCE_DARK = 2L
        private const val LIGHT = 0L
        private const val DARK = 1L
    }
}
