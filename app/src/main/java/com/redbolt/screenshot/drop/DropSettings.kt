package com.redbolt.screenshot.drop

import android.content.Context

data class DropMethodSetting(val id: String, val enabled: Boolean)

class DropSettings(context: Context) {
    private val prefs = context.getSharedPreferences("smart_drop_settings", Context.MODE_PRIVATE)

    fun methods(): List<DropMethodSetting> {
        val order = prefs.getString(KEY_ORDER, null)?.split(',')?.filter(String::isNotBlank)
            ?.let { saved -> DropMethodIds.DEFAULT_ORDER.sortedBy { saved.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } } }
            ?: DropMethodIds.DEFAULT_ORDER
        return order.map { id -> DropMethodSetting(id, id != DropMethodIds.IME && prefs.getBoolean("enabled_$id", id != DropMethodIds.CLIPBOARD)) }
    }

    fun enabledOrder(): List<String> = methods().filter { it.enabled }.map { it.id }

    fun setEnabled(id: String, enabled: Boolean) {
        if (id in DropMethodIds.DEFAULT_ORDER && id != DropMethodIds.IME) prefs.edit().putBoolean("enabled_$id", enabled).apply()
    }

    fun setOrder(ids: List<String>) {
        val normalized = (ids.filter { it in DropMethodIds.DEFAULT_ORDER } + DropMethodIds.DEFAULT_ORDER)
            .distinct().take(DropMethodIds.DEFAULT_ORDER.size)
        prefs.edit().putString(KEY_ORDER, normalized.joinToString(",")).apply()
    }

    fun reset() = prefs.edit().clear().apply()

    companion object { private const val KEY_ORDER = "method_order" }
}
