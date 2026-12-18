package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XrayTransportOptions {
    fun network(stream: JsonObject): String = stream.text("method").ifBlank { stream.text("network").ifBlank { "tcp" } }.lowercase()

    private val transports = mapOf(
        "vless" to setOf("tcp", "raw", "ws", "websocket", "grpc", "h2", "http", "xhttp", "splithttp", "httpupgrade"),
        "vmess" to setOf("tcp", "raw", "ws", "websocket", "grpc", "h2", "http", "kcp", "mkcp", "httpupgrade"),
        "trojan" to setOf("tcp", "raw", "ws", "websocket", "grpc", "httpupgrade")
    )

    fun supported(protocol: String, stream: JsonObject): Boolean {
        val allowed = transports[protocol] ?: when (protocol) {
            "http", "socks", "shadowsocks" -> setOf("tcp", "raw")
            else -> null
        }
        val network = network(stream)
        val security = stream.text("security")
        // Unlike Xray, the pinned Mihomo Trojan adapter always establishes TLS.
        if (protocol == "trojan" && security in setOf("", "none")) return false
        if (protocol in setOf("shadowsocks", "wireguard") && security !in setOf("", "none")) return false
        if (protocol in setOf("http", "socks") && security !in setOf("", "none", "tls")) return false
        return (allowed == null || network in allowed) && security in setOf("", "none", "tls", "reality", "xtls") &&
            (security != "reality" || protocol == "vless")
    }

    fun validReality(stream: JsonObject): Boolean {
        if (stream.text("security") != "reality") return true
        val reality = stream.obj("realitySettings")
        return ConverterSupport.validReality(realityPublicKey(reality), reality.text("shortId"))
    }

    // Xray treats a nonempty password as authoritative, even when publicKey is present.
    fun realityPublicKey(reality: JsonObject): String {
        val password = reality["password"]
        if (password == null || password is JsonNull) return reality.text("publicKey")
        if (password !is JsonPrimitive || !password.isString) return ""
        return password.content.ifEmpty { reality.text("publicKey") }
    }
}
