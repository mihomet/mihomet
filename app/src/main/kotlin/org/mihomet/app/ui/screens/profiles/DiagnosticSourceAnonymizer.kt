package org.mihomet.app.ui.screens.profiles

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.mihomet.app.core.config.ClashYamlConverter
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.config.HappRoutingConverter
import org.mihomet.app.core.config.HappRoutingInputReader
import org.mihomet.app.core.config.UriListConverter
import org.mihomet.app.core.config.UriLinkSupport
import org.mihomet.app.core.config.UriShadowsocksParser
import org.mihomet.app.core.config.WireGuardConfParser
import org.mihomet.app.core.config.XrayNativeBalancer
import org.mihomet.app.core.config.XraySourceFields
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

private val diagnosticSourceJson = Json { prettyPrint = true }
private val uriScheme = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://")

/** Produces a structurally useful copy of the submitted source without converting or retaining secrets. */
internal fun anonymizeDiagnosticSource(source: String): String? = runCatching {
    val trimmed = source.trim().removePrefix("\uFEFF").trim()
    val payload = if (ConverterSupport.isLikelyBase64(trimmed)) {
        runCatching { ConverterSupport.decodeBase64(trimmed) }.getOrDefault(trimmed)
    } else trimmed
    val root = readDiagnosticSource(payload) ?: return null
    if (root !is JsonObject && root !is JsonArray) return null

    // XrayInputReader also accepts an outbound or a flat list of outbounds as the document.
    // Use the same schema path without wrapping the submitted source or promoting nested lists.
    fun isOutbound(item: JsonElement) = item is JsonObject && (item["protocol"] as? JsonPrimitive)?.isString == true
    val bare = isOutbound(root) || root is JsonArray && root.all(::isOutbound)
    val copy = DiagnosticSourceRedactor(root).redact(root, path = if (bare) "outbounds" else "")
    diagnosticSourceJson.encodeToString(JsonElement.serializer(), copy)
}.getOrNull()

private fun readDiagnosticSource(source: String): JsonElement? {
    runCatching { ConverterSupport.json.parseToJsonElement(source) }.getOrNull()?.let { return it }
    if (HappRoutingConverter.isHappRouting(source)) {
        return runCatching { HappRoutingInputReader.read(source) }.getOrNull()
    }
    if (UriListConverter.isUriList(source)) return uriSource(source)
    if (WireGuardConfParser.isWireGuardConf(source)) return wireGuardSource(source)
    val inspection = ClashYamlConverter.inspect(source)
    if (!inspection.matches) return null
    return runCatching { inspection.root?.toDiagnosticJsonElement() }.getOrNull()
}

/** Keeps each submitted URI, including links the importer rejects, in a redacted source record. */
private fun uriSource(source: String): JsonArray = buildJsonArray {
    source.lineSequence().forEach { line ->
        val uri = line.trim()
        if (uri.isNotBlank() && !uri.startsWith('#') && uriScheme.containsMatchIn(uri)) {
            add(uriRecord(uri))
        }
    }
}

private fun uriRecord(uri: String): JsonObject {
    val scheme = uriScheme.find(uri)?.groupValues?.get(1)?.lowercase().orEmpty()
    val body = uri.substringAfter("://")
    if (scheme == "vmess") {
        val source = runCatching { ConverterSupport.json.parseToJsonElement(ConverterSupport.decodeBase64(body)) }
            .getOrNull()
        if (source is JsonObject) return buildJsonObject {
            put("type", JsonPrimitive(scheme))
            put("source", source)
        }
    }

    val withoutFragment = body.substringBefore('#')
    val query = withoutFragment.substringAfter('?', "")
    var authority = withoutFragment.substringBefore('?').substringBefore('/')
    var legacyShadowsocks: Pair<String, String>? = null
    if (scheme == "ss" && '@' !in authority) {
        val decoded = runCatching { ConverterSupport.decodeBase64(authority) }.getOrNull()
        if (decoded != null && '@' in decoded) {
            val userInfo = decoded.substringBeforeLast('@')
            legacyShadowsocks = userInfo.substringBefore(':') to userInfo.substringAfter(':', "")
            authority = decoded.substringAfterLast('@')
        }
    }

    val userInfo = authority.substringBeforeLast('@', "")
    if ('@' in authority) authority = authority.substringAfterLast('@')
    val path = withoutFragment.substringBefore('?').substringAfter('/', "")
    val hostPort = UriLinkSupport.parseHostPort(authority)
    val fragment = body.substringAfter('#', "").takeIf(String::isNotEmpty)?.let {
        runCatching { UriLinkSupport.decodeComponent(it) }.getOrDefault(it)
    }

    val options = linkedMapOf<String, MutableList<JsonElement>>()
    val unknownOptions = mutableListOf<Pair<String, String>>()
    query.split('&').filter(String::isNotEmpty).forEach { item ->
        val rawKey = item.substringBefore('=')
        val rawValue = item.substringAfter('=', "")
        val key = runCatching { UriLinkSupport.decodeComponent(rawKey) }.getOrDefault(rawKey)
        val value = runCatching { UriLinkSupport.decodeComponent(rawValue) }.getOrDefault(rawValue)
        val canonical = uriOptionNames[key.lowercase().replace('-', '_')]
        if (canonical == null) unknownOptions.add(key to value)
        else options.getOrPut(canonical, ::mutableListOf).add(JsonPrimitive(value))
    }

    val canonicalUserInfo = if (scheme == "ss" && userInfo.isNotEmpty()) {
        runCatching { UriShadowsocksParser.decodeShadowsocksUserinfo(userInfo) }.getOrNull()
    } else null
    val (user, password) = when {
        legacyShadowsocks != null -> legacyShadowsocks.first to legacyShadowsocks.second
        canonicalUserInfo != null -> canonicalUserInfo.first to canonicalUserInfo.second
        scheme == "trojan" -> "" to runCatching { UriLinkSupport.decodeComponent(userInfo) }.getOrDefault(userInfo)
        ':' in userInfo -> userInfo.substringBefore(':') to userInfo.substringAfter(':')
        else -> userInfo to ""
    }

    return buildJsonObject {
        put("type", JsonPrimitive(scheme))
        fragment?.let { put("name", JsonPrimitive(it)) }
        hostPort?.let { (host, port) ->
            put("server", JsonPrimitive(host))
            if (port.isNotEmpty()) put("port", JsonPrimitive(port))
        } ?: authority.takeIf(String::isNotBlank)?.let { put("server", JsonPrimitive(it)) }
        if (user.isNotBlank()) {
            put(if (scheme == "ss") "cipher" else "user", JsonPrimitive(user))
        }
        if (password.isNotBlank()) put("password", JsonPrimitive(password))
        if (path.isNotEmpty()) put("path", JsonPrimitive(path))
        if (options.isNotEmpty()) put("options", JsonObject(options.mapValues { (_, values) ->
            if (values.size == 1) values.single() else JsonArray(values)
        }))
        if (unknownOptions.isNotEmpty()) put("unknownOptions", buildJsonArray {
            unknownOptions.forEachIndexed { index, (_, value) ->
                add(buildJsonObject {
                    put("optionName", JsonPrimitive("option-${index + 1}"))
                    put("value", JsonPrimitive(value))
                })
            }
        })
    }
}

