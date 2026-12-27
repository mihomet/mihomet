package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import org.mihomet.app.BuildConfig
import org.mihomet.app.core.capabilities.XrayFragmentOptions

internal object XrayFragment {
    private val fields = setOf("packets", "length", "lengths", "delay", "delays", "maxSplit")

    // A chain cannot be partially reordered. Only one TCP mask with no UDP masks is supported.
    fun apply(proxy: MutableMap<String, Any>, mask: JsonElement): Boolean {
        if (!BuildConfig.XRAY_FRAGMENT || mask !is JsonObject || !XraySourceFields.emptyMask(JsonObject(mask - "tcp"))) return false
        val entry = (mask["tcp"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return false
        val option = encode(entry) ?: return false
        if (!XrayFragmentOptions.valid(proxy, option)) return false
        proxy["xray-fragment"] = option
        // Xray ignores the legacy interval key here. Do not silently reinterpret it as delay.
        return "interval" !in entry.obj("settings")
    }

    fun encode(entry: JsonObject): String? {
        if (entry.keys != setOf("type", "settings") || entry["type"] != JsonPrimitive("fragment")) return null
        val settings = entry.obj("settings")
        if (settings.keys.any { it !in fields && it != "interval" } || !settings.text("packets").equals("tlshello", true)) return null
        val lengths = series(settings, "length", 65535) ?: return null
        val delays = series(settings, "delay", 1000) ?: return null
        val splits = scalar(settings["maxSplit"], 65535) ?: return null
        return "tlshello:$lengths:$delays:$splits"
    }

    private fun scalar(value: JsonElement?, limit: Int): String? =
        if (value == null) "0" else (value as? JsonPrimitive)?.content?.takeIf { XrayFragmentOptions.range(it, limit) }

    private fun series(settings: JsonObject, key: String, limit: Int): String? {
        val fallback = scalar(settings[key], limit) ?: return null
        val items = settings[key + "s"] ?: return fallback
        if (items !is JsonArray || items.size > 64) return null
        return if (items.isEmpty()) fallback else items.map { scalar(it, limit) ?: return null }.joinToString(",")
    }
}
