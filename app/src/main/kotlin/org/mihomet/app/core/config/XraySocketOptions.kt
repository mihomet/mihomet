package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XraySocketOptions {
    fun apply(map: MutableMap<String, Any>, source: JsonObject, omitted: (String) -> Unit) {
        for ((key, value) in source) {
            if (key == "dialerProxy") continue // Resolved by the outbound graph.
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
