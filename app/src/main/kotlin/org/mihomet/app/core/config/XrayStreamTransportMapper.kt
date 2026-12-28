package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Maps the active stream transport; inactive blocks never affect the converted node. */
internal object XrayStreamTransportMapper {
    fun heartbeat(raw: JsonElement?): Long? {
        if (!org.mihomet.app.BuildConfig.XRAY_WS_HEARTBEAT || raw !is JsonPrimitive || raw.isString) return null
        return raw.content.toUIntOrNull()?.toLong()?.takeIf { it > 0 }
    }

    fun apply(map: MutableMap<String, Any>, net: String, streamSettings: JsonObject) {
        // WS Settings
        if (net == "ws") {
            val wsSettings = streamSettings["wsSettings"] as? JsonObject
            val path = wsSettings?.get("path")?.jsonPrimitive?.contentOrNull ?: "/"
            val wsOpts = mutableMapOf<String, Any>("path" to path)
            val wsHeaders = wsSettings?.get("headers")?.jsonObject
            val headers = wsHeaders?.entries?.associate { (k, v) ->
                    k to (v.jsonPrimitive.contentOrNull ?: "")
                }.orEmpty().toMutableMap()
            wsSettings?.get("host")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { host ->
                headers.keys.filter { it.equals("host", ignoreCase = true) }.forEach(headers::remove)
                headers["Host"] = host
            }
            if (headers.isNotEmpty()) wsOpts["headers"] = headers
            val maxEarly = wsSettings?.get("maxEarlyData")?.jsonPrimitive?.intOrNull
                ?: wsSettings?.get("maxEarlyDataPx")?.let { null }
            if (maxEarly != null && maxEarly > 0) {
                wsOpts["max-early-data"] = maxEarly
                val earlyHeader = wsSettings?.get("earlyDataHeaderName")?.jsonPrimitive?.contentOrNull
                if (!earlyHeader.isNullOrBlank()) wsOpts["early-data-header-name"] = earlyHeader
            }
            heartbeat(wsSettings?.get("heartbeatPeriod"))?.let { wsOpts["xray-heartbeat"] = it }
            map["ws-opts"] = wsOpts
        }

        // gRPC Settings
        if (net == "grpc") {
            val grpcSettings = streamSettings["grpcSettings"] as? JsonObject
            val svc = grpcSettings?.get("serviceName")?.jsonPrimitive?.contentOrNull ?: ""
            val userAgent = grpcSettings?.get("user_agent")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (svc.isNotBlank() || userAgent.isNotBlank()) {
                val grpcOpts = mutableMapOf<String, Any>("grpc-service-name" to svc)
                if (userAgent.isNotBlank()) grpcOpts["grpc-user-agent"] = userAgent
                if (grpcSettings?.get("multiMode")?.jsonPrimitive?.booleanOrNull == true) {
                    grpcOpts["grpc-multi-mode"] = true
                }
                map["grpc-opts"] = grpcOpts
            }
        }

        // TCP with HTTP obfs header (header.type == "http") -> mihomo http-opts
        // (legacy tcpSettings; newer Xray calls it rawSettings)
        if (net == "tcp") {
            val tcpHeader = (streamSettings["tcpSettings"] ?: streamSettings["rawSettings"])
                ?.jsonObject?.get("header")?.jsonObject
            if (tcpHeader?.get("type")?.jsonPrimitive?.contentOrNull == "http") {
                val request = tcpHeader["request"]?.jsonObject
                val httpOpts = mutableMapOf<String, Any>()
                request?.get("method")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { httpOpts["method"] = it }
                val paths = request?.get("path")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                if (!paths.isNullOrEmpty()) httpOpts["path"] = paths
                val headers = request?.get("headers")?.jsonObject
                if (headers != null && headers.isNotEmpty()) {
                    val headerMap = headers.entries.associate { (k, v) ->
                        val list = (v as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                            ?: listOfNotNull(v.jsonPrimitive.contentOrNull)
                        k to list
                    }
                    httpOpts["headers"] = headerMap
                }
                map["network"] = "http"
                map["http-opts"] = httpOpts
            }
        }

        // HTTP / h2 Settings
        if (net == "http" || net == "h2") {
            val httpSettings = streamSettings["httpSettings"] as? JsonObject
            val path = httpSettings?.get("path")?.jsonPrimitive?.contentOrNull ?: "/"
            val host = httpSettings?.get("host")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            val h2Opts = mutableMapOf<String, Any>("path" to path)
            if (host.isNotEmpty()) h2Opts["host"] = host
            map["network"] = "h2"
            map["h2-opts"] = h2Opts
        }

        // HTTPUpgrade Settings
        if (net == "httpupgrade") {
            val upSettings = streamSettings["httpupgradeSettings"] as? JsonObject
            val path = upSettings?.get("path")?.jsonPrimitive?.contentOrNull ?: "/"
            val host = upSettings?.get("host")?.jsonPrimitive?.contentOrNull ?: ""
            map["network"] = "ws"
            map["ws-opts"] = buildMap<String, Any> {
                put("path", path)
                put("v2ray-http-upgrade", true)
                val headers = (upSettings?.get("headers") as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty().toMutableMap()
                if (host.isNotBlank()) {
                    headers.keys.filter { it.equals("host", ignoreCase = true) }.forEach(headers::remove)
                    headers["Host"] = host
                }
                if (headers.isNotEmpty()) put("headers", headers)
            }
        }

        // mKCP: Xray kcpSettings → mihomo mkcp-opts (current wiki name)
        if (net == "kcp" || net == "mkcp") {
            val kcp = (streamSettings["kcpSettings"] ?: streamSettings["mkcpSettings"])
                ?.jsonObject ?: JsonObject(emptyMap())
            val opts = mutableMapOf<String, Any>()
            kcp["mtu"]?.jsonPrimitive?.intOrNull?.let { opts["mtu"] = it }
            kcp["tti"]?.jsonPrimitive?.intOrNull?.let { opts["tti"] = it }
            kcp["uplinkCapacity"]?.jsonPrimitive?.intOrNull?.let { opts["uplink-capacity"] = it }
            kcp["downlinkCapacity"]?.jsonPrimitive?.intOrNull?.let { opts["downlink-capacity"] = it }
            kcp["congestion"]?.jsonPrimitive?.booleanOrNull?.let { opts["congestion"] = it }
            kcp["writeBufferSize"]?.jsonPrimitive?.intOrNull?.let { opts["write-buffer"] = it }
            kcp["readBufferSize"]?.jsonPrimitive?.intOrNull?.let { opts["read-buffer"] = it }
            kcp["seed"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { opts["seed"] = it }
            kcp["header"]?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() && it != "none" }?.let { opts["header"] = it }
            if (opts.isNotEmpty()) map["mkcp-opts"] = opts
        }

    }
}
