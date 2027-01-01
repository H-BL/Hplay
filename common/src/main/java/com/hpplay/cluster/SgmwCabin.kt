package com.hpplay.cluster

import com.sgmw.lingos.hvac.IHvac

/** 仅供车机上的本地面板调用，不接收来自手机的任意属性、编号或载荷。 */
internal interface SgmwCabinService {
    fun cabin(): CabinState?
    fun sendCabin(command: CabinCommand, report: (Boolean) -> Unit)
}

internal enum class CabinPreset(val label: String, private val mode: Int) {
    OFF("关闭预设", 0), COOL("一键清凉", 256), WARM("一键温暖", 768);

    fun allowedFrom(current: CabinPreset?) = current != null && (this == OFF) != (current == OFF)

    fun applyTo(api: IHvac, expected: CabinPreset, stillAllowed: () -> Boolean = { true }): Boolean {
        if (!allowedFrom(expected) || read(api) != expected || !stillAllowed()) return false
        api.setScene(if (this == OFF) expected.mode else mode, this != OFF)
        return true
    }

    companion object {
        // 雨雪、烟雾预设会联动车窗或雨刮，不替换、也不代为关闭。
        fun read(api: IHvac): CabinPreset? {
            val before = api.scene
            val on = api.isSceneOn
            if (before != api.scene) return null
            val preset = entries.singleOrNull { it.mode == before } ?: return null
            return if (!on) OFF else preset.takeUnless { it == OFF }
        }
    }
}

/** F510CV2 原车设置：只修改提示偏好，不触发寻车、门锁或灯光动作。 */
internal enum class CabinSetting(val label: String, val id: Int, val options: List<String>, val bytes: Boolean) {
    FOLLOW_HOME("伴你回家", 0x21705070, listOf("关闭", "开启"), true),
    LIGHT_DELAY("照明延时", 0x21705071, listOf("15 秒", "30 秒", "60 秒"), true),
    LOCATE_FEEDBACK("寻车提示", 0x21405343, listOf("闪灯", "闪灯和鸣笛"), false),
    LOCK_FEEDBACK("锁车提示", 0x21405335, listOf("闪灯", "闪灯和鸣笛"), false);

    fun decode(raw: Any?): Int? {
        val code = if (bytes) (raw as? ByteArray)?.singleOrNull()?.toInt() else raw as? Int
        return code?.takeIf { it in 1..options.size }
    }
}

internal data class CabinReading(val code: Int, val writable: Boolean)

internal data class CabinState(
    val preset: CabinPreset? = null,
    val settings: Map<CabinSetting, CabinReading> = emptyMap(),
) {
    fun allows(command: CabinCommand) = when (command) {
        is CabinCommand.Preset -> command.target.allowedFrom(preset)
        is CabinCommand.Setting -> settings[command.key]?.let { it.writable && it.code != command.value } == true
    }
}

internal sealed interface CabinCommand {
    data class Preset(val target: CabinPreset) : CabinCommand
    data class Setting(val key: CabinSetting, val value: Int) : CabinCommand {
        init { require(value in 1..key.options.size) }
    }
}
