package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.RealityVerification

/** A bad active proof rejects the outbound, including its independent download stream. */
internal class InvalidRealityProof(val path: String) : IllegalStateException()

/** Maps Xray TLS/Reality settings and rejects trust requirements Mihomo cannot retain. */
internal object XrayTlsOptionsMapper {
    private val protocolsWithVerification = setOf("vless", "vmess", "trojan", "http", "socks")
    private val protocolsWithFingerprint = setOf("vless", "vmess", "trojan")
    private val sniProtocols = setOf("trojan", "hysteria", "hysteria2", "tuic", "http", "socks")
    private val tlsKeys = setOf("serverName", "allowInsecure", "alpn", "fingerprint", "certificates") + XrayTlsVerification.mappedKeys
    private val realityKeys = setOf("publicKey", "password", "shortId", "serverName", "fingerprint", "show", "mldsa65Verify")

    fun auditTls(tls: JsonObject, stream: JsonObject, path: String, omitted: (String) -> Unit) {
        for ((key, value) in tls) {
            if (key in tlsKeys) continue
            // Only the real TLS block has this default, not the legacy XTLS fallback.
            if (key == "enableSessionResumption" && value == JsonPrimitive(false) &&
                stream.text("security") == "tls" && "xtlsSettings" !in stream) continue
            omitted("$path.tlsSettings.${XraySourceFields.safeName(key)}")
        }
    }

    private fun spiderPath(reality: JsonObject): String? {
        if (!org.mihomet.app.BuildConfig.REALITY_SPIDER_PATH || "target" in reality || "dest" in reality) return null
        val path = (reality["spiderX"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return path.takeIf { it != "/" && RealityVerification.validSpiderPath(it) }
    }

    fun auditReality(reality: JsonObject, path: String, omitted: (String) -> Unit) {
        for ((key, value) in reality) {
            if (key in realityKeys) continue
            if (key == "spiderX") {
                // The client starts at / when omitted. Do not discard a custom path or query.
                if ("target" !in reality && "dest" !in reality &&
                    (value == JsonPrimitive("") || value == JsonPrimitive("/"))) continue
                if (spiderPath(reality) == null) omitted("$path.realitySettings.spiderX")
            } else omitted("$path.realitySettings.${XraySourceFields.safeName(key)}")
        }
    }

    fun realityOptions(reality: JsonObject, path: String = "streamSettings"): Map<String, Any> {
        val base = ConverterSupport.realityOptions(
            XrayTransportOptions.realityPublicKey(reality), reality.text("shortId")
        )
        val options = spiderPath(reality)?.let { base + ("spider-path" to it) } ?: base
        val verification = reality["mldsa65Verify"] ?: return options
        // Some panel exporters serialize an unset optional field as JSON null.
        if (verification is JsonNull) return options
        val field = "$path.realitySettings.mldsa65Verify"
        if (verification !is JsonPrimitive || !verification.isString) throw InvalidRealityProof(field)
        return try {
            RealityVerification.options(options, verification.content.takeIf { it.isNotEmpty() })
        } catch (_: AppException) {
            throw InvalidRealityProof(field)
        }
    }

    fun apply(
        proxy: MutableMap<String, Any>,
        protocol: String,
        stream: JsonObject,
        omitted: (String) -> Unit
    ) {
        val security = stream.text("security")
        val tls = if (security in setOf("tls", "xtls")) {
            stream.obj("tlsSettings").ifEmpty { stream.obj("xtlsSettings") }
        } else {
            JsonObject(emptyMap())
        }
        val verification = XrayTlsVerification.options(tls)
        require(verification.isEmpty() || protocol in protocolsWithVerification)
        proxy.putAll(verification)

        if (security != "reality" && "mldsa65Verify" in stream.obj("realitySettings")) {
            omitted("streamSettings.realitySettings.mldsa65Verify")
        }
        if (security == "xtls") proxy["tls"] = true
        if (security == "reality") {
            val reality = stream.obj("realitySettings")
            proxy["tls"] = true
            proxy["servername"] = reality.text("serverName").ifBlank { proxy["server"].toString() }
            val options = realityOptions(reality)
            val canUsePath = protocol in protocolsWithFingerprint && XrayTransportOptions.network(stream) in
                setOf("tcp", "raw", "grpc", "h2", "http", "xhttp", "splithttp")
            proxy["reality-opts"] = if ("spider-path" in options && !canUsePath) {
                omitted("streamSettings.realitySettings.spiderX")
                options - "spider-path"
            } else options
            proxy["client-fingerprint"] = reality.text("fingerprint").ifBlank { "chrome" }
            auditReality(reality, "streamSettings", omitted)
        }
        if (security == "tls") {
            proxy["tls"] = true
            val allowInsecure = (tls["allowInsecure"] as? JsonPrimitive)?.booleanOrNull
                ?: (stream["allowInsecure"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (allowInsecure) proxy["skip-cert-verify"] = true
            if (protocol in protocolsWithFingerprint) {
                tls.text("fingerprint").takeIf(String::isNotBlank)?.let { proxy["client-fingerprint"] = it }
            } else if (tls.text("fingerprint").isNotBlank()) {
                omitted("streamSettings.tlsSettings.fingerprint")
            }
            val alpn = tls.array("alpn").map { it.jsonPrimitive.content }
            if (protocol in setOf("http", "socks")) require(alpn.isEmpty() || alpn == listOf("http/1.1"))
            if (alpn.isNotEmpty()) proxy["alpn"] = alpn
        }
        if (security == "xtls") {
            if ((tls["allowInsecure"] as? JsonPrimitive)?.booleanOrNull == true ||
                (stream["allowInsecure"] as? JsonPrimitive)?.booleanOrNull == true
            ) proxy["skip-cert-verify"] = true
        }

        if (protocol == "socks" && security == "tls") {
            val serverName = tls.text("serverName")
            require(serverName.isBlank() || serverName == proxy["server"])
        }
        val sniKey = if (protocol in sniProtocols) "sni" else "servername"
        tls.text("serverName").takeIf(String::isNotBlank)?.let { proxy[sniKey] = it }
        if (sniKey == "sni") proxy.remove("servername")
        if (security == "reality" && protocol !in setOf("vless", "vmess", "trojan")) {
            throw IllegalArgumentException("Reality is unsupported for this protocol")
        }
        auditTls(tls, stream, "streamSettings", omitted)
        if (security == "xtls") omitted("streamSettings.security")
    }
}