private val uriOptionNames = mapOf(
    "type" to "type", "network" to "network", "net" to "network", "security" to "security",
    "tls" to "tls", "flow" to "flow", "encryption" to "encryption", "sni" to "sni",
    "alpn" to "alpn", "fp" to "fingerprint", "fingerprint" to "fingerprint",
    "pqv" to "mldsa65Verify",
    "pbk" to "publicKey", "public_key" to "publicKey", "sid" to "shortId", "short_id" to "shortId",
    "pk" to "privateKey", "private_key" to "privateKey", "peer_pk" to "publicKey",
    "preshared_key" to "preSharedKey", "pre_shared_key" to "preSharedKey", "psk" to "psk",
    "password" to "password", "pass" to "password", "user" to "username", "username" to "username",
    "allowinsecure" to "allowInsecure", "allow_insecure" to "allowInsecure", "insecure" to "insecure",
    "skip_cert_verify" to "skip-cert-verify", "headertype" to "headerType",
    "host" to "host", "path" to "path", "servicename" to "serviceName", "service_name" to "serviceName",
    "mode" to "mode", "obfs" to "obfs", "obfs_password" to "password", "version" to "version",
    "method" to "method", "cipher" to "cipher", "encryption" to "encryption", "ed" to "ed",
    "eh" to "eh", "seed" to "seed", "plugin" to "plugin", "auth" to "auth", "auth_str" to "authStr",
    "mport" to "mport", "ports" to "ports", "up" to "up", "down" to "down",
    "udp_relay_mode" to "udpRelayMode", "congestion_control" to "congestionControl",
    "disable_sni" to "disableSni", "minpacketsize" to "minPacketSize", "maxpacketsize" to "maxPacketSize",
    "local_address" to "localAddress", "reserved" to "reserved", "dns" to "dns", "mtu" to "mtu"
)

/** Reads raw WireGuard/AWG sections so malformed peers and unsupported fields remain diagnosable. */
private fun wireGuardSource(source: String): JsonObject {
    val iface = linkedMapOf<String, MutableList<JsonElement>>()
    val peers = mutableListOf<LinkedHashMap<String, MutableList<JsonElement>>>()
    val otherSections = mutableListOf<Pair<String, LinkedHashMap<String, MutableList<JsonElement>>>>()
    val malformedLines = mutableListOf<String>()
    val knownFields = setOf(
        "privatekey", "address", "dns", "mtu", "listenport", "table", "fwmark", "saveconfig",
        "publickey", "presharedkey", "endpoint", "allowedips", "persistentkeepalive", "preup", "postup", "predown", "postdown"
    )
    var current = iface
    var section = "interface"
    var unknownField = 0
    var unknownSection = 0

    source.lineSequence().forEach { raw ->
        val line = raw.substringBefore('#').trim()
        if (line.isBlank() || line.startsWith(';')) return@forEach
        if (line.startsWith('[') && line.endsWith(']')) {
            section = line.substring(1, line.lastIndex).trim().lowercase()
            current = when (section) {
                "interface" -> iface
                "peer" -> linkedMapOf<String, MutableList<JsonElement>>().also(peers::add)
                else -> linkedMapOf<String, MutableList<JsonElement>>().also {
                    otherSections.add("section-${++unknownSection}" to it)
                }
            }
            return@forEach
        }
        val separator = line.indexOf('=')
        if (separator <= 0) {
            malformedLines.add(line)
            return@forEach
        }
        val rawKey = line.substring(0, separator).trim().lowercase().replace("-", "").replace("_", "")
        val key = if (rawKey in knownFields) {
            when (rawKey) {
                "privatekey" -> "privateKey"
                "publickey" -> "publicKey"
                "presharedkey" -> "preSharedKey"
                "allowedips" -> "allowedIPs"
                "persistentkeepalive" -> "persistentKeepalive"
                "listenport" -> "listenPort"
                "saveconfig" -> "saveConfig"
                else -> rawKey
            }
        } else "option-${++unknownField}"
        current.getOrPut(key, ::mutableListOf).add(JsonPrimitive(line.substring(separator + 1).trim()))
    }

    fun fields(values: Map<String, List<JsonElement>>): JsonObject = JsonObject(values.mapValues { (_, entries) ->
        if (entries.size == 1) entries.single() else JsonArray(entries)
    })

    return buildJsonObject {
        put("protocol", JsonPrimitive("wireguard"))
        put("interface", fields(iface))
        put("peers", JsonArray(peers.map(::fields)))
        if (otherSections.isNotEmpty()) put("otherSections", buildJsonArray {
            otherSections.forEach { (name, values) -> add(buildJsonObject {
                put("type", JsonPrimitive(name))
                put("fields", fields(values))
            }) }
        })
        if (malformedLines.isNotEmpty()) put("malformedLines", JsonArray(malformedLines.map(::JsonPrimitive)))
    }
}

private fun Any?.toDiagnosticJsonElement(): JsonElement = when (this) {
    null -> JsonNull
    is Map<*, *> -> JsonObject(entries.associate { it.key.toString() to it.value.toDiagnosticJsonElement() })
    is Iterable<*> -> JsonArray(map { it.toDiagnosticJsonElement() })
    is Number -> JsonPrimitive(toString().toLongOrNull() ?: toString().toDouble())
    is Boolean -> JsonPrimitive(this)
    else -> JsonPrimitive(toString())
}

