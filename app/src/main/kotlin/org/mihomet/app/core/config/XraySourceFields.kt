package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import org.mihomet.app.core.config.XrayJsonConverter.obj
import org.mihomet.app.core.config.XrayJsonConverter.text

/** Audit original fields before normalization can erase malformed shapes or unsupported options. */
internal object XraySourceFields {
    fun safeName(key: String): String = key.takeIf { it in setOf("redirect", "domainStrategy", "userLevel", "fragment", "noises",
        "enableSessionResumption", "minVersion", "maxVersion", "cipherSuites", "masterKeyLog", "echConfigList", "echServerKeys",
        "tcpFastOpen", "tcpKeepAliveIdle", "tcpKeepAliveInterval", "mark", "interface", "sendThrough", "finalmask") } ?: "unmapped"

    private fun objectOrAbsent(value: JsonElement?): Boolean = value == null || value is JsonNull || value is JsonObject

    fun validShape(outbound: JsonObject): Boolean {
        if (!objectOrAbsent(outbound["settings"]) || !objectOrAbsent(outbound["streamSettings"]) || !objectOrAbsent(outbound["proxySettings"])) return false
        val stream = outbound.obj("streamSettings")
        if (!objectOrAbsent(stream["sockopt"])) return false
        if (listOf("network", "method", "security").any { key ->
                val value = stream[key]
                value != null && value !is JsonNull && (value !is JsonPrimitive || !value.isString)
            }) return false
        val active = when (XrayTransportOptions.network(stream)) {
            "tcp", "raw" -> listOf("tcpSettings", "rawSettings")
            "ws", "websocket" -> listOf("wsSettings")
            "grpc" -> listOf("grpcSettings")
            "httpupgrade" -> listOf("httpupgradeSettings")
            "xhttp", "splithttp" -> listOf("xhttpSettings", "splithttpSettings")
            "http", "h2" -> listOf("httpSettings")
            "kcp", "mkcp" -> listOf("kcpSettings", "mkcpSettings")
            "hysteria" -> listOf("hysteriaSettings")
            else -> emptyList()
        } + when (stream.text("security")) {
            "tls", "xtls" -> listOf("tlsSettings", "xtlsSettings")
            "reality" -> listOf("realitySettings")
            else -> emptyList()
        }
        if (!active.all { objectOrAbsent(stream[it]) }) return false
        if (outbound.text("protocol").equals("wireguard", ignoreCase = true)) {
            val settings = outbound.obj("settings")
            val peers = settings["peers"]
            if (peers != null && peers !is JsonNull &&
                (peers !is JsonArray || peers.any { peer ->
                    val obj = peer as? JsonObject ?: return@any true
                    val allowed = obj["allowedIPs"]
                    allowed != null && allowed !is JsonNull &&
                        (allowed !is JsonArray || allowed.any { it !is JsonPrimitive || !it.jsonPrimitive.isString })
                })
            ) return false
            val remoteDns = settings["remoteDNS"]
            if (remoteDns != null && remoteDns !is JsonNull &&
                (remoteDns !is JsonArray || remoteDns.any { it !is JsonPrimitive || !it.jsonPrimitive.isString })
            ) return false
            val address = settings["address"]
            if (address != null && address !is JsonNull &&
                (address !is JsonArray || address.any { it !is JsonPrimitive || !it.jsonPrimitive.isString })
            ) return false
        }
        return true
    }

