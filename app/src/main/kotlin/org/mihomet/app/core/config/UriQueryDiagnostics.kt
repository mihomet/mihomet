package org.mihomet.app.core.config

/** Reports URI options that cannot be represented by the target profile. */
internal object UriQueryDiagnostics {
    val awgKeys = setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3", "itime")

    fun reportQueryOptions(uri: String, sourceQuery: Map<String, String>, warnings: MutableList<ConversionWarning>?) {
        val query = if (uri.substringBefore("://") in setOf("wg", "awg")) sourceQuery.mapKeys { it.key.lowercase() } else sourceQuery
        if (!query["pqv"].isNullOrEmpty() && !query["security"].equals("reality", ignoreCase = true)) {
            warnings?.add(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "uri.security")))
        }
        val tls = setOf("sni", "alpn", "fp", "security", "insecure", "allowInsecure", "skip-cert-verify", "pcs", "vcn")
        val transport = when (query["type"].orEmpty().lowercase()) {
            "", "tcp", "raw" -> setOf("type", "headerType", "host", "path")
            "ws", "websocket" -> setOf("type", "host", "path", "ed", "eh")
            "grpc" -> setOf("type", "serviceName")
            "h2", "http", "httpupgrade" -> setOf("type", "host", "path")
            "xhttp", "splithttp" -> setOf("type", "host", "path", "mode")
            else -> setOf("type")
        }
        val wg = setOf("pk", "peer_pk", "preshared_key", "pre_shared_key", "local_address", "reserved", "dns", "mtu")
        val known = when (uri.substringBefore("://")) {
            "vless" -> tls + transport + setOf("encryption", "flow", "pbk", "sid", "pqv")
            "trojan" -> tls + transport
            "vmess" -> emptySet()
            "ss" -> setOf("plugin")
            "hysteria2", "hy2" -> (if (query["obfs"] == "gecko") setOf("minPacketSize", "maxPacketSize") else emptySet()) + setOf("security", "sni", "peer", "alpn", "insecure", "allowInsecure", "skip-cert-verify", "obfs", "obfs-password", "up", "down", "mport", "ports")
            "hysteria" -> setOf("sni", "peer", "alpn", "insecure", "auth", "upmbps", "downmbps", "up", "down", "obfs")
            "tuic" -> setOf("sni", "alpn", "congestion_control", "udp_relay_mode", "allow_insecure", "skip_cert_verify", "allowInsecure", "disable_sni")
            "ssh" -> setOf("private_key", "hk")
            "snell" -> setOf("psk", "version", "mode", "obfs", "obfs-host")
            "wg" -> wg
            "awg" -> wg + awgKeys
            else -> emptySet()
        }
        if (query.keys.any { it !in known }) warnings?.add(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "uri.options")))
        if (uri.substringBefore("://") in setOf("wg", "awg")) {
            val addresses = query["local_address"].orEmpty().split(',').filter(String::isNotBlank)
            if (addresses.count { ':' in it } > 1 || addresses.count { ':' !in it } > 1) {
                warnings?.add(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "uri.local_address")))
            }
        }
    }

}
