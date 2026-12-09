package org.mihomet.app.ui.screens.profiles

import kotlinx.serialization.json.Json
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

    val redactor = DiagnosticSourceRedactor(root)
    diagnosticSourceJson.encodeToString(JsonElement.serializer(), redactor.redact(root))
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
    private val selectorValues = linkedSetOf<String>()
    private val tagMappings = linkedMapOf<String, String>()
    private val selectorMappings = linkedMapOf<String, String>()
    private val matcherMappings = linkedMapOf<String, String>()
    private val labelMappings = linkedMapOf<String, String>()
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
        parentKey: String = "",
        regexpMatch: Boolean = false
    ): JsonElement = when (value) {
        JsonNull -> JsonNull
        is JsonObject -> buildJsonObject {
            value.forEach { (childKey, child) ->
                val safeKey = when (key.normalized()) {
                    "hosts" -> endpoint(childKey)
                    in labelMapKeys -> label(childKey)
                    else -> childKey
                }
                val childIsRegexpMatch = childKey.normalized() == "match" &&
                    value["regexp"]?.let { (it as? JsonPrimitive)?.booleanOrNull } == true
                put(safeKey, redact(child, childKey, key, childIsRegexpMatch))
            }
        }
        is JsonArray -> buildJsonArray {
            value.forEach { child ->
                if (key.normalized() == "selector" && child is JsonPrimitive && child.isString) {
                    add(JsonPrimitive(selector(child.content)))
                } else if (key.normalized() in nameReferenceKeys && child is JsonPrimitive && child.isString) {
                    add(JsonPrimitive(label(child.content)))
                } else {
                    add(redact(child, key, parentKey, regexpMatch))
                }
            }
        }
        is JsonPrimitive -> redactPrimitive(value, key, parentKey, regexpMatch)
    }

    private fun collect(value: JsonElement, key: String = "") {
        when (value) {
            is JsonObject -> value.forEach { (childKey, child) ->
                when (childKey.normalized()) {
                    "tag" -> (child as? JsonPrimitive)?.contentOrNull?.let(tagValues::add)
                    "selector" -> (child as? JsonArray)?.forEach { item ->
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
        parentKey: String,
        regexpMatch: Boolean
    ): JsonElement {
        if (value.isString) {
            val raw = value.content
            if (raw.isEmpty()) return value
            val normalized = key.normalized()
            val replacement = when {
                normalized == "match" && parentKey.normalized() == "costs" -> matcher(raw, regexpMatch)
                normalized in tagReferenceKeys -> tag(raw)
                normalized in labelKeys -> label(raw)
                normalized in endpointKeys -> endpoint(raw)
                normalized == "port" || normalized.endsWith("port") -> port(raw).toString()
                normalized in ipKeys -> redactIp(raw)
                normalized in domainKeys -> redactDomain(raw)
                normalized in secretKeys -> credential(normalized, raw)
                normalized == "path" || normalized.endsWith("path") -> "/redacted"
                normalized.contains("url") || normalized == "destination" -> safeUrl(raw)
                normalized == "email" -> credential(normalized, raw)
                safeEnumValue(normalized, raw) != null -> raw
                else -> "[redacted]"
            }
            return JsonPrimitive(replacement)
        }

        val normalized = key.normalized()
        if (normalized == "port" || normalized.endsWith("port")) return JsonPrimitive(port(value.content))
        if (normalized in numericPrivateKeys || normalized.endsWith("id") || normalized.contains("time")) return JsonPrimitive(0)
        return value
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
            "strategy" -> setOf("random", "roundrobin", "leastping", "leastload")
            "mode" -> setOf("default", "unshaped", "unsafe-raw")
            "obfs", "headertype", "header" -> setOf("none", "http", "tls", "utp", "srtp", "wechat-video", "dtls", "wireguard")
            "fingerprint" -> setOf("chrome", "firefox", "safari", "edge", "random", "ios", "android")
            "version" -> return raw.takeIf { it.all(Char::isDigit) }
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
        val ordinal = tagValues.indexOf(raw).let { if (it >= 0) it + 1 else tagMappings.size + 1 }
        val mapped = if (prefix == null) "tag-$ordinal-" else "${selectorMappings.getValue(prefix)}member-$ordinal"
        tagMappings[raw] = mapped
        return mapped
    }

    private fun matcher(raw: String, regexp: Boolean): String {
        matcherMappings["$regexp:$raw"]?.let { return it }
        if (regexp) {
            val matchedTags = tagValues.filter { tag ->
                runCatching { Regex(raw).containsMatchIn(tag) }.getOrDefault(false)
            }.map(::tag)
            val mapped = when (matchedTags.size) {
                0 -> "^(?!)"
                1 -> "^${matchedTags.single()}$"
                else -> "^(?:${matchedTags.joinToString("|")})$"
            }
            matcherMappings["$regexp:$raw"] = mapped
            return mapped
        }
        val matchedSelector = when {
            raw in selectorMappings -> raw
            else -> selectorMappings.keys.filter { selector ->
                raw.startsWith(selector) || selector.startsWith(raw) ||
                    runCatching { Regex(raw).containsMatchIn(selector) }.getOrDefault(false)
            }.maxByOrNull(String::length)
        }
        val mapped = matchedSelector?.let(selectorMappings::get)
            ?: tagValues.firstOrNull { it == raw }?.let(::tag)
            ?: "matcher-${matcherMappings.size + 1}-"
        matcherMappings["$regexp:$raw"] = mapped
        return mapped
    }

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
        val suffix = value.substringAfter('/', "").takeIf(String::isNotEmpty)?.let { "/$it" }.orEmpty()
        if (':' in value) "2001:db8::1$suffix" else "192.0.2.1$suffix"
    }

    private fun safeUrl(raw: String): String {
        val scheme = raw.substringBefore("://", "https").takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9+.-]*")) } ?: "https"
        return "$scheme://probe.example.invalid/"
    }

    private fun String.normalized(): String = lowercase().filter(Char::isLetterOrDigit)

    private companion object {
        val tagReferenceKeys = setOf("tag", "outbound", "outboundtag", "balancertag", "inboundtag", "detour", "ruletag")
        val nameReferenceKeys = setOf("proxies", "use")
        val labelMapKeys = setOf("proxyproviders", "ruleproviders", "users", "clients", "headers")
        val labelKeys = setOf("name", "remarks", "remark", "profile", "profilename", "ps")
        val endpointKeys = setOf("address", "add", "server", "host", "servername", "servernames", "sni", "peer", "endpoint", "hostname")
        val ipKeys = setOf("ip", "ips", "allowedips")
        val domainKeys = setOf("domain", "domains", "domainsuffix", "domainkeyword")
        val secretKeys = setOf("id", "uuid", "password", "passwd", "token", "secret", "auth", "authstr", "privatekey", "publickey", "presharedkey", "shortid", "psk", "username", "user", "key", "email")
        val numericPrivateKeys = setOf("token", "password", "userid", "accountid", "subscriptionid", "hwid", "deviceid", "expires", "expire", "quota", "traffic", "upload", "download")
    }
}
