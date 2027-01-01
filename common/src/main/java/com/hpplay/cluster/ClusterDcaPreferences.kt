package com.hpplay.cluster

import android.content.Context

/** User-selected/enabled Zone1 DCA pages and their steering-wheel order. */
object ClusterDcaPreferences {
    private const val PREFS = "cluster_dca"
    private const val KEY_ORDER = "order"

    val DEFAULT_ORDER = ClusterDcaPages.DEFAULT_ORDER

    fun loadOrder(context: Context): List<Int> {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ORDER, null)
            ?.split(',')
            ?.mapNotNull { it.toIntOrNull() }
            ?.filter { it in 0 until ClusterDcaPages.COUNT }
            ?.distinct()
            .orEmpty()
        return sanitize(stored)
    }

    fun saveOrder(context: Context, order: List<Int>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ORDER, sanitize(order).joinToString(","))
            .apply()
    }

    fun setEnabled(context: Context, page: Int, enabled: Boolean): List<Int> {
        val current = loadOrder(context)
        val next = when {
            enabled && page !in current -> sanitize(current + page)
            !enabled && page in current && current.size > 1 -> current - page
            else -> current
        }
        saveOrder(context, next)
        return next
    }

    fun move(context: Context, page: Int, delta: Int): List<Int> {
        val current = loadOrder(context).toMutableList()
        val from = current.indexOf(page)
        val to = (from + delta).coerceIn(0, current.lastIndex)
        if (from >= 0 && from != to) {
            current.add(to, current.removeAt(from))
            saveOrder(context, current)
        }
        return current
    }

    fun reset(context: Context): List<Int> {
        saveOrder(context, DEFAULT_ORDER)
        return DEFAULT_ORDER
    }

    private fun sanitize(order: List<Int>): List<Int> {
        val valid = order.filter { it in 0 until ClusterDcaPages.COUNT }.distinct()
        return valid.ifEmpty { listOf(ClusterDcaPages.MAP) }
    }
}
