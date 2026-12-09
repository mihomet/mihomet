package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XrayDatagramOutboundMapper {

    fun hysteria(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        // mihomo supports hysteria v1 natively — do NOT mislabel it as hysteria2.
        val serverSettings = (settings["servers"] as? JsonArray)?.firstOrNull()?.jsonObject
        fun nonBlank(source: JsonObject?, key: String): String? =
            (source?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        fun first(key: String): String? = nonBlank(settings, key) ?: nonBlank(serverSettings, key)

        val address = settings["address"]?.jsonPrimitive?.contentOrNull
            ?: serverSettings?.get("address")?.jsonPrimitive?.contentOrNull
            ?: return null
        val port = settings["port"]?.jsonPrimitive?.intOrNull
            ?: serverSettings?.get("port")?.jsonPrimitive?.intOrNull
            ?: 443
        val auth = first("auth")
        val authString = first("auth_str")
        val passwordAlias = first("password")
        val up = settings["up"]?.jsonPrimitive?.contentOrNull
            ?: settings["up_mbps"]?.jsonPrimitive?.intOrNull?.let { "$it Mbps" }
            ?: "50 Mbps"
        val down = settings["down"]?.jsonPrimitive?.contentOrNull
            ?: settings["down_mbps"]?.jsonPrimitive?.intOrNull?.let { "$it Mbps" }
            ?: "100 Mbps"
        val tlsSettings = streamSettings["tlsSettings"] as? JsonObject ?: JsonObject(emptyMap())

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "hysteria",
            "server" to address,
            "port" to port,
            "udp" to true,
            "up" to up,
            "down" to down
        )
        // Mihomo decodes auth as Base64 and uses it before auth-str when both exist.
        // Keep both fields when supplied; password is a legacy text alias only.
        auth?.let { map["auth"] = it }
        authString?.let { map["auth-str"] = it }
        if (auth == null && authString == null) passwordAlias?.let { map["auth-str"] = it }
        val sni = tlsSettings["serverName"]?.jsonPrimitive?.contentOrNull ?: address
        if (sni.isNotBlank() && !sni.matches(Regex("^[0-9.]+$"))) map["sni"] = sni
        map["alpn"] = listOf("h3")
        val allowInsecure = tlsSettings["allowInsecure"]?.jsonPrimitive?.booleanOrNull == true
        if (allowInsecure) map["skip-cert-verify"] = true
        map

    }

    fun hysteria2(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        val address = settings["address"]?.jsonPrimitive?.contentOrNull
            ?: (settings["servers"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("address")?.jsonPrimitive?.contentOrNull
            ?: return null
        val port = settings["port"]?.jsonPrimitive?.intOrNull
            ?: (settings["servers"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("port")?.jsonPrimitive?.intOrNull
            ?: 443
        val hysteriaSettings = streamSettings["hysteriaSettings"] as? JsonObject ?: JsonObject(emptyMap())
        val auth = hysteriaSettings["auth"]?.jsonPrimitive?.contentOrNull
            ?: settings["password"]?.jsonPrimitive?.contentOrNull
            ?: (settings["servers"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("password")?.jsonPrimitive?.contentOrNull
            ?: ""
        val tlsSettings = streamSettings["tlsSettings"] as? JsonObject ?: JsonObject(emptyMap())

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "hysteria2",
            "server" to address,
            "port" to port,
            "password" to auth,
            "udp" to true
        )
        val sni = tlsSettings["serverName"]?.jsonPrimitive?.contentOrNull ?: address
        if (sni.isNotBlank() && !sni.matches(Regex("^[0-9.]+$"))) map["sni"] = sni
        map["alpn"] = listOf("h3")

        val allowInsecure = tlsSettings["allowInsecure"]?.jsonPrimitive?.booleanOrNull == true
        if (allowInsecure) map["skip-cert-verify"] = true
        map

    }

    fun tuic(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        val address = settings["address"]?.jsonPrimitive?.contentOrNull ?: return null
        val port = settings["port"]?.jsonPrimitive?.intOrNull ?: 443
        val uuid = settings["uuid"]?.jsonPrimitive?.contentOrNull ?: ""
        val password = settings["password"]?.jsonPrimitive?.contentOrNull ?: ""
        val congestion = settings["congestion_controller"]?.jsonPrimitive?.contentOrNull ?: "bbr"
        val tlsSettings = streamSettings["tlsSettings"] as? JsonObject ?: JsonObject(emptyMap())

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "tuic",
            "server" to address,
            "port" to port,
            "uuid" to uuid,
            "password" to password,
            "congestion-controller" to congestion
        )
        settings["udp_relay_mode"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { map["udp-relay-mode"] = it }
        if (settings["reduce_rtt"]?.jsonPrimitive?.booleanOrNull == true) map["reduce-rtt"] = true
        if (settings["disable_sni"]?.jsonPrimitive?.booleanOrNull == true) map["disable-sni"] = true
        val sni = tlsSettings["serverName"]?.jsonPrimitive?.contentOrNull ?: address
        if (sni.isNotBlank() && !sni.matches(Regex("^[0-9.]+$"))) map["sni"] = sni
        val alpn = tlsSettings["alpn"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
        if (!alpn.isNullOrEmpty()) map["alpn"] = alpn
        val allowInsecure = tlsSettings["allowInsecure"]?.jsonPrimitive?.booleanOrNull == true
        if (allowInsecure) map["skip-cert-verify"] = true
        map

    }

}
