package com.hpplay.ultra

import com.hpplay.cluster.ClusterClimate
import com.hpplay.cluster.ClusterTelemetrySnapshot
import com.hpplay.iap2.message.Iap2NowPlayingState
import com.hpplay.iap2.message.Iap2PlaybackStatus
import com.hpplay.cluster.HvacCommand

/**
 * Vehicle-state accessory protocol ("vehicleStateProtocol") for the CarPlay Ultra instrument
 * theme. The phone reads the accessory/characteristic catalog from `/info`, opens an encrypted
 * DataStream, registers the iids it wants, and receives updateNotify pushes with live values
 * (speed, gear, battery, range, ...) which it renders as its native cluster gauges.
 *
 * Only values that come from a fresh vehicle-provider reading are pushed; unknown fields stay
 * at their neutral initial value.
 */
class UltraVehicleState(
    private val log: (String) -> Unit = {},
    private val minimalCatalog: Boolean = false,
    private val use985VehicleLayout: Boolean = false,
    /** true 只表示原车服务已接收调用；实际状态仍以 onTelemetry 为准。 */
    vehicleControl: ((HvacCommand) -> Boolean)? = null,
) {
    enum class Owner { PHONE, CAR, SHARED }

    @Volatile private var vehicleControl = vehicleControl
    private var climateReader: (() -> ClusterClimate?)? = null
    private var climateState: ClusterClimate? = null
    /** 本车读不回后除霜状态时，记住最后一次请求值，让手机上的后加热控件一直存在。 */
    @Volatile private var rearDefrostCommanded: Boolean? = null
    @Volatile private var rearDefrostAtNs = 0L
    /** MAX A/C 与 MAX 除霜同理；初值按参考实现取 false。 */
    @Volatile private var maxDefrostCommanded: Boolean? = null
    @Volatile private var maxDefrostAtNs = 0L
    private val openVents get() = climateState?.fanDirection?.let(DIRECTION_VENTS::get)
    /**
     * 原车目标温度（0x25405015，℃ = 10 + raw/2）偶尔读回 null。手机上的温度胶囊靠这一条特征，
     * 读空就撤值会让数字消失，所以只认有效回读，保留最后一次。
     */
    @Volatile private var lastTargetC: Double? = null
    /**
     * 三个出风口的虚拟位。原车只有 4 个互斥枚举，手机是三个独立开关：
     * 回读按 DIRECTION_VENTS 展开成位，写入先满足本次点击的位、再取其余位变化最小的合法模式。
     */
    @Volatile private var ventBits: MutableSet<Long>? = null

    // iPhone 可把同一次风向切换拆成两次写；只为合并下一次操作保留一次短期目标，不作为车辆读数。
    private data class VentStep(val channel: Channel?, val mode: Int, val atNs: Long)
    private var ventStep: VentStep? = null

    /** 只读取已采样的快照，握手不等仪表视频，也不在协议锁内做 Binder 调用。 */
    @Synchronized
    fun attachClimateReader(reader: () -> ClusterClimate?) {
        climateReader = reader
    }

    @Synchronized
    fun refreshClimate() {
        val reader = climateReader ?: return
        val changed = ArrayList<Pair<Long, Any?>>()
        applyClimate(reader(), changed)
        if (changed.isNotEmpty()) push(changed)
    }

    /** Activity 重建时复用原有协议会话，但控制必须转交给当前前台的原厂服务。 */
    @Synchronized
    fun attachClimateControl(control: ((HvacCommand) -> Boolean)?) {
        ventStep = null
        vehicleControl = control
    }

    private data class Characteristic(
        val iid: Long,
        val kind: Long,
        val name: String,
        val format: Int,
        val owner: Owner,
        val initial: Any?,
        val mutable: Boolean = true,
        val range: Triple<Double, Double, Double>? = null,
        val units: Long? = null,
        val notifier: Long? = null,
        val invalidable: Boolean = false,
        val priority: Long = HIGH_PRIORITY,
    )

    private data class Service(val iid: Long, val kind: Long, val characteristics: List<Characteristic>)
    private data class Accessory(val iid: Long, val kind: Long, val name: String, val services: List<Service>)

    private val accessories: List<Accessory> = if (minimalCatalog) minimalAccessories() else buildAccessories()
    private val characteristics: Map<Long, Characteristic> =
        accessories.flatMap { it.services }.flatMap { it.characteristics }.associateBy { it.iid }
    private val values = HashMap<Long, Any?>()

    private class Channel(
        val lane: String,
        val token: Any?,
        val send: (ByteArray) -> Boolean,
        val subscribed: MutableSet<Long>,
    )

    private val channels = HashMap<String, Channel>()
    // Only the tokenless handle(bytes) / setSender API shares one subscription across senders.
    // It may register before either sender exists. Runtime channels never inherit this set.
    private val standalone = HashSet<Long>()
    private var lastCharging: Boolean? = null
    private var lastPopover: String = ""
    private var lastNoticeText: String? = null
    private var lastNoticeId: String? = null

    /** TPMS accessory (iid 2048): each wheel's pressure characteristic iid. */
    private fun tirePressureIid(wheel: Int): Long = TIRES + 2 + 5L * wheel

    /** Closures accessory (iid 4864): each closure's latchState characteristic iid. */
    private fun closureLatchIid(closure: Int): Long = CLOSURES_ACCESSORY + 2 + 3L * closure

    init {
        for (c in characteristics.values) {
            if (c.initial != null) values[c.iid] = c.initial
        }
    }

    /** 只转发本次 CarPlay 会话的 iAP2 信息。由手机决定是否绘制媒体卡片，不抢地图或切换音源。 */
    @Synchronized
    internal fun onNowPlaying(state: Iap2NowPlayingState?, artwork: ByteArray?) {
        if (minimalCatalog) return
        val track = state?.takeIf {
            it.status != Iap2PlaybackStatus.STOPPED && it.status != Iap2PlaybackStatus.UNKNOWN &&
                (!it.title.isNullOrBlank() || !it.artist.isNullOrBlank() || !it.album.isNullOrBlank())
        }
        val changed = ArrayList<Pair<Long, Any?>>()
        carSet(MEDIA_DISABLED, track == null, changed)
        carSet(MEDIA_SOURCE, if (track != null) "MEDIA" else "", changed)
        carSet(MEDIA_TITLE, track?.title.orEmpty().trim().take(512), changed)
        carSet(MEDIA_ARTIST, track?.artist.orEmpty().trim().take(512), changed)
        carSet(MEDIA_ALBUM, track?.album.orEmpty().trim().take(512), changed)
        val cover = artwork?.takeIf { track?.artworkFileTransferId != null && it.size in 1..MAX_COVER_BYTES }
            ?: EMPTY_ARTWORK
        val previous = values[MEDIA_ARTWORK] as? ByteArray
        if (cover !== previous && !cover.contentEquals(previous)) carSet(MEDIA_ARTWORK, cover, changed)
        val playing = track != null && track.status != Iap2PlaybackStatus.PAUSED
        carSet(PLAYBACK_STATE, if (playing) 1L else 0L, changed)
        if (changed.isNotEmpty()) {
            push(changed)
            log("[cpVehicle] media track=${track != null} playing=$playing cover=${cover.isNotEmpty()} changed=${changed.size}")
        }
    }

    @Synchronized
    internal fun refreshPage(page: UltraThemeRuntime.NativePage) {
        val ids = when (page) {
            UltraThemeRuntime.NativePage.MEDIA -> listOf(MEDIA_DISABLED) + (MEDIA_SOURCE..PLAYBACK_STATE)
            UltraThemeRuntime.NativePage.TIRES -> (0..3).flatMap { wheel ->
                val pressure = tirePressureIid(wheel)
                listOf(pressure + 1, pressure + 3, pressure, pressure + 2)
            }
        }
        val subscribed = ids.filter { iid -> channels.values.any { iid in it.subscribed } }
        val held = subscribed.mapNotNull { iid -> values[iid]?.let { iid to it } }
        if (held.isNotEmpty()) push(held)
        val tires = if (page == UltraThemeRuntime.NativePage.TIRES) tireSummary(subscribed) else ""
        log("[cpVehicle] page=$page subscribed=${subscribed.size} available=${held.size}$tires")
    }

    private fun tireSummary(ids: Collection<Long>): String {
        val wheels = (0..3).map(::tirePressureIid)
        return " kpaReady=${wheels.count { it in values }}/4 kpaSubscribed=${wheels.count { it in ids }}/4" +
            " positions=${wheels.count { it + 1 in ids }}/4 sensors=${wheels.count { it + 3 in ids }}/4"
    }

    // ---------------------------------------------------------------- telemetry

    /** Applies a fresh vehicle snapshot and pushes the changed, phone-followed values. */
    @Synchronized
    fun onTelemetry(s: ClusterTelemetrySnapshot) {
        val changed = ArrayList<Pair<Long, Any?>>()
        if (s.speedKmh == null) {
            invalidate(SPEED, changed)
            invalidate(SPEED + 1, changed)
        }
        if (s.gear !in VALID_GEARS) invalidate(TRANSMISSION, changed)
        if (s.socPercent == null) {
            invalidate(BATTERY_LEVEL, changed)
            invalidate(BATTERY_LEVEL + 2, changed)
        }
        if (s.powerKw == null) invalidate(ENGINE_POWER, changed)
        if (s.odoKm == null) {
            invalidate(ODO_KM, changed)
            invalidate(ODO_KM + 1, changed)
        }
        s.speedKmh?.let { kph ->
            val clamped = kph.coerceIn(0, 300)
            carSet(SPEED, clamped.toLong(), changed)
            carSet(SPEED + 1, Math.round(clamped / KM_PER_MILE), changed)
        }
        s.gear?.let { gear ->
            val letter = when (gear) {
                "P" -> 80L; "R" -> 82L; "N" -> 78L; "D" -> 68L; else -> null
            }
            if (letter != null) {
                carSet(TRANSMISSION, letter, changed)
                carSet(TRANSMISSION + 1, 0L, changed)
            }
        }
        s.socPercent?.let { pct ->
            val level = pct.coerceIn(0, 100).toLong()
            carSet(BATTERY_LEVEL, level, changed)
            carSet(BATTERY_LEVEL + 2, levelState(level.toDouble()), changed)
        }
        fun reading(iid: Long, value: Any?) {
            if (value == null) invalidate(iid, changed) else carSet(iid, value, changed)
        }
        fun range(iid: Long, km: Int?) {
            reading(iid, km?.toLong())
            reading(iid + 1, km?.let { Math.round(it / KM_PER_MILE) })
            carSet(iid + 2, km == null, changed)
        }
        val remaining = s.combinedRangeKm?.takeIf { it >= 0 }
        range(TRIP_RANGE_KM, remaining)
        range(BATTERY_RANGE_KM, s.evRangeKm?.takeIf { it >= 0 })
        range(FUEL_RANGE_KM, s.fuelRangeKm?.takeIf { it >= 0 })
        s.powerKw?.let { kw ->
            val clamped = kw.coerceIn(-1000, 1000).toDouble()
            carSet(ENGINE_POWER, clamped, changed)
        }
        val mode = when (s.driveMode) {
            "E" -> 0L to "经济"
            "e", "EP" -> 0L to "经济+"
            "N", "n" -> 1L to "标准"
            "S", "s" -> 2L to "运动"
            "P" -> 3L to "个性化"
            else -> null
        }
        reading(DRIVE_MODE, mode?.first)
        carSet(DRIVE_MODE + 2, mode == null, changed)
        s.odoKm?.let { odo ->
            val k = odo.coerceAtLeast(0)
            carSet(ODO_KM, k, changed)
            carSet(ODO_KM + 1, Math.round(k / KM_PER_MILE), changed)
        }
        s.charging?.let { charging ->
            // A boolean charge flag carries no power value; only log transitions (the vehicle
            // does not expose charge power in the current 10021 state).
            if (charging != lastCharging) {
                lastCharging = charging
                log("[cpVehicle] charging status changed")
            }
        }
        for (n in 0..3) {
            val iid = tirePressureIid(n)
            val pressure = s.tireKpa?.getOrNull(n)?.takeIf { it in 1..1000 }
            // 单轮未更新时撤回旧读数。原厂告警码 1..7 并不是 Apple 的压力枚举。
            carSet(iid + 3, if (pressure == null) TIRE_SENSOR_WAITING else TIRE_SENSOR_ACTIVE, changed)
            if (pressure != null) carSet(iid, pressure.toLong(), changed)
            else invalidate(iid, changed)
        }
        val body = s.carBodyWord?.takeIf { it in 0..0xffff }
        val doors = body?.let { it and 0x0f != 0 }
        val hood = s.hoodOpen
        val tailgate = s.tailgateOpen
        for (n in 0..3) reading(closureLatchIid(n), body?.let { it and (1 shl n) == 0 })
        reading(closureLatchIid(4), hood?.not())
        reading(closureLatchIid(5), tailgate?.not())
        reading(TURN_LEFT, s.leftTurnOn?.let { if (it) 1L else 0L })
        reading(TURN_RIGHT, s.rightTurnOn?.let { if (it) 1L else 0L })
        if (use985VehicleLayout) {
            val soc = s.socPercent?.takeIf { it in 0..100 }
            // 充电枪并进动力电池：充电中/已连接才追加，未连接不占字。
            val plug = when {
                s.charging == true -> "充电中"
                s.pluggedIn == true -> "已连接"
                else -> null
            }
            val socText = when {
                soc != null && plug != null -> "$soc% · $plug"
                soc != null -> "$soc%"
                plug != null -> plug
                else -> NO_READING
            }
            val socCard = soc?.let { "$it%" } ?: NO_READING
            val rangeText = remaining?.let { "$it km" } ?: NO_READING
            val driveText = mode?.second ?: NO_READING
            carSet(SETTING_SOC, socText, changed)
            carSet(SETTING_RANGE, rangeText, changed)
            carSet(SETTING_DRIVE_MODE, driveText, changed)
            // 顶层卡片与普通行用同一份快照、同一次收集推送。
            if (PROMINENCE_RANGE) carSet(PROMI_RANGE, prominenceValue(6L, 10L, "续航", rangeText), changed)
            if (PROMINENCE_BATTERY) carSet(PROMI_BATTERY, prominenceValue(7L, 20L, "电量", socCard), changed)
            if (PROMINENCE_DRIVE) carSet(PROMI_DRIVE, prominenceValue(9L, 30L, "模式", driveText), changed)
            val closures = if (s.openDoors.isNotEmpty()) s.openDoors.joinToString("、", postfix = "开")
                else switchSummary("车门" to doors, "前机盖" to hood, "尾门" to tailgate)
            carSet(SETTING_CLOSURES, closures, changed)
            carSet(SETTING_EV_RANGE, s.evRangeKm?.takeIf { it >= 0 }?.let { "$it km" } ?: NO_READING, changed)
            carSet(SETTING_FUEL_RANGE, s.fuelRangeKm?.takeIf { it >= 0 }?.let { "$it km" } ?: NO_READING, changed)
            carSet(SETTING_ODOMETER, s.odoKm?.takeIf { it >= 0 }?.let { "$it km" } ?: NO_READING, changed)
            fun axle(first: Int): String {
                fun tire(index: Int): String? {
                    val kpa = s.tireKpa?.getOrNull(index)?.takeIf { it in 1..1000 } ?: return null
                    val t = s.tireTempC?.getOrNull(index)?.takeIf { it in -50..150 }
                    return if (t == null) "$kpa kPa" else "$kpa kPa · $t℃"
                }
                val left = tire(first)
                val right = tire(first + 1)
                return if (left == null && right == null) NO_READING else "${left ?: "—"} / ${right ?: "—"}"
            }
            carSet(SETTING_FRONT_TIRES, axle(0), changed)
            carSet(SETTING_REAR_TIRES, axle(2), changed)
        }
        val proximity = if (s.rearCollision == true) 1L else 0L
        carSet(PROXIMITY_REAR_LEFT, proximity, changed)
        carSet(PROXIMITY_REAR_RIGHT, proximity, changed)
        // 基座显示码：1 蓝色、2 灰色；缺信号时不得继续上报上次激活的目标速度。
        val target = s.cruiseSetKmh?.takeIf { it in 1..MAX_KPH && s.adasAccState != 0 }
        val cruiseState = when {
            s.adasAccState == 0 -> CRUISE_OFF
            target == null -> CRUISE_UNAVAILABLE
            s.adasAccState == 1 -> CRUISE_ACTIVE
            s.adasAccState == 2 -> CRUISE_READY
            else -> CRUISE_UNAVAILABLE
        }
        carSet(TARGET_SPEED_KMH, target?.toLong() ?: 0L, changed)
        carSet(TARGET_SPEED_KMH + 1, target?.let { Math.round(it / KM_PER_MILE) } ?: 0L, changed)
        carSet(TARGET_SPEED_STATE, cruiseState, changed)
        val doorOpen = doors == true || hood == true || tailgate == true || s.doorsOpen == true
        val tireWarning = s.tireAlert?.any { it in 1..7 } == true ||
            s.tireKpa?.any { it in 1..199 || it in 296..1000 } == true
        val popover = when {
            doorOpen -> BODY_POPOVER
            tireWarning -> TIRES_POPOVER
            s.charging == true -> CHARGING_POPOVER
            else -> ""
        }
        if (popover != lastPopover) {
            lastPopover = popover
            log("[cpVehicle] popover changed")
            // Request content in the cluster's Zone1 plus its dynamic-content popover element.
            carSet(CONTENT_ZONE1_URL, popover, changed)
            carSet(CONTENT_ZONE1_ON, popover.isNotEmpty(), changed)
            carSet(POPOVER_ZONE1_URL, popover, changed)
        }
        val reader = climateReader
        applyClimate(if (reader != null) reader() else s.climate, changed)

        // Native cluster notice: ADAS warnings take precedence over general faults. The theme's
        // temporary-content slot is opened together with the notice fields, exactly like LIVI's
        // show_notice(); clearing the source text closes it again.
        val noticeText = s.adasPopupText ?: s.faultPopupText
        val noticeId = when {
            s.adasPopupText != null -> s.adasPopupId?.let { "adas-$it" } ?: "adas"
            else -> s.faultPopupId?.let { "fault-$it" } ?: "fault"
        }
        if (noticeText != lastNoticeText || (noticeText != null && noticeId != lastNoticeId)) {
            lastNoticeText = noticeText
            lastNoticeId = if (noticeText != null) noticeId else null
            if (noticeText == null) {
                carSet(NOTICE_LABEL, null, changed)
                carSet(NOTICE_DESCRIPTION, null, changed)
                carSet(NOTICE_ID, null, changed)
                carSet(TEMP_ZONE1_URL, NOTICE_URL, changed)
                carSet(TEMP_ZONE1_ON, false, changed)
                log("[cpVehicle] car closes the notification")
            } else {
                carSet(NOTICE_LABEL, if (s.adasPopupText != null) "驾驶辅助" else "车辆提示", changed)
                carSet(NOTICE_DESCRIPTION, noticeText, changed)
                carSet(NOTICE_ID, noticeId, changed)
                carSet(NOTICE_SYMBOL, mapOf("name" to "exclamationmark.triangle.fill", "color" to 0), changed)
                carSet(NOTICE_BUTTON, mapOf("contentURLAction" to "", "type" to 1), changed)
                carSet(NOTICE_BUTTON_STATE, 0L, changed)
                carSet(TEMP_ZONE1_URL, NOTICE_URL, changed)
                carSet(TEMP_ZONE1_ON, true, changed)
                log("[cpVehicle] car shows the notification")
            }
        }
        if (changed.isNotEmpty()) push(changed)
    }

    /** 有开启项就列出开启项；仅部分信号可知时，不能笼统报全部关闭。 */
    private fun switchSummary(vararg signals: Pair<String, Boolean?>): String {
        val active = signals.filter { it.second == true }
        if (active.isNotEmpty()) return active.joinToString("、") { it.first } + "开"
        if (signals.all { it.second == false }) return "全部关闭"
        return signals.filter { it.second == false }.joinToString("、") { it.first + "关" }.ifEmpty { NO_READING }
    }

    private fun applyClimate(c: ClusterClimate?, changed: MutableList<Pair<Long, Any?>>) {
        fun climate(iid: Long, value: Any?) {
            // 目标温度只升不撤：没有新读数就保持最后一次确认值，绝不写空。
            if (value == null) {
                if (iid !in TEMPERATURE_HOLD) invalidate(iid, changed)
            } else carSet(iid, value, changed)
        }
        val before = changed.size
        if (c == null || c.hvacOn == false || c.fanDirection != climateState?.fanDirection) ventStep = null
        climateState = c
        // IHvac 没有这两项；仅凭通用快照中某个布尔值，不能向手机添加原厂扩展服务。
        climate(AUTO_CLIMATE, c?.takeIf { it.autoEnableSupported }?.autoClimateOn)
        // 本车写过一次属性后就读不回来；后除霜用最后一次请求值占位，保证手机上有这个控件。
        // 请求占位只在确认窗口内有效：超时不确认就必须撤值，不能无限期把请求当车况。
        val rearValue = c?.rearDefrostOn ?: commanding(rearDefrostCommanded, rearDefrostAtNs)
        climate(REAR_DEFROST, if (c?.rearDefrostWritable == true) rearValue?.let { if (it) 1L else 0L } else null)
        val fan = HvacCommand.fanLevel(c?.fanLevel)
        // 目标温度是单温区唯一来源：新读数优先，读回 null 不撤值（invalidate 也是先删值再判断，
        // 所以只在 climate() 里对这两个 IID 直接短路保护）。
        val target = HvacCommand.temperatureC(c?.targetTemperatureC)?.also { lastTargetC = it } ?: lastTargetC
        climate(HVAC_ON, c?.hvacOn)
        climate(COMPRESSOR, c?.compressorOn)
        // MAX A/C、MAX 除霜读不到时用最后一次请求值占位，保证手机上这两个控件存在。
        climate(MAX_DEFROST, if (c?.maxDefrostWritable == true) c?.maxDefrostOn ?: commanding(maxDefrostCommanded, maxDefrostAtNs) else null)
        climate(DRIVER_TEMPERATURE_ON, c?.hvacOn)
        climate(DRIVER_TARGET_TEMP, target)
        // 单温区：副驾显示同一个目标。本车没有座舱实测温度传感器，521/535 整条不声明。
        climate(PASSENGER_TEMPERATURE_ON, c?.hvacOn)
        climate(PASSENGER_TARGET_TEMP, target)
        climate(FAN_ON, if (c?.hvacOn == false) false else fan?.let { it > 0 })
        climate(FAN_LEVEL, fan?.toLong())
        // 回读是唯一真相：风向未知（0/5/9）时三个风口一起撤值，不沿用上次的展开结果。
        ventBits = openVents?.toMutableSet()
        val vents = ventBits
        for (iid in VENT_IIDS) climate(iid, vents?.contains(iid))
        climate(RECIRCULATION, c?.recirculationOn)
        climate(FRONT_DEFROST, c?.frontDefrostOn?.let { if (it) 1L else 0L })
        if (use985VehicleLayout && (changed.size != before || channels.isEmpty())) {
            // 空调行合并了 A/C 与送风：温度永远排第一，除霜/AUTO/风量只在温度之后附一项。
            // 实车吹风挡时 hvacOn=1 且 frontDefrost=1，旧写法会把 25.5℃ 与风量整句吞掉。
            val summary = when {
                c?.hvacOn != true -> if (c?.hvacOn == false) "已关闭" else NO_READING
                target == null -> if (c.frontDefrostOn == true) "除霜" else "已开启"
                c.frontDefrostOn == true -> "${target}℃ · 除霜"
                c.autoClimateOn == true -> "${target}℃ · AUTO"
                fan != null -> "${target}℃ · $fan 档"
                else -> "${target}℃"
            }
            carSet(SETTING_CLIMATE, summary, changed)
        }
        if (changed.size != before) {
            val available = CLIMATE_READINGS.filter { it in values }
            val subscribed = available.count { iid -> channels.values.any { iid in it.subscribed } }
            log("[cpVehicle] HVAC readback hvacAvailable=${available.size} subscribed=$subscribed " +
                "hasPower=${HVAC_ON in values} hasAc=${COMPRESSOR in values} hasTemperature=${DRIVER_TARGET_TEMP in values} " +
                "hasFan=${FAN_LEVEL in values} acWritable=${climateWritable(COMPRESSOR)} " +
                "hasAuto=${AUTO_CLIMATE in values} rearWritable=${climateWritable(REAR_DEFROST)} " +
                "rearProvisional=${rearDefrostCommanded}")
        }
    }

    /** 写入受理后的占位值只在确认窗口内有效，过期按无读数处理。 */
    private fun commanding(value: Boolean?, atNs: Long): Boolean? =
        value?.takeIf { System.nanoTime() - atNs in 0L until 3_000_000_000L }

    private fun levelState(pct: Double): Long = when {
        pct <= 5.0 -> 2L
        pct <= LOW_FUEL_PCT -> 1L
        else -> 0L
    }

    /** ProminenceInfo 的五字段字典：color/prominenceLevel/sortOrder/label/value，必须整字典下发。 */
    private fun prominenceValue(
        color: Long, order: Long, label: String, value: String, level: Long = 1L,
    ): Map<String, Any?> = linkedMapOf(
        "color" to color,
        "prominenceLevel" to level,
        "sortOrder" to order,
        "userVisibleLabel" to label,
        "userVisibleValue" to value,
    )

    private fun carSet(iid: Long, value: Any?, changed: MutableList<Pair<Long, Any?>>) {
        if (values[iid] == value || iid !in characteristics) return
        values[iid] = value
        if (channels.isNotEmpty()) changed.add(iid to value)
    }

    /** 失效的动态读数撤回，不再把上次请求或缓存值当作车辆状态。 */
    private fun invalidate(iid: Long, changed: MutableList<Pair<Long, Any?>>) {
        // 目标温度不撤值：本仓库是先删值再判 invalidable，不声明 supportsInvalid 也保不住本地值。
        if (iid in TEMPERATURE_HOLD) return
        if (values.remove(iid) != null && channels.isNotEmpty() && characteristics[iid]?.invalidable == true) {
            changed.add(iid to null)
        }
    }

    @Synchronized
    fun setSender(lane: String, sender: ((ByteArray) -> Boolean)?) {
        if (lane != LANE_HIGH && lane != LANE_NORMAL) return
        val previous = channels.remove(lane)
        if (previous != null && previous.token == null && previous.send !== sender &&
            channels.values.none { it.token == null }) {
            standalone.clear()
        }
        if (sender != null) channels[lane] = Channel(lane, null, sender, standalone)
    }

    @Synchronized
    internal fun bindSender(lane: String, token: Any, sender: (ByteArray) -> Boolean) {
        val subscribed = channels[lane]?.takeIf { it.token === token }?.subscribed ?: HashSet<Long>()
        channels[lane] = Channel(lane, token, sender, subscribed)
    }

    @Synchronized
    fun clearSenders() {
        ventStep = null
        channels.clear()
        standalone.clear()
    }

    private fun updateNotify(changed: List<Pair<Long, Any?>>): ByteArray =
        wrap(Opack.dict("command" to "updateNotify", "values" to Opack.intDict(changed)))

    /** Batch once per destination. A write's local notification follows its acknowledgement. */
    private fun push(changed: List<Pair<Long, Any?>>, replyTo: Channel? = null): ByteArray? {
        val batches = linkedMapOf<Channel, MutableList<Pair<Long, Any?>>>()
        for (change in changed) {
            val iid = change.first
            val high = channels[LANE_HIGH]?.takeIf { iid in it.subscribed }
            val normal = channels[LANE_NORMAL]?.takeIf { iid in it.subscribed }
            val target = if (characteristics[iid]?.priority == HIGH_PRIORITY) high ?: normal else normal ?: high
            if (target != null) batches.getOrPut(target) { ArrayList() }.add(change)
        }
        var local: ByteArray? = null
        for ((target, batch) in batches) {
            val frame = updateNotify(batch)
            if (target === replyTo) local = frame else target.send(frame)
        }
        return local
    }

    // ---------------------------------------------------------------- protocol

    fun handle(message: ByteArray): List<ByteArray> = handleMessage(null, message)

    internal fun handle(lane: String, token: Any, message: ByteArray): List<ByteArray> {
        val channel = synchronized(this) { channels[lane]?.takeIf { it.token === token } } ?: return emptyList()
        return handleMessage(channel, message)
    }

    private fun current(channel: Channel?): Boolean = channel == null || channels[channel.lane] === channel

    private fun handleMessage(channel: Channel?, message: ByteArray): List<ByteArray> {
        val outer = Opack.decode(message)
        if (outer == null) {
            log("[cpVehicle] drop undecodable ${message.size}B message")
            return emptyList()
        }
        if (outer.get("pluginID")?.asInt() != PLUGIN_ID) {
            log("[cpVehicle] drop plugin=${outer.get("pluginID")?.asInt()} size=${message.size}")
            return emptyList()
        }
        val inner = outer.get("pluginData")?.asData()?.let { Opack.decode(it) }
        if (inner == null) {
            log("[cpVehicle] drop unreadable pluginData size=${message.size}")
            return emptyList()
        }
        val transaction = inner.get("transactionID")
        val command = inner.get("command")?.asStr() ?: return emptyList()
        log("[cpVehicle] rx lane=${channel?.lane ?: "standalone"} command=$command size=${message.size}")
        if (command == "writeRequest") return write(channel, inner.get("values"), transaction)
        return respond(channel, command, inner, transaction)
    }

    @Synchronized
    private fun respond(channel: Channel?, command: String, inner: OVal, transaction: OVal?): List<ByteArray> {
        if (!current(channel)) return emptyList()
        if (command == "registerRequest" || command == "readRequest") refreshClimate()
        return when (command) {
            "configRequest" -> {
                log("[cpVehicle] phone reads the vehicle description")
                val answer = OVal.Dict(
                    listOf(
                        OVal.Str("command") to OVal.Str("configResponse"),
                        OVal.Str("transactionID") to (transaction ?: OVal.Null),
                        OVal.Str("values") to OVal.Dict(listOf(OVal.Str("accessories") to accessoryList())),
                    ),
                )
                val encoded = wrap(answer)
                log("[cpVehicle] configResponse ${encoded.size}B")
                listOf(encoded)
            }
            "registerRequest", "unregisterRequest" -> {
                val subscribe = command == "registerRequest"
                listOf(wrap(follow(channel, inner.get("values"), transaction, subscribe)))
            }
            "readRequest" -> {
                val iids = inner.get("values")?.asArr()?.mapNotNull { it.asInt() } ?: emptyList()
                listOf(wrap(read(iids, transaction)))
            }
            "controlRequest" -> {
                val answer = OVal.Dict(
                    listOf(
                        OVal.Str("command") to OVal.Str("controlResponse"),
                        OVal.Str("transactionID") to (transaction ?: OVal.Null),
                    ),
                )
                listOf(wrap(answer))
            }
            else -> {
                log("[cpVehicle] phone sent $command, not handled")
                emptyList()
            }
        }
    }

    // 原生气候应用会在车况就绪前注册。支持失效值的空调项缺读数时用 OPACK null，
    // 与 updateNotify 的撤回一致；不能对已支持的项目返回和未知 IID 相同的错误。
    private fun readField(iid: Long, held: MutableList<Pair<Long, Any?>>, missing: MutableList<Pair<Long, Any?>>) {
        // 目标温度不声明 supportsInvalid，但同样允许「已注册、暂无读数」，否则手机上温度控件会先被判无值。
        val pendingClimate = vehicleControl != null && iid in CLIMATE_READINGS &&
            (characteristics[iid]?.invalidable == true || iid in TEMPERATURE_HOLD)
        if (visible(iid) && (iid in values || pendingClimate)) held.add(iid to values[iid]) else missing.add(iid to NO_VALUE)
    }

    private fun follow(channel: Channel?, node: OVal?, transaction: OVal?, subscribe: Boolean): OVal.Dict {
        val subscribed = channel?.subscribed ?: standalone
        val items = node?.asArr().orEmpty()
        // Only an explicit wildcard means all. Missing, empty or malformed values must not expand.
        val iids = if (node?.asStr() == "*" || items.singleOrNull()?.asStr() == "*") {
            if (subscribe) characteristics.keys.filter(::visible) else characteristics.keys
        } else {
            items.mapNotNullTo(linkedSetOf<Long>()) { it.asInt() }
        }
        // 手机注册常早于首次气候采样：订阅空调项前强制拉一次回读，否则 520/534 没有 initialValue，
        // Apple 侧会判定该温区无值而不渲染。
        if (subscribe && (iids.any { it in CLIMATE_READINGS } || node?.asStr() == "*")) {
            runCatching { refreshClimate() }
        }
        val held = ArrayList<Pair<Long, Any?>>()
        val missing = ArrayList<Pair<Long, Any?>>()
        for (iid in iids) {
            when {
                iid !in characteristics || (subscribe && !visible(iid)) -> missing.add(iid to NO_VALUE)
                !subscribe -> subscribed.remove(iid)
                else -> {
                    // A known but temporarily unavailable reading must still receive future updates.
                    subscribed.add(iid)
                    readField(iid, held, missing)
                }
            }
        }
        val response = if (subscribe) "registerResponse" else "unregisterResponse"
        // 分区渲染排查：手机实际订阅了哪些温区/风口 iid，哪些被拒（不在 values 或不可见）。
        val climateSubs = subscribed.filter { it in 512L..600L }.sorted()
        val climateMissing = missing.map { it.first }.filter { it in 512L..600L }.sorted()
        log("[cpVehicle] climate subs=$climateSubs valued=${climateSubs.filter { it in values }} missing=$climateMissing")
        log("[cpVehicle] $response lane=${channel?.lane ?: "standalone"} requested=${iids.size} subscribed=${subscribed.size} " +
            "media=${subscribed.count { it == MEDIA_DISABLED || it in MEDIA_SOURCE..PLAYBACK_STATE }} " +
            "tires=${subscribed.count { it in TIRES + 2..TIRES + 20 }} hvac=${subscribed.count { it in CLIMATE_READINGS }} " +
            "hvacAvailable=${subscribed.count { it in CLIMATE_READINGS && it in values }}${tireSummary(subscribed)}")
        val answer = ArrayList<Pair<OVal, OVal>>()
        answer.add(OVal.Str("command") to OVal.Str(response))
        answer.add(OVal.Str("transactionID") to (transaction ?: OVal.Null))
        if (subscribe) answer.add(OVal.Str("values") to Opack.intDict(held))
        if (missing.isNotEmpty()) answer.add(OVal.Str("errors") to Opack.intDict(missing))
        return OVal.Dict(answer)
    }

    private fun read(iids: List<Long>, transaction: OVal?): OVal.Dict {
        val held = ArrayList<Pair<Long, Any?>>()
        val missing = ArrayList<Pair<Long, Any?>>()
        for (iid in iids) readField(iid, held, missing)
        val answer = ArrayList<Pair<OVal, OVal>>()
        answer.add(OVal.Str("command") to OVal.Str("readResponse"))
        answer.add(OVal.Str("transactionID") to (transaction ?: OVal.Null))
        if (held.isNotEmpty()) answer.add(OVal.Str("values") to Opack.intDict(held))
        if (missing.isNotEmpty()) answer.add(OVal.Str("errors") to Opack.intDict(missing))
        return OVal.Dict(answer)
    }

    private val controlLock = Any()

    private fun write(channel: Channel?, valuesNode: OVal?, transaction: OVal?): List<ByteArray> {
        val fields = valuesNode?.asDict().orEmpty()
        val controls = fields.filter { it.first.asInt() in CLIMATE_READINGS }
        val results = ArrayList<Pair<Long, Any?>>()
        if (controls.isNotEmpty()) synchronized(controlLock) {
            // 仅发送有明确原车映射的目标；同一请求内去重，不在遥测锁内等待车端。
            val attempts = mutableMapOf<HvacCommand, Boolean>()
            // 三个出风口共用一个原车目标，归入同一组（null），其余仍按各自 IID 处理。
            val grouped = controls.groupBy { entry -> requireNotNull(entry.first.asInt()).takeUnless { it in VENT_IIDS } }
            for ((iid, entries) in grouped) {
                val targets = entries.associate { requireNotNull(it.first.asInt()) to it.second }
                val control = vehicleControl
                val (writable, plan, directionBefore) = synchronized(this) {
                    if (!current(channel)) return emptyList()
                    if (iid == null || iid in PROPERTY_CONTROLS) refreshClimate()
                    val decision = if (iid == null) directionCommand(targets, channel)
                    else ControlPlan(climateCommand(iid, targets.getValue(iid)))
                    Triple(targets.keys.all(::climateWritable), decision, climateState?.fanDirection)
                }
                val command = plan.command
                val reason = when {
                    transaction !is OVal.Num -> "invalid-transaction"
                    entries.size != targets.size -> "duplicate"
                    control == null -> "no-controller"
                    !writable -> "read-only"
                    plan.settled || plan.pending -> "accepted"
                    command == null -> "unsupported-value"
                    attempts.getOrPut(command) {
                        runCatching { control(command) }.getOrDefault(false)
                    } -> "accepted"
                    else -> "not-accepted"
                }
                val accepted = reason == "accepted"
                if (accepted && command is HvacCommand.RearDefrost) {
                    // 原车状态读不回来时，用最后一次请求值短期占位并立即回推，手机上控件不会消失。
                    rearDefrostCommanded = command.on
                    rearDefrostAtNs = System.nanoTime()
                    refreshClimate()
                }
                if (accepted && command is HvacCommand.MaxDefrost) {
                    maxDefrostCommanded = command.on
                    maxDefrostAtNs = System.nanoTime()
                    refreshClimate()
                }
                if (iid == null) synchronized(this) {
                    if (current(channel) && vehicleControl === control) {
                        ventStep = if (accepted && command is HvacCommand.Direction &&
                            climateState?.fanDirection == directionBefore && climateState?.hvacOn == true
                        ) VentStep(channel, command.mode, System.nanoTime()) else null
                    }
                }
                // writeResponse.errors 是每个 IID 的结果表。0 只确认已受理，不更新车辆读数。
                for (id in targets.keys) {
                    log("[cpVehicle] HVAC iid=$id accepted=$accepted reason=$reason")
                    results.add(id to if (accepted) WRITTEN else NO_VALUE)
                }
            }
        }
        return finishWrite(channel, fields, transaction, results)
    }

    @Synchronized
    private fun finishWrite(
        channel: Channel?, fields: List<Pair<OVal, OVal>>, transaction: OVal?, results: MutableList<Pair<Long, Any?>>,
    ): List<ByteArray> {
        if (!current(channel)) return emptyList()
        val changed = ArrayList<Pair<Long, Any?>>()
        for ((key, v) in fields) {
            val iid = key.asInt() ?: continue
            // 手机写的是目标值，不能作为回读，也不能提前发 updateNotify。
            if (iid in CLIMATE_READINGS) continue
            val c = characteristics[iid]
            if (c == null || c.owner == Owner.CAR) {
                results.add(iid to NO_VALUE)
                continue
            }
            results.add(iid to WRITTEN)
            val newValue = fromOVal(v)
            val before = values.put(iid, newValue)
            if (before != newValue && (channel != null || iid in standalone)) changed.add(iid to newValue)
            log("[cpVehicle] phone wrote ${c.name}")
        }
        val answer = OVal.Dict(
            listOf(
                OVal.Str("command") to OVal.Str("writeResponse"),
                OVal.Str("transactionID") to (transaction ?: OVal.Null),
                OVal.Str("errors") to Opack.intDict(results),
            ),
        )
        val out = arrayListOf(wrap(answer))
        if (changed.isNotEmpty()) {
            val local = if (channel == null) updateNotify(changed) else push(changed, channel)
            if (local != null) out.add(local)
        }
        return out
    }

    private fun climateWritable(iid: Long): Boolean {
        if (vehicleControl == null || iid !in characteristics) return false
        return when (iid) {
            COMPRESSOR -> climateState?.supports(HvacCommand.Compressor(true)) == true
            REAR_DEFROST -> climateState?.supports(HvacCommand.RearDefrost(true)) == true
            MAX_DEFROST -> climateState?.supports(HvacCommand.MaxDefrost(true)) == true
            AUTO_CLIMATE -> climateState?.supports(HvacCommand.EnableAuto) == true
            // 服务在握手时就要存在；风向 0/5 时没有可拆分的三路状态，仍可明确选一个模式。
            in VENT_IIDS -> true
            else -> iid in OEM_WRITABLE
        }
    }

    private fun visible(iid: Long) = when (iid) {
        // AUTO 与后除霜始终上报，手机上才有这两个控件；没有读数时只显示控件不显示状态。
        in UPPER_VENT..(LOWER_VENT + 3) -> vehicleControl != null || UPPER_VENT in values
        else -> true
    }

    /** CAF BOOL 允许真正的布尔值或整数 0/1；不可将任意非零数、浮点或字符串转为开。 */
    private fun OVal.switchValue(): Boolean? = asBool() ?: when (asInt()) {
        0L -> false
        1L -> true
        else -> null
    }

    /** 一次写请求的结论：要下发的命令、真实回读已满足（settled）、窗口内重复（pending）——非法时全为空。 */
    private class ControlPlan(
        val command: HvacCommand?,
        val settled: Boolean = false,
        val pending: Boolean = false,
    )

    private fun directionCommand(targets: Map<Long, OVal>, channel: Channel?): ControlPlan {
        val climate = climateState ?: return ControlPlan(null)
        val requested = targets.mapValues { (_, value) -> value.switchValue() ?: return ControlPlan(null) }
        // 750ms 内的连续连点合并；过期后回到回读基线，不沿用未经确认的请求值。
        val step = ventStep?.takeIf { it.channel === channel && System.nanoTime() - it.atNs in 0L until 750_000_000L }
        val base = (step?.let { DIRECTION_VENTS[it.mode] } ?: ventBits).orEmpty()
        // 从未回读到风向时，只有空调确实开着且本次是「打开某个风口」才允许建立基线。
        if (base.isEmpty() && (climate.hvacOn != true || true !in requested.values)) return ControlPlan(null)
        // 手机是三个独立出风口，原车只有互斥枚举：先严格满足本次写到的每一位，
        // 再在剩下的合法模式里挑与当前差异最小的一条（12 种单击转换逐条对应）。
        val best = DIRECTION_VENTS.entries
            .filter { (_, set) -> requested.all { (iid, on) -> (iid in set) == on } }
            .minByOrNull { (_, set) -> (set - base).size + (base - set).size }
            ?: return ControlPlan(null)
        val size = (best.value - base).size + (base - best.value).size
        if (size == 0) {
            // 真实回读已经满足：按已受理回执，不重复下发。
            // 只在 750ms 未确认窗口里命中原请求：算 pending，不能给手机「已生效」的确认。
            return if (step == null) ControlPlan(null, settled = true) else ControlPlan(null, pending = true)
        }
        return ControlPlan(HvacCommand.Direction(best.key))
    }

    private fun climateCommand(iid: Long, value: OVal): HvacCommand? = when (iid) {
        HVAC_ON -> value.switchValue()?.let(HvacCommand::Power)
        COMPRESSOR -> value.switchValue()?.let(HvacCommand::Compressor)
        DRIVER_TARGET_TEMP, PASSENGER_TARGET_TEMP ->
            HvacCommand.temperatureC((value as? OVal.Real)?.value ?: value.asInt())
                ?.let(HvacCommand::Temperature)
        FAN_LEVEL -> HvacCommand.fanLevel(value.asInt())?.let(HvacCommand::Fan)
        RECIRCULATION -> value.switchValue()?.let(HvacCommand::Recirculation)
        AUTO_CLIMATE -> HvacCommand.EnableAuto.takeIf { value.switchValue() == true }
        MAX_DEFROST -> value.switchValue()?.let(HvacCommand::MaxDefrost)
        FRONT_DEFROST, REAR_DEFROST ->
            (value.asInt()?.takeIf { it == 0L || it == 1L } ?: value.switchValue()?.let { if (it) 1L else 0L })
                ?.let { if (iid == FRONT_DEFROST) HvacCommand.FrontDefrost(it == 1L) else HvacCommand.RearDefrost(it == 1L) }
        else -> null
    }

    private fun fromOVal(v: OVal): Any? = when (v) {
        OVal.Null -> null
        is OVal.Bool -> v.value
        is OVal.Num -> v.value
        is OVal.Real -> v.value
        is OVal.Str -> v.value
        is OVal.Data -> v.value
        is OVal.Arr -> v.items.mapNotNull { fromOVal(it) }
        is OVal.Dict -> v.entries.associate { it.first.toString() to fromOVal(it.second) }
    }

    private fun wrap(inner: OVal.Dict): ByteArray = Opack.encode(
        OVal.Dict(
            listOf(
                OVal.Str("pluginID") to OVal.Num(PLUGIN_ID),
                OVal.Str("pluginData") to OVal.Data(Opack.encode(inner)),
            ),
        ),
    )

    // ---------------------------------------------------------------- description

    private fun accessoryList(): OVal.Arr {
        refreshClimate()
        return OVal.Arr(accessories.map { a ->
            OVal.Dict(
                listOf(
                    OVal.Str("iid") to OVal.Num(a.iid),
                    OVal.Str("type") to OVal.Num(a.kind),
                    OVal.Str("version") to OVal.Str(ACCESSORY_VERSION),
                    OVal.Str("services") to OVal.Arr(
                        a.services.filter { visible(it.characteristics.first().iid) }.map { s ->
                            OVal.Dict(
                                listOf(
                                    OVal.Str("iid") to OVal.Num(s.iid),
                                    OVal.Str("type") to OVal.Num(s.kind),
                                    OVal.Str("characteristics") to OVal.Arr(
                                        s.characteristics.map { describe(it) },
                                    ),
                                ),
                            )
                        },
                    ),
                ),
            )
        })
    }

    private fun describe(c: Characteristic): OVal.Dict {
        val d = ArrayList<Pair<OVal, OVal>>()
        d.add(OVal.Str("iid") to OVal.Num(c.iid))
        d.add(OVal.Str("type") to OVal.Num(c.kind))
        d.add(OVal.Str("format") to OVal.Num(c.format.toLong()))
        d.add(OVal.Str("mutable") to OVal.Bool(c.mutable))
        val writable = if (c.iid in CLIMATE_READINGS) climateWritable(c.iid) else c.owner != Owner.CAR
        d.add(OVal.Str("writable") to OVal.Bool(writable))
        d.add(OVal.Str("oemWritable") to OVal.Bool(c.owner != Owner.PHONE))
        d.add(OVal.Str("priority") to OVal.Num(c.priority))
        c.range?.let { (min, max, step) ->
            fun number(n: Double): OVal = if (c.format == FLOAT) OVal.Real(n) else OVal.Num(n.toLong())
            d.add(OVal.Str("minimumValue") to number(min))
            d.add(OVal.Str("maximumValue") to number(max))
            d.add(OVal.Str("stepValue") to number(step))
        }
        if (c.format == STRING || c.format == DATA || c.format == DICT || c.format == ARRAY) {
            val length = if (c.iid == MEDIA_ARTWORK) MAX_COVER_BYTES.toLong() else MAX_LENGTH
            d.add(OVal.Str("maximumLength") to OVal.Num(length))
        }
        c.notifier?.let {
            d.add(OVal.Str("largePayload") to OVal.Bool(true))
            d.add(OVal.Str("iidNotifier") to OVal.Num(it))
        }
        if (c.iid in CLIMATE_READINGS && (writable || c.iid in PROPERTY_CONTROLS)) {
            d.add(OVal.Str("disabled") to OVal.Bool(!writable))
        }
        c.units?.let { d.add(OVal.Str("units") to OVal.Num(it)) }
        if (c.invalidable) d.add(OVal.Str("supportsInvalid") to OVal.Bool(true))
        // 手机可在注册前读取目录；动态值不能一直是启动时的占位值。
        val initial = if (c.invalidable || c.iid in TEMPERATURE_HOLD ||
            c.kind == TIRE_SENSOR_KIND || c.kind == SETTING_VALUE_KIND ||
            c.kind == HIDDEN_KIND || c.kind == PROMINENCE_KIND) values[c.iid] else c.initial
        initial?.let { d.add(OVal.Str("initialValue") to Opack.value(it)) }
        return OVal.Dict(d)
    }

    /** The vehicleStateProtocolInfo dictionary embedded in the /info plist. */
    @Synchronized
    fun infoPlist(): Map<String, Any?> = linkedMapOf(
        "protocolVersion" to PROTOCOL_VERSION,
        "pluginCount" to 1L,
        "pluginMapping" to linkedMapOf(PLUGIN to 0L),
        "pluginConfigs" to listOf(
            linkedMapOf(
                "name" to PLUGIN,
                "pluginID" to 0L,
                "accessories" to accessoryList().toPlistValue(),
            ),
        ),
    )

    @Synchronized
    fun diagnostics(): Map<String, Any?> {
        val byLane = channels.mapValues { it.value.subscribed.sorted() }
        val subscribed = (standalone + byLane.values.flatten()).sorted()
        return mapOf(
            "accessories" to accessories.size,
            "subscribedIds" to subscribed,
            "subscribedIdsByLane" to byLane,
            "characteristics" to characteristics.keys.count(::visible),
            "followed" to subscribed.size,
            "values" to values.keys.count(::visible),
            "senders" to channels.keys.toList(),
        )
    }

    // ---------------------------------------------------------------- catalog

    /** Diagnostic catalog: only speed, to test whether the phone accepts configResponse. */
    private fun minimalAccessories(): List<Accessory> = listOf(
        Accessory(
            3840, 0x09000001L, "vehicle motion",
            listOf(
                Service(
                    3841, 0x1A000009L,
                    listOf(
                        Characteristic(
                            iid = SPEED, kind = 0x30000046L, name = "speedKmh", format = UINT32,
                            owner = Owner.CAR, initial = 0L, range = Triple(0.0, 300.0, 1.0),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun buildAccessories(): List<Accessory> {
        fun car(
            iid: Long, kind: Long, name: String, format: Int, initial: Any?,
            range: Triple<Double, Double, Double>? = null,
            units: Long? = null,
            fixed: Boolean = false,
            upTo: Int? = null,
        ): Characteristic {
            val effectiveRange = when {
                upTo != null -> Triple(0.0, upTo.toDouble(), 1.0)
                range != null -> range
                format == UINT32 || format == UINT64 -> Triple(0.0, 4294967295.0, 1.0)
                else -> null
            }
            return Characteristic(
                iid = iid, kind = kind, name = name, format = format, owner = Owner.CAR,
                initial = initial, mutable = !fixed, range = effectiveRange, units = units,
                invalidable = iid in INVALIDABLE_READINGS,
            )
        }

        fun distance(serviceIid: Long, kind: Long, km: Long, hidden: Long?, names: List<String>): Service {
            val chars = ArrayList<Characteristic>()
            val initial = if (hidden == null) 0L else null
            chars.add(car(km, 0x3000004AL, names[0], UINT64, initial, units = KILOMETERS))
            chars.add(car(km + 1, 0x3000004BL, names[1], UINT64, initial, units = MILES))
            if (hidden != null) {
                chars.add(car(hidden, HIDDEN_KIND, names[2], BOOL, true))
            }
            return Service(serviceIid, kind, chars)
        }

        fun shared(
            iid: Long, kind: Long, name: String, format: Int, initial: Any?,
            invalidable: Boolean = false, range: Triple<Double, Double, Double>? = null,
        ): Characteristic =
            Characteristic(
                iid = iid, kind = kind, name = name, format = format, owner = Owner.SHARED,
                initial = initial, mutable = true, range = range, invalidable = invalidable,
            )

        /** ProminenceInfo：把设置项提升成车辆 App 顶层的原生卡片（DICT，五字段全量下发）。 */
        fun prominence(iid: Long, color: Long, order: Long, label: String, value: String, level: Long = 1L) =
            Characteristic(
                iid = iid, kind = PROMINENCE_KIND, name = "prominenceInfo", format = DICT,
                owner = Owner.CAR, initial = prominenceValue(color, order, label, value, level), mutable = true,
            )

        val list = ArrayList<Accessory>()

        // 占位座椅配件（只读、恒 0 档）：本车没有座椅加热，但为了把主驾卡片挤成参考实现
        // 的两列布局（出风口 2+1 折行）保留一个空竖条。随时可整体移除。
        list.add(
            Accessory(
                1024, 0x01500001L, "seats",
                listOf(
                    Service(1025, 0x22000001L, listOf(
                        car(1026, 0x31000021L, "driverSeatHeatingLevel", INT32, 0L, upTo = 2),
                        car(1027, 0x30000002L, "driverSeatHeatingOn", BOOL, false),
                        car(1028, 0x36000065L, "vehicleLayoutKey", STRING, "seat_front_left", fixed = true),
                    )),
                    Service(1029, 0x22000001L, listOf(
                        car(1030, 0x31000021L, "passengerSeatHeatingLevel", INT32, 0L, upTo = 2),
                        car(1031, 0x30000002L, "passengerSeatHeatingOn", BOOL, false),
                        car(1032, 0x36000065L, "vehicleLayoutKey", STRING, "seat_front_right", fixed = true),
                    )),
                ),
            ),
        )

        // vehicle resources
        list.add(
            Accessory(
                768, 0x01200002L, "vehicle resources",
                listOf(
                    Service(
                        769, 0x20000001L,
                        if (use985VehicleLayout) {
                            // 985 Extras 的四门五座资源键；vehicleLayout.json 提供四个 tire_* 的文字锚点。
                            // 不是车辆型号，不影响 Hub 对 F510C 的识别。
                            val resource = "DBX"
                            listOf(
                                car(771, 0x48000003L, "exteriorStyle", STRING, resource, fixed = true),
                                car(770, 0x48000004L, "interiorStyle", STRING, resource, fixed = true),
                                car(772, 0x48000005L, "vehicleLayout", STRING, resource, fixed = true),
                            )
                        } else listOf(car(770, 0x48000004L, "interiorStyle", STRING, "5Seater", fixed = true)),
                    ),
                ),
            ),
        )

        // trip computer
        list.add(
            Accessory(
                1792, 0x04000001L, "trip computer",
                listOf(
                    distance(
                        1793, 0x1A00000BL, 1794, 1796,
                        listOf("remainingRangeKm", "remainingRangeMiles", "remainingRangeHidden"),
                    ),
                    distance(
                        1797, 0x1A00000AL, 1798, null,
                        listOf("odometerKm", "odometerMiles", ""),
                    ),
                ),
            ),
        )

        // vehicle motion
        list.add(
            Accessory(
                3840, 0x09000001L, "vehicle motion",
                listOf(
                    Service(
                        3841, 0x1A000009L,
                        listOf(
                            car(SPEED, 0x30000046L, "speedKmh", UINT32, 0L, upTo = 300),
                            car(SPEED + 1, 0x30000047L, "speedMph", UINT32, 0L, upTo = MAX_MPH),
                            // F510C 电子限速 180：量程按 180 上报，原生表盘/刻度/横条才不会只用掉一半。
                            car(SPEED + 2, 0x30000048L, "speedMaxKmh", UINT32, 180L, upTo = 300, fixed = true),
                            // 英里量程跟随 180 km/h（112 mph），不再沿用 300 km/h 换算出的 186。
                            car(SPEED + 3, 0x30000049L, "speedMaxMph", UINT32, 112L, upTo = MAX_MPH, fixed = true),
                            car(SECONDARY_SPEED, 0x46000002L, "showSecondarySpeed", BOOL, false),
                        ),
                    ),
                ),
            ),
        )

        // drive state
        list.add(
            Accessory(
                5376, 0x09000003L, "drive state",
                listOf(
                    Service(
                        5377, 0x1A000003L,
                        listOf(
                            car(TRANSMISSION, 0x41000011L, "transmissionMode", UINT8, 0L, upTo = 255),
                            car(TRANSMISSION + 1, 0x41000012L, "gearPosition", UINT8, 0L, upTo = 10),
                        ),
                    ),
                    Service(
                        5380, 0x1A000007L,
                        listOf(
                            car(
                                GEAR_SHIFT, 0x41000016L, "gearShiftRecommendation", INT8, 0L,
                                range = Triple(-1.0, 1.0, 1.0),
                            ),
                        ),
                    ),
                    Service(
                        5382, 0x1A000008L,
                        listOf(
                            car(DRIVE_MODE, 0x30000038L, "currentIndex", UINT8, null, upTo = 3),
                            car(
                                DRIVE_MODE + 1, 0x30000037L, "identifiers", ARRAY,
                                listOf("eco", "comfort", "sport", "individual"), fixed = true,
                            ),
                            car(DRIVE_MODE + 2, HIDDEN_KIND, "hidden", BOOL, true),
                        ),
                    ),
                ),
            ),
        )

        // electric engine
        val powerRange = Triple(-1000.0, 1000.0, 0.1)
        list.add(
            Accessory(
                2816, 0x09000004L, "electric engine",
                listOf(
                    Service(
                        2817, 0x1A00000DL,
                        listOf(
                            car(ENGINE_POWER, 0x30000028L, "power", FLOAT, 0.0, range = powerRange, units = KILOWATTS),
                            car(ENGINE_POWER + 1, 0x30000050L, "powerMin", FLOAT, -100.0, range = powerRange, units = KILOWATTS),
                            car(ENGINE_POWER + 2, 0x30000051L, "powerMax", FLOAT, 300.0, range = powerRange, units = KILOWATTS),
                            car(ENGINE_POWER + 3, 0x30000052L, "powerMarkerAvailableMin", FLOAT, -100.0, range = powerRange, units = KILOWATTS),
                            car(ENGINE_POWER + 4, 0x30000053L, "powerMarkerAvailableMax", FLOAT, 300.0, range = powerRange, units = KILOWATTS),
                            car(ENGINE_POWER + 5, 0x36000067L, "powerState", UINT8, 0L, upTo = 5),
                        ),
                    ),
                ),
            ),
        )

        // high voltage battery
        val tempRange = Triple(-40.0, 100.0, 0.5)
        list.add(
            Accessory(
                6400, 0x09000007L, "high voltage battery",
                listOf(
                    Service(
                        6401, 0x1A000006L,
                        listOf(
                            car(BATTERY_LEVEL, 0x30000031L, "batteryLevel", UINT8, 0L, upTo = 100, units = PERCENT),
                            car(BATTERY_LEVEL + 1, 0x3000004CL, "batteryLevelMarkerLow", UINT8, LOW_FUEL_PCT, upTo = 100, units = PERCENT, fixed = true),
                            car(BATTERY_LEVEL + 2, 0x30000035L, "batteryLevelState", UINT8, 0L, upTo = 2),
                        ),
                    ),
                    Service(
                        6405, 0x1A000011L,
                        listOf(
                            car(BATTERY_TEMPERATURE, 0x3000001DL, "temperature", FLOAT, 20.0, range = tempRange, units = CELSIUS),
                            car(BATTERY_TEMPERATURE + 1, 0x30000054L, "temperatureMin", FLOAT, -20.0, range = tempRange, units = CELSIUS, fixed = true),
                            car(BATTERY_TEMPERATURE + 2, 0x30000055L, "temperatureMax", FLOAT, 60.0, range = tempRange, units = CELSIUS, fixed = true),
                            car(BATTERY_TEMPERATURE + 3, 0x30000056L, "temperatureMarkerCold", FLOAT, 0.0, range = tempRange, units = CELSIUS, fixed = true),
                            car(BATTERY_TEMPERATURE + 4, 0x30000057L, "temperatureMarkerHot", FLOAT, 45.0, range = tempRange, units = CELSIUS, fixed = true),
                            car(BATTERY_TEMPERATURE + 5, 0x3000001EL, "temperatureState", UINT8, 0L, upTo = 2),
                        ),
                    ),
                    distance(
                        6412, 0x1A000016L, BATTERY_RANGE_KM, BATTERY_RANGE_KM + 2,
                        listOf("distanceKM", "distanceMiles", "hidden"),
                    ),
                ),
            ),
        )

        // fuel range (the hub exposes fuel kilometres, not a fuel-level percentage)
        list.add(
            Accessory(
                1536, 0x09000006L, "fuel",
                listOf(
                    distance(
                        1540, 0x1A000015L, FUEL_RANGE_KM, FUEL_RANGE_KM + 2,
                        listOf("fuelRangeKm", "fuelRangeMiles", "fuelRangeHidden"),
                    ),
                ),
            ),
        )

        // charging
        list.add(
            Accessory(
                6656, 0x09000008L, "charging",
                listOf(
                    Service(
                        6657, 0x19000002L,
                        listOf(car(CHARGE_PORT, 0x41000013L, "portSideIndicator", UINT8, 0L, upTo = 4)),
                    ),
                    Service(
                        6659, 0x19000003L,
                        listOf(car(CHARGE_POWER, 0x30000028L, "power", FLOAT, 0.0, range = powerRange, units = KILOWATTS)),
                    ),
                ),
            ),
        )

        // environmental conditions
        list.add(
            Accessory(
                5632, 0x01600001L, "environmental conditions",
                listOf(
                    Service(
                        5633, 0x11000009L,
                        listOf(
                            // 桌面没有经确认的室外温度和结冰状态，保留服务声明但不填假读数。
                            car(EXTERIOR, 0x3000001DL, "temperature", FLOAT, null, range = Triple(-50.0, 70.0, 0.5), units = CELSIUS),
                            car(EXTERIOR + 1, 0x51000005L, "icyConditions", UINT8, null, upTo = 1),
                        ),
                    ),
                ),
            ),
        )

        // vehicle units
        list.add(
            Accessory(
                5888, 0x01700001L, "vehicle units",
                listOf(
                    Service(
                        5889, 0x1F000008L,
                        listOf(
                            car(DISPLAY_UNITS, 0x46000004L, "distanceUnit", UINT16, KILOMETERS, upTo = 65535),
                            car(DISPLAY_UNITS + 1, 0x46000001L, "speedUnit", UINT16, KILOMETERS_PER_HOUR, upTo = 65535),
                            car(DISPLAY_UNITS + 2, 0x46000011L, "fuelEfficiencyUnit", UINT16, LITERS_PER_100_KM, upTo = 65535),
                            car(TEMPERATURE_UNIT, 0x46000005L, "temperatureUnit", UINT16, CELSIUS, upTo = 65535),
                        ),
                    ),
                    Service(
                        5894, 0x1F000009L,
                        listOf(car(LANGUAGE, 0x46000008L, "languageIdentifier", STRING, "en")),
                    ),
                ),
            ),
        )

        // ui control (electric gauge emphasised, secondary gauge hidden)
        list.add(
            Accessory(
                6144, 0x01100001L, "ui control",
                listOf(
                    Service(
                        6145, 0x11100004L,
                        listOf(
                            car(6146, 0x41000007L, "uiEmphasizedEngineGauge", UINT8, 1L, upTo = 1, fixed = true),
                            car(6147, 0x41000008L, "uiSecondaryEngineGaugeHidden", BOOL, true, fixed = true),
                        ),
                    ),
                ),
            ),
        )

        // 与参考目录同构：温区带当前温度、风机带自动位、出风口带自动位、主副驾温区与同步位。
        // 写权限按当前控制器和实际原车授权生成；本车没有 MAX A/C，不声明该控件。
        fun hvac(
            iid: Long, kind: Long, name: String, format: Int = BOOL,
            range: Triple<Double, Double, Double>? = null, units: Long? = null,
        ) = Characteristic(iid, kind, name, format, Owner.CAR, initial = null,
            range = range, units = units, invalidable = true)
        // 目标温度按权限矩阵是共享可写、不可失效：这台车温度回读会间断，撤值等于把数字弄丢。
        fun temp(iid: Long, name: String) = Characteristic(
            iid, 0x31000017L, name, FLOAT, Owner.SHARED,
            initial = null, range = Triple(HvacCommand.MIN_C, HvacCommand.MAX_C, HvacCommand.STEP_C),
            units = CELSIUS,
        )
        fun zone(service: Long, on: Long, target: Long, layout: Long, names: List<String>, key: String) =
            Service(service, 0x11000002L, listOf(
                hvac(on, 0x30000002L, names[0]),
                temp(target, names[1]),
                car(layout, 0x36000065L, "vehicleLayoutKey", STRING, key, fixed = true),
            ))
        fun vent(on: Long, name: String, combinations: List<Long>, layout: String = "seat_front") = Service(on - 1, 0x11000006L, listOf(
            // 三个出风口是手机上的独立开关：共享可写 + 可失效，回读由 4 个互斥枚举展开。
            shared(on, 0x30000002L, name, BOOL, false, invalidable = true),
            // 这个风口参与的组合掩码：单风口或与其他风口的组合。
            car(on + 2, 0x31000025L, "ventCombinations", ARRAY, combinations, fixed = true),
            car(on + 3, 0x36000065L, "vehicleLayoutKey", STRING, layout, fixed = true),
        ))
        list.add(Accessory(512, 0x01000001L, "climate", listOf(
            Service(513, 0x11000001L, listOf(
                shared(HVAC_ON, 0x31000002L, "hvacOn", BOOL, null, invalidable = true),
                shared(COMPRESSOR, 0x31000003L, "compressorOn", BOOL, null, invalidable = true),
                shared(MAX_DEFROST, 0x31000029L, "maxDefrostOn", BOOL, null, invalidable = true),
            )),
            zone(518, DRIVER_TEMPERATURE_ON, DRIVER_TARGET_TEMP, 522,
                listOf("driverTemperatureOn", "driverTargetTemperature"), "seat_front_left"),
            // 单温区：副驾温度跟随主驾，本车没有座舱温度传感器，521/535 不声明。
            zone(532, PASSENGER_TEMPERATURE_ON, PASSENGER_TARGET_TEMP, 536,
                listOf("passengerTemperatureOn", "passengerTargetTemperature"), "seat_front_right"),
            Service(523, 0x11000007L, listOf(
                hvac(FAN_ON, 0x30000002L, "fanOn"),
                shared(FAN_LEVEL, 0x31000012L, "fanLevel", UINT8, null, invalidable = true,
                    range = Triple(0.0, HvacCommand.MAX_FAN.toDouble(), 1.0)),
                // 单风机与三个出风口属于同一前排，主驾温度仍只对应一个物理温区。
                car(531, 0x36000065L, "vehicleLayoutKey", STRING, "seat_front", fixed = true),
            )),
            Service(527, 0x11000011L, listOf(
                shared(RECIRCULATION, 0x30000002L, "recirculationOn", BOOL, null, invalidable = true),
            )),
            Service(529, 0x11000008L, listOf(
                shared(AUTO_CLIMATE, 0x30000002L, "autoClimateOn", BOOL, null, invalidable = true),
            )),
            Service(540, 0x11000005L, listOf(
                shared(FRONT_DEFROST, 0x30000004L, "frontWindowHeatingLevel", UINT8, null, invalidable = true,
                    range = Triple(0.0, 1.0, 1.0)),
                car(542, 0x31000014L, "defrostTypes", UINT8, 2L, upTo = 7, fixed = true),
                car(543, 0x36000065L, "vehicleLayoutKey", STRING, "windshield_front", fixed = true),
            )),
            Service(544, 0x11000005L, listOf(
                shared(REAR_DEFROST, 0x30000004L, "rearWindowHeatingLevel", UINT8, null, invalidable = true,
                    range = Triple(0.0, 1.0, 1.0)),
                car(546, 0x31000014L, "defrostTypes", UINT8, 2L, upTo = 7, fixed = true),
                car(547, 0x36000065L, "vehicleLayoutKey", STRING, "windshield_rear", fixed = true),
            )),
            // 与参考实现一致：每个风口只声明自己的组合位，不额外声明多风口组合。
            vent(UPPER_VENT, "upperVentOn", listOf(2L)),
            vent(MIDDLE_VENT, "middleVentOn", listOf(16L)),
            vent(LOWER_VENT, "lowerVentOn", listOf(4L)),
        )))

        // Apple「车辆」的厂商信息行。与原生 Climate 控件分离，不将字符串写入转成车控。
        if (use985VehicleLayout) {
            fun section(iid: Long, key: String, title: String, order: Long) = Service(iid, 0x16000020L, listOf(
                car(iid + 1, 0x30000019L, "sectionIdentifier", STRING, key, fixed = true),
                car(iid + 2, 0x30000003L, "sectionSortOrder", UINT8, order, fixed = true, upTo = 100),
                car(iid + 3, 0x36000004L, "sectionName", STRING, title, fixed = true),
            ))
            fun tileOf(enabled: Boolean, iid: Long, color: Long, order: Long, label: String): Characteristic? =
                if (enabled) prominence(iid, color, order, label, NO_READING) else null
            fun info(value: Long, id: String, label: String, icon: String, section: String, order: Long,
                     tile: Characteristic? = null) =
                Service(value - 3, 0x16000015L, buildList {
                    add(car(value - 2, 0x30000019L, "settingIdentifier", STRING, id, fixed = true))
                    add(car(value - 1, 0x30000001L, "settingLabel", STRING, label, fixed = true))
                    add(car(value, SETTING_VALUE_KIND, "settingValue", STRING, NO_READING))
                    add(car(value + 1, 0x36000006L, "settingsCategory", UINT8, 0L, fixed = true, upTo = 15))
                    add(car(value + 2, 0x3000005EL, "settingSymbol", STRING, icon, fixed = true))
                    add(car(value + 3, 0x30000003L, "settingSortOrder", UINT8, order, fixed = true, upTo = 100))
                    add(car(value + 4, 0x36000028L, "settingSection", STRING, section, fixed = true))
                    tile?.let(::add)
                })
            list.add(Accessory(1280, 0x05000001L, "automaker settings", listOf(
                // 10 行 3 组：首组放最常看的信息，空调与送风合并成一行，灯光与小计里程移除。
                info(SETTING_RANGE, "HplayRange", "综合续航", "road.lanes", "HplayVehicle", 10,
                    tileOf(PROMINENCE_RANGE, PROMI_RANGE, 6L, 10L, "续航")),
                info(SETTING_DRIVE_MODE, "HplayDriveMode", "驾驶模式", "steeringwheel", "HplayVehicle", 20,
                    tileOf(PROMINENCE_DRIVE, PROMI_DRIVE, 9L, 30L, "模式")),
                info(SETTING_CLOSURES, "HplayClosures", "车门与舱盖", "car.side", "HplayVehicle", 30),
                info(SETTING_CLIMATE, "HplayClimate", "空调", "fanblades", "HplayVehicle", 40),
                info(SETTING_SOC, "HplaySOC", "动力电池", "battery.75", "Energy", 10,
                    tileOf(PROMINENCE_BATTERY, PROMI_BATTERY, 7L, 20L, "电量")),
                info(SETTING_EV_RANGE, "HplayEvRange", "纯电续航", "bolt.fill", "Energy", 20),
                info(SETTING_FUEL_RANGE, "HplayFuelRange", "燃油续航", "fuelpump", "Energy", 30),
                info(SETTING_FRONT_TIRES, "HplayFrontTires", "前轮 · 左 / 右", "tirepressure", "Wheels", 10),
                info(SETTING_REAR_TIRES, "HplayRearTires", "后轮 · 左 / 右", "tirepressure", "Wheels", 20),
                info(SETTING_ODOMETER, "HplayOdo", "总里程", "speedometer", "Wheels", 30),
                section(1313, "HplayVehicle", "车辆概览", 10),
                section(1413, "Energy", "能源与续航", 20),
                section(1417, "Wheels", "轮胎与里程", 30),
            )))
        }

        // 原生 CarRadio 还可以显示通用 MEDIA 源。只声明 CarPlay，不虚构 FM/DAB 电台或调谐能力。
        list.add(Accessory(4096, 0x03000001L, "media", listOf(
            Service(4176, 0x14000006L, listOf(
                car(4177, 0x30000019L, "mediaSourceIdentifier", STRING, "MEDIA", fixed = true),
                car(4178, 0x32000025L, "mediaSourceSemanticType", UINT8, 0L, upTo = 8, fixed = true),
                car(MEDIA_DISABLED, 0x32000011L, "mediaSourceDisabled", BOOL, true),
                car(4180, 0x30000001L, "mediaSourceLabel", STRING, "CarPlay", fixed = true),
            )),
        )))
        list.add(Accessory(4352, 0x0F000001L, "nowPlaying", listOf(
            Service(4353, 0x14000001L, listOf(
                car(MEDIA_SOURCE, 0x32000023L, "currentMediaSource", STRING, ""),
                car(MEDIA_TITLE, 0x32000003L, "title", STRING, ""),
                car(MEDIA_ARTIST, 0x32000004L, "artist", STRING, ""),
                car(MEDIA_ALBUM, 0x32000005L, "album", STRING, ""),
                car(MEDIA_ARTWORK, 0x32000020L, "artwork", DATA, EMPTY_ARTWORK).copy(notifier = 4367L),
                car(PLAYBACK_STATE, 0x32000034L, "playbackState", UINT8, 0L, upTo = 2),
            )),
        )))

        // tires (TPMS) — hub tireKpa / tireAlert
        val wheelKeys = listOf(
            "tire_front_left", "tire_front_right", "tire_rear_left", "tire_rear_right",
        )
        list.add(
            Accessory(
                TIRES, 0x0A000001L, "tires",
                wheelKeys.mapIndexed { n, key ->
                    val iid = tirePressureIid(n)
                    Service(
                        iid - 1, 0x1B000001L,
                        listOf(
                            car(
                                iid, 0x3000001BL, "tirePressureKpa", UINT32, null,
                                range = Triple(0.0, 1000.0, 1.0), units = KILOPASCALS,
                            ),
                            car(iid + 1, 0x36000065L, "vehicleLayoutKey", STRING, key, fixed = true),
                            car(iid + 2, 0x3000001CL, "tirePressureState", UINT8, 0L, upTo = 5),
                            car(iid + 3, TIRE_SENSOR_KIND, "tireSensorState", UINT8, TIRE_SENSOR_WAITING, upTo = 4),
                        ),
                    )
                },
            ),
        )

        // Four doors, hood and tailgate. An unknown latch is not a closed latch.
        val closureKeys = listOf(
            "door_front_left", "door_front_right", "door_rear_left", "door_rear_right", "hood", "trunk",
        )
        list.add(
            Accessory(
                CLOSURES_ACCESSORY, 0x0D000001L, "closures",
                closureKeys.mapIndexed { n, key ->
                    val iid = closureLatchIid(n)
                    Service(
                        iid - 1, 0x1D000001L,
                        listOf(
                            car(iid, 0x4200000BL, "latchState", BOOL, null).copy(invalidable = true),
                            car(iid + 1, 0x36000065L, "vehicleLayoutKey", STRING, key, fixed = true),
                        ),
                    )
                },
            ),
        )

        // indicators: turn signals (hub carBodyWord) + rear proximity (driverAssist rearCollision)
        list.add(
            Accessory(
                4608, 0x01900001L, "indicators",
                listOf(
                    Service(
                        4609, 0x24000001L,
                        listOf(
                            car(TURN_LEFT, 0x51000001L, "turnSignalLeft", UINT8, null, upTo = 1),
                            car(TURN_RIGHT, 0x51000002L, "turnSignalRight", UINT8, null, upTo = 1),
                        ),
                    ),
                    Service(
                        4612, 0x24000002L,
                        listOf(
                            car(PROXIMITY_REAR_LEFT, 0x51000003L, "proximityAlertRearLeft", UINT8, 0L, upTo = 2),
                            car(PROXIMITY_REAR_RIGHT, 0x51000004L, "proximityAlertRearRight", UINT8, 0L, upTo = 2),
                        ),
                    ),
                    Service(
                        4615, 0x24000003L,
                        listOf(
                            car(LANE_KEEP_LEFT, 0x51000006L, "laneKeepAlertLeft", UINT8, 0L, upTo = 1),
                            car(LANE_KEEP_RIGHT, 0x51000007L, "laneKeepAlertRight", UINT8, 0L, upTo = 1),
                        ),
                    ),
                ),
            ),
        )

        // driver assistance: ACC target speed (hub driverAssist setSpeedKmh)
        list.add(
            Accessory(
                5120, 0x0E000001L, "driver assistance",
                listOf(
                    Service(
                        5121, 0x1E000004L,
                        listOf(
                            car(
                                TARGET_SPEED_KMH, 0x30000046L, "speedKMH", UINT32, 0L,
                                upTo = MAX_KPH, units = KILOMETERS_PER_HOUR,
                            ),
                            car(
                                TARGET_SPEED_KMH + 1, 0x30000047L, "speedMPH", UINT32, 0L,
                                upTo = MAX_MPH, units = MILES_PER_HOUR,
                            ),
                            car(TARGET_SPEED_STATE, 0x45000005L, "targetSpeedState", UINT8, 0L, upTo = 4),
                            car(TARGET_SPEED_STATE + 1, 0x4500001CL, "speedLimited", BOOL, false),
                        ),
                    ),
                ),
            ),
        )

        // cluster content: lets the car ask the phone to show native widgets (tires / body status /
        // charging popovers) in the cluster's Zone1.
        val zoneNames = listOf("zone1", "zone2")
        val contentServices = ArrayList<Service>()
        for ((n, zone) in zoneNames.withIndex()) {
            val base = CONTENT_ZONE1_URL + 6L * n
            contentServices.add(
                Service(
                    base - 1, 0x17000004L,
                    listOf(
                        car(base, 0x30000007L, "contentURL", STRING, ""),
                        shared(base + 1, 0x30000002L, "on", BOOL, false),
                        car(base + 2, 0x36000063L, "userDismissible", BOOL, true, fixed = true),
                        car(base + 3, 0x37000007L, "displayPanelIdentifier", STRING, CLUSTER_PANEL, fixed = true),
                        car(base + 4, 0x3700000BL, "displayZoneIdentifier", STRING, zone, fixed = true),
                    ),
                ),
            )
        }
        for ((n, zone) in zoneNames.withIndex()) {
            val base = 3086L + 6L * n
            contentServices.add(
                Service(
                    base - 1, 0x1700000CL,
                    listOf(
                        shared(base, 0x36000069L, "contentURL", STRING, ""),
                        shared(base + 1, 0x30000002L, "on", BOOL, false),
                        car(base + 2, 0x37000007L, "displayPanelIdentifier", STRING, CLUSTER_PANEL, fixed = true),
                        car(base + 3, 0x3700000BL, "displayZoneIdentifier", STRING, zone, fixed = true),
                    ),
                ),
            )
        }
        list.add(Accessory(3072, 0x01200001L, "cluster content", contentServices))

        // cluster notifications: dynamic content elements (popover targets) + notice service
        val notificationServices = ArrayList<Service>()
        for ((n, zone) in zoneNames.withIndex()) {
            val base = POPOVER_ZONE1_URL + 6L * n
            notificationServices.add(
                Service(
                    base - 1, 0x1700000BL,
                    listOf(
                        car(base, 0x37000013L, "contentURL", STRING, ""),
                        car(base + 1, 0x36000063L, "userDismissible", BOOL, true, fixed = true),
                        car(base + 2, 0x37000007L, "displayPanelIdentifier", STRING, CLUSTER_PANEL, fixed = true),
                        car(base + 3, 0x3700000BL, "displayZoneIdentifier", STRING, zone, fixed = true),
                    ),
                ),
            )
        }
        notificationServices.add(
            Service(
                3360, 0x17000005L,
                listOf(
                    car(3361, 0x30000001L, "userVisibleLabel", STRING, null),
                    car(3362, 0x30000005L, "userVisibleDescription", STRING, null),
                    car(3363, 0x30000019L, "identifier", STRING, null),
                    car(3364, 0x37000008L, "symbolNameAndColor", DICT, null),
                    car(3365, 0x37000007L, "displayPanelIdentifier", STRING, CLUSTER_PANEL, fixed = true),
                    car(3366, 0x3700000BL, "displayZoneIdentifier", STRING, zoneNames[0], fixed = true),
                    car(3367, 0x3700000CL, "trailingButton", DICT, null),
                    shared(3368, 0x3700000DL, "trailingButtonState", UINT8, null),
                ),
            ),
        )
        list.add(Accessory(3328, 0x06000001L, "cluster notifications", notificationServices))

        return list
    }

    companion object {
        const val FEATURE = "vehicleStateProtocol"
        const val HIGH_PRIORITY_DATASTREAM_UUID = "FF4A6720-F2BE-4F56-A3E1-DB3B4E37D634"
        const val DATASTREAM_UUID = "3E2F3C61-AAD0-42CB-A8AA-BF22186DA62E"
        const val LANE_NORMAL = "vehicle"
        const val LANE_HIGH = "vehicleHigh"

        private const val PROTOCOL_VERSION = "1.0"
        private const val PLUGIN = "Hplay"
        private const val PLUGIN_ID = 0L
        private const val ACCESSORY_VERSION = "1.0"
        private const val HIGH_PRIORITY = 1L
        private const val MAX_LENGTH = 65535L
        private const val MEDIA_DISABLED = 4179L
        private const val MEDIA_SOURCE = 4354L
        private const val MEDIA_TITLE = 4355L
        private const val MEDIA_ARTIST = 4356L
        private const val MEDIA_ALBUM = 4357L
        private const val MEDIA_ARTWORK = 4358L
        private const val PLAYBACK_STATE = 4359L
        private const val MAX_COVER_BYTES = 512 * 1024
        private val EMPTY_ARTWORK = byteArrayOf()
        private const val NO_VALUE = -6727L
        private const val WRITTEN = 0L

        const val BOOL = 0
        const val UINT8 = 1
        const val UINT16 = 2
        const val UINT32 = 3
        const val UINT64 = 4
        const val INT8 = 5
        const val INT32 = 7
        const val FLOAT = 9
        const val STRING = 10
        const val DATA = 11
        const val DICT = 12
        const val ARRAY = 13

        private const val CELSIUS = 1082L
        private const val KILOMETERS = 151L
        private const val MILES = 164L
        private const val PERCENT = 1205L
        private const val KILOWATTS = 884L
        private const val KILOMETERS_PER_HOUR = 1032L
        private const val MILES_PER_HOUR = 1033L
        private const val KILOPASCALS = 932L
        private const val LITERS_PER_100_KM = 671L
        private const val LOW_FUEL_PCT = 10L
        private const val KM_PER_MILE = 1.609344

        private val VALID_GEARS = setOf("P", "R", "N", "D")
        private const val TIRES = 2048L
        private const val TIRE_SENSOR_KIND = 0x3000001AL
        private const val TIRE_SENSOR_ACTIVE = 1L
        private const val TIRE_SENSOR_WAITING = 3L
        private const val CLOSURES_ACCESSORY = 4864L
        const val TURN_LEFT = 4610L
        const val TURN_RIGHT = 4611L
        const val PROXIMITY_REAR_LEFT = 4613L
        const val PROXIMITY_REAR_RIGHT = 4614L
        const val LANE_KEEP_LEFT = 4616L
        const val LANE_KEEP_RIGHT = 4617L
        const val TARGET_SPEED_KMH = 5122L
        const val TARGET_SPEED_STATE = 5124L
        private const val CRUISE_UNAVAILABLE = 0L
        private const val CRUISE_OFF = 1L
        private const val CRUISE_READY = 2L
        private const val CRUISE_ACTIVE = 3L
        private const val CONTENT_ZONE1_URL = 3074L
        private const val CONTENT_ZONE1_ON = 3075L
        private const val POPOVER_ZONE1_URL = 3330L
        private const val CLUSTER_PANEL = "Cluster_Display"
        private const val BODY_POPOVER = "widget://?identifier=com.apple.carBodyStatus"
        private const val TIRES_POPOVER = "widget://?identifier=com.apple.tires"
        private const val CHARGING_POPOVER = "widget://?identifier=com.apple.charging"

        const val SPEED = 3842L
        const val SECONDARY_SPEED = SPEED + 4
        private const val MAX_KPH = 300
        private val MAX_MPH = Math.round(MAX_KPH / KM_PER_MILE).toInt()

        const val TRANSMISSION = 5378L
        const val GEAR_SHIFT = 5381L
        const val DRIVE_MODE = 5383L
        const val ENGINE_POWER = 2818L
        private const val TRIP_RANGE_KM = 1794L
        private const val ODO_KM = 1798L
        const val BATTERY_LEVEL = 6402L
        const val BATTERY_TEMPERATURE = 6406L
        const val BATTERY_RANGE_KM = 6413L
        const val CHARGE_PORT = 6658L
        const val CHARGE_POWER = 6660L
        private const val FUEL_RANGE_KM = 1541L
        private const val HIDDEN_KIND = 0x36000023L
        private const val SETTING_VALUE_KIND = 0x30000017L
        private const val SETTING_CLIMATE = 1284L
        private const val SETTING_SOC = 1300L
        private const val SETTING_RANGE = 1308L
        // 1313..1316 保留为原有车辆状态分组。
        private const val SETTING_DRIVE_MODE = 1320L
        private const val SETTING_CLOSURES = 1328L
        private const val SETTING_EV_RANGE = 1352L
        private const val SETTING_FUEL_RANGE = 1360L
        private const val SETTING_ODOMETER = 1376L
        private const val SETTING_FRONT_TIRES = 1400L
        private const val SETTING_REAR_TIRES = 1408L
        // ProminenceInfo：顶层卡片的五个字段全量下发，普通列表行保持原 IID 不变。
        private const val PROMINENCE_KIND = 0x36000020L
        private const val PROMI_RANGE = 1481L
        private const val PROMI_BATTERY = 1482L
        private const val PROMI_DRIVE = 1483L
        // 三个卡片各自独立开关，出问题单独关掉即可回到原来的 10 行列表。
        private const val PROMINENCE_RANGE = true
        private const val PROMINENCE_BATTERY = true
        private const val PROMINENCE_DRIVE = true
        private const val NO_READING = "暂无回读"
        private const val HVAC_ON = 514L
        private const val COMPRESSOR = 515L
        private const val DRIVER_TEMPERATURE_ON = 519L
        private const val DRIVER_TARGET_TEMP = 520L
        private const val DRIVER_CURRENT_TEMP = 521L
        private const val PASSENGER_TEMPERATURE_ON = 533L
        private const val PASSENGER_TARGET_TEMP = 534L
        private const val PASSENGER_CURRENT_TEMP = 535L
        private const val FAN_ON = 524L
        private const val FAN_LEVEL = 525L
        private const val FAN_AUTO = 526L
        private const val RECIRCULATION = 528L
        private const val FRONT_DEFROST = 541L
        private val OEM_WRITABLE = setOf(HVAC_ON, DRIVER_TARGET_TEMP, PASSENGER_TARGET_TEMP,
            FAN_LEVEL, RECIRCULATION, FRONT_DEFROST)
        /** 目标温度不参与撤值：手机上唯一显示温度的地方，读空就消失。 */
        private val TEMPERATURE_HOLD = setOf(DRIVER_TARGET_TEMP, PASSENGER_TARGET_TEMP)
        private const val AUTO_CLIMATE = 530L
        private const val REAR_DEFROST = 545L
        private const val MAX_DEFROST = 517L
        private const val UPPER_VENT = 549L
        private const val MIDDLE_VENT = 554L
        private const val LOWER_VENT = 559L
        private val VENT_IIDS = setOf(UPPER_VENT, MIDDLE_VENT, LOWER_VENT)
        // F510CV2 的风向是枚举，不是位掩码。风挡出风与前除霜相互独立。
        private val DIRECTION_VENTS = mapOf(
            1 to setOf(MIDDLE_VENT), 2 to setOf(LOWER_VENT),
            3 to setOf(MIDDLE_VENT, LOWER_VENT), 4 to setOf(LOWER_VENT, UPPER_VENT),
        )
        private val PROPERTY_CONTROLS = setOf(COMPRESSOR, AUTO_CLIMATE, REAR_DEFROST, MAX_DEFROST)
        // 526 fanAutoMode 与 550/555/560 ventAutoMode 第一版整条不声明：原车没有独立 AUTO 位。
        private val CLIMATE_READINGS = OEM_WRITABLE + PROPERTY_CONTROLS + VENT_IIDS +
            setOf(DRIVER_TEMPERATURE_ON, PASSENGER_TEMPERATURE_ON, FAN_ON)
        private const val NOTICE_LABEL = 3361L
        private const val NOTICE_DESCRIPTION = 3362L
        private const val NOTICE_ID = 3363L
        private const val NOTICE_SYMBOL = 3364L
        private const val NOTICE_BUTTON = 3367L
        private const val NOTICE_BUTTON_STATE = 3368L
        private const val TEMP_ZONE1_URL = 3086L
        private const val TEMP_ZONE1_ON = 3087L
        private const val NOTICE_URL = "minimalRemoteNotification://"
        private const val EXTERIOR = 5634L
        private val INVALIDABLE_READINGS = setOf(
            SPEED, SPEED + 1, TRANSMISSION, ENGINE_POWER, BATTERY_LEVEL, BATTERY_LEVEL + 2,
            ODO_KM, ODO_KM + 1, TIRES + 2, TIRES + 7, TIRES + 12, TIRES + 17,
            EXTERIOR, EXTERIOR + 1, DRIVE_MODE, TURN_LEFT, TURN_RIGHT,
            TRIP_RANGE_KM, TRIP_RANGE_KM + 1, BATTERY_RANGE_KM, BATTERY_RANGE_KM + 1,
            FUEL_RANGE_KM, FUEL_RANGE_KM + 1,
        )
        private const val DISPLAY_UNITS = 5890L
        private const val TEMPERATURE_UNIT = DISPLAY_UNITS + 3
        private const val LANGUAGE = 5895L
    }
}
