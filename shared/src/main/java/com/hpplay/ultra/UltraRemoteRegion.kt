package com.hpplay.ultra

/** 985 Layout.lua 的 popover 区域，使用整张 1920×720 画布的坐标，不是本地页码。 */
@ConsistentCopyVisibility
data class UltraRemoteRegion internal constructor(
    val zone: UltraThemeCatalog.Zone,
    val x: Float, val y: Float, val width: Float, val height: Float,
    val transform: List<Float>, val opacity: Float, val radius: Float,
) {
    companion object {
        private fun vector(raw: Any?, size: Int): List<Float>? {
            if (raw !is List<*> || raw.size != size) return null
            return raw.map { (it as? Number)?.toFloat()?.takeIf(Float::isFinite) ?: return null }
        }

        internal fun parse(layoutId: String, regions: Any?): List<UltraRemoteRegion> {
            val entries = when (regions) {
                is Map<*, *> -> regions.values
                is List<*> -> regions
                else -> return emptyList()
            }
            val layout = UltraThemeCatalog.layout(layoutId) ?: return emptyList()
            val visible = linkedMapOf<String, UltraRemoteRegion>()
            for (entry in entries.asSequence().take(64)) {
                val fields = entry as? Map<*, *> ?: continue
                val id = fields["identifier"] as? String ?: continue
                if (!id.startsWith("popover:") || id.length > 512) continue
                val zoneId = id.substringAfter('?', "").split('&').firstOrNull { it.startsWith("zone=") }
                    ?.substringAfter('=') ?: continue
                val zone = UltraThemeCatalog.popoverZone(layout, zoneId) ?: continue
                val alpha = ((fields["cumulative_opacity"] ?: fields["opacity"]) as? Number)?.toFloat() ?: continue
                if (!alpha.isFinite() || alpha <= 0f) {
                    visible.remove(id)
                    continue
                }
                val (x, y, w, h) = vector(fields["bounds"], 4) ?: continue
                if (x < 0 || y < 0 || w <= 0 || h <= 0 || w > zone.width || h > zone.height ||
                    x + w > zone.x + zone.width || y + h > zone.y + zone.height) continue
                val transform = vector(fields["transform2D"], 6) ?: continue
                if (transform.take(4).any { it !in -8f..8f } || transform[4] !in -1920f..1920f ||
                    transform[5] !in -720f..720f) continue
                val radius = (fields["corner_radius"] as? Number)?.toFloat() ?: 0f
                if (!radius.isFinite() || radius < 0f) continue
                visible[id] = UltraRemoteRegion(zone, x, y, w, h, transform, alpha.coerceAtMost(1f),
                    radius.coerceAtMost(minOf(w, h) / 2f))
            }
            return visible.values.toList()
        }
    }
}