    fun reportUnmappedFields(outbound: JsonObject, settings: JsonObject, omitted: (String) -> Unit) {
        fun fields(source: JsonObject, mapped: Set<String>, path: String) {
            // Unknown keys can themselves contain credentials; persist only generated schema paths.
            if (source.keys.any { it !in mapped }) omitted("$path.unmapped")
            if ((source["level"] as? JsonPrimitive)?.intOrNull?.let { it != 0 } == true) omitted("$path.level")
        }
        fields(outbound, setOf("protocol", "tag", "settings", "streamSettings", "proxySettings", "mux", "remarks"), "outbound")
        fields(outbound.obj("proxySettings"), setOf("tag", "transportLayer"), "proxySettings")
        val protocol = outbound.text("protocol").lowercase()
        val common = setOf("address", "port", "level", "email", "servers")
        val keys = when (protocol) {
            "vless" -> setOf("id", "flow", "encryption", "packetEncoding")
            "vmess" -> setOf("id", "alterId", "security", "packetEncoding")
            "hysteria" -> if (XrayTransportOptions.network(outbound.obj("streamSettings")) == "udp") {
                setOf("auth", "auth_str", "password", "up", "down", "up_mbps", "down_mbps", "obfs", "disable_udp")
            } else setOf("version")
            "hysteria2" -> setOf("password", "auth", "up", "down", "up_mbps", "down_mbps", "obfs", "obfsPassword", "version")
            "wireguard" -> setOf("secretKey", "address", "peers", "mtu", "reserved", "remoteDNS", "noKernelTun", "workers")
            "trojan" -> setOf("password")
            "shadowsocks" -> setOf("method", "password")
            "http" -> setOf("users", "user", "pass", "headers")
            "socks" -> setOf("users", "user", "pass")
            // These legacy panel extensions have their own parsers, outside the Xray mapping scope.
            else -> null
        }
        if (keys != null) {
            fields(settings, common + keys, "settings")
            (settings["servers"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { fields(it, common + keys, "settings.servers") }
            (settings["users"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { fields(it, setOf("user", "pass", "level", "email"), "settings.users") }
        }
        if (protocol == "wireguard") {
            (settings["peers"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach {
                fields(it, setOf("publicKey", "preSharedKey", "presharedKey", "endpoint", "keepAlive", "allowedIPs", "level", "email"), "settings.peers")
            }
            val keepalives = (settings["peers"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                .map { (it["keepAlive"] as? JsonPrimitive)?.intOrNull ?: 0 }.distinct()
            if (keepalives.size > 1) omitted("settings.peers.keepAlive")
            val addresses = (settings["address"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
            if (addresses.count { ':' in it } > 1 || addresses.count { ':' !in it } > 1) omitted("settings.address")
            if ((settings["noKernelTun"] as? JsonPrimitive)?.booleanOrNull == true) {
                omitted("settings.noKernelTun")
            }
        }
        if (protocol == "hysteria" && XrayTransportOptions.network(outbound.obj("streamSettings")) == "udp" &&
            (settings["disable_udp"] as? JsonPrimitive)?.booleanOrNull == true
        ) {
            omitted("settings.disable_udp")
        }
        val stream = outbound.obj("streamSettings")
        when (XrayTransportOptions.network(stream)) {
            "ws", "websocket" -> fields(stream.obj("wsSettings"), setOf("host", "path", "headers", "maxEarlyData", "earlyDataHeaderName"), "streamSettings.wsSettings")
            "grpc" -> fields(stream.obj("grpcSettings"), setOf("serviceName", "multiMode", "user_agent"), "streamSettings.grpcSettings")
            "httpupgrade" -> fields(stream.obj("httpupgradeSettings"), setOf("host", "path", "headers"), "streamSettings.httpupgradeSettings")
            "http", "h2" -> fields(stream.obj("httpSettings"), setOf("host", "path"), "streamSettings.httpSettings")
            "tcp", "raw" -> {
                val tcp = stream.obj("tcpSettings").ifEmpty { stream.obj("rawSettings") }
                fields(tcp, setOf("header"), "streamSettings.tcpSettings")
                fields(tcp.obj("header"), setOf("type", "request"), "streamSettings.tcpSettings.header")
                fields(tcp.obj("header").obj("request"), setOf("method", "path", "headers"), "streamSettings.tcpSettings.header.request")
            }
            "hysteria" -> {
                val hysteria = stream.obj("hysteriaSettings")
                fields(hysteria, setOf("version", "auth", "udpIdleTimeout", "masquerade"), "streamSettings.hysteriaSettings")
                if ((hysteria["udpIdleTimeout"] as? JsonPrimitive)?.intOrNull?.let { it != 0 } == true) {
                    omitted("streamSettings.hysteriaSettings.udpIdleTimeout")
                }
                if (hysteria["masquerade"] != null && hysteria["masquerade"] !is JsonNull) {
                    omitted("streamSettings.hysteriaSettings.masquerade")
                }
            }
        }
    }
}
