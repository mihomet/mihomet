package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxOtherOutboundMapper {
    fun parse(type: String, tag: String, server: String, port: Int, ob: JsonObject): Map<String, Any>? {
        return when (type) {
            "shadowsocks" -> {
                val method = ob["method"]?.jsonPrimitive?.contentOrNull ?: return null
                val password = ob["password"]?.jsonPrimitive?.contentOrNull ?: return null
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "ss",
                    "server" to server,
                    "port" to port,
                    "cipher" to method,
                    "password" to password
                )
                val plugin = ob["plugin"]?.jsonPrimitive?.contentOrNull
                val pluginOpts = ob["plugin_opts"]?.jsonPrimitive?.contentOrNull
                if (!plugin.isNullOrBlank()) {
                    ShadowsocksPlugin.apply(map, plugin, pluginOpts.orEmpty())
                }
                map
            }
            "http" -> {
                // sing-box http outbound -> mihomo http proxy.
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "http",
                    "server" to server,
                    "port" to port
                )
                ob["username"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["username"] = it }
                ob["password"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
                map
            }
            "anytls" -> {
                // mihomo supports the anytls protocol natively.
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "anytls",
                    "server" to server,
                    "port" to port,
                    "password" to (ob["password"]?.jsonPrimitive?.contentOrNull ?: "")
                )
                map
            }
            "wireguard" -> {
                val privateKey = ob["private_key"]?.jsonPrimitive?.contentOrNull ?: ""
                val peerPublicKey = ob["peer_public_key"]?.jsonPrimitive?.contentOrNull ?: ""
                val preSharedKey = ob["pre_shared_key"]?.jsonPrimitive?.contentOrNull
                // sing-box allows local_address as either an array or a single string
                val localAddress = SingBoxConversionValues.jsonStringList(ob["local_address"])

                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "wireguard",
                    "server" to server,
                    "port" to port,
                    "private-key" to privateKey,
                    "public-key" to peerPublicKey
                )
                localAddress.firstOrNull { ':' !in it }?.let { map["ip"] = it.substringBefore('/') }
                localAddress.firstOrNull { ':' in it }?.let { map["ipv6"] = it.substringBefore('/') }
                if (!preSharedKey.isNullOrBlank()) map["pre-shared-key"] = preSharedKey
                // reserved: either a [n,n,n] array or a base64 string — mihomo
                // takes the array form
                when (val reserved = ob["reserved"]) {
                    is kotlinx.serialization.json.JsonArray -> {
                        val list = reserved.mapNotNull { it.jsonPrimitive.contentOrNull?.toIntOrNull() }
                        if (list.size == 3) map["reserved"] = list
                    }
                    is kotlinx.serialization.json.JsonPrimitive -> runCatching {
                        val bytes = java.util.Base64.getDecoder().decode(reserved.content)
                        if (bytes.size == 3) {
                            map["reserved"] = listOf(
                                bytes[0].toInt() and 0xFF,
                                bytes[1].toInt() and 0xFF,
                                bytes[2].toInt() and 0xFF
                            )
                        }
                    }
                    else -> {}
                }
                ob["mtu"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 }?.let { map["mtu"] = it }
                map
            }
            "ssh" -> {
                // mihomo supports the ssh protocol natively (same field names).
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "ssh",
                    "server" to server,
                    "port" to port,
                    "username" to (ob["user"]?.jsonPrimitive?.contentOrNull ?: "root")
                )
                ob["password"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
                ob["private_key"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["private-key"] = it }
                ob["private_key_path"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["private-key-path"] = it }
                SingBoxConversionValues.jsonStringList(ob["host_key"]).takeIf { it.isNotEmpty() }?.let { map["host-key"] = it }
                val hk = (ob["host_key_algorithms"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                if (!hk.isNullOrEmpty()) map["host-key-algorithms"] = hk
                map
            }
            "socks" -> {
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "socks5",
                    "server" to server,
                    "port" to port
                )
                ob["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it == "4" }
                    ?.let { map["version"] = "4" }
                ob["username"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["username"] = it }
                ob["password"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
                map
            }
        else -> null
        }
    }
}
