package com.hpplay.rail

import com.hpplay.cluster.ClusterTelemetrySnapshot

internal object VehicleRailText {
    fun drive(s: ClusterTelemetrySnapshot) = when (s.driveMode) {
        "N" -> "标准"
        "EP" -> "经济+"
        "E" -> "经济"
        "S" -> "运动"
        else -> "--"
    }

    fun doors(s: ClusterTelemetrySnapshot) = when {
        s.openDoors.isNotEmpty() -> "未关：${s.openDoors.joinToString("/")}"
        s.doorsOpen == true -> "车门未关"
        s.doorsOpen == false -> "车门已关闭"
        else -> "--"
    }

    fun charge(s: ClusterTelemetrySnapshot) = when {
        s.charging == true -> "充电中"
        s.pluggedIn == true -> "已插枪"
        s.pluggedIn == false -> "未插枪"
        else -> "--"
    }

    fun summary(s: ClusterTelemetrySnapshot): String {
        fun status(value: Boolean?) = when (value) { true -> "开"; false -> "关"; null -> "--" }
        val range = s.combinedRangeKm?.let { "$it km" } ?: "--"
        val soc = s.socPercent?.let { "$it%" } ?: "--"
        return "驾驶 ${drive(s)}    电量 $soc    续航 $range    ${charge(s)}\n" +
            "${doors(s)}    前机盖 ${status(s.hoodOpen)}    尾门 ${status(s.tailgateOpen)}\n" +
            "前雾灯 ${status(s.frontFogOn)}    后雾灯 ${status(s.rearFogOn)}"
    }
}
