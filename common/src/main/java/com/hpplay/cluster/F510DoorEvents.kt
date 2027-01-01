package com.hpplay.cluster

/** 只对照本次开门的两个上升沿，不从某扇门推断另一扇门的接线。时间均为 elapsedRealtimeNanos。 */
internal class F510DoorEvents {
    companion object {
        const val PROPERTY = 0x26705090
        private const val WINDOW = 1_250_000_000L
        private const val MASK = 0x2f
        private val bits = mapOf(1 to 1, 4 to 2, 16 to 4, 64 to 8, 0x20000000 to 32)
        private val names = mapOf(1 to "左前", 2 to "右前", 4 to "左后", 8 to "右后", 32 to "尾门")
        fun supports(area: Int) = area in bits
    }

    private data class Level(val open: Boolean, val at: Long)
    private val levels = mutableMapOf<Int, Level>()
    private var previous: Int? = null
    private var lastHubAt = 0L
    private var closedSince = 0L
    private var hubRise = 0L
    private var physicalRise = 0L
    private var target = 0
    private var matched = false

    @Synchronized fun clear() {
        levels.clear()
        resetPair()
    }

    private fun resetPair() {
        previous = null
        closedSince = 0L
        hubRise = 0L
        physicalRise = 0L
        target = 0
        matched = false
    }

    @Synchronized fun observe(area: Int, value: Any?, available: Boolean, at: Long, now: Long) {
        val bit = bits[area] ?: return
        val old = levels[bit]
        val code = (value as? ByteArray)?.singleOrNull()?.toInt()
        if (!available || at !in 1L..now || (code != 0 && code != 1) ||
            (old != null && (at < old.at || (at == old.at && (code == 1) != old.open)))) {
            if (levels.remove(bit) != null) resetPair()
            return
        }
        val open = code == 1
        levels[bit] = Level(open, at)
        // 初值和重复回读只能建立基线，不能证明发生了开门，也不能给旧事件续期。
        if (old?.open == open || (old == null && !open)) return
        if (!open || old == null || target != 0 || levels.any { it.key != bit && it.value.open }) {
            resetPair()
            return
        }
        if (closedSince != 0L && at > closedSince && now - at <= WINDOW) {
            physicalRise = at
            target = bit
        }
    }

    @Synchronized fun correct(snapshot: ClusterTelemetrySnapshot, now: Long): ClusterTelemetrySnapshot {
        val word = snapshot.carBodyWord
        if (word == null || word !in 0..0xffff) {
            resetPair()
            return snapshot
        }
        if (now - lastHubAt !in 0L..WINDOW) resetPair()
        lastHubAt = now
        val mask = word and MASK
        val from = names[mask]
        // 泛化的“车门”告警不能当作全关基线；缺失、重复或互相矛盾的门位也不作证。
        if (snapshot.doorsOpen != snapshot.openDoors.isNotEmpty() ||
            (mask == 0 && snapshot.openDoors.any { it != "前机盖" }) ||
            (mask != 0 && (from == null || snapshot.openDoors.singleOrNull { it in names.values } != from))) {
            resetPair()
            return snapshot
        }
        if (mask != previous) {
            if (previous == 0) {
                hubRise = now
            } else {
                resetPair()
                if (mask == 0) closedSince = now
            }
            previous = mask
        }
        if (hubRise == 0L || target == 0 || target == mask) return snapshot
        if (!matched) {
            if (now - physicalRise !in 0L..WINDOW || now - hubRise !in 0L..WINDOW) return snapshot
            // ON_CHANGE 不会为一直开着的门续报。仅在同一次连续的单门警告内保持已确认的位置。
            matched = true
        }
        val to = names.getValue(target)
        return snapshot.copy(
            carBodyWord = (word and MASK.inv()) or target,
            openDoors = snapshot.openDoors.map { if (it == from) to else it },
        )
    }
}
