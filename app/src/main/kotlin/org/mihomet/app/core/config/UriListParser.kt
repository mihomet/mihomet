package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder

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
            val isExpiryPseudoLink =
                Regex("^[a-z0-9]+://.*--\\d{4}\\.\\d{2}\\.\\d{2}\\.time:\\d+")
                    .containsMatchIn(uri)
            val hashIdx = uri.indexOf('#')
            val rawRemarks = if (hashIdx != -1) uri.substring(hashIdx + 1) else ""
            // URL-decoded remarks may carry CR/LF from a hostile subscription —
            // a node name lands inside the YAML config and log lines, so control
            // characters must never survive (YAML/header injection guard).
            val remarks = runCatching { decodeComponent(rawRemarks) }
                .getOrDefault(rawRemarks)
                .replace(Regex("[\\r\\n\u0000-\u001f]+"), " ")
                .trim()
                .ifBlank { "Node" }
            val cleanUri = (if (hashIdx != -1) uri.substring(0, hashIdx) else uri).let {
                it.substringBefore("://").lowercase() + "://" + it.substringAfter("://")
            }

            var recognized = true
            val query = cleanUri.substringAfter('?', "").let(::parseQueryParams)
            requirePortable(cleanUri.substringBefore("://") in setOf("vless", "trojan") || listOf("pcs", "vcn").none { !query[it].isNullOrBlank() }, "security")
            requirePortable(listOf("pinSHA256", "certificate_public_key_sha256", "ech", "echConfig", "echConfigList", "ca", "certificate", "minVersion", "maxVersion").none { !query[it].isNullOrBlank() }, "security")
            val proxy = when {
                isExpiryPseudoLink -> null
                cleanUri.startsWith("vless://") -> parseVlessUri(cleanUri, remarks)
                cleanUri.startsWith("vmess://") -> parseVmessUri(cleanUri, remarks, warnings)
                cleanUri.startsWith("trojan://") -> parseTrojanUri(cleanUri, remarks)
                cleanUri.startsWith("ss://") -> parseShadowsocksUri(cleanUri, remarks)
                cleanUri.startsWith("hysteria2://") || cleanUri.startsWith("hy2://") -> parseHysteria2Uri(cleanUri, remarks)
                cleanUri.startsWith("hysteria://") -> parseHysteriaUri(cleanUri, remarks)
                cleanUri.startsWith("tuic://") -> parseTuicUri(cleanUri, remarks)
                cleanUri.startsWith("ssh://") -> parseSshUri(cleanUri, remarks)
                cleanUri.startsWith("snell://") -> parseSnellUri(cleanUri, remarks)
                cleanUri.startsWith("wg://") -> parseWireguardUri(cleanUri, remarks)
                cleanUri.startsWith("awg://") -> parseAwgUri(cleanUri, remarks)
                else -> {
                    recognized = false
                    null
                }
            }
            require(proxy == null || MihomoProfileChecks.validNode(proxy))
            if (proxy != null) reportQueryOptions(cleanUri, query, warnings)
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

    private fun reportQueryOptions(uri: String, sourceQuery: Map<String, String>, warnings: MutableList<ConversionWarning>?) {
        val query = if (uri.substringBefore("://") in setOf("wg", "awg")) sourceQuery.mapKeys { it.key.lowercase() } else sourceQuery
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
            "vless" -> tls + transport + setOf("encryption", "flow", "pbk", "sid")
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

    private fun parseVlessUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("vless://")
        val atIdx = noScheme.substringBefore('?').lastIndexOf('@')
        if (atIdx == -1) return null
        val uuid = decodeComponent(noScheme.substring(0, atIdx))
        val rest = noScheme.substring(atIdx + 1)
        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = parseHostPort(hostPort) ?: return null
        val port = parsePort(rawPort, 443)
        if (uuid.isBlank() || server.isBlank() || port !in 1..65535) return null

        val params = parseQueryParams(query)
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
        applyLinkTls(map, params, server, "none")
        applyLinkTransport(map, params)

        return map
    }

    private fun parseVmessUri(uri: String, defaultName: String, warnings: MutableList<ConversionWarning>?): Map<String, Any>? {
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
        applyLinkTls(map, params + ("security" to tls.ifBlank { "none" }), server, "none")
        applyLinkTransport(map, params + ("type" to net) +
            ("headerType" to (params["headerType"] ?: params["type"].orEmpty())) +
            ("serviceName" to (params["serviceName"] ?: if (net == "grpc") params["path"].orEmpty() else "")))

        return map
    }

    private fun validateVmessOptions(obj: JsonObject, warnings: MutableList<ConversionWarning>?) {
        // VMess share JSON is flat; never flatten away nested TLS requirements.
        val unsupportedSecurity = setOf("security", "tlsSettings", "reality", "realitySettings", "ech", "echConfig", "echConfigList", "certificate_public_key_sha256", "certificate", "ca", "pinSHA256", "minVersion", "maxVersion", "pinnedPeerCertSha256", "verifyPeerCertByName")
        requirePortable(obj.keys.none { it in unsupportedSecurity }, "security")
        val known = setOf("v", "ps", "add", "port", "id", "aid", "scy", "net", "type", "headerType", "host", "path", "tls", "sni", "alpn", "fp", "insecure", "allowInsecure", "skip-cert-verify", "pcs", "vcn", "serviceName", "ed", "eh", "seed")
        requirePortable(obj.filterKeys { it in known }.values.all { it is JsonPrimitive }, "options")
        if (obj.keys.any { it !in known }) {
            warnings?.add(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "uri.options")))
        }
    }

    private fun parseTrojanUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("trojan://")
        val atIdx = noScheme.substringBefore('?').lastIndexOf('@')
        if (atIdx == -1) return null
        val password = decodeComponent(noScheme.substring(0, atIdx))
        val rest = noScheme.substring(atIdx + 1)
        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = parseHostPort(hostPort) ?: return null
        val port = parsePort(rawPort, 443)

        val params = parseQueryParams(query)

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "trojan",
            "server" to server,
            "port" to port,
            "password" to password,
            "udp" to true
        )
        require(password.isNotBlank())
        applyLinkTls(map, params, server, "tls")
        applyLinkTransport(map, params)
        return map
    }

    private fun parseShadowsocksUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("ss://")
        return if (noScheme.contains("@")) {
            // SIP002: ss://userinfo@host:port — userinfo is either websafe-base64(cipher:password)
            // or, with SS2022 panels (3x-ui etc.), a percent-encoded plain "cipher:psk[:ipsk]"
            val atIdx = noScheme.lastIndexOf('@')
            val userinfo = noScheme.substring(0, atIdx)
            val rest = noScheme.substring(atIdx + 1)
            val (method, password) = decodeShadowsocksUserinfo(userinfo) ?: return null
            val qIdx = rest.indexOf('?')
            val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
            val (server, rawPort) = parseHostPort(hostPort) ?: return null
            val map = mutableMapOf<String, Any>(
                "name" to name,
                "type" to "ss",
                "server" to server,
                "port" to (parsePort(rawPort, 8388)),
                "cipher" to method,
                "password" to password,
                "udp" to true
            )
            // SIP003 plugin (simple-obfs / v2ray-plugin) -> mihomo plugin + plugin-opts
            if (qIdx != -1) {
                val params = parseQueryParams(rest.substring(qIdx + 1))
                val pluginParam = params["plugin"]
                if (!pluginParam.isNullOrBlank()) {
                    ShadowsocksPlugin.apply(map, pluginParam.substringBefore(';'), pluginParam.substringAfter(';', ""))
                }
            }
            map
        } else {
            val decoded = ConverterSupport.decodeBase64(noScheme)
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx == -1) return null
            val userinfo = decoded.substring(0, atIdx)
            val hp = decoded.substring(atIdx + 1)
            val upParts = userinfo.split(":", limit = 2)
            val hostPort = parseHostPort(hp) ?: return null
            if (upParts.size != 2) return null
            mutableMapOf(
                "name" to name,
                "type" to "ss",
                "server" to hostPort.first,
                "port" to (parsePort(hostPort.second, 8388)),
                "cipher" to upParts[0],
                "password" to upParts[1]
            )
        }
    }

    /**
     * Decodes the SIP002 userinfo part of an ss:// link into (cipher, password).
     */
    private fun decodeShadowsocksUserinfo(userinfo: String): Pair<String, String>? {
        val raw = decodeComponent(userinfo)
        val decoded = if (':' in raw) raw else ConverterSupport.decodeBase64(raw)
        val method = decoded.substringBefore(':')
        val password = decoded.substringAfter(':', "")
        return if (method.isNotBlank() && password.isNotBlank()) method to password else null
    }

    private fun parseHysteria2Uri(uri: String, name: String): Map<String, Any>? {
        val cleanScheme = if (uri.startsWith("hy2://")) uri.removePrefix("hy2://") else uri.removePrefix("hysteria2://")
        val atIdx = cleanScheme.indexOf('@')
        if (atIdx == -1) return null
        val password = decodeComponent(cleanScheme.substring(0, atIdx))
        val rest = cleanScheme.substring(atIdx + 1)
        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = parseHostPort(hostPort) ?: return null

        val params = parseQueryParams(query)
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

    private fun parseHysteriaUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("hysteria://")
        // Auth may be either userinfo ("hysteria://auth@host:port") or the "auth" query param.
        // lastIndexOf keeps bare IPv6 user info from breaking the split.
        val atIdx = noScheme.lastIndexOf('@')
        var auth = ""
        val rest: String
        if (atIdx != -1 && noScheme.indexOf(':', atIdx + 1) != -1) {
            auth = decodeComponent(noScheme.substring(0, atIdx))
            rest = noScheme.substring(atIdx + 1)
        } else {
            rest = noScheme
        }

        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val (server, rawPort) = parseHostPort(hostPort) ?: return null
        val port = rawPort.toIntOrNull() ?: return null

        val params = parseQueryParams(query)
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

    private fun parseTuicUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("tuic://")
        val atIdx = noScheme.lastIndexOf('@')
        if (atIdx == -1) return null
        val userinfo = noScheme.substring(0, atIdx)
        val rest = noScheme.substring(atIdx + 1)

        val qIdx = rest.indexOf('?')
        val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
        val query = if (qIdx != -1) rest.substring(qIdx + 1) else ""

        val uuid = decodeComponent(userinfo.substringBefore(':'))
        val password = decodeComponent(userinfo.substringAfter(':', missingDelimiterValue = ""))

        val (server, rawPort) = parseHostPort(hostPort) ?: return null
        val port = rawPort.toIntOrNull() ?: return null

        val params = parseQueryParams(query)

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
    private fun parseSnellUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("snell://")
        val qIdx = noScheme.indexOf('?')
        var authority = if (qIdx != -1) noScheme.substring(0, qIdx) else noScheme
        val query = if (qIdx != -1) noScheme.substring(qIdx + 1) else ""
        authority = authority.trimEnd('/').substringAfterLast('@')

        val (server, rawPort) = parseHostPort(authority) ?: return null
        val port = rawPort.toIntOrNull() ?: return null
        val params = parseQueryParams(query)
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
    private fun parseWireguardUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("wg://")
        val qIdx = noScheme.indexOf('?')
        var authority = if (qIdx != -1) noScheme.substring(0, qIdx) else noScheme
        val query = if (qIdx != -1) noScheme.substring(qIdx + 1) else ""
        authority = authority.trimEnd('/')

        val (server, rawPort) = parseHostPort(authority) ?: return null
        val port = rawPort.toIntOrNull() ?: return null
        val params = parseQueryParams(query).mapKeys { it.key.lowercase() }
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
    private fun parseSshUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("ssh://")
        val qIdx = noScheme.indexOf('?')
        var authority = if (qIdx != -1) noScheme.substring(0, qIdx) else noScheme
        val query = if (qIdx != -1) noScheme.substring(qIdx + 1) else ""
        authority = authority.trimEnd('/')

        val atIdx = authority.lastIndexOf('@')
        if (atIdx == -1) return null
        val userinfo = authority.substring(0, atIdx)
        val (server, rawPort) = parseHostPort(authority.substring(atIdx + 1)) ?: return null
        val port = parsePort(rawPort, 22)

        val username = decodeComponent(userinfo.substringBefore(':'))
        val password = decodeComponent(userinfo.substringAfter(':', missingDelimiterValue = ""))
            .takeIf { it.isNotBlank() }

        val params = parseQueryParams(query)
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
    private fun parseHostPort(raw: String): Pair<String, String>? {
        val text = raw.trim().trimEnd('/')
        val (host, port) = if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 2) return null
            val rest = text.substring(close + 1)
            if (rest.isNotEmpty() && !rest.startsWith(':')) return null
            if (rest == ":") return null
            text.substring(1, close) to rest.removePrefix(":")
        } else {
            if (text.count { it == ':' } > 1) return null
            if (text.endsWith(':')) return null
            text.substringBefore(':') to text.substringAfter(':', "")
        }
        if (host.isBlank() || host.any { it.isWhitespace() || it in "@/?#" }) return null
        return host to port
    }

    private fun parsePort(raw: String, default: Int): Int =
        (if (raw.isEmpty()) default else requireNotNull(raw.toIntOrNull())).also { require(it in 1..65535) }

    private fun decodeComponent(raw: String): String = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")

    private fun parseQueryParams(query: String): Map<String, String> = query.split('&').filter { it.isNotEmpty() }.associate {
        decodeComponent(it.substringBefore('=')) to decodeComponent(it.substringAfter('=', ""))
    }

    private fun applyLinkTls(map: MutableMap<String, Any>, params: Map<String, String>, server: String, default: String) {
        val security = params["security"].orEmpty().ifBlank { default }.lowercase()
        require(security in setOf("none", "tls", "reality"))
        requirePortable(map["type"] != "trojan" || security == "tls", "security", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        requirePortable(security != "reality" || map["type"] == "vless", "security", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        if (security == "none") return
        requirePortable(listOf("ech", "echConfig", "echConfigList", "certificate_public_key_sha256", "ca", "certificate").none { !params[it].isNullOrBlank() }, "security")
        val verification = kotlinx.serialization.json.buildJsonObject {
            params["pcs"]?.let { put("pinnedPeerCertSha256", kotlinx.serialization.json.JsonPrimitive(it)) }
            params["vcn"]?.let { put("verifyPeerCertByName", kotlinx.serialization.json.JsonPrimitive(it)) }
        }
        map.putAll(runCatching { XrayTlsVerification.options(verification) }.getOrElse {
            throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "security")
        })
        map["tls"] = true
        map[if (map["type"] == "trojan") "sni" else "servername"] = params["sni"].orEmpty().ifBlank { server }
        params["alpn"]?.takeIf { it.isNotBlank() }?.let { map["alpn"] = it.split(',') }
        params["fp"]?.takeIf { it.isNotBlank() }?.let { map["client-fingerprint"] = it }
        if (listOf("allowInsecure", "insecure", "skip-cert-verify").any { params[it] in setOf("1", "true") }) map["skip-cert-verify"] = true
        if (security == "reality") {
            requirePortable(params["pqv"].isNullOrBlank(), "security")
            require(ConverterSupport.validReality(params["pbk"].orEmpty(), params["sid"].orEmpty()))
            map["reality-opts"] = ConverterSupport.realityOptions(params["pbk"].orEmpty(), params["sid"].orEmpty())
            map.putIfAbsent("client-fingerprint", "chrome")
        }
    }

    private fun applyLinkTransport(map: MutableMap<String, Any>, params: Map<String, String>) {
        requirePortable(params["extra"].isNullOrBlank(), "transport.options")
        val network = when (val raw = params["type"].orEmpty().ifBlank { "tcp" }.lowercase()) {
            "raw" -> "tcp"
            "websocket" -> "ws"
            "splithttp" -> "xhttp"
            "http" -> "h2"
            "mkcp" -> "kcp"
            else -> raw
        }
        val allowed = when (map["type"]) {
            "vless" -> setOf("tcp", "ws", "grpc", "h2", "xhttp", "httpupgrade")
            "vmess" -> setOf("tcp", "ws", "grpc", "h2", "kcp", "httpupgrade")
            else -> setOf("tcp", "ws", "grpc", "httpupgrade")
        }
        requirePortable(network in allowed, "transport", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        map["network"] = network
        val path = params["path"].orEmpty().ifBlank { "/" }
        val host = params["host"].orEmpty()
        when (network) {
            "ws" -> map["ws-opts"] = mutableMapOf<String, Any>("path" to path).apply {
                if (host.isNotEmpty()) put("headers", mapOf("Host" to host))
                params["ed"]?.let { put("max-early-data", requireNotNull(it.toIntOrNull())) }
                params["eh"]?.let { put("early-data-header-name", it) }
            }
            "grpc" -> map["grpc-opts"] = mapOf("grpc-service-name" to params["serviceName"].orEmpty())
            "h2" -> map["h2-opts"] = mapOf("path" to path, "host" to host.split(',').filter(String::isNotEmpty))
            "httpupgrade" -> {
                map["network"] = "ws"
                map["ws-opts"] = mutableMapOf<String, Any>("path" to path, "v2ray-http-upgrade" to true).apply {
                    if (host.isNotEmpty()) put("headers", mapOf("Host" to host))
                }
            }
            "xhttp" -> map["$network-opts"] = mutableMapOf<String, Any>("path" to path).apply {
                if (host.isNotEmpty()) put("host", host)
                if (network == "xhttp") params["mode"]?.let { put("mode", it) }
            }
            "kcp" -> map["mkcp-opts"] = mutableMapOf<String, Any>().apply {
                params["seed"]?.let { put("seed", it) }
                params["headerType"]?.takeIf { it != "none" }?.let { put("header", it) }
            }
            "tcp" -> {
                require(params["headerType"].orEmpty() in setOf("", "none", "http"))
                if (params["headerType"] == "http") {
                    requirePortable(map["type"] in setOf("vless", "vmess"), "transport", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
                    map["network"] = "http"
                    map["http-opts"] = mapOf("path" to listOf(path), "headers" to mapOf("Host" to host.split(',').filter(String::isNotBlank)))
                }
            }
        }
    }

    private val awgKeys = setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3", "itime")

    /** AmneziaWG URI uses the same case-insensitive option names as its INI form. */
    private fun parseAwgUri(uri: String, name: String): Map<String, Any>? {
        val base = parseWireguardUri(uri.replaceFirst("awg://", "wg://"), name)?.toMutableMap() ?: return null
        val params = parseQueryParams(uri.substringAfter('?', "")).mapKeys { it.key.lowercase() }
        val options = params.filterKeys { it in awgKeys }.mapValues { (key, value) ->
            if (key in setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "itime")) requireNotNull(value.toIntOrNull()) else value
        }
        if (options.isNotEmpty()) base["amnezia-wg-option"] = options
        return base
    }
}
