package org.mihomet.app.core.config

/** Validates representable WireGuard peers and maps them to one Mihomo WireGuard proxy. */
internal object WireGuardProxyMapper {
    private val amneziaOptionKeys = setOf(
        "jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4",
        "i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3", "itime"
    )
    private val integerOptionKeys = setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "itime")

    fun convert(
        document: WireGuardIniDocument,
        name: String,
        issues: MutableList<ConversionIssue>
    ): Map<String, Any>? {
        val interfaceFields = document.interfaceFields
        val key = interfaceFields["privatekey"]?.takeIf(String::isNotBlank) ?: return null
        val addresses = interfaceFields["address"].orEmpty().split(',').map(String::trim).filter(String::isNotBlank)
        if (addresses.isEmpty() || addresses.any { MihomoRuleSyntax.ipTerm(false, it) == null }) return null
        if (addresses.count { ':' in it } > 1 || addresses.count { ':' !in it } > 1) {
            issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "interface.address"))
        }

        val proxy = linkedMapOf<String, Any>("name" to name, "type" to "wireguard", "private-key" to key, "udp" to true)
        addresses.firstOrNull { ':' !in it }?.let { proxy["ip"] = it.substringBefore('/') }
        addresses.firstOrNull { ':' in it }?.let { proxy["ipv6"] = it.substringBefore('/') }
        interfaceFields["mtu"]?.let { proxy["mtu"] = requireNotNull(it.toIntOrNull()).also { mtu -> require(mtu > 0) } }
        interfaceFields["dns"]?.let { proxy["dns"] = it.split(',').map(String::trim) }
        val amneziaOptions = interfaceFields.filterKeys { it in amneziaOptionKeys }.mapValues { (option, value) ->
            if (option in integerOptionKeys) requireNotNull(value.toIntOrNull()) else value
        }
        if (amneziaOptions.isNotEmpty()) proxy["amnezia-wg-option"] = amneziaOptions
        interfaceFields.keys.filterNot {
            it in setOf("privatekey", "address", "mtu", "dns", "persistentkeepalive") + amneziaOptionKeys
        }.forEach { issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "interface.options")) }

        val validPeers = document.peers.mapIndexedNotNull { index, peer ->
            val convertedPeer = runCatching {
                val endpoint = requireNotNull(peer["endpoint"])
                val host = endpoint.substringBeforeLast(':').removeSurrounding("[", "]")
                val port = endpoint.substringAfterLast(':').toIntOrNull()
                require(':' in endpoint && host.isNotBlank() && port in 1..65535)
                val publicKey = requireNotNull(peer["publickey"]?.takeIf(String::isNotBlank))
                val allowed = requireNotNull(peer["allowedips"]).split(',').map(String::trim)
                require(allowed.isNotEmpty() && allowed.all { MihomoRuleSyntax.ipTerm(false, it) != null })
                linkedMapOf<String, Any>(
                    "server" to host,
                    "port" to requireNotNull(port),
                    "public-key" to publicKey,
                    "allowed-ips" to allowed
                ).apply { peer["presharedkey"]?.let { put("pre-shared-key", it) } }
            }.getOrNull()
            if (convertedPeer == null) issues.add(ConversionIssue(ConversionIssueCode.INVALID_NODE, "peers[$index]"))
            peer.keys.filterNot {
                it in setOf("endpoint", "publickey", "presharedkey", "allowedips", "persistentkeepalive")
            }.forEach { issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "peers[$index].options")) }
            convertedPeer?.let {
                it to (peer["persistentkeepalive"] ?: interfaceFields["persistentkeepalive"] ?: "0")
            }
        }
        if (validPeers.isEmpty()) return null

        // Mihomo exposes one global keepalive, so per-peer intervals must agree.
        val keepalive = validPeers.map { (_, interval) ->
            if (interval.equals("off", ignoreCase = true)) 0 else interval.toIntOrNull()
        }.distinct()
        if (keepalive.size != 1 || keepalive.single() !in 0..65535) {
            issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "peers.persistentKeepalive"))
            return null
        }
        proxy["persistent-keepalive"] = requireNotNull(keepalive.single())
        proxy["peers"] = validPeers.map { it.first }
        return proxy
    }
}