private class DiagnosticSourceRedactor(root: JsonElement) {
    private val tagValues = linkedSetOf<String>()
    private val outboundTagValues = linkedSetOf<String>()
    private val selectorValues = linkedSetOf<String>()
    private val tagMappings = linkedMapOf<String, String>()
    private val selectorMappings = linkedMapOf<String, String>()
    private val matcherMappings = linkedMapOf<String, Pair<String, Boolean>>()
    private val labelMappings = linkedMapOf<String, String>()
    private val fieldMappings = linkedMapOf<String, String>()
    private val endpointMappings = linkedMapOf<String, String>()
    private val portMappings = linkedMapOf<String, Int>()
    private val credentialMappings = linkedMapOf<Pair<String, String>, String>()
    private val secureRandom = SecureRandom()

    init {
        collect(root)
        val orderedSelectors = selectorValues.sortedWith(compareBy<String> { it.length }.thenBy { it })
        orderedSelectors.forEachIndexed { index, selector ->
            val parent = selectorMappings.keys
                .filter(selector::startsWith)
                .maxByOrNull(String::length)
            selectorMappings[selector] = if (parent == null) {
                "selector-${index + 1}-"
            } else {
                "${selectorMappings.getValue(parent)}prefix-${index + 1}-"
            }
        }
    }

