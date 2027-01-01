package com.hpplay.cluster

/** 车速和挡位为 ON_CHANGE，停车后可以长期不变。用总线事件时间验证连接，不用读取时间给旧值续期。 */
internal class F510ParkingGuard {
    data class Frame(val speed: Int, val gear: Int, val speedAt: Long, val gearAt: Long, val pulseAt: Long)
    companion object {
        // 仅认本车已核对的正常状态对。单个 0、缺值或其他通道的状态不能作证。
        fun busHealthy(value: Any?): Boolean = when (value) {
            is Array<*> -> value.size == 2 && value[0] == 88 && value[1] == 0
            is IntArray -> value.size == 2 && value[0] == 88 && value[1] == 0
            else -> false
        }
    }

    private var last: Frame? = null
    private var sampledAt = 0L
    private var confirmed = false

    fun observe(now: Long, frame: Frame?): Boolean {
        val prior = last
        if (frame == null || frame.speed != 0 || frame.gear != 10 ||
            frame.speedAt !in 1..now || frame.gearAt !in 1..now || frame.pulseAt !in 1..now ||
            now - frame.pulseAt >= 1500 || (prior != null && (frame.speedAt < prior.speedAt ||
                frame.gearAt < prior.gearAt || frame.pulseAt < prior.pulseAt))) {
            last = null
            confirmed = false
            return false
        }
        confirmed = prior != null && now - sampledAt in 0L until 1500L &&
            frame.speedAt == prior.speedAt && frame.gearAt == prior.gearAt &&
            (confirmed || frame.pulseAt > prior.pulseAt)
        sampledAt = now
        last = frame
        return confirmed
    }
}
