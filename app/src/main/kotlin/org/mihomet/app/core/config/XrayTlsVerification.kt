package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Preserve certificate verification; a requirement without an equivalent rejects the node. */
internal object XrayTlsVerification {
    val mappedKeys = setOf("pinnedPeerCertSha256", "verifyPeerCertByName")

    fun options(tls: JsonObject): Map<String, Any> {
        val certificates = tls["certificates"]
        require(certificates == null || certificates is JsonNull || certificates is JsonArray && certificates.isEmpty())
        require((tls["disableSystemRoot"] as? JsonPrimitive)?.booleanOrNull != true)
        for (key in listOf("pinnedPeerCertificateChainSha256", "pinnedPeerCertificateSha256", "pinnedPeerCertificatePublicKeySha256")) {
            require(empty(tls[key]))
        }
        val result = linkedMapOf<String, Any>()
        single(tls["pinnedPeerCertSha256"])?.let { pin ->
            val hex = pin.replace(":", "").lowercase()
            require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' })
            // Both cores accept a matching leaf, or verify the chain/name against a pinned CA.
            result["fingerprint"] = hex
        }
        single(tls["verifyPeerCertByName"])?.let { result["name-cert-verify"] = it }
        return result
    }

    private fun empty(value: JsonElement?): Boolean = value == null || value is JsonNull ||
        value is JsonArray && value.isEmpty() || value is JsonPrimitive && value.isString && value.content.isBlank()

    private fun single(value: JsonElement?): String? {
        if (empty(value)) return null
        require(value is JsonPrimitive && value.isString)
        val text = value.content.trim()
        // The pinned Mihomo core supports one pin/name, not Xray's comma-separated OR list.
        require(',' !in text)
        return text
    }
}
