package org.mihomet.app.core.config

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLDecoder

/** Shared URI decoding, authority, TLS and transport rules used by protocol parsers. */
internal object UriLinkSupport {
    fun parseHostPort(raw: String): Pair<String, String>? {
        val text = raw.trim().trimEnd('/')
        val (host, port) = if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 2) return null
            val rest = text.substring(close + 1)
            if (rest.isNotEmpty() && !rest.startsWith(':')) return null
            if (rest == ":") return null
            text.substring(1, close) to rest.removePrefix(":")
        } else {
            if (text.count { it == ':' } > 1) return null
            if (text.endsWith(':')) return null
            text.substringBefore(':') to text.substringAfter(':', "")
        }
        if (host.isBlank() || host.any { it.isWhitespace() || it in "@/?#" }) return null
        return host to port
    }


    fun parsePort(raw: String, default: Int): Int =
        (if (raw.isEmpty()) default else requireNotNull(raw.toIntOrNull())).also { require(it in 1..65535) }


    fun decodeComponent(raw: String): String = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")


    fun parseQueryParams(query: String): Map<String, String> {
        val params = linkedMapOf<String, String>()
        var duplicateSecurity = false
        for (pair in query.splitToSequence('&').filter(String::isNotEmpty)) {
            val key = decodeComponent(pair.substringBefore('='))
            val previous = params.put(key, decodeComponent(pair.substringAfter('=', "")))
            if (previous != null && key in setOf("pqv", "pbk", "sid", "security", "type")) duplicateSecurity = true
        }
        requirePortable(!duplicateSecurity || "pqv" !in params, "security")
        return params
    }

    fun applyLinkTls(map: MutableMap<String, Any>, params: Map<String, String>, server: String, default: String) {
        val security = params["security"].orEmpty().ifBlank { default }.lowercase()
        require(security in setOf("none", "tls", "reality"))
        requirePortable(map["type"] != "trojan" || security == "tls", "security", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        requirePortable(security != "reality" || map["type"] == "vless", "security", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        if (security == "none") return
        requirePortable(listOf("ech", "echConfig", "echConfigList", "certificate_public_key_sha256", "ca", "certificate").none { !params[it].isNullOrBlank() }, "security")
        val verification = kotlinx.serialization.json.buildJsonObject {
            params["pcs"]?.let { put("pinnedPeerCertSha256", kotlinx.serialization.json.JsonPrimitive(it)) }
            params["vcn"]?.let { put("verifyPeerCertByName", kotlinx.serialization.json.JsonPrimitive(it)) }
        }
        map.putAll(runCatching { XrayTlsVerification.options(verification) }.getOrElse {
            throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "security")
        })
        map["tls"] = true
        map[if (map["type"] == "trojan") "sni" else "servername"] = params["sni"].orEmpty().ifBlank { server }
        params["alpn"]?.takeIf { it.isNotBlank() }?.let { map["alpn"] = it.split(',') }
        params["fp"]?.takeIf { it.isNotBlank() }?.let { map["client-fingerprint"] = it }
        if (listOf("allowInsecure", "insecure", "skip-cert-verify").any { params[it] in setOf("1", "true") }) map["skip-cert-verify"] = true
        if (security == "reality") {
            require(ConverterSupport.validReality(params["pbk"].orEmpty(), params["sid"].orEmpty()))
            map["reality-opts"] = try {
                org.mihomet.app.core.capabilities.RealityVerification.options(
                    ConverterSupport.realityOptions(params["pbk"].orEmpty(), params["sid"].orEmpty()),
                    params["pqv"]?.takeIf { it.isNotEmpty() }
                )
            } catch (_: org.mihomet.app.core.AppException) {
                throw ConversionRejected(ConversionIssueCode.INVALID_NODE, "pqv")
            }
            map.putIfAbsent("client-fingerprint", "chrome")
        }
    }


    fun applyLinkTransport(map: MutableMap<String, Any>, params: Map<String, String>) {
        requirePortable(params["extra"].isNullOrBlank(), "transport.options")
        val network = when (val raw = params["type"].orEmpty().ifBlank { "tcp" }.lowercase()) {
            "raw" -> "tcp"
            "websocket" -> "ws"
            "splithttp" -> "xhttp"
            "http" -> "h2"
            "mkcp" -> "kcp"
            else -> raw
        }
        val allowed = when (map["type"]) {
            "vless" -> setOf("tcp", "ws", "grpc", "h2", "xhttp", "httpupgrade")
            "vmess" -> setOf("tcp", "ws", "grpc", "h2", "kcp", "httpupgrade")
            else -> setOf("tcp", "ws", "grpc", "httpupgrade")
        }
        requirePortable(network in allowed, "transport", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        map["network"] = network
        val path = params["path"].orEmpty().ifBlank { "/" }
        val host = params["host"].orEmpty()
        when (network) {
            "ws" -> map["ws-opts"] = mutableMapOf<String, Any>("path" to path).apply {
                if (host.isNotEmpty()) put("headers", mapOf("Host" to host))
                params["ed"]?.let { put("max-early-data", requireNotNull(it.toIntOrNull())) }
                params["eh"]?.let { put("early-data-header-name", it) }
            }
            "grpc" -> map["grpc-opts"] = mapOf("grpc-service-name" to params["serviceName"].orEmpty())
            "h2" -> map["h2-opts"] = mapOf("path" to path, "host" to host.split(',').filter(String::isNotEmpty))
            "httpupgrade" -> {
                map["network"] = "ws"
                map["ws-opts"] = mutableMapOf<String, Any>("path" to path, "v2ray-http-upgrade" to true).apply {
                    if (host.isNotEmpty()) put("headers", mapOf("Host" to host))
                }
            }
            "xhttp" -> map["$network-opts"] = mutableMapOf<String, Any>("path" to path).apply {
                if (host.isNotEmpty()) put("host", host)
                if (network == "xhttp") params["mode"]?.let { put("mode", it) }
            }
            "kcp" -> map["mkcp-opts"] = mutableMapOf<String, Any>().apply {
                params["seed"]?.let { put("seed", it) }
                params["headerType"]?.takeIf { it != "none" }?.let { put("header", it) }
            }
            "tcp" -> {
                require(params["headerType"].orEmpty() in setOf("", "none", "http"))
                if (params["headerType"] == "http") {
                    requirePortable(map["type"] in setOf("vless", "vmess"), "transport", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
                    map["network"] = "http"
                    map["http-opts"] = mapOf("path" to listOf(path), "headers" to mapOf("Host" to host.split(',').filter(String::isNotBlank)))
                }
            }
        }
    }

}