    fun redact(
        value: JsonElement,
        key: String = "",
        schemaContext: Boolean = true,
        path: String = "",
        protocol: String = "",
        publicNumber: Boolean = false
    ): JsonElement = when (value) {
        JsonNull -> JsonNull
        is JsonObject -> buildJsonObject {
            val sourceProtocol = if (path in setOf("", "source", "outbounds", "inbounds", "proxies")) {
                (value["protocol"] ?: value["type"])?.let { (it as? JsonPrimitive)?.content?.lowercase() }
                    ?: if (path in setOf("", "source") && "v" in value && "add" in value) "vmess" else protocol
            } else protocol
            val publicNumbers = numericFields(path, sourceProtocol)
            val costMatch = if (schemaContext && path in setOf("routing/balancers/strategy/settings/costs", "proxygroups/leastload/costs")) {
                (value["match"] as? JsonPrimitive)?.takeIf { it.isString }?.let {
                    matcher(it.content, (value["regexp"] as? JsonPrimitive)?.booleanOrNull == true)
                }
            } else null
            value.forEach { (childKey, child) ->
                if (schemaContext && path == "inbounds") {
                    inboundOption(value["protocol"], childKey, child)?.let {
                        put(childKey, it)
                        return@forEach
                    }
                }
                if (schemaContext) xrayOption(path, sourceProtocol, childKey, child)?.let {
                    put(childKey, it)
                    return@forEach
                }
                if (path == "requiredcapabilities" && childKey == "id" && child is JsonPrimitive) {
                    val id = child.content.takeIf { it in org.mihomet.app.core.capabilities.CoreCapabilities.supported }
                    put(childKey, JsonPrimitive(id ?: "[unsupported capability omitted]"))
                    return@forEach
                }
                if (path == "requiredcapabilities" && childKey == "revision") {
                    val revision = (child as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
                    put(childKey, if (revision in 1L..4294967295L) JsonPrimitive(revision) else JsonPrimitive("[invalid revision omitted]"))
                    return@forEach
                }
                val safeKey = when (key.normalized()) {
                    "xrayobservatories" -> label(childKey)
                    "hosts" -> endpoint(childKey)
                    in labelMapKeys -> label(childKey)
                    else -> childKey.takeIf { it in schemaKeys } ?: field(childKey)
                }
                val nativeObserver = path == "xrayobservatories"
                val valueKey = when {
                    nativeObserver || key.normalized() == "headers" -> ""
                    path == "routing/rules" && childKey in setOf("source", "sourceIP") -> "ip"
                    else -> childKey
                }
                val childPath = if (nativeObserver) "xrayobservatories/declaration" else listOf(path, childKey.normalized()).filter(String::isNotEmpty).joinToString("/")
                val redacted = when {
                    schemaContext && path == "outbounds" && childKey == "settings" && value["protocol"] == JsonPrimitive("dns") ->
                        dnsSettings(child)
                    schemaContext && path.isEmpty() && childKey == "burstObservatory" -> xrayObserver(child, burstKeys)
                    schemaContext && path.isEmpty() && childKey == "observatory" -> xrayObserver(child, basicKeys)
                    // Keep legacy integer RTT diagnostics, but never interpret numeric strings as durations.
                    schemaContext && path == "routing/balancers/strategy/settings" && childKey == "maxRTT" ->
                        boundedInteger(child, 3_600_000) ?: nativeDuration(child)
                    schemaContext && path == "routing/balancers/strategy/settings" && childKey == "baselines" ->
                        nativeBaselines(child)
                    // A rule's protocol is a match value, even when it also names a supported outbound type.
                    path == "routing/rules" && childKey == "protocol" -> redact(child, schemaContext = false)
                    schemaContext && path == "xrayobservatories/declaration" && childKey == "probe-interval" ->
                        nativeDuration(child, minSeconds = 1)
                    schemaContext && path == "xrayobservatories/declaration" && childKey == "ping-config" ->
                        xrayObserver(child, nativePingKeys)
                    schemaContext && path == "xrayobservatories/declaration" && childKey == "max-nodes" ->
                        boundedInteger(child, 256) ?: redactedValue
                    schemaContext && path == "proxygroups/leastload" && childKey == "baselines" -> nativeBaselines(child)
                    schemaContext && path == "proxygroups/leastload" && childKey == "max-rtt" -> nativeDuration(child)
                    costMatch != null && childKey == "match" -> JsonPrimitive(costMatch.first)
                    costMatch != null && childKey == "regexp" -> JsonPrimitive(costMatch.second)
                    else -> redact(child, valueKey,
                        schemaContext && key.normalized() != "headers" && validContainer(childPath, child) &&
                            (childKey in schemaKeys || key.normalized() == "hosts" || key.normalized() in labelMapKeys),
                        path = childPath,
                        protocol = sourceProtocol,
                        publicNumber = childKey.normalized() in publicNumbers)
                }
                put(safeKey, redacted)
            }
            if (costMatch != null) put("regexp", JsonPrimitive(costMatch.second))
            if (schemaContext && path in setOf("routing/balancers/strategy/settings", "proxygroups/leastload")) (value["costs"] as? JsonArray)?.let { costs ->
                costDiagnostics(costs)?.let { put("_mihometDiagnosticCosts", it) }
            }
        }
        is JsonArray -> buildJsonArray {
            value.forEach { child ->
                if (schemaContext && key.normalized() in selectorKeys && child is JsonPrimitive && child.isString) {
                    add(JsonPrimitive(selector(child.content)))
                } else if (schemaContext && key.normalized() in nameReferenceKeys && child is JsonPrimitive && child.isString) {
                    add(JsonPrimitive(label(child.content)))
                } else {
                    val nestedList = child is JsonArray && path in configLists
                    add(redact(child, key, schemaContext && !nestedList, path, protocol, publicNumber))
                }
            }
        }
        is JsonPrimitive -> if (schemaContext) redactPrimitive(value, key, publicNumber) else JsonPrimitive("[redacted]")
    }

    // Array traversal keeps the parent path. Only a single list of configs, balancers or groups is a schema context.
    // Expose only fixed choices on real listener declarations. Never copy a bind address or credentials.
    private fun inboundOption(protocol: JsonElement?, key: String, value: JsonElement): JsonElement? {
        val socks = protocol == JsonPrimitive("socks")
        if (!socks && protocol != JsonPrimitive("http")) return null
        if (key == "listen") return when (value) {
            JsonPrimitive("127.0.0.1"), JsonPrimitive("localhost") -> JsonPrimitive("127.0.0.1")
            JsonPrimitive("::1") -> JsonPrimitive("::1")
            else -> redactedValue
        }
        if (key !in setOf("sniffing", "settings") || value !is JsonObject) return null
        val flags = when {
            key == "sniffing" -> setOf("enabled", "routeOnly", "metadataOnly")
            socks -> setOf("udp")
            else -> setOf("allowTransparent")
        }
        return buildJsonObject {
            value.forEach { (name, option) ->
                when {
                    name in flags -> put(name, if (option == JsonPrimitive(true) || option == JsonPrimitive(false)) option else redactedValue)
                    key == "settings" && socks && name == "auth" ->
                        put(name, if (option == JsonPrimitive("noauth")) option else redactedValue)
                    key == "settings" && name == "accounts" ->
                        put(name, if (option is JsonArray && option.isEmpty()) option else redactedValue)
                    key == "sniffing" && name == "destOverride" && option is JsonArray ->
                        put(name, JsonArray(option.map { item ->
                            if (item is JsonPrimitive && item.isString &&
                                item.content in setOf("http", "tls", "quic", "fakedns", "fakedns+others")) item else redactedValue
                        }))
                    else -> put(field(name), redactedValue)
                }
            }
        }
    }

    private fun validContainer(path: String, child: JsonElement): Boolean = when (path) {
        "outbounds", "inbounds", "routing/balancers", "proxygroups", "dns/servers" -> child is JsonArray
        in xrayObjectPaths -> child is JsonObject
        "routing", "routing/balancers/strategy", "routing/balancers/strategy/settings",
        "xrayobservatories", "xrayobservatories/declaration", "proxygroups/leastload" -> child is JsonObject
        else -> true
    }

    // A fixed vocabulary only. Never copy a scheme, hostname, port, path or token from the input.
    private fun resolverType(value: JsonElement): JsonElement {
        val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return redactedValue
        val kind = when {
            raw.equals("localhost", true) -> "system"
            raw.equals("fakedns", true) -> "fake"
            raw.contains("://") -> when (raw.substringBefore("://").lowercase()) {
                "https" -> "https"
                "https+local" -> "https-local"
                "tcp" -> "tcp"
                "tcp+local" -> "tcp-local"
                "quic+local" -> "quic-local"
                "h2c" -> "h2c"
                "h2c+local" -> "h2c-local"
                else -> "other"
            }
            ':' in raw && raw.all { it in "0123456789abcdefABCDEF:." } -> "ipv6"
            raw.count { it == '.' } == 3 && raw.all { it in "0123456789." } -> "ipv4"
            else -> "other"
        }
        return JsonPrimitive("[$kind]")
    }

    // Never promote these keys to the global schema (headers, arbitrary metadata, etc.).
    // Preserve exact defaults, not private paths, mask contents or provider-specific numbers.
    private fun xrayOption(path: String, protocol: String, key: String, value: JsonElement): JsonElement? = when {
        path == "dns" && key in dnsFlags || path == "dns/servers" && key in resolverFlags ->
            if (value == JsonPrimitive(true) || value == JsonPrimitive(false)) value else redactedValue
        path == "outbounds/streamsettings/wssettings" && key == "acceptProxyProtocol" ->
            if (value == JsonPrimitive(true) || value == JsonPrimitive(false)) value else redactedValue
        path == "outbounds/streamsettings/wssettings" && key == "heartbeatPeriod" ->
            if (value == JsonPrimitive(0)) value else redactedValue
        path == "dns/servers" && key == "address" -> resolverType(value)
        path == "dns/servers" && key in resolverPrivateFields -> redactedValue
        key == "queryStrategy" && (path == "dns" || path == "dns/servers") ->
            org.mihomet.app.core.config.XrayDnsStrategy.parse(value)?.let { JsonPrimitive(it.wireName) } ?: redactedValue
        key == "domainStrategy" && (path == "routing" || path == "outbounds/settings" && protocol == "freedom") ->
            XraySourceFields.strategy(value, routing = path == "routing")?.let(::JsonPrimitive) ?: redactedValue
        key == "script" && path == "routing" -> redactedValue
        (key == "dest" || key == "target") && path in xrayReality -> redactedValue
        // Only the download stream in XHTTP extra is a schema context, not its arbitrary siblings.
        key == "extra" && path in xrayTransports && value is JsonObject -> buildJsonObject {
            for ((name, child) in value) {
                if (name == "downloadSettings" && child is JsonObject) {
                    put(name, redact(child, name, path = "$path/extra/downloadsettings", protocol = protocol))
                } else {
                    put(if (name == "downloadSettings") name else field(name), redactedValue)
                }
            }
        }
        key == "finalmask" && path in xrayStreams -> maskShape(value)
        key == "enableSessionResumption" && path in xrayTls ->
            if (value == JsonPrimitive(true) || value == JsonPrimitive(false)) value else redactedValue
        key == "spiderX" && path in xrayReality ->
            when {
                value == JsonPrimitive("") || value == JsonPrimitive("/") -> value
                value is JsonPrimitive && value.isString &&
                    org.mihomet.app.core.capabilities.RealityVerification.validSpiderPath(value.content) ->
                    JsonPrimitive("/example")
                else -> redactedValue
            }
        key == "mux" && path == "outbounds" -> if (value !is JsonObject) redactedValue else buildJsonObject {
            for ((name, option) in value) {
                when (name) {
                    "enabled" -> put(name, if (option == JsonPrimitive(true) || option == JsonPrimitive(false)) option else redactedValue)
                    "concurrency", "xudpConcurrency" -> put(name, if (XraySourceFields.muxInteger(option)) {
                        JsonPrimitive((option as JsonPrimitive).content.toInt().compareTo(0))
                    } else redactedValue)
                    "xudpProxyUDP443" -> put(name, if (XraySourceFields.muxPolicy(option)) option else redactedValue)
                    else -> put(field(name), redactedValue)
                }
            }
        }
        else -> null
    }

    private fun fragmentShape(entry: JsonObject) = buildJsonObject {
        put("type", JsonPrimitive("fragment"))
        val encoded = org.mihomet.app.core.config.XrayFragment.encode(entry)
        if (encoded != null && org.mihomet.app.core.capabilities.XrayFragmentOptions.validSetting(encoded)) {
            put("settings", buildJsonObject {
                put("packets", JsonPrimitive("tlshello"))
                put("length", JsonPrimitive(1))
                if ("interval" in entry.getValue("settings").jsonObject) put("interval", JsonPrimitive(0))
            })
        }
    }

    // Retain mask support and interval warnings with fixed synthetic values. Never copy headers, packet contents or provider ranges.
    private fun maskShape(value: JsonElement): JsonElement {
        if (value !is JsonObject || value.keys.any { it != "tcp" && it != "udp" }) return redactedValue
        return buildJsonObject {
            for ((transport, entries) in value) {
                if (entries !is JsonArray) put(transport, redactedValue)
                else put(transport, buildJsonArray {
                    for (entry in entries) {
                        if (transport == "tcp" && (entry as? JsonObject)?.get("type") == JsonPrimitive("fragment")) {
                            add(fragmentShape(entry.jsonObject))
                        } else add(redactedValue)
                    }
                })
            }
        }
    }

    // DNS policies can contain private upstreams, domains and arbitrary subtrees. Report only
    // the known legacy mode and the presence of fields relevant to a refusal, not their contents.
    private fun dnsSettings(value: JsonElement): JsonElement {
        if (value == JsonNull) return JsonNull
        if (value !is JsonObject) return redactedValue
        return buildJsonObject {
            for ((key, child) in value) {
                when (key) {
                    "nonIPQuery" -> put(key, when {
                        child == JsonNull -> JsonNull
                        child is JsonPrimitive && child.isString && child.content in setOf("", "skip", "drop", "reject") -> child
                        else -> redactedValue
                    })
                    "rules", "blockTypes" -> put(key, if (child == JsonNull || child is JsonArray && child.isEmpty()) child else redactedValue)
                    "address", "network", "port", "rewriteAddress", "rewritePort", "rewriteNetwork", "userLevel" -> put(key, redactedValue)
                    else -> put(field(key), redactedValue)
                }
            }
        }
    }

    // Match exact source keys, not normalized aliases from the other format.
    private fun xrayObserver(value: JsonElement, keys: Set<String>): JsonElement {
        if (value !is JsonObject) return redactedValue
        return buildJsonObject {
            for ((key, child) in value) {
                if (key !in keys) {
                    put(field(key), redact(child, schemaContext = false, path = "private"))
                    continue
                }
                val text = (child as? JsonPrimitive)?.takeIf { it.isString }?.content
                val safe = when (key) {
                    "pingConfig" -> xrayObserver(child, pingKeys)
                    "subjectSelector" -> (child as? JsonArray)?.let { selectors ->
                        JsonArray(selectors.map {
                            if (it is JsonPrimitive && it.isString) JsonPrimitive(selector(it.content)) else redactedValue
                        })
                    }
                    "probeURL", "destination" -> text?.let { JsonPrimitive(safeUrl(it)) }
                    "connectivity" -> child.takeIf { text == "" }
                    "enableConcurrency" -> child.takeIf { it == JsonPrimitive(true) || it == JsonPrimitive(false) }
                    "httpMethod" -> text?.let(XrayNativeBalancer::trimBurstField)
                        ?.takeIf { it == "GET" || it == "HEAD" }?.let(::JsonPrimitive)
                    "http-method" -> child.takeIf { text == "GET" || text == "HEAD" }
                    "sampling" -> boundedInteger(child, 64)
                    "probeInterval" -> nativeDuration(child, minSeconds = 1)
                    "interval" -> nativeDuration(child)
                    "timeout" -> nativeDuration(child, maxSeconds = 300)
                    else -> null
                }
                put(key, safe ?: redactedValue)
            }
        }
    }

    private fun boundedInteger(value: JsonElement, max: Int): JsonPrimitive? {
        if (value !is JsonPrimitive || value.isString) return null
        val number = value.content.toIntOrNull() ?: return null
        return value.takeIf { number in 0..max && number.toString() == value.content }
    }

    private fun nativeBaselines(value: JsonElement): JsonElement = if (value is JsonArray && value.size <= 64) {
        JsonArray(value.map { nativeDuration(it) })
    } else invalidDuration

    // Export only short unsigned durations. Zero selects the native default; never export the normalized default instead.
    private fun nativeDuration(value: JsonElement, minSeconds: Int = 0, maxSeconds: Int = 3600): JsonPrimitive {
        if (value !is JsonPrimitive || !value.isString) return invalidDuration
        val text = value.content
        if (text.length !in 1..32 || text.first() in "+-") return invalidDuration
        val nanos = runCatching { XrayNativeBalancer.durationNanos(text) }.getOrNull() ?: return invalidDuration
        return if (nanos == 0L || nanos in minSeconds * 1_000_000_000L..maxSeconds * 1_000_000_000L) value else invalidDuration
    }

    private fun collect(value: JsonElement, key: String = "") {
        when (value) {
            is JsonObject -> value.forEach { (childKey, child) ->
                if (key.normalized() == "headers") return@forEach
                if (key.normalized() !in labelMapKeys && childKey !in schemaKeys) return@forEach
                if (key.normalized() == "entries") {
                    (child as? JsonPrimitive)?.takeIf { childKey == "tag" && it.isString }?.content?.let(outboundTagValues::add)
                }
                if (childKey.normalized() == "outbounds") (child as? JsonArray)?.forEach { outbound ->
                    ((outbound as? JsonObject)?.get("tag") as? JsonPrimitive)?.takeIf { it.isString }
                        ?.content?.let(outboundTagValues::add)
                }
                when (childKey.normalized()) {
                    "tag" -> (child as? JsonPrimitive)?.contentOrNull?.let(tagValues::add)
                    in selectorKeys -> (child as? JsonArray)?.forEach { item ->
                        (item as? JsonPrimitive)?.contentOrNull?.let(selectorValues::add)
                    }
                }
                collect(child, childKey)
            }
            is JsonArray -> value.forEach { collect(it, key) }
            else -> Unit
        }
    }

    private fun redactPrimitive(
        value: JsonPrimitive,
        key: String,
        publicNumber: Boolean
    ): JsonElement {
        if (value.isString) {
            val raw = value.content
            if (raw.isEmpty()) return value
            val normalized = key.normalized()
            val replacement = when {
                normalized in tagReferenceKeys -> tag(raw)
                normalized in labelKeys || normalized in setOf("proxy", "scope", "observatory", "fallback") -> label(raw)
                normalized in endpointKeys -> endpoint(raw)
                normalized == "port" || normalized.endsWith("port") -> port(raw).toString()
                normalized in ipKeys -> redactIp(raw)
                normalized in domainKeys -> redactDomain(raw)
                normalized in secretKeys -> credential(normalized, raw)
                normalized == "path" || normalized.endsWith("path") -> "/redacted"
                normalized.contains("url") || normalized == "destination" -> safeUrl(raw)
                normalized == "email" -> credential(normalized, raw)
                publicNumber && raw.toDoubleOrNull()?.isFinite() == true -> raw
                safeEnumValue(normalized, raw) != null -> raw
                else -> "[redacted]"
            }
            return JsonPrimitive(replacement)
        }

        val normalized = key.normalized()
        if (normalized == "port" || normalized.endsWith("port")) return JsonPrimitive(port(value.content))
        if (value.booleanOrNull != null && normalized in booleanKeys) return value
        if (publicNumber && value.content.toDoubleOrNull()?.isFinite() == true) return value
        return JsonPrimitive("[redacted]")
    }

    // A familiar leaf name is public only in its actual source schema, never in arbitrary settings.
    private fun numericFields(path: String, protocol: String): Set<String> = when (path) {
        "routing/balancers/strategy/settings" -> setOf("expected", "tolerance")
        "routing/balancers/strategy/settings/costs", "proxygroups/leastload/costs" -> setOf("value")
        "proxygroups/leastload" -> setOf("expected", "failureratio")
        "proxygroups" -> setOf("interval", "tolerance", "timeout")
        "outbounds/settings" -> if (protocol == "wireguard") setOf("mtu") else emptySet()
        "outbounds/settings/peers" -> if (protocol == "wireguard") setOf("persistentkeepalive") else emptySet()
        "outbounds/settings/vnext/users", "inbounds/settings/clients" -> when (protocol) {
            "vmess" -> setOf("alterid", "level")
            "vless" -> setOf("level")
            else -> emptySet()
        }
        "outbounds/settings/servers" -> if (protocol in setOf("trojan", "shadowsocks")) setOf("level") else emptySet()
        "interface" -> if (protocol == "wireguard") setOf("mtu") else emptySet()
        "peers" -> if (protocol == "wireguard") setOf("persistentkeepalive") else emptySet()
        "", "source", "proxies", "outbounds", "options" -> when (protocol) {
            "vmess" -> setOf("v", "alterid", "aid")
            "wireguard", "awg" -> setOf("mtu", "persistentkeepalive")
            "snell", "tuic" -> setOf("version")
            "hysteria", "hysteria2" -> setOf("up", "down")
            else -> emptySet()
        }
        "proxies/wsopts", "outbounds/streamsettings/wssettings" -> setOf("maxearlydata")
        else -> emptySet()
    }

    private fun safeEnumValue(key: String, raw: String): String? {
        val value = raw.lowercase()
        val allowed = when (key) {
            "protocol", "type" -> setOf(
                "vless", "vmess", "trojan", "ss", "hysteria", "hysteria2", "tuic", "ssh", "snell",
                "wireguard", "awg", "http", "socks", "socks5", "direct", "reject", "dns",
                "freedom", "blackhole", "block", "field", "select", "selector", "url-test", "urltest",
                "fallback", "load-balance", "random", "roundrobin", "leastping", "leastload",
                "tcp", "raw", "ws", "websocket", "grpc", "h2", "xhttp", "splithttp",
                "httpupgrade", "kcp", "mkcp", "quic"
            )
            "network", "net", "transport" -> setOf("tcp", "raw", "ws", "websocket", "grpc", "h2", "http", "xhttp", "splithttp", "httpupgrade", "kcp", "mkcp", "quic")
            "security", "securitytype" -> setOf("none", "tls", "reality", "xtls")
            "flow" -> setOf("xtls-rprx-vision", "xtls-rprx-direct")
            "encryption" -> setOf("none")
            "domainmatcher" -> setOf("linear", "hybrid")
            "packetencoding" -> setOf("xudp", "packetaddr")
            "strategy" -> setOf("random", "roundrobin", "leastping", "leastload", "least-load")
            "mode" -> setOf("default", "unshaped", "unsafe-raw", "basic", "burst")
            "obfs", "headertype", "header" -> setOf("none", "http", "tls", "utp", "srtp", "wechat-video", "dtls", "wireguard")
            "fingerprint" -> setOf("chrome", "firefox", "safari", "edge", "random", "ios", "android")
            "allowinsecure", "insecure", "tls" -> return raw.takeIf { it.lowercase() in setOf("true", "false", "1", "0") }
            "alpn" -> return raw.takeIf {
                it.split(',').map(String::trim).filter(String::isNotEmpty).all { item ->
                    item.lowercase() in setOf("h2", "http/1.1", "h3", "h3-29", "h3-32", "h3-34")
                }
            }
            else -> return null
        }
        return raw.takeIf { value in allowed }
    }

    private fun selector(raw: String): String = selectorMappings[raw] ?: "selector-${selectorMappings.size + 1}"

    private fun tag(raw: String): String {
        tagMappings[raw]?.let { return it }
        val prefix = selectorMappings.keys.filter(raw::startsWith).maxByOrNull(String::length)
        val ordinal = tagMappings.size + 1
        val mapped = if (prefix == null) "tag-$ordinal-" else "${selectorMappings.getValue(prefix)}member-$ordinal"
        tagMappings[raw] = mapped
        return mapped
    }

    private fun matcher(raw: String, regexp: Boolean): Pair<String, Boolean> =
        matcherMappings.getOrPut("$regexp:$raw") {
            val matchedTags = tagValues.filter { tag ->
                if (regexp) runCatching { Regex(raw).find(tag)?.value.orEmpty().isNotEmpty() }.getOrDefault(false)
                else raw.isNotEmpty() && tag.contains(raw)
            }.map(::tag).toSet()
            val candidate = selectorMappings[raw] ?: tagMappings[raw]
            val preservesSet = candidate != null && tagValues.map(::tag).filter { it.contains(candidate) }.toSet() == matchedTags
            if (!regexp && preservesSet) {
                requireNotNull(candidate) to false
            } else {
                val pattern = if (matchedTags.isEmpty()) "^unmatched$"
                    else "^(?:${matchedTags.joinToString("|") { Regex.escape(it) }})$"
                pattern to true
            }
        }

    /** Xray weight.go v26.10.31: first nonempty match; nonpositive/absent values extract a decimal. */
    private fun costDiagnostics(costs: JsonArray): JsonObject? {
        val rules = costs.map { it as? JsonObject }
        fun explicitWeight(rule: JsonObject): Float =
            (rule["value"] as? JsonPrimitive)?.content?.toFloatOrNull() ?: 0f
        if (rules.filterNotNull().none { explicitWeight(it) <= 0f }) return null
        return buildJsonObject {
            put("limitation", JsonPrimitive("AUTOMATIC_COST_TEXT_REDACTED"))
            put("regexScope", JsonPrimitive("COMMON_RE2_COMPATIBLE_PATTERNS_EVALUATED_ON_JVM"))
            put("defaultWeight", JsonPrimitive(1))
            put("effectiveWeights", buildJsonArray {
                outboundTagValues.forEach { original ->
                    var weight = 1.0
                    var matchedRule: Int? = null
                    for ((index, entry) in rules.withIndex()) {
                        val rule = entry ?: continue
                        val pattern = (rule["match"] as? JsonPrimitive)?.content ?: continue
                        val matched = if ((rule["regexp"] as? JsonPrimitive)?.booleanOrNull == true) {
                            runCatching { Regex(pattern).find(original)?.value.orEmpty() }.getOrDefault("")
                        } else pattern.takeIf(original::contains).orEmpty()
                        if (matched.isEmpty()) continue
                        val explicit = explicitWeight(rule)
                        weight = if (explicit > 0f) explicit.toDouble() else
                            decimalNumber.find(matched)?.value?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: 1.0
                        matchedRule = index
                        break
                    }
                    add(buildJsonObject {
                        put("tag", JsonPrimitive(tag(original)))
                        put("weight", JsonPrimitive(weight))
                        put("ruleIndex", matchedRule?.let(::JsonPrimitive) ?: JsonNull)
                    })
                }
            })
        }
    }

    private fun field(raw: String): String = fieldMappings.getOrPut(raw) { "field-${fieldMappings.size + 1}" }

    private fun label(raw: String): String = labelMappings.getOrPut(raw) { "profile-${labelMappings.size + 1}" }

    private fun endpoint(raw: String): String = endpointMappings.getOrPut(raw) {
        "server-${endpointMappings.size + 1}.example.invalid"
    }

    private fun port(raw: String): Int = portMappings.getOrPut(raw) { 10000 + portMappings.size }

    private fun credential(key: String, raw: String): String = credentialMappings.getOrPut(key to raw) {
        when (key) {
            "id", "uuid" -> UUID.randomUUID().toString()
            "publickey", "privatekey", "presharedkey", "key" ->
                Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(secureRandom::nextBytes))
            "shortid" -> UUID.randomUUID().toString().filter(Char::isLetterOrDigit).take(8).lowercase()
            "email" -> "user-${credentialMappings.size + 1}@example.invalid"
            "username", "user" -> "user-${credentialMappings.size + 1}"
            else -> "redacted-${credentialMappings.size + 1}"
        }
    }

