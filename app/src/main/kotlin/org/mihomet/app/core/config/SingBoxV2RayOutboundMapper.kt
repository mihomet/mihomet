package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxV2RayOutboundMapper {
    fun parse(type: String, tag: String, server: String, port: Int, ob: JsonObject): Map<String, Any>? {
        return when (type) {
            "vless" -> {
                val uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null
                val flow = ob["flow"]?.jsonPrimitive?.contentOrNull ?: ""
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "vless",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid
                )
                if (flow.isNotBlank()) map["flow"] = flow
                ob["packet_encoding"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["packet-encoding"] = it }

                map
            }
            "vmess" -> {
                val uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null
                val alterId = ob["alter_id"]?.jsonPrimitive?.intOrNull ?: 0
                val security = ob["security"]?.jsonPrimitive?.contentOrNull ?: "auto"
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "vmess",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid,
                    "alterId" to alterId,
                    "cipher" to security
                )
                ob["packet_encoding"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["packet-encoding"] = it }
                ob["global_padding"]?.let { map["global-padding"] = it.jsonPrimitive.booleanOrNull ?: false }
                ob["authenticated_length"]?.let { map["authenticated-length"] = it.jsonPrimitive.booleanOrNull ?: false }
                map
            }
            "trojan" -> {
                val pass = ob["password"]?.jsonPrimitive?.contentOrNull ?: return null
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "trojan",
                    "server" to server,
                    "port" to port,
                    "password" to pass
                )
                map
            }
        else -> null
        }
    }
}
