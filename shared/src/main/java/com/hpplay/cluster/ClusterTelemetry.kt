package com.hpplay.cluster

/**
 * Only fields backed by a fresh, successful vehicle-provider reading are populated.
 * Null means unknown and is never rendered as a synthetic zero.
 */
data class ClusterTelemetrySnapshot(
    val speedKmh: Int? = null,
    val gear: String? = null,
    val socPercent: Int? = null,
    val rangeKm: Int? = null,
    val charging: Boolean? = null,
    val doorsOpen: Boolean? = null,
    val openDoors: List<String> = emptyList(),
    /** Traction power in kW (positive drive, negative recuperation), from the hub state. */
    val powerKw: Int? = null,
    /** Power percentage -100..(+): 0 is neutral, positive drive, negative regen. */
    val powerPct: Int? = null,
    /** Drive mode letter reported by the instrument (N standard, E eco, EP eco+, S sport). */
    val driveMode: String? = null,
    /** "EV" or "PHEV". */
    val powertrain: String? = null,
    /** Instrument panel resolution reported by the hub's StandardVehicleState. */
    val screenWidth: Int? = null,
    val screenHeight: Int? = null,
    /** 纯电续航。[rangeKm] 保留旧 HUD 的首选值，综合续航见 [combinedRangeKm]。 */
    val evRangeKm: Int? = null,
    /** Fuel range only (km). */
    val fuelRangeKm: Int? = null,
    /**
     * Raw fuel gauge value from the hub (pkt10[0x3A], 0..100). The base app's FuelGauge maps it
     * to the factory instrument scale (8..50 -> /100, 51..90 -> /91, 91..100 -> full, low 0..14).
     */
    val fuelBars: Int? = null,
    val odoKm: Long? = null,
    /** Instrument clock text ("HH:mm") reported by the hub; shown in the cluster scene header. */
    val clockText: String? = null,
    /** Four tyre pressures in kPa (front-left, front-right, rear-left, rear-right) from hub TPMS. */
    val tireKpa: List<Int>? = null,
    /** Four tyre temperatures in degrees Celsius (FL, FR, RL, RR) from hub TPMS. */
    val tireTempC: List<Int>? = null,
    /** Per-wheel TPMS warning level (0 = normal) reported by the hub. */
    val tireAlert: List<Int>? = null,
    /** Current trip distance in km (instrument trip meter) from the hub. */
    val tripKm: Double? = null,
    /** 经 Hub 有效性校验的车身字：0..3 左前/右前/左后/右后，5 尾门，8/9 左右转向，12 后雾灯。 */
    val carBodyWord: Int? = null,
    /** ACC set speed in km/h from the hub driver-assist block. */
    val cruiseSetKmh: Int? = null,
    /** Instrument speed-limit display in km/h from the hub driver-assist block. */
    val speedLimitKmh: Int? = null,
    /** Lane-departure level (0 = none) from the hub driver-assist block. */
    val laneDeparture: Int? = null,
    /** Rear cross-traffic / obstacle warning flag from the hub driver-assist block. */
    val rearCollision: Boolean? = null,
    // Raw driver-assist codes from the hub (0 = inactive/none; null = no fresh block).
    /** Front target class 1 car, 2 truck, 3 rider, 4 walker, 5 cone, 6 bus, 7 unclassified. */
    val adasTargetType: Int? = null,
    /** Target highlight colour: 0 grey, 1 blue, 2 yellow, 3 orange, 4 red. */
    val adasTargetColor: Int? = null,
    /** Lane line: type 0 hidden, 1 solid, 2 dashed; colour 0 grey, 1 blue, 2 yellow, 3 red. */
    val adasLeftLineType: Int? = null,
    val adasLeftLineColor: Int? = null,
    val adasRightLineType: Int? = null,
    val adasRightLineColor: Int? = null,
    /** Following-distance setting 1..4 when ACC gap display is active. */
    val adasFollowingGap: Int? = null,
    /** Lane-change indicator: 1 left, 2 right. */
    val adasLaneChange: Int? = null,
    /** Cruise/NOA indicator: 1 green blink, 2 green, 3..5 steering-wheel states. */
    val adasWorkingIndicator: Int? = null,
    /** Take-over request: 1 blue wheel, 2/3 red flash. */
    val adasTakeover: Int? = null,
    /** Memory-pilot indicator: 1 grey, 2 blue. */
    val adasMemoryDriving: Int? = null,
    /** ACC state word (1..2 = engaged styles). */
    val adasAccState: Int? = null,
    /** Front collision warning level 1..6. */
    val adasFrontCollision: Int? = null,
    /** Instrument speed-limit sign code: 0 none, 1 derestricted, >=2 limit shown. */
    val adasSpeedLimitCode: Int? = null,
    /** Instrument traffic light: 1 red, 2 yellow, 3 green. */
    val adasTrafficLight: Int? = null,
    /** Raw lamp words from the hub (Xg10Protocol bit layout); used by native/local tell-tales. */
    val lampWord1: Long? = null,
    val lampWord2: Long? = null,
    /** 0 off, 1/2 automatic high-beam modes (2 = blue adaptive high-beam). */
    val autoHighBeamMode: Int? = null,
    /** 0 off, 1 green, 2 green blinking, 3 red. */
    val hdcState: Int? = null,
    val brakeRedActive: Boolean? = null,
    val brakeYellowActive: Boolean? = null,
    val faultPopupId: Int? = null,
    val faultPopupText: String? = null,
    val adasPopupId: Int? = null,
    val adasPopupText: String? = null,
    /** Hybrid-only odometer and the hub's 1 EV / 2 HEV / 3 blue-EV indicator. */
    val hevOdoKm: Long? = null,
    val hybridMode: Int? = null,
    /** Fuel indicator code (0 none, 1/2 reported by the hub); not a percentage. */
    val fuelIndicator: Int? = null,
    /** 原车空调服务的有效读数，缺测项保持未知。 */
    val climate: ClusterClimate? = null,
    /** 基座确认的车身型号。不能用屏幕尺寸或 Apple 主题资源键推断。 */
    val bodyModelId: String? = null,
) {
    private fun lampBit(bit: Int): Boolean? = lampWord1?.takeIf { it in 0..0xffffffffL }
        ?.let { it and (1L shl bit) != 0L }
    private fun bodyBit(bit: Int): Boolean? = carBodyWord?.takeIf { it in 0..0xffff }
        ?.let { it and (1 shl bit) != 0 }

    // 灯字反映当前相位，不是开关命令。只有缺少灯字时才回退到车身字。
    val leftTurnOn: Boolean? get() = lampBit(6) ?: bodyBit(8)
    val rightTurnOn: Boolean? get() = lampBit(7) ?: bodyBit(9)
    val hazardsOn: Boolean? get() = if (leftTurnOn == true && rightTurnOn == true) true else null
    val highBeamOn: Boolean? get() = lampBit(3)
    val lowBeamOn: Boolean? get() = lampBit(2)
    val sideMarkerOn: Boolean? get() = lampBit(1)
    val frontFogOn: Boolean? get() = lampBit(5)
    val rearFogOn: Boolean? get() = lampBit(4) ?: bodyBit(12)
    val readyOn: Boolean? get() = lampBit(0)
    val hvOn: Boolean? get() = lampWord2?.let { (it ushr 11) and 1L == 1L }
    /** 充电枪连接指示，与 [charging]（正在充电）独立。 */
    val pluggedIn: Boolean? get() = lampBit(11)
    val chargingCableOn: Boolean? get() = pluggedIn
    val hoodOpen: Boolean? get() = lampBit(9)
    val tailgateOpen: Boolean? get() = bodyBit(5) ?: lampBit(10)
    val hdcOn: Boolean? get() = hdcState?.let { it in 1..3 }
    val autoHighBeamOn: Boolean? get() = autoHighBeamMode?.let { it in 1..2 }
    val brakeWarningOn: Boolean? get() = if (brakeRedActive == true || brakeYellowActive == true) true else null
    /** True for PHEV/HEV vehicles; EV is everything without hybrid/fuel signals. */
    val isHybrid: Boolean
        get() = powertrain?.trim()?.uppercase() == "PHEV" ||
            (powertrain == null && (fuelBars != null || fuelRangeKm != null || (hybridMode ?: 0) != 0))

    /** 混动缺任一路都不能把另一条当总续航；普通数据源只认其自身的 [rangeKm]。 */
    val combinedRangeKm: Int?
        get() = when (powertrain?.trim()?.uppercase()) {
            "PHEV", "HEV" -> if (evRangeKm != null && fuelRangeKm != null) evRangeKm + fuelRangeKm else null
            "EV" -> evRangeKm
            // F510C 的 Hub 不一定带 powertrain 字样；油、电两路都在就按混动相加，不能拿其中一路冒充总量。
            else -> if (isHybrid && evRangeKm != null && fuelRangeKm != null) {
                evRangeKm + fuelRangeKm
            } else {
                rangeKm
            }
        }

    /** Short Chinese powertrain label; null while the hub has not reported it. */
    val powertrainLabel: String?
        get() = when {
            powertrain?.trim()?.uppercase() == "EV" -> "纯电"
            powertrain?.trim()?.uppercase() == "PHEV" -> "混动"
            isHybrid -> "混动"
            powertrain == null -> null
            else -> powertrain
        }

    val hybridLabel: String?
        get() = hybridMode?.let { when (it) { 1, 3 -> "EV"; 2 -> "HEV"; else -> null } }

    /** Factory fuel-gauge fraction matching WulingClusterHub's FuelGauge.fraction(raw). */
    val fuelFraction: Float?
        get() = fuelBars?.takeIf { it in 0..100 }?.let { raw ->
            when (raw) {
                in 8..50 -> raw / 100f
                in 51..90 -> raw / 91f
                in 91..100 -> 1f
                else -> 0f
            }
        }

    /** Fuel level percentage on the factory scale (base FuelGauge.reading). */
    val fuelPercent: Int?
        get() = fuelFraction?.let { Math.round(it * 100f) }

    /** Low-fuel warning (raw 0..14 on the base FuelGauge). */
    val fuelLow: Boolean
        get() = fuelBars?.let { it in 0..14 } == true

    /** True when the hub supplied a usable driver-assist block (not just nulls). */
    val hasAssistSignals: Boolean
        get() = adasWorkingIndicator != null || adasTargetType != null ||
            adasLeftLineType != null || adasRightLineType != null ||
            adasFollowingGap != null || adasAccState != null || laneDeparture != null

    val hasDisplayFields: Boolean
        get() = speedKmh != null || gear != null || socPercent != null || rangeKm != null || charging == true

    /** Safety and status alerts derived exclusively from reported vehicle values. */
    val alerts: List<ClusterAlert>
        get() = buildList {
            if (doorsOpen == true || openDoors.isNotEmpty()) {
                add(ClusterAlert(
                    code = "door_open",
                    text = if (openDoors.isEmpty()) "车门未关" else "车门未关：${openDoors.joinToString("、")}",
                    severity = ClusterAlertSeverity.CAUTION,
                ))
            }
            socPercent?.let {
                when {
                    it < 20 -> add(ClusterAlert("low_soc", "电量低 $it%", ClusterAlertSeverity.CRITICAL))
                    it < 40 -> add(ClusterAlert("low_soc", "电量偏低 $it%", ClusterAlertSeverity.CAUTION))
                }
            }
            rangeKm?.let {
                if (it < 30) add(ClusterAlert("low_range", "续航低 ${it}km", ClusterAlertSeverity.CRITICAL))
            }
            if (charging == true) add(ClusterAlert("charging", "充电中", ClusterAlertSeverity.INFO))
        }.sortedByDescending { it.severity.ordinal }
}

