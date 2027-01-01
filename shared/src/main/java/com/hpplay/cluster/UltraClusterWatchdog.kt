package com.hpplay.cluster

/**
 * 仅在启动时校验双路解码、实际显示区域与主屏内容。静止的正常画面不要求连续来帧。
 * 确认失败后由宿主重试一次已验证的双屏几何，不改变用户保存的投屏模式。
 */
class UltraClusterWatchdog(val fallbackReason: String? = null) {
    private var sessionKey: Any? = null
    private var sessionStartedAtMs = 0L
    private var everHealthy = false
    private var suspended = false
    private var observingTransition = false
    private var blankSinceMs: Long? = null
    private var refreshEligible = false
    private var lastRefreshMs: Long? = null
    private var refreshInFlight = false
    var refreshCount = 0
        private set
    val qualified: Boolean get() = everHealthy

    /** 相同 RECORD 和后台重绑保留原观察窗口；只有真正的新会话才重置。 */
    fun bind(key: Any, reason: String?): UltraClusterWatchdog {
        if (sessionKey === key) return this
        return UltraClusterWatchdog(reason).also { it.sessionKey = key; it.suspended = true }
    }

    /** 首次连续空白 3 秒后刷新；仍然空白才允许再试一次，给手机留足重排时间。 */
    fun claimMainRefresh(nowMs: Long): Boolean {
        val since = blankSinceMs ?: return false
        if (!refreshEligible || everHealthy || suspended || refreshInFlight || refreshCount >= 2) return false
        if (nowMs - since < FIRST_REFRESH_MS) return false
        if (lastRefreshMs?.let { nowMs - it < REFRESH_RETRY_MS } == true) return false
        refreshInFlight = true
        return true
    }

    /** 主线程收到后台任务完成通知后再计时。未执行的旧任务不消耗次数。 */
    fun finishMainRefresh(key: Any, nowMs: Long, attempted: Boolean) {
        if (key !== sessionKey || !refreshInFlight) return
        refreshInFlight = false
        if (!attempted) return
        refreshCount++
        lastRefreshMs = nowMs
        if (blankSinceMs != null) blankSinceMs = nowMs
    }

    fun suspendStartup() {
        if (!everHealthy) {
            suspended = true
            blankSinceMs = null
            refreshEligible = false
        }
    }

