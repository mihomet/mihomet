package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XraySocketOptions {
    private val timers = setOf("tcpKeepAliveIdle", "tcpKeepAliveInterval")

    private fun keepAlive(map: MutableMap<String, Any>, source: JsonObject): Boolean {
        if (!org.mihomet.app.BuildConfig.XRAY_KEEP_ALIVE || source.keys.none { it in timers }) return false
        val values = timers.map { key ->
            val raw = source[key] ?: return@map 0
            if (raw !is JsonPrimitive || raw.isString) return false
            raw.intOrNull ?: return false
        }
        val value = values.joinToString(":")
        if (!org.mihomet.app.core.capabilities.XrayKeepAlive.valid(map, value)) return false
        map["xray-keep-alive"] = value
        return true
    }

    fun apply(map: MutableMap<String, Any>, source: JsonObject, omitted: (String) -> Unit) {
        val applied = keepAlive(map, source)
        for ((key, value) in source) {
            if (key == "dialerProxy" || applied && key in timers) continue // Resolved by the outbound graph.
            val primitive = (value as? JsonPrimitive)?.takeUnless { it.isString || it is JsonNull }
            val boolean = primitive?.booleanOrNull
            when {
                key == "tcpMptcp" && boolean != null -> map["mptcp"] = boolean
                key == "tcpFastOpen" && boolean != null -> map["tfo"] = boolean
                key == "tcpFastOpen" && primitive?.intOrNull != null -> {
                    val queue = primitive.intOrNull!!
                    // On an outbound socket Xray uses only the sign; zero leaves the OS default.
                    if (queue != 0) map["tfo"] = queue > 0
                }
                else -> omitted("streamSettings.sockopt.${XraySourceFields.safeName(key)}")
            }
        }
    }
}