data class ClusterAlert(val code: String, val text: String, val severity: ClusterAlertSeverity)

enum class ClusterAlertSeverity { INFO, CAUTION, CRITICAL }

/** Real HVAC state; null fields stay unknown even after a command has been accepted. */
data class ClusterClimate(
    val hvacOn: Boolean? = null,
    val compressorOn: Boolean? = null,
    val targetTemperatureC: Double? = null,
    val fanLevel: Int? = null,
    val fanAuto: Boolean? = null,
    val recirculationOn: Boolean? = null,
    val autoClimateOn: Boolean? = null,
    val fanDirection: Int? = null,
    val frontDefrostOn: Boolean? = null,
    val rearDefrostOn: Boolean? = null,
    val maxDefrostOn: Boolean? = null,
    /** 仅在系统授权且原车 A/C 属性可读写时成立；有 IHvac 回读不代表能写。 */
    val compressorWritable: Boolean = false,
    val rearDefrostWritable: Boolean = false,
    val maxDefrostWritable: Boolean = false,
    val autoEnableSupported: Boolean = false,
) {
    /**
     * 可写性只看授权与属性配置。本车写过一次属性后读取会变成不可用，
     * 因此后除霜与 AUTO 在状态未知时仍允许下发，否则会把自己刚打开的功能锁死。
     */
    fun supports(command: HvacCommand.Property): Boolean = when (command) {
        // 这台车写过一次 A/C 属性后就读不回状态，不能拿 compressorOn != null 当可写前提，
        // 否则第一次写入就把自己锁成只读。可写性只看属性配置已授予的权限。
        is HvacCommand.Compressor -> compressorWritable
        is HvacCommand.RearDefrost -> rearDefrostWritable
        is HvacCommand.MaxDefrost -> maxDefrostWritable
        HvacCommand.EnableAuto -> autoEnableSupported && autoClimateOn != true
    }
}

/** Blocking provider read; ClusterHudCapture invokes it on its own background worker. */
fun interface ClusterTelemetrySource {
    fun read(): ClusterTelemetrySnapshot
}
