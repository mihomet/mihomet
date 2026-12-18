package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxOutboundSupport {
    fun applySingBoxTls(map: MutableMap<String, Any>, tls: JsonObject?, fallbackServer: String) {
        if (tls == null || tls["enabled"] != JsonPrimitive(true)) return
        map["tls"] = true
        val type = map["type"]
        val sniKey = if (type in setOf("vless", "vmess")) "servername" else "sni"
        map.remove(if (sniKey == "sni") "servername" else "sni")
        map[sniKey] = (tls["server_name"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { fallbackServer }
        if (tls["insecure"] == JsonPrimitive(true)) map["skip-cert-verify"] = true
        if (tls["disable_sni"] == JsonPrimitive(true)) map["disable-sni"] = true
        val alpn = SingBoxConversionValues.jsonStringList(tls["alpn"])
        if (alpn.isNotEmpty()) map["alpn"] = alpn
        val utls = tls["utls"] as? JsonObject
        if (utls?.get("enabled") == JsonPrimitive(true)) {
            (utls["fingerprint"] as? JsonPrimitive)?.contentOrNull?.let { map["client-fingerprint"] = it }
        }
        val reality = tls["reality"] as? JsonObject
        if (reality?.get("enabled") == JsonPrimitive(true)) {
            map["reality-opts"] = ConverterSupport.realityOptions(
                (reality["public_key"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (reality["short_id"] as? JsonPrimitive)?.contentOrNull.orEmpty())
            map.putIfAbsent("client-fingerprint", "chrome")
        }
    }

    fun applySingBoxTransport(map: MutableMap<String, Any>, transport: JsonObject?) {
        if (transport == null) return
        val tType = transport["type"]?.jsonPrimitive?.contentOrNull ?: return

        when (tType) {
            "ws" -> {
                map["network"] = "ws"
                val path = transport["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                val wsOpts = mutableMapOf<String, Any>("path" to path)
                val wsHeaders = transport["headers"] as? JsonObject
                if (wsHeaders != null && wsHeaders.isNotEmpty()) {
                    wsOpts["headers"] = wsHeaders.entries.associate { (k, v) ->
                        k to headerValue(v)
                    }
                }
                val maxEarly = transport["max_early_data"]?.jsonPrimitive?.intOrNull
                if (maxEarly != null && maxEarly > 0) {
                    wsOpts["max-early-data"] = maxEarly
                    val earlyHeader = transport["early_data_header_name"]?.jsonPrimitive?.contentOrNull
                    if (!earlyHeader.isNullOrBlank()) wsOpts["early-data-header-name"] = earlyHeader
                }
                map["ws-opts"] = wsOpts
            }
            "httpupgrade" -> {
                map["network"] = "ws"
                val headers = (transport["headers"] as? JsonObject).orEmpty().mapValues { headerValue(it.value) }.toMutableMap()
                (transport["host"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.let { host ->
                    headers.keys.filter { it.equals("Host", true) }.forEach(headers::remove)
                    headers["Host"] = host
                }
                map["ws-opts"] = mutableMapOf<String, Any>("path" to ((transport["path"] as? JsonPrimitive)?.contentOrNull ?: "/"), "v2ray-http-upgrade" to true).apply {
                    if (headers.isNotEmpty()) put("headers", headers)
                }
            }
            "grpc" -> {
                map["network"] = "grpc"
                val svc = transport["service_name"]?.jsonPrimitive?.contentOrNull ?: ""
                if (svc.isNotBlank()) {
                    map["grpc-opts"] = mapOf("grpc-service-name" to svc)
                }
            }
            "http", "h2" -> {
                map["network"] = "h2"
                val path = transport["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                val host = SingBoxConversionValues.jsonStringList(transport["host"])
                val h2Opts = mutableMapOf<String, Any>("path" to path)
                if (host.isNotEmpty()) h2Opts["host"] = host
                map["h2-opts"] = h2Opts
            }
        }

    }

    private fun headerValue(value: JsonElement): String = when (value) {
        is JsonPrimitive -> value.contentOrNull ?: throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
        is JsonArray -> (value.singleOrNull() as? JsonPrimitive)?.contentOrNull
            ?: throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
        else -> throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
    }

    /** Multiplex block (sing-box "multiplex") -> mihomo "smux". */
    fun applyMultiplex(map: MutableMap<String, Any>, mux: JsonObject?) {
        if (mux?.get("enabled")?.jsonPrimitive?.booleanOrNull != true) return
        val smux = mutableMapOf<String, Any>("enabled" to true)
        mux["protocol"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { smux["protocol"] = it }
        mux["max_connections"]?.jsonPrimitive?.intOrNull?.let { smux["max-connections"] = it }
        mux["min_streams"]?.jsonPrimitive?.intOrNull?.let { smux["min-streams"] = it }
        mux["max_streams"]?.jsonPrimitive?.intOrNull?.let { smux["max-streams"] = it }
        if (mux["padding"]?.jsonPrimitive?.booleanOrNull == true) smux["padding"] = true
        if (smux.isNotEmpty()) map["smux"] = smux
    }

}
