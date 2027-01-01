package com.hpplay.rail

import com.hpplay.cluster.HvacCommand

/** 连按时仅暂存目标用于计算。显示始终取原车回读。 */
internal class HvacSteps(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var temperature: Double? = null
    private var fan: Int? = null
    private var temperatureAt = 0L
    private var fanAt = 0L

    fun temperatureTarget(actual: Double?, delta: Double): Double? {
        val now = nowMs()
        val current = temperature?.takeIf { now - temperatureAt in 0 until 1_500L } ?: actual ?: return null
        return HvacCommand.temperatureC(current + delta)?.also(::setTemperatureTarget)
    }

    fun setTemperatureTarget(celsius: Double) {
        temperature = celsius
        temperatureAt = nowMs()
    }

    fun fanTarget(actual: Int?, delta: Int): Int? {
        val now = nowMs()
        val current = fan?.takeIf { now - fanAt in 0 until 1_500L } ?: actual ?: return null
        return HvacCommand.fanLevel(current + delta)?.also(::setFanTarget)
    }

    fun setFanTarget(level: Int) {
        fan = level
        fanAt = nowMs()
    }

    fun reset() {
        temperature = null
        fan = null
    }
}