    fun evaluate(
        nowMs: Long,
        sessionKey: Any?,
        enabled: Boolean,
        ultraMode: Boolean,
        sessionActive: Boolean,
        uiSyncReady: Boolean,
        recentDecodedFrame: Boolean,
        inboundIdleMs: Long?,
        recentMainFrame: Boolean? = null,
        fixedCenterInLargerFrame: Boolean = false,
        awaitingWindow: Boolean = false,
        keepAliveIdleMs: Long? = null,
        transitionAttempted: Boolean = false,
        clusterGeometryConfirmed: Boolean = true,
        requireLivePair: Boolean = false,
        /** 本会话是否已经出过帧；缺省保留旧调用方的“最近出帧”语义。 */
        mainFrameSeen: Boolean? = null,
        clusterFrameSeen: Boolean? = null,
        /** 实际主屏缩略图。null 表示不可读取，不等于黑屏。 */
        mainContent: Boolean? = null,
        requireMainContent: Boolean = false,
    ): String? {
        if (fallbackReason != null) return null
        if (!enabled || !ultraMode || !sessionActive || sessionKey == null) {
            this.sessionKey = null
            everHealthy = false
            refreshEligible = false
            blankSinceMs = null
            return null
        }
        if (sessionKey !== this.sessionKey) {
            this.sessionKey = sessionKey
            sessionStartedAtMs = nowMs
            everHealthy = false
            observingTransition = false
            blankSinceMs = null
            refreshCount = 0
            refreshInFlight = false
            lastRefreshMs = null
        }
        if (suspended) {
            sessionStartedAtMs = nowMs
            suspended = false
        }
        if (transitionAttempted && !observingTransition) {
            observingTransition = true
            sessionStartedAtMs = nowMs
            blankSinceMs = null
        }
        if (everHealthy) return null
        val mainSeen = mainFrameSeen ?: recentMainFrame
        val clusterSeen = clusterFrameSeen ?: recentDecodedFrame
        val elapsed = nowMs - sessionStartedAtMs
        val idle = listOfNotNull(inboundIdleMs, keepAliveIdleMs).minOrNull()
        val trialStillStreaming = requireLivePair && (recentDecodedFrame || recentMainFrame == true)
        val quiet = idle != null && idle >= LINK_IDLE_LIMIT_MS && !trialStillStreaming
        refreshEligible = mainContent == false && uiSyncReady && mainSeen == true && clusterSeen &&
            clusterGeometryConfirmed && !awaitingWindow && !fixedCenterInLargerFrame && !quiet
        // 读不到纹理或手机正在重排都不是持续空白，不能把这段时间计入重试。
        blankSinceMs = if (refreshEligible) blankSinceMs ?: nowMs else null
        // 至少观察 10 秒，确认首帧之后几何与协议仍稳定。不能要求 10 秒时仍“最近 3 秒出帧”：
        // CarPlay 在画面静止时可暂停或大幅降频编码，否则会把全幅正常会话误判为停流并回退。
        if (recentMainFrame != null && elapsed < 10_000L) return null
        if (mainContent != false && uiSyncReady && clusterSeen && mainSeen != false && !fixedCenterInLargerFrame &&
            !awaitingWindow && clusterGeometryConfirmed && (!requireLivePair || mainSeen == true) &&
            (!requireMainContent || mainContent == true)
        ) {
            everHealthy = true
            return null
        }
        if (elapsed < STARTUP_GRACE_MS) return null
        // A stale optional UDP heartbeat must not mask newer control traffic. A confirmed
        // geometry mismatch with two live decoders is not loss of the radio link either.
        val liveFixed = fixedCenterInLargerFrame && uiSyncReady && recentDecodedFrame && recentMainFrame == true
        if (quiet && !liveFixed) return null
        // 若第一帧迟到，仍须给最后一次刷新留出完整观察窗口，避免在动画中误回退。
        if (refreshInFlight && elapsed < STARTUP_GRACE_MS + REFRESH_RETRY_MS) return null
        if (lastRefreshMs?.let { nowMs - it < REFRESH_RETRY_MS } == true) return null
        if (mainSeen == false) return "Ultra main stream has no recent decoded output"
        if (requireLivePair && !uiSyncReady) return "Ultra protocols or layout not ready"
        if (requireLivePair && !clusterSeen) return "Ultra uiSync ready but cluster stream produced no frames"
        if (!clusterGeometryConfirmed) return "Ultra cluster full window not confirmed"
        if (fixedCenterInLargerFrame) return "Ultra main view area is still the fixed center panel"
        if (awaitingWindow && uiSyncReady && clusterSeen) return "Ultra main full window not confirmed"
        if (requireMainContent && mainContent == null) return "Ultra main texture unavailable"
        blankSinceMs?.let { since ->
            if (mainContent != false || nowMs - since < BLANK_CONFIRM_MS) return null
            return "Ultra main texture is blank"
        }
        return if (uiSyncReady) {
            "Ultra uiSync ready but cluster stream produced no frames"
        } else {
            "Ultra uiSync did not become ready"
        }
    }

    companion object {
        private const val STARTUP_GRACE_MS = 15_000L
        private const val LINK_IDLE_LIMIT_MS = 10_000L
        private const val FIRST_REFRESH_MS = 3_000L
        private const val REFRESH_RETRY_MS = 5_000L
        private const val BLANK_CONFIRM_MS = 5_000L

        /** 只判定整屏黑、白底色，不用帧率或相邻帧差异判断静止地图。 */
        fun hasContent(pixels: IntArray): Boolean? {
            if (pixels.isEmpty() || pixels.any { it ushr 24 != 255 }) return null
            return !pixels.all { it and 0x00f8f8f8 == 0 } &&
                !pixels.all { it and 0x00f8f8f8 == 0x00f8f8f8 }
        }
    }
}
