package com.hpplay.cluster

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** 同一次车况抓取的两种结论：驻车可证、车辆数据实时有效。 */
internal data class F510cGate(val parked: Boolean, val live: Boolean)

/** WS 和 HTTP 共享仪表时间戳。重复、倒序以及失败后的旧快照不能续期。 */
class WulingHubClusterTelemetrySource(
    private val endpoint: String = DEFAULT_ENDPOINT,
    private val timeoutMs: Int = 450,
    private val fetch: (String, Int) -> String? = { url, timeout -> httpGet(url, timeout) },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val staleAfterMs: Long = 1800L,
    private val preferStream: Boolean = false,
) : ClusterTelemetrySource {
    private val empty = ClusterTelemetrySnapshot()
    private var lastTick: Long? = null
    private var lastChange = 0L
    private var latest = empty
    private var lastStream: Long? = null
    private var lastFetch: Long? = null
    private var restartTick: Long? = null
    private var streamRevision = 0L
    private var gateTwoFrames = false

    @Synchronized
    fun acceptStreamState(data: JSONObject) {
        val now = nowMs()
        if (accept(data, now)) {
            lastStream = now
            streamRevision++
        }
    }

    private fun fresh(now: Long) = latest !== empty && now - lastChange in 0 until staleAfterMs

    private fun accept(data: JSONObject, now: Long): Boolean {
        val tick = data.longField("uptimeMs")?.takeIf { it in 1..0xffffffffL }
        // 新版 Hub 断开时仍可能保留 P 挡、零车速和上一帧时间。立即撤回，不用它们续期。
        if (data.opt("vehicleFresh") == false) {
            val last = lastTick
            if (tick != null && last != null && ((tick - last) and 0xffffffffL) > 0x7fffffffL && fresh(now)) return false
            if (tick != null) lastTick = tick
            restartTick = null
            latest = empty
            return true
        }
        if (tick == null) return false
        val previous = lastTick
        if (previous != null) {
            if (tick == previous) return false
            if (((tick - previous) and 0xffffffffL) > 0x7fffffffL) {
                if (fresh(now)) return false
                // 上电重启后计数可从低值重新开始，必须先看到两帧推进。
                val candidate = restartTick
                restartTick = tick
                if (candidate == null || tick <= candidate) return false
            }
        }
        val sample = WulingHubClusterTelemetry.parse(data)
        if (!sample.hasHubValues()) return false
        lastTick = tick
        lastChange = now
        restartTick = null
        latest = sample
        val w = sample.screenWidth
        val h = sample.screenHeight
        if (w != null && h != null) ClusterHudSpec.updateClusterSize(w, h)
        return true
    }

    private fun fetchState() = runCatching { fetch(endpoint, timeoutMs)?.let { JSONObject(it) } }.getOrNull()

    /** 控制入口使用独立实例。旧快照即使挡位仍为 P，也不能作为新一次操作的驻车证据。 */
    internal fun readParkedF510c(): Boolean = readF510cState().parked

    /** 车辆数据实时有效即可，不要求驻车。断流、冻结时钟、无效挡位或其他车型一律为 false。 */
    internal fun readLiveF510c(): Boolean = readF510cState().live

    /** 同一次抓取同时给出驻车与实时有效；分开抓取会因仪表时钟尚未推进而把第二项误判为无变化。 */
    internal fun readF510cState(): F510cGate {
        val data = fetchState()
        if (data != null && (data.opt("modelId") != "F510C" || data.opt("vehicleFresh") != true ||
                data.opt("gearValid") != true)) {
            return F510cGate(false, false)
        }
        return synchronized(this) {
            val now = nowMs()
            val previousTick = lastTick
            val previousChange = lastChange
            // 仪表时钟按秒推进：本轮未推进或抓取失败时沿用仍在有效期内的上一帧，超期即撤回。
            val accepted = data != null && accept(data, now)
            if (!fresh(now) || latest.gear == null || latest.speedKmh == null) {
                gateTwoFrames = false
                F510cGate(false, false)
            } else {
                // 驻车仍需有效期内的两帧；实时有效只需当前帧。
                if (accepted) gateTwoFrames = previousTick != null && now - previousChange in 0 until staleAfterMs
                F510cGate(gateTwoFrames && latest.gear == "P" && latest.speedKmh == 0, true)
            }
        }
    }

    override fun read(): ClusterTelemetrySnapshot {
        val start = nowMs()
        val revision = synchronized(this) {
            if (lastStream?.let { start - it in 0 until STREAM_WAIT_MS } == true && fresh(start)) return latest
            if (preferStream && lastFetch?.let { start - it in 0 until HTTP_INTERVAL_MS } == true) {
                return if (fresh(start)) latest else empty
            }
            lastFetch = start
            streamRevision
        }
        // 阻塞请求期间 WS 已推进时，旧 HTTP 响应（包括无时间戳的失效消息）不得覆盖。
        val data = fetchState()
        synchronized(this) {
            val now = nowMs()
            if (data != null && revision == streamRevision) accept(data, now)
            if (!fresh(now)) return empty
            if (!preferStream && data?.longField("uptimeMs") != lastTick && lastStream == null) return empty
            return latest
        }
    }

    companion object {
        private const val STREAM_WAIT_MS = 1100L
        private const val HTTP_INTERVAL_MS = 500L
        const val DEFAULT_ENDPOINT = "http://127.0.0.1:10021/state"

        private fun httpGet(endpoint: String, timeoutMs: Int): String? {
            val conn = URL(endpoint).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode != 200) return null
                return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }
}

