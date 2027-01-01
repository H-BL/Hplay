package com.hpplay.airplay

/**
 * 普通中控的 UI 选择。一个控制会话持有一份状态，仪表只由 uiSync 驱动。
 * 手机给的是要回传给它的界面标识，不在 Android 打开 URL，也不将其写入日志。
 */
internal class OrdinaryMainUiContext {
    @Volatile var enabled: Boolean? = null
        private set
    private var mainReady = false
    private var alternateUrls = emptySet<String>()
    private var pending: String? = null
    private var sent: String? = null

    @Synchronized
    fun negotiate(features: List<*>): Boolean {
        if (enabled != null) mainStreamClosed()
        val accepted = FEATURE in features && ALT_SCREEN in features
        enabled = accepted
        if (!accepted) pending = null
        return accepted
    }

    @Synchronized
    fun info(request: Map<String, Any?>) {
        if (enabled == false) return
        val alt = request["altScreenURLs"] as? List<*>
        if (alt != null) {
            alternateUrls = alt.filterIsInstance<String>().toSet()
            if (pending in alternateUrls) pending = null
        }
        // uiContextURLs 和 LastOnDisplayURLs 不是本次的显示请求。
        choose(request["uiContextNowOnDisplayURLs"] as? List<*>)
    }

    @Synchronized
    fun receive(type: String, params: Map<String, Any?>) {
        if (enabled != true) return
        for (key in listOf("uuid", "displayUUID")) {
            if (key in params && !AirPlayInfoPlist.MAIN_UUID.equals(params[key] as? String, ignoreCase = true)) return
        }
        when (type) {
            "suggestUI" -> choose(params["urls"] as? List<*>)
            "changeUIContext" -> choose(listOf(params["url"]))
        }
    }

    private fun choose(candidates: List<*>?) {
        val selected = candidates?.firstOrNull { url ->
            url is String && url.length in 1..4096 && url.isNotBlank() && url.none { it.isISOControl() } &&
                url !in alternateUrls && !url.contains("/instrumentcluster", ignoreCase = true)
        } as? String ?: return
        pending = selected.takeUnless { it == sent }
    }

    @Synchronized fun mainStreamReady() { mainReady = true }

    @Synchronized fun mainStreamClosed() {
        mainReady = false
        sent = null
        pending = null
    }

    /** SETUP 应答已写出，且事件通道可用后才投递；未写出时保留最新选择。 */
    @Synchronized
    fun flush(send: (Map<String, Any?>) -> Boolean) {
        if (enabled != true || !mainReady) return
        val url = pending ?: return
        val command = linkedMapOf("type" to "showUI", "params" to linkedMapOf(
            "uuid" to AirPlayInfoPlist.MAIN_UUID, "url" to url,
        ))
        if (send(command)) {
            sent = url
            pending = null
        }
    }

    companion object {
        const val FEATURE = "uiContext"
        const val ALT_SCREEN = "altScreen"
    }
}
