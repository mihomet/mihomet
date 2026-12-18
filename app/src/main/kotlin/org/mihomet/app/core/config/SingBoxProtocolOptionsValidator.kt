package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxProtocolOptionsValidator {
    fun validate(outbound: JsonObject, type: String) {
        fun text(key: String) = (outbound[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (type in setOf("vless", "vmess")) requirePortable(text("packet_encoding") in setOf("", "xudp", "packetaddr"), "packet_encoding")
        if (type == "hysteria2") validateHysteriaObfs(outbound["obfs"])
        if (type == "wireguard") validateWireGuard(outbound)
        if (type == "socks") require(text("version") in setOf("", "5"))
        if ("network" in outbound) require(text("network") in setOf("", "tcp", "udp", "tcp,udp"))
        if (type == "shadowsocks") require(text("plugin") in setOf("", "obfs-local", "simple-obfs", "v2ray-plugin"))
        if (type == "vless") require(text("flow") in setOf("", "xtls-rprx-vision"))
        if (outbound["udp_over_tcp"].let { it != null && it != JsonPrimitive(false) }) error("Incompatible UDP encapsulation")
        validateMultiplex(outbound["multiplex"] as? JsonObject, type)
    }

    fun validServerPorts(value: JsonElement?): Boolean {
        val ports = when (value) {
            is JsonPrimitive -> if (value.isString) listOf(value.content) else return false
            is JsonArray -> {
                if (value.any { (it as? JsonPrimitive)?.isString != true }) return false
                value.map { it.jsonPrimitive.content }
            }
            else -> return false
        }
        return ports.isNotEmpty() && ports.all { SingBoxConversionValues.parsePortRange(it) != null }
    }

    private fun validateWireGuard(outbound: JsonObject) {
        val addresses = SingBoxConversionValues.jsonStringList(outbound["local_address"])
        requirePortable(addresses.isNotEmpty() && addresses.all { MihomoRuleSyntax.ipTerm(false, it) != null } &&
            addresses.count { ':' in it } <= 1 && addresses.count { ':' !in it } <= 1, "local_address")
        val reserved = outbound["reserved"] ?: return
        val bytes = if (reserved is JsonArray) {
            reserved.map { it.jsonPrimitive.int }
        } else {
            java.util.Base64.getDecoder().decode(reserved.jsonPrimitive.content).map { it.toInt() and 255 }
        }
        requirePortable(bytes.size == 3 && bytes.all { it in 0..255 }, "reserved")
    }

    private fun validateMultiplex(mux: JsonObject?, type: String) {
        if (mux?.get("enabled") != JsonPrimitive(true)) return
        require(type in setOf("vless", "vmess", "trojan", "shadowsocks"))
        require(mux.keys.all { it in setOf("enabled", "protocol", "max_connections", "min_streams", "max_streams", "padding") })
        require((mux["protocol"] as? JsonPrimitive)?.contentOrNull in setOf(null, "", "smux", "yamux", "h2mux"))
    }

    private fun validateHysteriaObfs(value: JsonElement?) {
        if (value == null) return
        requirePortable(value is JsonObject, "obfs")
        val obfs = value as JsonObject
        requirePortable(obfs.keys.all { it in setOf("type", "password", "min_packet_size", "max_packet_size") }, "obfs")
        val obfsType = (obfs["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val min = (obfs["min_packet_size"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val max = (obfs["max_packet_size"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if ("min_packet_size" in obfs || "max_packet_size" in obfs) {
            requirePortable(obfsType == "gecko" && min != null && max != null && min in 1..2048 && max in 1..2048 && min <= max, "obfs")
        }
    }
}
