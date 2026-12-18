package org.mihomet.app.core.config


/** Protocol-specific URI to Mihomo mappings. */
internal object UriDatagramProtocolParser {
    fun parseHysteria2Uri(uri: String, name: String): Map<String, Any>? {
        val cleanScheme = if (uri.startsWith("hy2://")) uri.removePrefix("hy2://") else uri.removePrefix("hysteria2://")
        val atIdx = cleanScheme.indexOf('@')
        if (atIdx == -1) return null
        val password = UriLinkSupport.decodeComponent(cleanScheme.substring(0, atIdx))
        val rest = cleanScheme.substring(atIdx + 1)
        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = UriLinkSupport.parseHostPort(hostPort) ?: return null

        val params = UriLinkSupport.parseQueryParams(query)
        requirePortable(params["security"].let { it.isNullOrBlank() || it == "tls" }, "security", ConversionIssueCode.UNSUPPORTED_TRANSPORT)

        val port = if (rawPort.isEmpty()) 443 else {
            require(rawPort.split(',').all { segment ->
                val ports = segment.split('-').map { it.toIntOrNull() }
                ports.size in 1..2 && ports.all { it in 1..65535 } &&
                    (ports.size == 1 || requireNotNull(ports[0]) <= requireNotNull(ports[1]))
            })
            rawPort.substringBefore(',').substringBefore('-').toInt()
        }

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "hysteria2",
            "server" to server,
            "port" to port,
            "password" to password,
            "udp" to true
        )

        // Port hopping support (e.g. 20000-40000 or mport parameter)
        if (rawPort.contains("-") || rawPort.contains(",")) {
            map["ports"] = rawPort
        } else if (!params["mport"].isNullOrBlank()) {
            map["ports"] = params["mport"]!!
        } else if (!params["ports"].isNullOrBlank()) {
            map["ports"] = params["ports"]!!
        }

        val sni = params["sni"]?.ifBlank { null }
            ?: params["peer"]?.ifBlank { null }
            ?: if (!server.matches(Regex("^[0-9.]+$")) && !server.contains(":")) server else null
        if (sni != null) {
            map["sni"] = sni
        }

        map["alpn"] = params["alpn"]?.split(",") ?: listOf("h3")

        val insecure = params["insecure"] == "1" ||
                params["insecure"].equals("true", ignoreCase = true) ||
                params["skip-cert-verify"].equals("true", ignoreCase = true) ||
                params["allowInsecure"] == "1"
        if (insecure) {
            map["skip-cert-verify"] = true
        }

        params["obfs"]?.let {
            map["obfs"] = it
            params["obfs-password"]?.let { op -> map["obfs-password"] = op }
        }
        if (params["obfs"] == "gecko" && listOf("minPacketSize", "maxPacketSize").any { it in params }) {
            val min = params["minPacketSize"]?.toIntOrNull()
            val max = params["maxPacketSize"]?.toIntOrNull()
            requirePortable(min in 1..2048 && max in 1..2048 && requireNotNull(min) <= requireNotNull(max), "obfs")
            map["obfs-min-packet-size"] = requireNotNull(min)
            map["obfs-max-packet-size"] = requireNotNull(max)
        }
        params["up"]?.let { map["up"] = it }
        params["down"]?.let { map["down"] = it }
        return map
    }


    fun parseHysteriaUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("hysteria://")
        // Auth may be either userinfo ("hysteria://auth@host:port") or the "auth" query param.
        // lastIndexOf keeps bare IPv6 user info from breaking the split.
        val atIdx = noScheme.lastIndexOf('@')
        var auth = ""
        val rest: String
        if (atIdx != -1 && noScheme.indexOf(':', atIdx + 1) != -1) {
            auth = UriLinkSupport.decodeComponent(noScheme.substring(0, atIdx))
            rest = noScheme.substring(atIdx + 1)
        } else {
            rest = noScheme
        }

        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = UriLinkSupport.parseHostPort(hostPort) ?: return null
        val port = rawPort.toIntOrNull() ?: return null

        val params = UriLinkSupport.parseQueryParams(query)
        params["auth"]?.takeIf { it.isNotBlank() }?.let { auth = it }

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "hysteria",
            "server" to server,
            "port" to port,
            "udp" to true
        )
        if (auth.isNotBlank()) map["auth-str"] = auth
        val up = params["upmbps"]?.toIntOrNull() ?: params["up"]?.toIntOrNull() ?: 50
        val down = params["downmbps"]?.toIntOrNull() ?: params["down"]?.toIntOrNull() ?: 100
        map["up"] = up
        map["down"] = down

        val sni = params["peer"]?.takeIf { it.isNotBlank() } ?: params["sni"]?.takeIf { it.isNotBlank() }
        if (sni != null) map["sni"] = sni

        val insecure = params["insecure"] == "1" || params["insecure"].equals("true", ignoreCase = true)
        if (insecure) map["skip-cert-verify"] = true

        params["obfs"]?.takeIf { it.isNotBlank() }?.let { map["obfs"] = it }
        params["alpn"]?.takeIf { it.isNotBlank() }?.let { map["alpn"] = it.split(",") }
        return map
    }


    fun parseTuicUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("tuic://")
        val atIdx = noScheme.lastIndexOf('@')
        if (atIdx == -1) return null
        val userinfo = noScheme.substring(0, atIdx)
        val rest = noScheme.substring(atIdx + 1)

        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val uuid = UriLinkSupport.decodeComponent(userinfo.substringBefore(':'))
        val password = UriLinkSupport.decodeComponent(userinfo.substringAfter(':', missingDelimiterValue = ""))

        val (server, rawPort) = UriLinkSupport.parseHostPort(hostPort) ?: return null
        val port = rawPort.toIntOrNull() ?: return null

        val params = UriLinkSupport.parseQueryParams(query)

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "tuic",
            "server" to server,
            "port" to port,
            "uuid" to uuid,
            "password" to password,
            "udp" to true
        )
        params["sni"]?.takeIf { it.isNotBlank() }?.let { map["sni"] = it }
        params["congestion_control"]?.takeIf { it.isNotBlank() }?.let { map["congestion-controller"] = it }
        params["udp_relay_mode"]?.takeIf { it.isNotBlank() }?.let { map["udp-relay-mode"] = it }
        params["alpn"]?.takeIf { it.isNotBlank() }?.let { map["alpn"] = it.split(",") }

        val insecure = params["allow_insecure"] == "1" ||
                params["allow_insecure"].equals("true", ignoreCase = true) ||
                params["skip_cert_verify"].equals("true", ignoreCase = true) ||
                params["allowInsecure"] == "1"
        if (insecure) map["skip-cert-verify"] = true

        if (params["disable_sni"] == "1" || params["disable_sni"].equals("true", ignoreCase = true)) {
            map["disable-sni"] = true
        }
        return map
    }

    /**
     * Snell URI (Hiddify-style): snell://[userinfo@]host:port?psk=...&version=4&obfs=none
     */
}
