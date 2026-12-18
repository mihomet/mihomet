package org.mihomet.app.core.config

/**
 * Parser for the share-link URI schemes mihomet understands: vless, vmess,
 * trojan, ss (SIP002 + legacy base64), hysteria2/hy2, hysteria, tuic, ssh,
 * snell and wg. Each URI maps to a Mihomo proxy map or null (the caller is
 * responsible for reporting the drop).
 *
 * New protocols must be added to [parseUriToMihomoProxy] dispatch + fixture
 * tests (see AGENTS.md invariant 7).
 */
internal object UriListParser {

    fun parseUriToMihomoProxy(uri: String, warnings: MutableList<ConversionWarning>? = null): Map<String, Any>? {
        return try {
            // Hiddify embeds an "expiry date" pseudo-link (trojan://…--YYYY.MM.DD.time:<port>) that is
            // client-side display metadata, not a proxy node — reported as unrecognized below
            val isExpiryPseudoLink = UriListSyntax.isExpiryPseudoLink(uri)
            val hashIdx = uri.indexOf('#')
            val rawRemarks = if (hashIdx != -1) uri.substring(hashIdx + 1) else ""
            // URL-decoded remarks may carry CR/LF from a hostile subscription —
            // a node name lands inside the YAML config and log lines, so control
            // characters must never survive (YAML/header injection guard).
            val remarks = runCatching { UriLinkSupport.decodeComponent(rawRemarks) }
                .getOrDefault(rawRemarks)
                .replace(Regex("[\\r\\n\u0000-\u001f]+"), " ")
                .trim()
                .ifBlank { "Node" }
            val cleanUri = (if (hashIdx != -1) uri.substring(0, hashIdx) else uri).let {
                it.substringBefore("://").lowercase() + "://" + it.substringAfter("://")
            }

            var recognized = true
            val query = cleanUri.substringAfter('?', "").let { UriLinkSupport.parseQueryParams(it) }
            requirePortable(cleanUri.substringBefore("://") in setOf("vless", "trojan") || listOf("pcs", "vcn").none { !query[it].isNullOrBlank() }, "security")
            requirePortable(listOf("pinSHA256", "certificate_public_key_sha256", "ech", "echConfig", "echConfigList", "ca", "certificate", "minVersion", "maxVersion").none { !query[it].isNullOrBlank() }, "security")
            val proxy = when {
                isExpiryPseudoLink -> null
                cleanUri.startsWith("vless://") -> UriSecureProtocolParser.parseVlessUri(cleanUri, remarks)
                cleanUri.startsWith("vmess://") -> UriSecureProtocolParser.parseVmessUri(cleanUri, remarks, warnings)
                cleanUri.startsWith("trojan://") -> UriSecureProtocolParser.parseTrojanUri(cleanUri, remarks)
                cleanUri.startsWith("ss://") -> UriShadowsocksParser.parseShadowsocksUri(cleanUri, remarks)
                cleanUri.startsWith("hysteria2://") || cleanUri.startsWith("hy2://") -> UriDatagramProtocolParser.parseHysteria2Uri(cleanUri, remarks)
                cleanUri.startsWith("hysteria://") -> UriDatagramProtocolParser.parseHysteriaUri(cleanUri, remarks)
                cleanUri.startsWith("tuic://") -> UriDatagramProtocolParser.parseTuicUri(cleanUri, remarks)
                cleanUri.startsWith("ssh://") -> UriOtherProtocolParser.parseSshUri(cleanUri, remarks)
                cleanUri.startsWith("snell://") -> UriOtherProtocolParser.parseSnellUri(cleanUri, remarks)
                cleanUri.startsWith("wg://") -> UriOtherProtocolParser.parseWireguardUri(cleanUri, remarks)
                cleanUri.startsWith("awg://") -> UriOtherProtocolParser.parseAwgUri(cleanUri, remarks)
                else -> {
                    recognized = false
                    null
                }
            }
            require(proxy == null || MihomoProfileChecks.validNode(proxy))
            if (proxy != null) {
                org.mihomet.app.core.capabilities.RealityVerification.validateTree(
                    mapOf("proxies" to listOf(proxy))
                )
            }
            if (proxy != null) UriQueryDiagnostics.reportQueryOptions(cleanUri, query, warnings)
            if (proxy == null) {
                // A matched scheme that failed to parse must not vanish silently either
                warnings?.add(
                    if (recognized) ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.INVALID_NODE, "uri")) else ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.INVALID_NODE, "uri.scheme"))
                )
            }
            proxy
        } catch (e: Exception) {
            warnings?.add(ConversionWarning.ConversionLoss(ConversionIssue(
                (e as? ConversionRejected)?.code ?: ConversionIssueCode.INVALID_NODE,
                "uri" + ((e as? ConversionRejected)?.field?.let { ".$it" } ?: "")
            )))
            null
        }
    }

}
