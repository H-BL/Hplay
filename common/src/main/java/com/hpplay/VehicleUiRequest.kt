package com.hpplay

/** 只接收当前主屏手动点击后的无目标车厂界面请求。普通资源变更不表示点击「车辆」。 */
internal class VehicleUiRequest {
    private var tappedSession: Any? = null
    private var tappedAt = 0L

    fun tap(session: Any?, now: Long) {
        tappedSession = session
        tappedAt = now
    }

    fun consume(session: Any, now: Long, type: String, params: Map<String, Any?>): Boolean {
        if (type != "requestUI" || session !== tappedSession) return false
        tappedSession = null
        if (now - tappedAt !in 0L..1500L) return false
        return params.isEmpty() || (params.size == 1 && params["url"] == "")
    }
}
