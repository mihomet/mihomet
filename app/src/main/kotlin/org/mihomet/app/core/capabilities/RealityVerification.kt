package org.mihomet.app.core.capabilities

import java.util.Base64

internal object RealityVerification {
    private enum class Placement { GENERAL, PROXIES, OUTBOUND, PROVIDERS, PROVIDER, INLINE_PAYLOAD, WEBSOCKET, XHTTP, DOWNLOAD, REALITY_OPTIONS }

    fun validateKey(key: Any?) {
        val text = key as? String ?: CoreCapabilities.refuse()
        if (text.length != 2603 || !text.matches(Regex("[A-Za-z0-9_-]+")) ||
            runCatching { Base64.getUrlDecoder().decode(text).size }.getOrNull() != 1952) CoreCapabilities.refuse()
    }

    fun options(base: Map<String, Any>, key: Any?): Map<String, Any> {
        if (key == null) return base
        validateKey(key)
        return base + ("mldsa65-verify" to requireNotNull(key))
    }

    fun validSpiderPath(path: String): Boolean =
        path.length in 1..2048 && path.startsWith('/') && !path.startsWith("//") &&
            path.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/._~-" }

    fun validateTree(
        root: Map<*, *>,
        onMux: () -> Unit = {},
        onFragment: () -> Unit = {},
        onHeartbeat: () -> Unit = {},
        onKeepAlive: () -> Unit = {},
        onSpiderPath: () -> Unit = {}
    ): Boolean {
        var verified = false
        var remaining = 200_000
        fun visit(value: Any?, depth: Int, placement: Placement) {
            if (depth > 24 || --remaining < 0) CoreCapabilities.refuse()
            when (value) {
                is Map<*, *> -> {
                    if ("xray-heartbeat" in value) {
                        val period = value["xray-heartbeat"]
                        if (placement != Placement.WEBSOCKET || (period !is Int && period !is Long) ||
                            period.toString().toLong() !in 1L..4294967295L ||
                            (value["v2ray-http-upgrade"] ?: false) != false) CoreCapabilities.refuse()
                        onHeartbeat()
                    }
                    if ("xray-keep-alive" in value) {
                        val setting = value["xray-keep-alive"] as? String ?: CoreCapabilities.refuse()
                        if (placement != Placement.OUTBOUND || !XrayKeepAlive.valid(value, setting)) CoreCapabilities.refuse()
                        onKeepAlive()
                    }
                    if ("xray-fragment" in value) {
                        val setting = value["xray-fragment"] as? String ?: CoreCapabilities.refuse()
                        if (placement != Placement.OUTBOUND || !XrayFragmentOptions.valid(value, setting)) CoreCapabilities.refuse()
                        onFragment()
                    }
                    if ("xray-mux" in value) {
                        val setting = value["xray-mux"] as? String ?: CoreCapabilities.refuse()
                        if (placement != Placement.OUTBOUND || !XrayMuxOptions.valid(value, setting)) CoreCapabilities.refuse()
                        onMux()
                    }
                    if ("spider-path" in value) {
                        val path = value["spider-path"] as? String ?: CoreCapabilities.refuse()
                        if (placement != Placement.REALITY_OPTIONS || !validSpiderPath(path) ||
                            (value["public-key"] as? String).isNullOrBlank()) CoreCapabilities.refuse()
                        onSpiderPath()
                    }
                    if ("mldsa65-verify" in value) {
                        if (placement != Placement.REALITY_OPTIONS) CoreCapabilities.refuse()
                        verified = true
                        validateKey(value["mldsa65-verify"])
                        val key = value["public-key"] as? String ?: CoreCapabilities.refuse()
                        val shortId = if ("short-id" in value) value["short-id"] as? String ?: CoreCapabilities.refuse() else ""
                        if (key.length != 43 || runCatching { Base64.getUrlDecoder().decode(key).size }.getOrNull() != 32 ||
                            !shortId.matches(Regex("(?:[0-9a-fA-F]{2}){0,8}"))) CoreCapabilities.refuse()
                    }
                    value.forEach { (rawKey, child) ->
                        val key = rawKey as? String
                        val childPlacement = when {
                            placement == Placement.GENERAL && value === root && key == "proxies" -> Placement.PROXIES
                            placement == Placement.GENERAL && value === root && key == "proxy-providers" -> Placement.PROVIDERS
                            placement == Placement.PROVIDERS && child is Map<*, *> -> Placement.PROVIDER
                            placement == Placement.PROVIDER && key == "payload" && value["type"] == "inline" -> Placement.INLINE_PAYLOAD
                            placement == Placement.OUTBOUND && key == "ws-opts" && value["network"] == "ws" &&
                                value["type"] in setOf("vless", "vmess", "trojan") && child is Map<*, *> -> Placement.WEBSOCKET
                            // Stage 7 parses one independent VLESS XHTTP download TLS stream.
                            placement == Placement.OUTBOUND && key == "xhttp-opts" && value["type"] == "vless" &&
                                value["network"] == "xhttp" && child is Map<*, *> -> Placement.XHTTP
                            placement == Placement.XHTTP && key == "download-settings" && value["mode"] != "stream-one" &&
                                child is Map<*, *> -> Placement.DOWNLOAD
                            placement == Placement.DOWNLOAD && key == "reality-opts" && value["tls"] == true &&
                                child is Map<*, *> -> Placement.REALITY_OPTIONS
                            placement == Placement.OUTBOUND && key == "reality-opts" && child is Map<*, *> &&
                                value["type"] in setOf("vless", "vmess", "trojan") &&
                                value["tls"] == true &&
                                value["network"] in setOf(null, "", "tcp", "grpc", "h2", "http", "xhttp") -> Placement.REALITY_OPTIONS
                            else -> Placement.GENERAL
                        }
                        visit(child, depth + 1, childPlacement)
                    }
                }
                is List<*> -> value.forEach { child ->
                    val childPlacement = if (placement == Placement.PROXIES || placement == Placement.INLINE_PAYLOAD) Placement.OUTBOUND else Placement.GENERAL
                    visit(child, depth + 1, childPlacement)
                }
            }
        }
        visit(root, 0, Placement.GENERAL)
        return verified
    }
}
