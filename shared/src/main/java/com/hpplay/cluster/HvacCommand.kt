package com.hpplay.cluster

/** 原车单温区的明确目标。压缩机单独授权，不能用空调总电源代替。 */
sealed interface HvacCommand {
    data class Power(val on: Boolean) : HvacCommand
    sealed interface Property : HvacCommand
    data class Compressor(val on: Boolean) : Property
    data class RearDefrost(val on: Boolean) : Property
    data class MaxDefrost(val on: Boolean) : Property
    data object EnableAuto : Property
    data class Recirculation(val inner: Boolean) : HvacCommand
    data class FrontDefrost(val on: Boolean) : HvacCommand
    data class Temperature(val celsius: Double) : HvacCommand {
        init { require(temperatureC(celsius) != null) }
    }
    data class Fan(val level: Int) : HvacCommand {
        init { require(level in 0..MAX_FAN) }
    }
    data class Direction(val mode: Int) : HvacCommand {
        init { require(mode in directions) }
    }

    companion object {
        const val MIN_C = 17.0
        const val MAX_C = 33.0
        const val STEP_C = 0.5
        const val MAX_FAN = 9
        val directions = 1..4

        fun temperatureC(value: Number?): Double? = value?.toDouble()?.takeIf {
            it in MIN_C..MAX_C && it % STEP_C == 0.0
        }

        fun fanLevel(value: Number?): Int? = integer(value, 0..MAX_FAN)
        fun directionCode(value: Number?): Int? = integer(value, directions)

        private fun integer(value: Number?, range: IntRange): Int? = value?.toDouble()?.let {
            it.toInt().takeIf { n -> n in range && n.toDouble() == it }
        }
    }
}
