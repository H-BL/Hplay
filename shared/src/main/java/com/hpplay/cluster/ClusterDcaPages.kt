package com.hpplay.cluster

/**
 * Pages of the instrument cluster's Zone1 Dynamic Content Area (DCA).
 *
 * The iPhone only generates pages for the components a theme declares. The 985 theme package
 * declares just two primary components — `DCA_Map` (iPhone-rendered navigation) and `DCA_ADAS`
 * (`inputStream: adasView`, car provided) — so the iPhone's own carousel has two stops.
 * 以下扩展卡片只在用户打开 Hplay 本地分页后使用，不改变主题车况适配。
 *
 *   MAP         0  iPhone-rendered map (phone page 0)
 *   NOW_PLAYING 1  local Now Playing card (iAP2 Now Playing, phone stays on page 1)
 *   ADAS        2  local driver-assist card (phone page 1)
 *   TRIP        3  local trip computer card (hub tripKm / odo / range)
 *   TYRES       4  local tyre pressure card (hub TPMS)
 *   ENERGY      5  local energy / charging card (SOC, traction power, EV/fuel range, hybrid mode)
 */
object ClusterDcaPages {
    const val MAP = 0
    const val NOW_PLAYING = 1
    const val ADAS = 2
    const val TRIP = 3
    const val TYRES = 4
    const val ENERGY = 5
    const val COUNT = 6

    fun normalize(page: Int): Int = ((page % COUNT) + COUNT) % COUNT

    val DEFAULT_ORDER = listOf(MAP, NOW_PLAYING, ADAS, TRIP, TYRES, ENERGY)

    /** Next enabled page for a steering-wheel page key, respecting the user's order/selection. */
    fun next(page: Int, direction: Int, order: List<Int> = DEFAULT_ORDER): Int {
        val enabled = order.filter { it in 0 until COUNT }.distinct().ifEmpty { DEFAULT_ORDER }
        val step = if (direction < 0) -1 else 1
        val current = enabled.indexOf(normalize(page))
        val next = if (current >= 0) {
            (current + step) % enabled.size
        } else {
            if (step > 0) 0 else enabled.lastIndex
        }
        return enabled[(next + enabled.size) % enabled.size]
    }

    /** MapsMedia keeps the phone on its live full map beneath the local card. */
    fun phonePage(page: Int, mapsMedia: Boolean = false): Int =
        if (mapsMedia || normalize(page) == MAP) 0 else 1
}

/** null 表示手机拥有分页；MAP 是本地列表中的地图页。二者都不决定车况表盘的样式。 */
class ClusterPageRouter {
    @Volatile var localPage: Int? = null
        private set
    private var phonePage = 0

    fun reset(local: Boolean, order: List<Int>) {
        phonePage = 0
        localPage = when {
            !local -> null
            ClusterDcaPages.MAP in order -> ClusterDcaPages.MAP
            else -> order.firstOrNull() ?: ClusterDcaPages.MAP
        }
    }

    fun selectLocal(page: Int) {
        if (localPage != null) localPage = ClusterDcaPages.normalize(page)
    }

    /** 返回值仅表示旋钮事件已入队，不代表手机已经切页。 */
    fun turn(direction: Int, mapsMedia: Boolean, order: List<Int>, enqueue: (Int) -> Boolean): Boolean {
        if (direction == 0) return false
        val step = if (direction < 0) -1 else 1
        val current = localPage ?: return enqueue(step)
        val next = ClusterDcaPages.next(current, step, order)
        localPage = next
        val target = ClusterDcaPages.phonePage(next, mapsMedia)
        if (mapsMedia || target == phonePage || !enqueue(step)) return false
        phonePage = target
        return true
    }
}

/**
 * Local trip statistics derived from real hub readings. The hub reports the instrument trip
 * distance ([ClusterTelemetrySnapshot.tripKm]) but not trip time or average speed, so those two
 * are accumulated from observed motion (speed > 0) while Hplay is running; the card shows "--"
 * until there is data instead of inventing values. A drop in tripKm is treated as the instrument
 * trip meter being reset and starts a new measurement.
 */
