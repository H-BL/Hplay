package com.hpplay.cluster

/**
 * User-selectable instrument cluster output mode (settings: 五菱仪表投屏方式).
 *
 * OFF      no instrument display is advertised at all.
 * MAPCAST  classic projection: the 1280x480 panel is advertised so the iPhone streams its
 *          navigation/map picture (type 111) and the head unit forwards it over WCV1; the
 *          CarPlay Ultra theme protocol (uiSync / vehicleState) is NOT offered, so any iPhone
 *          works and the hub's own HUD can sit on top of the full-screen map.
 * ULTRA    手机通过 uiSync 选择布局、配色，方向盘默认直接操作仪表旋钮 HID。
 *          车端按主题区域适配 10021 车况，动态内容区始终由手机控制。
 */
enum class ClusterCastMode(val storageValue: String) {
    OFF("off"),
    MAPCAST("mapcast"),
    ULTRA("ultra");

    val clusterEnabled: Boolean get() = this != OFF
    val themeProtocol: Boolean get() = this == ULTRA

    companion object {
        fun fromStorage(value: String?): ClusterCastMode =
            entries.firstOrNull { it.storageValue == value } ?: OFF
    }
}
