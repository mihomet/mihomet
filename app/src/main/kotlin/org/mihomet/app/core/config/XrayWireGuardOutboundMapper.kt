package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XrayWireGuardOutboundMapper {
    fun parse(name: String, settings: JsonObject): Map<String, Any>? {
        val peers = (settings["peers"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        fun peer(source: JsonObject): Map<String, Any>? {
            val endpoint = source["endpoint"]?.jsonPrimitive?.contentOrNull
            val server = endpoint?.substringBeforeLast(':')?.removeSurrounding("[", "]")
                ?: settings["address"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return null
            val port = endpoint?.substringAfterLast(':')?.toIntOrNull()
                ?: settings["port"]?.jsonPrimitive?.intOrNull ?: 51820
            val result = mutableMapOf<String, Any>("server" to server, "port" to port,
                "public-key" to (source["publicKey"]?.jsonPrimitive?.contentOrNull ?: ""))
            source["preSharedKey"]?.jsonPrimitive?.contentOrNull?.let { result["pre-shared-key"] = it }
            source["presharedKey"]?.jsonPrimitive?.contentOrNull?.let { result["pre-shared-key"] = it }
            (source["allowedIPs"] as? JsonArray)?.let { result["allowed-ips"] = it.map { ip -> ip.jsonPrimitive.content } }
            return result
        }
        val mapped = peers.mapNotNull(::peer)
        val first = mapped.firstOrNull() ?: return null
        val map = mutableMapOf<String, Any>("name" to name, "type" to "wireguard", "private-key" to
            (settings["secretKey"]?.jsonPrimitive?.contentOrNull ?: return null))
        map.putAll(first)
        if (mapped.size > 1) map["peers"] = mapped
        val addresses = (settings["address"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        addresses.firstOrNull { ':' !in it }?.let { map["ip"] = it.substringBefore('/') }
        addresses.firstOrNull { ':' in it }?.let { map["ipv6"] = it.substringBefore('/') }
        settings["mtu"]?.jsonPrimitive?.intOrNull?.let { map["mtu"] = it }
        settings["workers"]?.jsonPrimitive?.intOrNull?.let { map["workers"] = it }
        (settings["reserved"] as? JsonArray)?.let { map["reserved"] = it.map { byte -> byte.jsonPrimitive.int } }
        return map

    }
}
