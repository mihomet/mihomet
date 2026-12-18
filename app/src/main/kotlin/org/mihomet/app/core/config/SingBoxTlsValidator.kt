package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxTlsValidator {
    fun validate(type: String, server: String, rawTls: JsonElement?) {
        requirePortable(rawTls == null || rawTls is JsonObject, "tls")
        val tls = rawTls as? JsonObject
        requireBoolean(tls, "enabled", "tls")
        requireBoolean(tls, "insecure", "tls")
        requireBoolean(tls, "disable_sni", "tls")
        val enabled = (tls?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        if (type in setOf("trojan", "anytls")) requirePortable(enabled, "tls", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        if (type in setOf("shadowsocks", "wireguard", "ssh")) require(!enabled)
        if (!enabled) return

        requireNotNull(tls)
        requirePortable(tls.keys.all { it in setOf("enabled", "server_name", "insecure", "alpn", "utls", "reality", "certificate", "disable_sni") }, "tls")
        if (tls["disable_sni"] == JsonPrimitive(true)) require(type == "tuic")
        // sing-box's certificate is a trust anchor; Mihomo's identically named field is a client keypair.
        requirePortable(SingBoxConversionValues.jsonStringList(tls["certificate"]).isEmpty(), "tls.certificate")
        val rawReality = tls["reality"]
        requirePortable(rawReality == null || rawReality is JsonObject, "tls.reality")
        val reality = rawReality as? JsonObject
        requireBoolean(reality, "enabled", "tls.reality")
        if (reality?.get("enabled") == JsonPrimitive(true)) {
            require(type == "vless")
            require(reality.keys.all { it in setOf("enabled", "public_key", "short_id") })
            require(ConverterSupport.validReality(
                (reality["public_key"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (reality["short_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            ))
        }
        val rawUtls = tls["utls"]
        requirePortable(rawUtls == null || rawUtls is JsonObject, "tls.utls")
        val utls = rawUtls as? JsonObject
        requirePortable(utls == null || utls.keys.all { it in setOf("enabled", "fingerprint") }, "tls.utls")
        requireBoolean(utls, "enabled", "tls.utls")
        if (utls?.get("enabled") == JsonPrimitive(true)) require(type in setOf("vless", "vmess", "trojan", "anytls"))
        if (type in setOf("http", "socks")) {
            val alpn = SingBoxConversionValues.jsonStringList(tls["alpn"])
            require(alpn.isEmpty() || alpn == listOf("http/1.1"))
        }
        if (type == "socks") require((tls["server_name"] as? JsonPrimitive)?.contentOrNull.let { it.isNullOrBlank() || it == server })
    }

    private fun requireBoolean(obj: JsonObject?, key: String, field: String) {
        val value = obj?.get(key)
        requirePortable(value == null || (value is JsonPrimitive && !value.isString && value.booleanOrNull != null), "$field.$key")
    }
}
