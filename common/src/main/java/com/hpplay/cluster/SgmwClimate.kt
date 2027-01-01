package com.hpplay.cluster

import com.sgmw.lingos.hvac.IHvac

/** F510CV2 空调服务 359 的 getTempLevel 是离散档位，不是车端原码，也不是摄氏度。 */
internal object SgmwClimate {
    // 原厂档位 1..8 对应原码 14/18/22/28/32/36/40/46；原码 / 2 + 10 = ℃。
    private val temperatures = listOf(17.0, 19.0, 21.0, 24.0, 26.0, 28.0, 30.0, 33.0)

    /** 359 的写接口直接接收原码，和 getTempLevel 的档号不是同一套编码。 */
    fun send(api: IHvac, command: HvacCommand, propertyWriter: ((HvacCommand.Property) -> Boolean)? = null): Boolean {
        when (command) {
            is HvacCommand.Property -> return propertyWriter?.invoke(command) == true
            is HvacCommand.Power -> api.setOnOffStatus(command.on)
            is HvacCommand.Fan -> api.setWindLevel(command.level)
            is HvacCommand.Direction -> api.setWindMode(command.mode)
            is HvacCommand.Recirculation -> api.setLoopMode(if (command.inner) 1 else 2)
            is HvacCommand.FrontDefrost -> api.setBeforeDeforestOn(command.on)
            is HvacCommand.Temperature -> api.setTemLevel(((command.celsius - 10.0) * 2).toInt())
        }
        return true
    }

    /** null 表示原车无法核实目标；尤其不能把未映射的温度档位当作指令成功。 */
    fun matches(state: ClusterClimate, command: HvacCommand): Boolean? = when (command) {
        is HvacCommand.Power -> state.hvacOn?.let { it == command.on }
        is HvacCommand.Fan -> state.fanLevel?.let { it == command.level }
        is HvacCommand.Direction -> state.fanDirection?.let { it == command.mode }
        is HvacCommand.Recirculation -> state.recirculationOn?.let { it == command.inner }
        is HvacCommand.FrontDefrost -> state.frontDefrostOn?.let { it == command.on }
        is HvacCommand.Temperature -> state.targetTemperatureC?.let { it == command.celsius }
        is HvacCommand.Compressor -> state.compressorOn?.let { it == command.on }
        is HvacCommand.RearDefrost -> state.rearDefrostOn?.let { it == command.on }
        is HvacCommand.MaxDefrost -> state.maxDefrostOn?.let { it == command.on }
        HvacCommand.EnableAuto -> state.autoClimateOn
    }

    fun autoStatus(raw: Int?): Boolean? = when (raw) {
        1 -> false
        2 -> true
        else -> null
    }

    fun withProperties(
        state: ClusterClimate, ac: Boolean?, writable: Boolean, raw: Int?, fanRaw: Int? = null,
    ): ClusterClimate =
        state.copy(
            compressorOn = ac ?: state.compressorOn,
            // 这台车写过一次属性后读取会变成不可用；可写性只看配置，否则写入口会被自己的写入锁死。
            compressorWritable = writable,
            targetTemperatureC = raw?.takeIf { it in 14..46 }?.let { 10.0 + it / 2.0 } ?: state.targetTemperatureC,
            // 0x25405016 实测跟档位同步（关=0、1 档=1、3 档=3），但名字是 RPM：只在有效档位上覆盖 IHvac，
            // 0 或越界仍保留 IHvac 的记忆档位，避免把这台车的“已关”显示成“0 档”。
            fanLevel = HvacCommand.fanLevel(fanRaw?.takeIf { it > 0 }) ?: state.fanLevel,
        )

    fun decode(
        power: Boolean, ac: Boolean, temperatureLevel: Int, wind: Int,
        mode: Int, loop: Int, frontDefrost: Boolean,
    ): ClusterClimate? {
        // getTempLevel 实测返回原码（14..46，0.5℃ 步进）：原码 / 2 + 10 = ℃。
        // 保留 1..8 档位下标的旧映射作为兼容。
        val temperature = when {
            temperatureLevel in 14..46 -> 10.0 + temperatureLevel / 2.0
            else -> temperatures.getOrNull(temperatureLevel - 1)
        }
        val fan = HvacCommand.fanLevel(wind)
        val direction = HvacCommand.directionCode(mode)
        val recirculation = when (loop) {
            1 -> true
            2 -> false
            else -> null
        }
        // 服务尚未取得车辆数据时也会返回一整组 0/false。此时不能显示“空调已关”。
        if (!power && !ac && !frontDefrost && (fan ?: 0) == 0 && temperature == null &&
            direction == null && recirculation == null) return null
        return ClusterClimate(
            hvacOn = power,
            compressorOn = ac,
            targetTemperatureC = temperature,
            fanLevel = fan,
            recirculationOn = recirculation,
            fanDirection = direction,
            frontDefrostOn = frontDefrost,
        )
    }
}
