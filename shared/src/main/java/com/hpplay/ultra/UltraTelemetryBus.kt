package com.hpplay.ultra

import com.hpplay.cluster.ClusterTelemetrySnapshot

/**
 * 基座 10021 → Apple 车辆状态通道。只在启动握手时短暂复用近期快照。
 */
object UltraTelemetryBus {
    @Volatile
    private var vehicle: UltraVehicleState? = null

    private var latest: ClusterTelemetrySnapshot? = null
    private var latestAtNs = 0L

    @Synchronized
    fun attach(state: UltraVehicleState) {
        vehicle = state
        if (System.nanoTime() - latestAtNs in 0 until 1_800_000_000L) latest?.let { state.onTelemetry(it) }
    }

    @Synchronized
    fun detach(state: UltraVehicleState) {
        if (vehicle === state) {
            vehicle = null
            latest = null
        }
    }

    fun publish(snapshot: ClusterTelemetrySnapshot) {
        val target = synchronized(this) {
            latest = snapshot
            latestAtNs = System.nanoTime()
            vehicle
        }
        target?.onTelemetry(snapshot)
    }
}