internal class ClusterTripTracker(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var baseTripKm: Double? = null
    private var lastSampleAtMs = 0L
    private var movingMillis = 0L
    private var lastPowerKw: Int? = null
    private var usedKwh = 0.0
    private var recoveredKwh = 0.0

    var tripKm: Double? = null
        private set
    var odoKm: Long? = null
        private set

    fun update(snapshot: ClusterTelemetrySnapshot): Long {
        val now = nowMillis()
        val trip = snapshot.tripKm
        if (trip != null) {
            val base = baseTripKm
            if (base == null) {
                baseTripKm = trip
                movingMillis = 0L
                usedKwh = 0.0
                recoveredKwh = 0.0
                lastPowerKw = null
            } else if (trip + RESET_SLACK_KM < base) {
                baseTripKm = 0.0
                movingMillis = 0L
                usedKwh = 0.0
                recoveredKwh = 0.0
                lastPowerKw = null
            } else if (lastSampleAtMs > 0L && (snapshot.speedKmh ?: 0) > 0) {
                val dt = (now - lastSampleAtMs).coerceIn(0L, MAX_SAMPLE_STEP_MS)
                movingMillis += dt
                val power = snapshot.powerKw
                val previousPower = lastPowerKw
                if (power != null && previousPower != null) {
                    val averageKw = (previousPower + power) / 2.0
                    val kwh = averageKw * (dt / 3_600_000.000)
                    if (kwh >= 0.0) usedKwh += kwh else recoveredKwh += -kwh
                }
                lastPowerKw = power
            } else {
                lastPowerKw = null
            }
            tripKm = trip
        }
        odoKm = snapshot.odoKm
        lastSampleAtMs = now
        return movingMillis
    }

    /** Trip distance covered since the current measurement started (km). */
    val measuredKm: Double
        get() {
            val base = baseTripKm ?: return 0.0
            val trip = tripKm ?: return 0.0
            return (trip - base).coerceAtLeast(0.0)
        }

    /** Moving time accumulated while speed > 0 (ms), or null before any sample. */
    val movingTimeMs: Long? get() = movingMillis.takeIf { lastSampleAtMs > 0L }

    /** Traction energy estimated by integrating the hub's traction power while moving. */
    val usedEnergyKwh: Double get() = usedKwh
    val recoveredEnergyKwh: Double get() = recoveredKwh
    val netEnergyKwh: Double get() = usedKwh - recoveredKwh
    val averageEnergyKwhPer100Km: Double?
        get() = if (measuredKm >= MIN_ENERGY_DISTANCE_KM) netEnergyKwh / measuredKm * 100.0 else null

    /** Average speed over the measured trip segment, or null until enough motion was sampled. */
    val averageSpeedKmh: Double?
        get() {
            if (movingMillis < MIN_AVG_SAMPLE_MS) return null
            return measuredKm / (movingMillis / 3_600_000.0)
        }

    private companion object {
        const val RESET_SLACK_KM = 0.05
        const val MAX_SAMPLE_STEP_MS = 2_000L
        const val MIN_AVG_SAMPLE_MS = 5_000L
        const val MIN_ENERGY_DISTANCE_KM = 0.5
    }
}

/** Per-wheel min/max observed since Hplay started; used by the tyre card for honest trend context. */
internal class ClusterTireTracker {
    private val minima = arrayOfNulls<Int>(4)
    private val maxima = arrayOfNulls<Int>(4)

    fun update(snapshot: ClusterTelemetrySnapshot) {
        snapshot.tireKpa?.forEachIndexed { index, value ->
            if (index !in minima.indices || value !in 1..1000) return@forEachIndexed
            minima[index] = minima[index]?.let { minOf(it, value) } ?: value
            maxima[index] = maxima[index]?.let { maxOf(it, value) } ?: value
        }
    }

    fun min(wheel: Int): Int? = minima.getOrNull(wheel)
    fun max(wheel: Int): Int? = maxima.getOrNull(wheel)
}