    private fun redactDomain(raw: String): String {
        val prefix = listOf("full:", "domain:", "regexp:", "geosite:", "geoip:", "keyword:", "suffix:")
            .firstOrNull { raw.startsWith(it, ignoreCase = true) }
        return if (prefix == null) endpoint(raw) else prefix + endpoint(raw.removePrefix(prefix))
    }

    private fun redactIp(raw: String): String = raw.split(',').joinToString(",") { value ->
        val suffix = value.substringAfter('/', "").toIntOrNull()
            ?.takeIf { it in 0..if (':' in value) 128 else 32 }?.let { "/$it" }.orEmpty()
        if (':' in value) "2001:db8::1$suffix" else "192.0.2.1$suffix"
    }

    private fun safeUrl(raw: String): String {
        val scheme = raw.substringBefore("://", "https").lowercase()
            .takeIf { it in setOf("http", "https", "tls", "quic", "udp", "tcp") } ?: "https"
        return "$scheme://probe.example.invalid/"
    }

    private fun String.normalized(): String = lowercase().filter(Char::isLetterOrDigit)

    private companion object {
        val redactedValue = JsonPrimitive("[redacted]")
        val invalidDuration = JsonPrimitive("[invalid duration omitted]")
        val dnsFlags = setOf("disableCache", "serveStale", "disableFallback", "disableFallbackIfMatch", "enableParallelQuery", "useSystemHosts")
        val resolverPrivateFields = setOf(
            "clientIp", "timeoutMs", "serveExpiredTTL", "expectedIPs", "expectIPs", "unexpectedIPs"
        )
        val resolverFlags = setOf("disableCache", "serveStale", "skipFallback", "finalQuery")
        val configLists = setOf("", "outbounds", "inbounds", "routing/balancers", "proxygroups", "dns/servers")
        val xrayTransports = setOf("outbounds/streamsettings/xhttpsettings", "outbounds/streamsettings/splithttpsettings")
        val xrayStreams = setOf("outbounds/streamsettings") + xrayTransports.flatMap {
            listOf("$it/downloadsettings", "$it/extra/downloadsettings")
        }
        val xrayTls = xrayStreams.map { "$it/tlssettings" }.toSet()
        val xrayReality = xrayStreams.map { "$it/realitysettings" }.toSet()
        val xrayObjectPaths = xrayTransports + xrayStreams + xrayTls + xrayReality + "outbounds/settings"
        val basicKeys = setOf("subjectSelector", "probeURL", "probeInterval", "enableConcurrency")
        val burstKeys = setOf("subjectSelector", "pingConfig")
        val pingKeys = setOf("destination", "connectivity", "interval", "sampling", "timeout", "httpMethod")
        val nativePingKeys = pingKeys - "httpMethod" + "http-method"
        val decimalNumber = Regex("[0-9]+(?:\\.[0-9]+)?")
        val selectorKeys = setOf("selector", "subjectselector")
        val tagReferenceKeys = setOf("tag", "outbound", "outbounds", "outboundtag", "balancertag", "inboundtag", "detour", "ruletag", "fallbacktag", "default", "final")
        val nameReferenceKeys = setOf("proxies", "use")
        val labelMapKeys = setOf("proxyproviders", "ruleproviders", "headers", "xrayobservatories")
        val labelKeys = setOf("name", "remarks", "remark", "profile", "profilename", "ps", "dialerproxy")
        val endpointKeys = setOf("address", "add", "server", "host", "servername", "servernames", "sni", "peer", "endpoint", "hostname")
        val ipKeys = setOf("ip", "ips", "allowedips")
        val domainKeys = setOf("domain", "domains", "domainsuffix", "domainkeyword")
        val secretKeys = setOf("id", "uuid", "password", "passwd", "token", "secret", "auth", "authstr", "privatekey", "publickey", "presharedkey", "shortid", "psk", "username", "user", "key", "email")
        val booleanKeys = setOf("enableconcurrency", "regexp", "enabled", "enable", "udp", "tls", "allowinsecure", "insecure", "skipcertverify",
            "multimode", "tcpfastopen", "tcpmptcp", "disablemtudiscovery", "disableudp", "lazy", "tfo", "mptcp", "useconcurrent")
        // Only schema keys may leave the device; user-defined keys can themselves be credentials.
        val schemaKeys = """
            required-capabilities revision xray-observatories subject-map scope entries proxy subject-selector max-nodes
            least-load fallback observatory selector max-rtt failure-ratio probe-url probe-interval enable-concurrency ping-config http-method
            outbounds inbounds routing route rules balancers strategy settings streamSettings proxySettings
            tag tags outbound outboundTag balancerTag inboundTag ruleTag detour fallbackTag default final selector subjectSelector
            observatory burstObservatory pingConfig probeURL probeInterval destination interval timeout sampling connectivity
            type protocol network net security securityType encryption flow packetEncoding method cipher id uuid user username pass password
            privateKey publicKey preSharedKey psk shortId token secret auth authStr key email hwid deviceId
            name remarks remark profile profileName ps server server_port server_ports address add host hostname port ports
            serverName serverNames servername sni peer endpoint ip ips allowedIPs localAddress domain domains domain_suffix domain_keyword
            url path serviceName headers wsSettings rawSettings tcpSettings httpSettings grpcSettings httpupgradeSettings
            mldsa65Verify mldsa65-verify downloadSettings download-settings xhttp-opts
            xhttpSettings splithttpSettings kcpSettings quicSettings tlsSettings realitySettings tls transport tls-opts reality-opts
            ws-opts grpc-opts h2-opts http-opts plugin-opts reality utls certificate certificates certificate_path fingerprint
            server_name insecure allowInsecure skip-cert-verify alpn enabled enable regexp match costs baselines expected maxRTT tolerance
            version v alterId aid level mtu udp up down mode obfs seed minPacketSize maxPacketSize maxEarlyData earlyDataHeaderName
            headerType header request response method hosts users clients servers vnext next
            proxies proxy-groups proxy-providers rule-providers use dialer-proxy include-all include-all-proxies include-all-providers
            lazy filter exclude-filter strategy udpRelayMode congestionControl persistentKeepalive
            tcpFastOpen tcpMptcp tcpKeepAliveIdle tcpKeepAliveInterval sockopt bindInterface sendThrough mark
            interface peers otherSections fields malformedLines options unknownOptions optionName value protocol
            dns listen listenPort listen_port listen_port_range nameserver nameserver-policy nameserver-policy fallback fake-ip-range
            domainStrategy domainMatcher source sourceIP sourcePort destinationPort source_ip_cidr ip_cidr rule_set ruleset action
            ruleSet geosite geoip process_name package_name interface_name rule-providers route-options
            cert certs private_key public_key pre_shared_key preshared-key private-key public-key allowed-ips keepalive
            local-address servername reserved udp-relay-mode congestion-controller disable-sni disableSni
            obfs-password obfs-min-packet-size obfs-max-packet-size ip-version packet-encoding encryption
        """.trimIndent().split(Regex("\\s+")).toSet()

    }
}
