package com.hpplay.airplay

/** 一次兼容重连的临时凭据。只在内存中比对已验证的对端，不写入偏好或日志。 */
class UltraMainRetry internal constructor(
    private val peer: String,
    private val main: AirPlayDisplayConfig,
    val reason: String,
    private val issuedNs: Long,
) {
    private var spent = false

    @Synchronized
    internal fun select(normal: AirPlayConfig, controllerId: String?, nowNs: Long = System.nanoTime()): AirPlayConfig {
        if (spent) return normal
        spent = true
        if (controllerId != peer || nowNs - issuedNs !in 0 until VALID_NS || !normal.ultraThemeProtocol ||
            normal.cluster == null || normal.theme == null || normal.theme.mainDisplayUuid != AirPlayInfoPlist.MAIN_UUID
        ) return normal
        // 只覆盖显示声明，保留本次无线或有线连接自己的配置。
        return normal.copy(main = main, theme = normal.theme.copy(mainDisplayUuid = normal.theme.mainPanelUid),
            requestOrdinaryMain = false, mainWindowAreaIndex = null, ultraRetry = null)
    }

    /** 限制同一手机短时间内反复在两种画布之间拆栈重连。 */
    class Budget {
        private var lastPeer: String? = null
        private var lastNs = 0L

        @Synchronized
        fun claim(controllerId: String?, main: AirPlayDisplayConfig, reason: String,
            nowNs: Long = System.nanoTime()): UltraMainRetry? {
            if (controllerId.isNullOrBlank()) return null
            if (controllerId == lastPeer && nowNs - lastNs in 0 until VALID_NS) return null
            lastPeer = controllerId
            lastNs = nowNs
            return UltraMainRetry(controllerId, main, reason, nowNs)
        }
    }

    private companion object {
        const val VALID_NS = 60_000_000_000L
    }
}
