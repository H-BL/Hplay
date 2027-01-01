package com.hpplay.lingfans

/** 只用于解析旧快照的兼容数据类型，不访问桌面或下发控制。 */
data class LingFansReading(val key: String, val value: Any?, val status: String)

internal object LingFansClient {
    enum class Result {
        QUEUED, RUNNING, SENT, REJECTED, SUPERSEDED, EXPIRED, BACKGROUND_DENIED, UNCONFIRMED;

        val pending get() = this == QUEUED || this == RUNNING
        val accepted get() = pending || this == SENT

        companion object {
            fun parse(status: String): Result = entries.firstOrNull { it.name == status } ?: UNCONFIRMED
        }
    }
}
