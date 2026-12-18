package org.mihomet.app.core.config


/** Protocol-specific URI to Mihomo mappings. */
internal object UriOtherProtocolParser {
    fun parseSnellUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("snell://")
        val qIdx = noScheme.indexOf('?')
        var authority = if (qIdx != -1) noScheme.substring(0, qIdx) else noScheme
        val query = if (qIdx != -1) noScheme.substring(qIdx + 1) else ""
        authority = authority.trimEnd('/').substringAfterLast('@')

        val (server, rawPort) = UriLinkSupport.parseHostPort(authority) ?: return null
        val port = rawPort.toIntOrNull() ?: return null
        val params = UriLinkSupport.parseQueryParams(query)
        val psk = params["psk"]?.takeIf { it.isNotBlank() } ?: return null
        val version = params["version"]?.takeIf { it.isNotBlank() }?.let {
            requirePortable(it.toIntOrNull() in 1..6, "version", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
            it.toInt()
        } ?: 1
        // Hiddify v6 userinfo is a ClientID, not the PSK; the pinned core cannot send it.
        requirePortable(version != 6 || '@' !in noScheme.substringBefore('?'), "security")
        requirePortable(params["userkey"].isNullOrBlank(), "security")
        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "snell",
            "server" to server,
            "port" to port,
            "psk" to psk,
            "udp" to (version >= 3)
        )
        if (!params["version"].isNullOrBlank()) map["version"] = version
        params["mode"]?.takeIf { it.isNotBlank() }?.let {
            requirePortable(version == 6 && it in setOf("default", "unshaped", "unsafe-raw"), "mode", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
            map["mode"] = it
        }
        val obfsMode = params["obfs"]?.takeIf { it.isNotBlank() && it != "none" }
        if (obfsMode != null) {
            val obfsOpts = mutableMapOf<String, Any>("mode" to obfsMode)
            params["obfs-host"]?.takeIf { it.isNotBlank() }?.let { obfsOpts["host"] = it }
            map["obfs-opts"] = obfsOpts
        }
        return map
    }

    /**
     * WireGuard URI (Hiddify wg:// scheme): wg://host:port
     * ?pk=<private key>&local_address=<cidr>&peer_pk=<peer public>&pre...=<preshared>
     */

    fun parseWireguardUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("wg://")
        val qIdx = noScheme.indexOf('?')
        var authority = if (qIdx != -1) noScheme.substring(0, qIdx) else noScheme
        val query = if (qIdx != -1) noScheme.substring(qIdx + 1) else ""
        authority = authority.trimEnd('/')

        val (server, rawPort) = UriLinkSupport.parseHostPort(authority) ?: return null
        val port = rawPort.toIntOrNull() ?: return null
        val params = UriLinkSupport.parseQueryParams(query).mapKeys { it.key.lowercase() }
        val privateKey = params["pk"]?.takeIf { it.isNotBlank() } ?: return null

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "wireguard",
            "server" to server,
            "port" to port,
            "private-key" to privateKey
        )
        params["peer_pk"]?.takeIf { it.isNotBlank() }?.let { map["public-key"] = it }
        (params["preshared_key"] ?: params["pre_shared_key"])?.takeIf { it.isNotBlank() }?.let { map["pre-shared-key"] = it }
        // mihomo wants a bare ip — "10.7.0.2/32" fails netip parsing
        params["local_address"]?.takeIf { it.isNotBlank() }?.let {
            val addresses = it.split(',').map(String::trim)
            require(addresses.all { address -> MihomoRuleSyntax.ipTerm(false, address) != null })
            addresses.firstOrNull { a -> ':' !in a }?.let { a -> map["ip"] = a.substringBefore('/') }
            addresses.firstOrNull { a -> ':' in a }?.let { a -> map["ipv6"] = a.substringBefore('/') }
        }
        params["reserved"]?.let { value ->
            val reserved = value.split(',').map(String::toInt)
            require(reserved.size == 3 && reserved.all { it in 0..255 })
            map["reserved"] = reserved
        }
        params["dns"]?.takeIf { it.isNotBlank() }?.let { map["dns"] = it.split(',').map(String::trim).filter(String::isNotBlank) }
        params["mtu"]?.let { map["mtu"] = requireNotNull(it.toIntOrNull()).also { mtu -> require(mtu > 0) } }
        return map

    }

    /**
     * Parses ssh:// links (Hiddify-style): ssh://user:password@host:port
     * ?private_key=...&hk=<host key>. Multi-line key material arrives
     * percent-encoded and goes into the YAML as a quoted scalar.
     */

    fun parseSshUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("ssh://")
        val qIdx = noScheme.indexOf('?')
        var authority = if (qIdx != -1) noScheme.substring(0, qIdx) else noScheme
        val query = if (qIdx != -1) noScheme.substring(qIdx + 1) else ""
        authority = authority.trimEnd('/')

        val atIdx = authority.lastIndexOf('@')
        if (atIdx == -1) return null
        val userinfo = authority.substring(0, atIdx)
        val (server, rawPort) = UriLinkSupport.parseHostPort(authority.substring(atIdx + 1)) ?: return null
        val port = UriLinkSupport.parsePort(rawPort, 22)

        val username = UriLinkSupport.decodeComponent(userinfo.substringBefore(':'))
        val password = UriLinkSupport.decodeComponent(userinfo.substringAfter(':', missingDelimiterValue = ""))
            .takeIf { it.isNotBlank() }

        val params = UriLinkSupport.parseQueryParams(query)
        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "ssh",
            "server" to server,
            "port" to port,
            "username" to username
        )
        password?.let { map["password"] = it }
        params["private_key"]?.takeIf { it.isNotBlank() }?.let {
            map["private-key"] = it
        }
        params["hk"]?.takeIf { it.isNotBlank() }?.let {
            map["host-key"] = listOf(it)
        }
        return map
    }

    /**
     * Parses "host:port" tolerating IPv6: "[2001:db8::1]:443" or plain "host:443".
     * A trailing "/" (authority form before the query string) is tolerated.
     * Returns the host and the raw (unparsed) port; null for a bracket-less IPv6
     * literal (ambiguous without a port) or a malformed bracket form.
     */

    fun parseAwgUri(uri: String, name: String): Map<String, Any>? {
        val base = parseWireguardUri(uri.replaceFirst("awg://", "wg://"), name)?.toMutableMap() ?: return null
        val params = UriLinkSupport.parseQueryParams(uri.substringAfter('?', "")).mapKeys { it.key.lowercase() }
        val options = params.filterKeys { it in UriQueryDiagnostics.awgKeys }.mapValues { (key, value) ->
            if (key in setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "itime")) requireNotNull(value.toIntOrNull()) else value
        }
        if (options.isNotEmpty()) base["amnezia-wg-option"] = options
        return base
    }
}
