package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Audit original fields before normalization can erase malformed shapes or unsupported options. */
internal object XraySourceFields {
    // Compare the original JSON, not obj()/text(): malformed values must not look absent.
    fun asIs(value: JsonElement): Boolean = value is JsonPrimitive && value.isString &&
        (value.content.isEmpty() || value.content.lowercase() == "asis")

    fun strategy(value: JsonElement?, routing: Boolean): String? {
        if (value !is JsonPrimitive || !value.isString) return null
        if (asIs(value)) return "AsIs"
        val names = if (routing) listOf("IPOnDemand", "IPIfNonMatch") else listOf(
            "UseIP", "UseIPv4", "UseIPv6", "UseIPv4v6", "UseIPv6v4",
            "ForceIP", "ForceIPv4", "ForceIPv6", "ForceIPv4v6", "ForceIPv6v4"
        )
        return names.firstOrNull { it.lowercase() == value.content.lowercase() }
    }

    // Every mask is built separately; even an empty quicParams object triggers a build.
    fun emptyMask(value: JsonElement): Boolean = value is JsonObject && value.all { (key, masks) ->
        (key == "tcp" || key == "udp") && masks is JsonArray && masks.isEmpty()
    }

    fun muxInteger(value: JsonElement): Boolean = value is JsonPrimitive && !value.isString &&
        value.content.toShortOrNull() != null && value.content.matches(jsonInteger)

    private val jsonInteger = Regex("-?(?:0|[1-9][0-9]*)")
    private val udp443Policies = setOf("", "allow", "reject", "skip")

    fun muxPolicy(value: JsonElement): Boolean =
        value is JsonPrimitive && value.isString && value.content in udp443Policies

    // Xray builds the configuration even when disabled. Only enabled mux creates managers
    // or changes UDP/443 handling, and Mihomo smux is not a compatible implementation.
    fun auditMux(
        value: JsonElement, path: String, issue: (ConversionIssueCode, String) -> Unit,
        proxy: MutableMap<String, Any>? = null
    ) {
        if (value !is JsonObject) {
            issue(ConversionIssueCode.UNSUPPORTED_FIELD, path)
            return
        }
        var valid = true
        for ((key, setting) in value) {
            val field = when (key) {
                "enabled" -> if (setting == JsonPrimitive(false) || setting == JsonPrimitive(true)) continue else key
                "concurrency", "xudpConcurrency" -> if (muxInteger(setting)) continue else key
                "xudpProxyUDP443" -> if (muxPolicy(setting)) continue else key
                else -> "unmapped"
            }
            valid = false
            issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.$field")
        }
        if (value["enabled"] != JsonPrimitive(true)) return
        if (valid && proxy != null && org.mihomet.app.BuildConfig.XRAY_MUX) {
            val tcp = value["concurrency"]?.jsonPrimitive?.int ?: 0
            val udp = value["xudpConcurrency"]?.jsonPrimitive?.int ?: 0
            val policy = value.text("xudpProxyUDP443").ifEmpty { "reject" }
            val option = "$tcp:$udp:$policy"
            if (org.mihomet.app.core.capabilities.XrayMuxOptions.valid(proxy, option)) {
                proxy["xray-mux"] = option
                return
            }
        }
        issue(ConversionIssueCode.MUX_UNSUPPORTED, path)
    }

    fun safeName(key: String): String = key.takeIf { it in setOf("redirect", "domainStrategy", "userLevel", "fragment", "noises",
        "enableSessionResumption", "minVersion", "maxVersion", "cipherSuites", "masterKeyLog", "echConfigList", "echServerKeys",
        "tcpFastOpen", "tcpMptcp", "tcpKeepAliveIdle", "tcpKeepAliveInterval", "mark", "interface", "sendThrough", "finalmask",
        "costs", "baselines", "expected", "maxRTT", "tolerance") } ?: "unmapped"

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
            else -> emptyList()
        } + when (stream.text("security")) {
            "tls", "xtls" -> listOf("tlsSettings", "xtlsSettings")
            "reality" -> listOf("realitySettings")
            else -> emptyList()
        }
        return active.all { objectOrAbsent(stream[it]) }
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
        val stream = outbound.obj("streamSettings")
        when (XrayTransportOptions.network(stream)) {
            "ws", "websocket" -> {
                val ws = stream.obj("wsSettings")
                val path = "streamSettings.wsSettings"
                fields(ws, setOf("host", "path", "headers", "maxEarlyData", "earlyDataHeaderName",
                    "acceptProxyProtocol", "heartbeatPeriod"), path)
                // Xray reads acceptProxyProtocol only in the listener, never in the outbound dialer.
                ws["acceptProxyProtocol"]?.let {
                    if (it != JsonPrimitive(false) && it != JsonPrimitive(true)) omitted("$path.acceptProxyProtocol")
                }
                ws["heartbeatPeriod"]?.let {
                    if (it != JsonPrimitive(0) && (protocol !in setOf("vless", "vmess", "trojan") ||
                            XrayStreamTransportMapper.heartbeat(it) == null)) omitted("$path.heartbeatPeriod")
                }
            }
            "grpc" -> fields(stream.obj("grpcSettings"), setOf("serviceName", "multiMode", "user_agent"), "streamSettings.grpcSettings")
            "httpupgrade" -> fields(stream.obj("httpupgradeSettings"), setOf("host", "path", "headers"), "streamSettings.httpupgradeSettings")
            "http", "h2" -> fields(stream.obj("httpSettings"), setOf("host", "path"), "streamSettings.httpSettings")
            "tcp", "raw" -> {
                val tcp = stream.obj("tcpSettings").ifEmpty { stream.obj("rawSettings") }
                fields(tcp, setOf("header"), "streamSettings.tcpSettings")
                fields(tcp.obj("header"), setOf("type", "request"), "streamSettings.tcpSettings.header")
                fields(tcp.obj("header").obj("request"), setOf("method", "path", "headers"), "streamSettings.tcpSettings.header.request")
            }
        }
    }
}
