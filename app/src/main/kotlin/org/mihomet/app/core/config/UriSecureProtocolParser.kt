package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Protocol-specific URI to Mihomo mappings. */
internal object UriSecureProtocolParser {
    fun parseVlessUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("vless://")
        val atIdx = noScheme.substringBefore('?').lastIndexOf('@')
        if (atIdx == -1) return null
        val uuid = UriLinkSupport.decodeComponent(noScheme.substring(0, atIdx))
        val rest = noScheme.substring(atIdx + 1)
        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = UriLinkSupport.parseHostPort(hostPort) ?: return null
        val port = UriLinkSupport.parsePort(rawPort, 443)
        if (uuid.isBlank() || server.isBlank() || port !in 1..65535) return null

        val params = UriLinkSupport.parseQueryParams(query)
        // splithttp is emitted by some panels as the alias of xhttp
        val network = when (params["type"]) {
            "splithttp" -> "xhttp"
            else -> params["type"] ?: "tcp"
        }

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "vless",
            "server" to server,
            "port" to port,
            "uuid" to uuid,
            "network" to network,
            "udp" to true
        )
        params["flow"]?.let {
            requirePortable(it in setOf("", "xtls-rprx-vision"), "flow")
            if (it.isNotBlank()) map["flow"] = it
        }

        params["encryption"]?.takeIf { it.isNotBlank() && it != "none" }?.let { map["encryption"] = it }
        UriLinkSupport.applyLinkTls(map, params, server, "none")
        UriLinkSupport.applyLinkTransport(map, params)

        return map
    }


    fun parseVmessUri(uri: String, defaultName: String, warnings: MutableList<ConversionWarning>?): Map<String, Any>? {
        val noScheme = uri.removePrefix("vmess://")
        val decoded = runCatching { ConverterSupport.decodeBase64(noScheme) }.getOrNull() ?: return null
        val obj = runCatching { ConverterSupport.json.parseToJsonElement(decoded).jsonObject }.getOrNull() ?: return null

        validateVmessOptions(obj, warnings)
        val server = obj["add"]?.jsonPrimitive?.contentOrNull ?: return null
        val port = obj["port"]?.jsonPrimitive?.intOrNull ?: (obj["port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()) ?: return null
        val uuid = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val alterId = obj["aid"]?.jsonPrimitive?.intOrNull ?: (obj["aid"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()) ?: 0
        val ps = obj["ps"]?.jsonPrimitive?.contentOrNull ?: defaultName
        val net = obj["net"]?.jsonPrimitive?.contentOrNull ?: "tcp"
        val tls = obj["tls"]?.jsonPrimitive?.contentOrNull ?: ""

        val map = mutableMapOf<String, Any>(
            "name" to ps.ifBlank { defaultName },
            "type" to "vmess",
            "server" to server,
            "port" to port,
            "uuid" to uuid,
            "alterId" to alterId,
            "cipher" to (obj["scy"]?.jsonPrimitive?.contentOrNull ?: "auto"),
            "network" to net,
            "udp" to true
        )

        require(server.isNotBlank() && uuid.isNotBlank() && port in 1..65535)
        val params = obj.mapNotNull { (key, value) -> (value as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
        UriLinkSupport.applyLinkTls(map, params + ("security" to tls.ifBlank { "none" }), server, "none")
        UriLinkSupport.applyLinkTransport(map, params + ("type" to net) +
            ("headerType" to (params["headerType"] ?: params["type"].orEmpty())) +
            ("serviceName" to (params["serviceName"] ?: if (net == "grpc") params["path"].orEmpty() else "")))

        return map
    }


    fun validateVmessOptions(obj: JsonObject, warnings: MutableList<ConversionWarning>?) {
        // VMess share JSON is flat; never flatten away nested TLS requirements.
        val unsupportedSecurity = setOf("security", "tlsSettings", "reality", "realitySettings", "ech", "echConfig", "echConfigList", "certificate_public_key_sha256", "certificate", "ca", "pinSHA256", "minVersion", "maxVersion", "pinnedPeerCertSha256", "verifyPeerCertByName")
        requirePortable(obj.keys.none { it in unsupportedSecurity }, "security")
        val known = setOf("v", "ps", "add", "port", "id", "aid", "scy", "net", "type", "headerType", "host", "path", "tls", "sni", "alpn", "fp", "insecure", "allowInsecure", "skip-cert-verify", "pcs", "vcn", "serviceName", "ed", "eh", "seed")
        requirePortable(obj.filterKeys { it in known }.values.all { it is JsonPrimitive }, "options")
        if (obj.keys.any { it !in known }) {
            warnings?.add(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "uri.options")))
        }
    }


    fun parseTrojanUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("trojan://")
        val atIdx = noScheme.substringBefore('?').lastIndexOf('@')
        if (atIdx == -1) return null
        val password = UriLinkSupport.decodeComponent(noScheme.substring(0, atIdx))
        val rest = noScheme.substring(atIdx + 1)
        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = UriLinkSupport.parseHostPort(hostPort) ?: return null
        val port = UriLinkSupport.parsePort(rawPort, 443)

        val params = UriLinkSupport.parseQueryParams(query)

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "trojan",
            "server" to server,
            "port" to port,
            "password" to password,
            "udp" to true
        )
        require(password.isNotBlank())
        UriLinkSupport.applyLinkTls(map, params, server, "tls")
        UriLinkSupport.applyLinkTransport(map, params)
        return map
    }

}