/**
 * Primary/fallback telemetry source. If the primary cannot produce a fresh usable snapshot
 * (e.g. ClusterHub app not running), the previous provider is tried.
 */
class FallbackClusterTelemetrySource(
    private val primary: ClusterTelemetrySource,
    private val fallback: ClusterTelemetrySource,
) : ClusterTelemetrySource {
    override fun read(): ClusterTelemetrySnapshot {
        val first = primary.read()
        return if (first.hasHubValues()) first else fallback.read()
    }
}

private fun ClusterTelemetrySnapshot.hasHubValues() = hasDisplayFields || driveMode != null || doorsOpen != null ||
    tireKpa != null || tireAlert != null || carBodyWord != null || hasAssistSignals || cruiseSetKmh != null ||
    tripKm != null || lampWord1 != null || lampWord2 != null || powerKw != null || powerPct != null ||
    faultPopupText != null || adasPopupText != null || hevOdoKm != null || odoKm != null || fuelBars != null

private fun JSONObject.longField(key: String): Long? = when (val value = opt(key)) {
    is Long -> value
    is Int -> value.toLong()
    else -> null
}

/** 只读基座导出的对应层级，不从字符串内容、其他对象或残缺数组猜字段。 */
object WulingHubClusterTelemetry {
    private val bodyModels = setOf("F510C", "F510S", "F410S", "EQ100")
    private val doorNames = listOf("左前", "右前", "左后", "右后")

    private fun JSONObject.unsignedField(key: String, max: Long = 0xffffffffL) =
        longField(key)?.takeIf { it in 0..max }

    private fun validBodyWord(json: JSONObject, assist: JSONObject?): Int? {
        val word = json.unsignedField("carBodyWord", 0xffffL)?.toInt() ?: return null
        // 旧 Hub 可能不带 modelId；已声明但不支持的车型不套用这套位定义。
        if (json.has("modelId") && stringField(json, "modelId") !in bodyModels) return null
        // 失联默认帧也会填 0。动力原码（包括 0）或完整辅助原字才能证明这是全关帧。
        if (word != 0 || json.unsignedField("powertrainCode", 255L) != null) return word
        return word.takeIf { assist?.unsignedField("word60") != null && assist.unsignedField("word64") != null }
    }

    private fun intField(json: JSONObject?, key: String): Int? = json?.opt(key) as? Int
    private fun stringField(json: JSONObject, key: String): String? = json.opt(key) as? String
    private fun boolField(json: JSONObject?, key: String): Boolean? = json?.opt(key) as? Boolean
    private fun intListField(json: JSONObject, key: String): List<Int>? {
        val array = json.optJSONArray(key) ?: return null
        if (array.length() != 4) return null
        return List(4) { array.opt(it) as? Int ?: return null }
    }

    fun parse(json: String): ClusterTelemetrySnapshot =
        runCatching { parse(JSONObject(json)) }.getOrElse { ClusterTelemetrySnapshot() }

