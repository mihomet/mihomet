package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxDatagramOutboundMapper {
    fun parse(type: String, tag: String, server: String, port: Int, ob: JsonObject): Map<String, Any>? {
        return when (type) {
            "hysteria2" -> {
                val pass = ob["password"]?.jsonPrimitive?.contentOrNull ?: ""
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "hysteria2",
                    "server" to server,
                    "port" to port,
                    "password" to pass,
                    "udp" to true
                )
                val tlsObj = ob["tls"] as? JsonObject
                val sni = tlsObj?.get("server_name")?.jsonPrimitive?.contentOrNull
                    ?: if (!server.matches(Regex("^[0-9.]+$")) && !server.contains(":")) server else null
                if (!sni.isNullOrBlank()) map["sni"] = sni
                map["alpn"] = listOf("h3")

                val insecure = tlsObj?.get("insecure")?.jsonPrimitive?.booleanOrNull == true
                if (insecure) map["skip-cert-verify"] = true

                ob["up_mbps"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 }?.let { map["up"] = it }
                ob["down_mbps"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 }?.let { map["down"] = it }

                val serverPorts = SingBoxConversionValues.jsonStringList(ob["server_ports"]).joinToString(",")
                if (serverPorts.isNotBlank()) {
                    map["ports"] = serverPorts.replace(":", "-")
                }

                val obfs = ob["obfs"] as? JsonObject
                val obfsType = obfs?.get("type")?.jsonPrimitive?.contentOrNull
                val obfsPass = obfs?.get("password")?.jsonPrimitive?.contentOrNull
                if (!obfsType.isNullOrBlank() && !obfsPass.isNullOrBlank()) {
                    map["obfs"] = obfsType
                    map["obfs-password"] = obfsPass
                    val min = obfs["min_packet_size"]?.jsonPrimitive?.intOrNull
                    val max = obfs["max_packet_size"]?.jsonPrimitive?.intOrNull
                    if (min != null) map["obfs-min-packet-size"] = min
                    if (max != null) map["obfs-max-packet-size"] = max
                }
                map
            }
            "hysteria" -> {
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "hysteria",
                    "server" to server,
                    "port" to port,
                    // Text authentication maps to auth-str; auth is the binary form.
                    "auth-str" to (ob["auth_str"]?.jsonPrimitive?.contentOrNull
                        ?: ob["password"]?.jsonPrimitive?.contentOrNull ?: ""),
                    "udp" to true
                )
                val up = ob["up_mbps"]?.jsonPrimitive?.intOrNull?.let { "$it Mbps" }
                    ?: ob["up"]?.jsonPrimitive?.contentOrNull
                    ?: "50 Mbps"
                val down = ob["down_mbps"]?.jsonPrimitive?.intOrNull?.let { "$it Mbps" }
                    ?: ob["down"]?.jsonPrimitive?.contentOrNull
                    ?: "100 Mbps"
                map["up"] = up
                map["down"] = down
                val sni = (ob["tls"] as? JsonObject)?.get("server_name")?.jsonPrimitive?.contentOrNull
                if (!sni.isNullOrBlank()) map["sni"] = sni
                map
            }
            "tuic" -> {
                val uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: ""
                val pass = ob["password"]?.jsonPrimitive?.contentOrNull ?: ""
                // sing-box renamed the field across versions: accept both spellings.
                val cc = ob["congestion_control"]?.jsonPrimitive?.contentOrNull
                    ?: ob["congestion_controller"]?.jsonPrimitive?.contentOrNull ?: "bbr"
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "tuic",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid,
                    "password" to pass,
                    "congestion-controller" to cc
                )
                ob["udp_relay_mode"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["udp-relay-mode"] = it }
                if (ob["reduce_rtt"]?.jsonPrimitive?.booleanOrNull == true) map["reduce-rtt"] = true
                val alpn = SingBoxConversionValues.jsonStringList((ob["tls"] as? JsonObject)?.get("alpn"))
                if (alpn.isNotEmpty()) map["alpn"] = alpn
                val sni = (ob["tls"] as? JsonObject)?.get("server_name")?.jsonPrimitive?.contentOrNull
                if (!sni.isNullOrBlank()) map["sni"] = sni
                map
            }
        else -> null
        }
    }
}
