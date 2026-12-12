package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Maps Xray XHTTP upload/download options into Mihomo's scoped xhttp-opts. */
internal object XrayXHttpOptions {
    private val xhttpKeys = mapOf(
        "path" to "path", "host" to "host", "mode" to "mode", "headers" to "headers",
        "noGRPCHeader" to "no-grpc-header", "noGrpcHeader" to "no-grpc-header", "xPaddingBytes" to "x-padding-bytes",
        "xPaddingObfsMode" to "x-padding-obfs-mode", "xPaddingKey" to "x-padding-key", "xPaddingHeader" to "x-padding-header",
        "xPaddingPlacement" to "x-padding-placement", "xPaddingMethod" to "x-padding-method",
        "uplinkHTTPMethod" to "uplink-http-method", "sessionIDPlacement" to "session-placement", "sessionIDKey" to "session-key",
        "sessionIDTable" to "session-table", "sessionIDLength" to "session-length", "sessionPlacement" to "session-placement", "sessionKey" to "session-key",
        "sessionTable" to "session-table", "sessionLength" to "session-length", "seqPlacement" to "seq-placement",
        "seqKey" to "seq-key", "uplinkDataPlacement" to "uplink-data-placement", "uplinkDataKey" to "uplink-data-key",
        "uplinkChunkSize" to "uplink-chunk-size", "scMaxEachPostBytes" to "sc-max-each-post-bytes", "scMinPostsIntervalMs" to "sc-min-posts-interval-ms"
    )

    fun convert(source: JsonObject, omitted: (String) -> Unit, path: String = "streamSettings.xhttpSettings", allowDownload: Boolean = true): Map<String, Any> {
        val extra = source["extra"]
        require(extra == null || extra is JsonNull || extra is JsonObject)
        // Xray replaces optional fields with extra, retaining only the outer host, path and mode.
        val merged = if (extra is JsonObject) extra + source.filterKeys { it in setOf("host", "path", "mode") } else source
        val result = linkedMapOf<String, Any>()
        for ((key, value) in merged) {
            when (key) {
                "extra" -> Unit
                "xmux" -> {
                    val names = mapOf("maxConcurrency" to "max-concurrency", "maxConnections" to "max-connections", "cMaxReuseTimes" to "c-max-reuse-times", "hMaxRequestTimes" to "h-max-request-times", "hMaxReusableSecs" to "h-max-reusable-secs", "hKeepAlivePeriod" to "h-keep-alive-period")
                    require(value is JsonObject)
                    val opts = value
                    result["reuse-settings"] = reuse(names.mapNotNull { (source, target) -> opts[source]?.let { target to scalar(it) } }.toMap())
                    opts.keys.filterNot { it in names }.forEach { omitted("$path.xmux.${XraySourceFields.safeName(it)}") }
                }
                "downloadSettings" -> {
                    if (!allowDownload) { omitted("$path.downloadSettings"); continue }
                    require(value is JsonObject)
                    result["download-settings"] = download(value, omitted, "$path.downloadSettings")
                }
                else -> {
                    val target = xhttpKeys[key]
                    if (target == null) omitted("$path.${XraySourceFields.safeName(key)}")
                    else if (key == "headers" && value is JsonObject) result[target] = value.mapValues { it.value.jsonPrimitive.content }
                    else if (value is JsonPrimitive && value !is JsonNull) result[target] = scalar(value)
                    else omitted("$path.${XraySourceFields.safeName(key)}")
                }
            }
        }
        return result
    }

    private fun download(source: JsonObject, omitted: (String) -> Unit, path: String): Map<String, Any> {
        val result = linkedMapOf<String, Any>()
        require(XrayTransportOptions.network(source) in setOf("xhttp", "splithttp"))
        val server = source.text("address")
        val port = (source["port"] as? JsonPrimitive)?.intOrNull
        require(server.isNotBlank() && port in 1..65535)
        result["server"] = server
        result["port"] = requireNotNull(port)
        val nested = convert(source.obj("xhttpSettings").ifEmpty { source.obj("splithttpSettings") }, omitted, "$path.xhttpSettings", allowDownload = false)
        result.putAll(nested.filterKeys { it in setOf("path", "host", "headers", "reuse-settings") })
        nested.keys.filterNot { it in setOf("path", "host", "headers", "reuse-settings") }.forEach { omitted("$path.xhttpSettings.$it") }
        // These are independent Xray streams; Mihomo otherwise inherits the upload stream's values.
        result.putIfAbsent("path", "/")
        result.putIfAbsent("host", "")
        result.putIfAbsent("headers", emptyMap<String, String>())
        result.putIfAbsent("reuse-settings", reuse(emptyMap()))
        val security = source.text("security")
        require(security in setOf("", "none", "tls", "reality"))
        val tls = if (security == "tls") source.obj("tlsSettings") else JsonObject(emptyMap())
        result["fingerprint"] = ""
        result["name-cert-verify"] = ""
        result.putAll(XrayTlsVerification.options(tls))
        result["tls"] = security in setOf("tls", "reality")
        result["servername"] = tls.text("serverName").ifBlank { server }
        result["skip-cert-verify"] = (tls["allowInsecure"] as? JsonPrimitive)?.booleanOrNull == true
        result["client-fingerprint"] = if (security == "tls") tls.text("fingerprint").ifBlank { "chrome" } else ""
        result["alpn"] = tls.array("alpn").map { p -> p.jsonPrimitive.content }
        result["reality-opts"] = mapOf("public-key" to "")
        tls.keys.filterNot { it in setOf("serverName", "allowInsecure", "alpn", "fingerprint", "certificates") + XrayTlsVerification.mappedKeys }
            .forEach { omitted("$path.tlsSettings.${XraySourceFields.safeName(it)}") }
        val reality = if (security == "reality") source.obj("realitySettings") else JsonObject(emptyMap())
        if (security == "reality") {
            require(XrayTransportOptions.validReality(source))
            result["reality-opts"] = ConverterSupport.realityOptions(reality.text("publicKey").ifBlank { reality.text("password") }, reality.text("shortId")).let { org.mihomet.app.core.capabilities.RealityVerification.options(it, reality["mldsa65Verify"]?.takeUnless { it is JsonNull }?.let { value -> require(value is JsonPrimitive && value.isString); value.content.takeIf { it.isNotBlank() } }) }
            result["servername"] = reality.text("serverName").ifBlank { server }
            result["client-fingerprint"] = reality.text("fingerprint").ifBlank { "chrome" }
            reality.keys.filterNot { it in setOf("publicKey", "password", "shortId", "serverName", "fingerprint", "show", "mldsa65Verify") }
                .forEach { omitted("$path.realitySettings.${XraySourceFields.safeName(it)}") }
        }
        source.keys.filterNot { it in setOf("address", "port", "network", "method", "security", "tlsSettings", "realitySettings", "xhttpSettings", "splithttpSettings") }
            .forEach { omitted("$path.${XraySourceFields.safeName(it)}") }
        return result
    }

    private fun reuse(source: Map<String, Any>): Map<String, Any> {
        // All six fields are required by the pinned core's strict map decoder.
        val defaults: Map<String, Any> = mapOf("max-concurrency" to "0", "max-connections" to "0",
            "c-max-reuse-times" to "0", "h-max-request-times" to "0", "h-max-reusable-secs" to "0", "h-keep-alive-period" to 0)
        return defaults + source
    }

    private fun scalar(value: JsonElement): Any {
        val primitive = value as? JsonPrimitive ?: return value.toString()
        return primitive.booleanOrNull ?: primitive.intOrNull ?: primitive.content
    }
}