    internal fun parse(json: JSONObject): ClusterTelemetrySnapshot {
        if (json.opt("vehicleFresh") == false || (json.longField("uptimeMs") ?: 0L) !in 1..0xffffffffL) {
            return ClusterTelemetrySnapshot()
        }
        val speed = intField(json, "speedKmh")?.takeIf { it in 0..300 }
        val gear = stringField(json, "gear")?.trim()?.uppercase()
            ?.takeIf { boolField(json, "gearValid") != false && it in setOf("P", "R", "N", "D") }
        val soc = intField(json, "soc")?.takeIf { it in 0..100 }
        val evRange = intField(json, "evRangeKm")?.takeIf { it in 0..2000 }
        val fuelRange = intField(json, "fuelRangeKm")?.takeIf { it in 0..2000 }
        // pkt10[0x3A] raw fuel gauge value (0..100 on the base's FuelGauge scale), not segments.
        val fuelBars = intField(json, "fuelBars")?.takeIf { it in 0..100 }
        val range = evRange ?: fuelRange
        val lamp1 = json.unsignedField("lampWord1")
        val lamp2 = json.unsignedField("lampWord2")
        val autoHighBeamMode = intField(json, "autoHighBeamMode")?.takeIf { it in 0..3 }
        val hdcState = intField(json, "hdcState")?.takeIf { it in 0..3 }
        val brakeRedActive = boolField(json, "brakeRedActive")
        val brakeYellowActive = boolField(json, "brakeYellowActive")
        val faultPopupId = intField(json, "faultPopupId")?.takeIf { it > 0 }
        val adasPopupId = intField(json, "adasPopupId")?.takeIf { it > 0 }
        val faultPopupText = stringField(json, "faultPopupText")?.trim()?.takeIf { it.isNotEmpty() }
        val adasPopupText = stringField(json, "adasPopupText")?.trim()?.takeIf { it.isNotEmpty() }
        val hevOdoKm = json.longField("hevOdoKm")?.takeIf { it >= 0L }
        val hybridMode = intField(json, "hybridMode")?.takeIf { it in 0..3 }
        val fuelIndicator = intField(json, "fuelIndicator")?.takeIf { it in 0..2 }
        val assist = json.optJSONObject("driverAssist")
        val carBodyWord = validBodyWord(json, assist)
        fun lampOn(bit: Int) = lamp1 != null && lamp1 and (1L shl bit) != 0L
        val openDoors = buildList {
            if (carBodyWord != null) {
                doorNames.forEachIndexed { bit, name ->
                    if (carBodyWord and (1 shl bit) != 0) add(name)
                }
            }
            if (isEmpty() && lampOn(8)) add("车门")
            if (lampOn(9)) add("前机盖")
            if (carBodyWord?.let { it and 0x20 != 0 } ?: lampOn(10)) add("尾门")
        }
        val doorsOpen = if (carBodyWord != null || lamp1 != null) openDoors.isNotEmpty() else null
        val charging = if (lampOn(12)) true else null
        val powerKw = intField(json, "powerKw")?.takeIf { it in -1000..1000 }
        val powerPct = intField(json, "powerPct")?.takeIf { it in -100..250 }
        val modelId = stringField(json, "modelId")
        // pkt10[0x3B] 的 e 是经济+，不能先转成大写 E。
        val driveMode = when (stringField(json, "driveMode")?.trim()) {
            "e", "EP" -> "EP"
            "E" -> "E"
            "N", "n" -> "N"
            "S", "s" -> "S"
            "P" -> if (modelId == "F510S" || modelId == "F410S") "P" else null
            else -> null
        }
        val powertrain = stringField(json, "powertrain")?.trim()?.uppercase()
            ?.takeIf { it in setOf("EV", "PHEV") }
        val odoKm = json.longField("odoKm")?.takeIf { it >= 0 }
        val screenWidth = intField(json, "screenWidth")?.takeIf { it in 320..4096 }
        val screenHeight = intField(json, "screenHeight")?.takeIf { it in 160..4096 }
        val clockText = stringField(json, "clockText")?.trim()
            ?.takeIf { it.matches(Regex("^\\d{1,2}:\\d{2}$")) }
        // 旧 Hub 未提供整页标志。星光只有原车码 0、1、4 带有效读数，不能用别的轮补位。
        val unavailable = boolField(json, "tirePageUnavailable") == true
        val star = modelId in setOf("F510C", "F510S")
        val tireCodes = intListField(json, "tireAlert")
        val tireKpa = if (unavailable) null else intListField(json, "tireKpa")?.mapIndexed { wheel, kpa ->
            val code = tireCodes?.get(wheel)
            // 0 仅为内部缺测标记，UltraVehicleState 会撤回对应的 IID，不会将它上报成 0 kPa。
            if (star && code != null && code != 0 && code != 1 && code != 4) 0 else kpa
        }?.takeIf { list -> list.any { it in 1..1000 } }
        val tireTempC = if (unavailable) null else intListField(json, "tireTempC")?.map { it.coerceIn(-50, 150) }
        val tireAlert = if (unavailable) null else tireCodes?.map { code ->
            if (star && code != 1 && code != 4) 0 else code.coerceAtLeast(0)
        }
        val tripKm = (json.opt("tripKm") as? Number)?.toDouble()?.takeIf { it in 0.0..999999.0 }
        val cruiseSetKmh = intField(assist, "setSpeedKmh")?.takeIf { it in 1..254 }
        val speedLimitKmh = intField(assist, "speedLimitKmh")?.takeIf { it in 1..300 }
        val laneDeparture = intField(assist, "laneDeparture")?.takeIf { it in 0..7 }
        val rearCollision = boolField(assist, "rearCollision")
        val adasTargetType = intField(assist, "targetType")?.takeIf { it in 0..7 }
        val adasTargetColor = intField(assist, "targetColor")?.takeIf { it in 0..4 }
        val adasLeftLineType = intField(assist, "leftLineType")?.takeIf { it in 0..2 }
        val adasLeftLineColor = intField(assist, "leftLineColor")?.takeIf { it in 0..3 }
        val adasRightLineType = intField(assist, "rightLineType")?.takeIf { it in 0..2 }
        val adasRightLineColor = intField(assist, "rightLineColor")?.takeIf { it in 0..3 }
        val adasFollowingGap = intField(assist, "followingGap")?.takeIf { it in 0..4 }
        val adasLaneChange = intField(assist, "laneChange")?.takeIf { it in 0..2 }
        val adasWorkingIndicator = intField(assist, "workingIndicator")?.takeIf { it in 0..7 }
        val adasTakeover = intField(assist, "takeover")?.takeIf { it in 0..3 }
        val adasMemoryDriving = intField(assist, "memoryDriving")?.takeIf { it in 0..2 }
        val adasAccState = intField(assist, "accState")?.takeIf { it in 0..7 }
        val adasFrontCollision = intField(assist, "frontCollision")?.takeIf { it in 0..7 }
        val adasSpeedLimitCode = intField(assist, "speedLimitCode")?.takeIf { it in 0..31 }
        val adasTrafficLight = intField(assist, "trafficLight")?.takeIf { it in 0..3 }
        return ClusterTelemetrySnapshot(
            speedKmh = speed,
            gear = gear,
            socPercent = soc,
            rangeKm = range,
            charging = charging,
            doorsOpen = doorsOpen,
            openDoors = openDoors,
            powerKw = powerKw,
            powerPct = powerPct,
            driveMode = driveMode,
            powertrain = powertrain,
            evRangeKm = evRange,
            fuelRangeKm = fuelRange,
            fuelBars = fuelBars,
            odoKm = odoKm,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            clockText = clockText,
            lampWord1 = lamp1,
            lampWord2 = lamp2,
            autoHighBeamMode = autoHighBeamMode,
            hdcState = hdcState,
            brakeRedActive = brakeRedActive,
            brakeYellowActive = brakeYellowActive,
            faultPopupId = faultPopupId,
            faultPopupText = faultPopupText,
            adasPopupId = adasPopupId,
            adasPopupText = adasPopupText,
            hevOdoKm = hevOdoKm,
            hybridMode = hybridMode,
            fuelIndicator = fuelIndicator,
            tireKpa = tireKpa,
            tireTempC = tireTempC,
            tireAlert = tireAlert,
            tripKm = tripKm,
            carBodyWord = carBodyWord,
            bodyModelId = modelId?.takeIf { carBodyWord != null && it in bodyModels },
            cruiseSetKmh = cruiseSetKmh,
            speedLimitKmh = speedLimitKmh,
            laneDeparture = laneDeparture,
            rearCollision = rearCollision,
            adasTargetType = adasTargetType,
            adasTargetColor = adasTargetColor,
            adasLeftLineType = adasLeftLineType,
            adasLeftLineColor = adasLeftLineColor,
            adasRightLineType = adasRightLineType,
            adasRightLineColor = adasRightLineColor,
            adasFollowingGap = adasFollowingGap,
            adasLaneChange = adasLaneChange,
            adasWorkingIndicator = adasWorkingIndicator,
            adasTakeover = adasTakeover,
            adasMemoryDriving = adasMemoryDriving,
            adasAccState = adasAccState,
            adasFrontCollision = adasFrontCollision,
            adasSpeedLimitCode = adasSpeedLimitCode,
            adasTrafficLight = adasTrafficLight,
        )
    }
}
