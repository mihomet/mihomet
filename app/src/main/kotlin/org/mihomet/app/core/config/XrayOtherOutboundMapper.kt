package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XrayOtherOutboundMapper {

    fun shadowsocks(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        val srv = (settings["servers"] as? JsonArray)?.firstOrNull() as? JsonObject ?: settings
        val address = srv["address"]?.jsonPrimitive?.contentOrNull ?: return null
        val port = srv["port"]?.jsonPrimitive?.intOrNull ?: return null
        val method = srv["method"]?.jsonPrimitive?.contentOrNull ?: return null
        val password = srv["password"]?.jsonPrimitive?.contentOrNull ?: return null

        mutableMapOf(
            "name" to name,
            "type" to "ss",
            "server" to address,
            "port" to port,
            "cipher" to method,
            "password" to password
        )

    }

    fun trojan(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
            val srv = (settings["servers"] as? JsonArray)?.firstOrNull() as? JsonObject ?: settings
            val address = srv["address"]?.jsonPrimitive?.contentOrNull ?: return null
            val port = srv["port"]?.jsonPrimitive?.intOrNull ?: 443
            val password = srv["password"]?.jsonPrimitive?.contentOrNull ?: return null

            val map = mutableMapOf<String, Any>(
                "name" to name,
                "type" to "trojan",
                "server" to address,
                "port" to port,
                "password" to password,
                "network" to if (net == "splithttp") "xhttp" else net
            )
        map

    }

    fun http(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        // Xray http outbound -> mihomo http proxy (with optional basic auth).
        val address = settings["address"]?.jsonPrimitive?.contentOrNull ?: return null
        val port = settings["port"]?.jsonPrimitive?.intOrNull ?: 8080
        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "http",
            "server" to address,
            "port" to port
        )
        val users = settings["users"] as? JsonArray
        val user = users?.firstOrNull() as? JsonObject ?: settings
        user["user"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { map["username"] = it }
        user["pass"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
        (settings["headers"] as? JsonObject)?.let { headers ->
            map["headers"] = headers.mapValues { it.value.jsonPrimitive.content }
        }
        map

    }

    fun socks(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        // Xray socks outbound -> mihomo socks5.
        val address = settings["address"]?.jsonPrimitive?.contentOrNull ?: return null
        val port = settings["port"]?.jsonPrimitive?.intOrNull ?: 1080
        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "socks5",
            "server" to address,
            "port" to port
        )
        val users = settings["users"] as? JsonArray
        val user = users?.firstOrNull() as? JsonObject ?: settings
        user["user"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { map["username"] = it }
        user["pass"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
        map

    }

}
