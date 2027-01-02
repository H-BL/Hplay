package com.hpplay.cluster

/** Source modes defined by the instrument display-layer specification. */
enum class ClusterProjectionMode { NATIVE, NAVCAST, ULTRA, FALLBACK }

/**
 * Ultra 只在手机动态内容区外适配表盘及安全告警，不合成本地分页。
 * NAVCAST is a plain video cast and gets the full telemetry ribbon plus alerts.
 * NATIVE/FALLBACK carry no host overlay.
 */
data class ClusterHudOverlayContent(
    val telemetry: ClusterTelemetrySnapshot? = null,
    val alerts: List<ClusterAlert> = emptyList(),
) {
    val isEmpty: Boolean get() = telemetry == null && alerts.isEmpty()
}

object ClusterHudOverlayPolicy {
    /** 与原画模式的车速、挡位、灯语和告警一一对应。其他车况只发给手机，不重绘本地纹理。 */
    internal fun sameSafety(
        a: ClusterTelemetrySnapshot,
        b: ClusterTelemetrySnapshot,
    ): Boolean {
        if (a === b) return true

        return a.speedKmh == b.speedKmh &&
            a.gear == b.gear &&
            a.lampWord1 == b.lampWord1 &&
            a.lampWord2 == b.lampWord2 &&
            a.leftTurnOn == b.leftTurnOn &&
            a.rightTurnOn == b.rightTurnOn &&
            a.rearFogOn == b.rearFogOn &&
            a.charging == b.charging &&
            a.brakeRedActive == b.brakeRedActive &&
            a.brakeYellowActive == b.brakeYellowActive &&
            a.hdcState == b.hdcState &&
            a.autoHighBeamMode == b.autoHighBeamMode &&
            a.alerts == b.alerts
    }

    internal fun sameGauges(
        a: ClusterTelemetrySnapshot,
        b: ClusterTelemetrySnapshot,
    ): Boolean {
        if (a === b) return true

        return sameSafety(a, b) &&
            a.powerKw == b.powerKw &&
            a.powerPct == b.powerPct &&
            a.driveMode == b.driveMode &&
            a.powertrain == b.powertrain &&
            a.hybridMode == b.hybridMode &&
            a.evRangeKm == b.evRangeKm &&
            a.fuelRangeKm == b.fuelRangeKm &&
            a.fuelBars == b.fuelBars &&
            a.fuelIndicator == b.fuelIndicator &&
            a.socPercent == b.socPercent
    }

    fun content(mode: ClusterProjectionMode, snapshot: ClusterTelemetrySnapshot): ClusterHudOverlayContent {
        val alerts = when (mode) {
            ClusterProjectionMode.ULTRA -> snapshot.alerts.filter { it.severity != ClusterAlertSeverity.INFO }.take(3)
            ClusterProjectionMode.NAVCAST -> snapshot.alerts.take(3)
            ClusterProjectionMode.NATIVE, ClusterProjectionMode.FALLBACK -> emptyList()
        }
        val telemetry = if (mode == ClusterProjectionMode.NAVCAST && snapshot.hasDisplayFields) snapshot else null
        return ClusterHudOverlayContent(telemetry, alerts)
    }
}
