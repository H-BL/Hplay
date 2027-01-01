package com.hpplay.cluster

import com.hpplay.lingfans.LingFansReading
import kotlin.math.roundToInt

/** 历史快照字段，仅保留离线解析，不作为车况提供方。 */
internal object LingFansClusterTelemetrySource {
    val KEYS = listOf(
        "vehicle.speed", "vehicle.gearName", "vehicle.gear", "vehicle.parking",
        "battery.soc", "battery.power", "vehicle.remainingRange",
        "charging.active", "charging.stateName",
        "body.doorsOpen", "body.door.driver", "body.door.passenger",
        "body.door.rearLeft", "body.door.rearRight", "body.door.tailgate",
    )
}

/** Pure mapping from the provider's reported values; no Android calls, directly unit-testable. */
object LingFansClusterTelemetry {
    private val doorLabels = linkedMapOf(
        "body.door.driver" to "左前",
        "body.door.passenger" to "右前",
        "body.door.rearLeft" to "左后",
        "body.door.rearRight" to "右后",
        "body.door.tailgate" to "后备箱",
    )

    fun map(readings: Map<String, LingFansReading>): ClusterTelemetrySnapshot {
        val speed = numberOk(readings, "vehicle.speed")?.takeIf { it in 0.0..300.0 }?.roundToInt()
        val parking = boolOk(readings, "vehicle.parking")
        val gear = stringOk(readings, "vehicle.gearName")?.trim()?.take(6)?.takeIf { it.isNotEmpty() }
            ?: if (parking == true) "P" else gearFromRaw(numberOk(readings, "vehicle.gear"))
        val soc = numberOk(readings, "battery.soc")?.takeIf { it in 0.0..100.0 }?.roundToInt()
        val range = numberOk(readings, "vehicle.remainingRange")?.takeIf { it > 0.0 }?.roundToInt()
        val packPower = numberOk(readings, "battery.power")
        val parked = parking == true || gear == "P"
        val charging = boolOk(readings, "charging.active")
            ?: numberOk(readings, "charging.active")?.let { it != 0.0 }
            ?: if (parked && packPower != null) packPower < 0.0 else null
        val openDoors = doorLabels.mapNotNull { (key, label) ->
            if (numberOk(readings, key) == 1.0) label else null
        }
        val anyDoor = boolOk(readings, "body.doorsOpen")
        return ClusterTelemetrySnapshot(
            speedKmh = speed,
            gear = gear,
            socPercent = soc,
            rangeKm = range,
            charging = charging,
            doorsOpen = if (openDoors.isNotEmpty()) true else anyDoor,
            openDoors = openDoors,
        )
    }

    private fun numberOk(readings: Map<String, LingFansReading>, key: String): Double? {
        val item = readings[key]?.takeIf { it.status == "ok" } ?: return null
        return when (val value = item.value) {
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull()
            else -> null
        }
    }

    private fun stringOk(readings: Map<String, LingFansReading>, key: String): String? =
        readings[key]?.takeIf { it.status == "ok" }?.value?.toString()?.takeIf { it.isNotEmpty() }

    private fun boolOk(readings: Map<String, LingFansReading>, key: String): Boolean? {
        val item = readings[key]?.takeIf { it.status == "ok" } ?: return null
        return when (val value = item.value) {
            is Boolean -> value
            is String -> when (value.lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
            else -> null
        }
    }

    /** Same two model families already supported by StatusRailView for a lagging translated gear. */
    private fun gearFromRaw(raw: Double?): String? = when (raw?.toInt()) {
        10, 3 -> "P"
        14, 2 -> "R"
        13, 0 -> "N"
        12, 1 -> "D"
        else -> null
    }
}
