package com.hpplay.rail

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo

/** 只打开车厂公开的设置主界面，不传操作参数、不尝试内部页面。 */
internal object InterfaceProbe {
    private val settings = ComponentName("com.sgmw.lingos.setting", "com.sgmw.lingos.setting.MainActivity")

    fun openVehicleSettings(context: Context): Boolean = runCatching {
        val pm = context.packageManager
        val intent = pm.getLaunchIntentForPackage(settings.packageName) ?: return false
        if (intent.component != settings) return false
        val info = pm.getActivityInfo(settings, 0)
        if (!info.enabled || !info.exported || !info.permission.isNullOrEmpty() ||
            info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0) return false
        context.startActivity(android.content.Intent.makeMainActivity(settings))
    }.isSuccess
}
