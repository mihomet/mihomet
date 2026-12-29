package org.mihomet.app.core.capabilities

import kotlinx.serialization.json.*
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException

/** Exact contracts, never inferred from a version, filename, label or REST peer. */
internal object CoreCapabilities {
    const val NATIVE = "mihomet.least-load.native-bounded-burst"
    const val REALITY = "mihomet.reality.mldsa65-verify"
    const val FINITE = "mihomet.least-load.xray-observatory-finite"
    const val SCOPED = "mihomet.least-load.scoped-subjects"
    const val ANDROID_OWNER = "mihomet.android.connection-owner-uid"
    const val DNS_NON_IP = "mihomet.dns.xray-non-ip-query"
    const val DNS_CAPTURE = "mihomet.dns.xray-capture"
    const val USE_IP = "mihomet.direct.xray-use-ip"
    const val DNS_TIMEOUT_MS = "mihomet.dns.xray-timeout-ms"
    const val DNS_SKIP_FALLBACK = "mihomet.dns.xray-skip-fallback"
    const val DNS_SCOPED_HOSTS = "mihomet.dns.xray-scoped-hosts"
    const val DNS_SCOPES = "mihomet.dns.xray-scopes"
    const val DNS_ORDER = "mihomet.dns.xray-order"
    const val ROUTING_SCOPES = "mihomet.routing.xray-scopes"
    const val ROUTING_IPS = "mihomet.routing.xray-ips"
    const val BITTORRENT = "mihomet.routing.xray-bittorrent"
    const val SPIDER_PATH = "mihomet.reality.spider-path"
    const val LOCAL_SNIFF = "mihomet.local.xray-sniff"
    const val LOCAL_DNS = "mihomet.local.original-dns"
    const val LOCAL_SPLIT = "mihomet.local.split-ports"
    const val LOCAL_AUTH = "mihomet.local.auth-associate"
    const val XRAY_WS_HEARTBEAT = "mihomet.ws.xray-heartbeat"
    const val XRAY_KEEP_ALIVE = "mihomet.tcp.xray-keep-alive"
    const val XRAY_FRAGMENT = "mihomet.tls.xray-fragment"
    const val XRAY_MUX = "mihomet.vless.xray-mux"
    val supported = setOf(USE_IP, DNS_ORDER, DNS_TIMEOUT_MS, DNS_SKIP_FALLBACK, DNS_SCOPES, DNS_SCOPED_HOSTS, ROUTING_IPS, ROUTING_SCOPES, LOCAL_AUTH, LOCAL_DNS, LOCAL_SPLIT, LOCAL_SNIFF, XRAY_WS_HEARTBEAT, XRAY_KEEP_ALIVE, XRAY_FRAGMENT, XRAY_MUX, SPIDER_PATH, BITTORRENT, NATIVE, REALITY, FINITE, SCOPED, ANDROID_OWNER, DNS_NON_IP, DNS_CAPTURE)
    val idPattern = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
    const val MAX_REPORT_BYTES = 16 * 1024

    data class Report(val version: String, val revisions: Map<String, Long>) {
        fun require(requirements: Map<String, Long>) {
            if (requirements.any { (id, revision) -> revisions[id] != revision }) refuse(AppErrorCode.CORE_CAPABILITY_MISSING)
        }
    }

    /** A detached legacy daemon may be adopted only for a feature-free saved config. */
    fun requireForAdoption(requirements: Map<String, Long>, report: Report?) {
        if (requirements.isEmpty()) return
        (report ?: refuse(AppErrorCode.CORE_CAPABILITY_MISSING)).require(requirements)
    }

    fun decode(bytes: ByteArray): Report = try {
        require(bytes.size in 1..MAX_REPORT_BYTES)
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        StrictJson.check(text)
        val root = Json.parseToJsonElement(text) as JsonObject
        require(root.keys == setOf("meta", "version", "schemaVersion", "implementation", "capabilities"))
        require(root["meta"] == JsonPrimitive(true))
        require(root["schemaVersion"] == JsonPrimitive(1))
        require(root["implementation"] == JsonPrimitive("mihomet-core"))
        val version = (root["version"] as JsonPrimitive).also { require(it.isString) }.content
        require(version.isNotEmpty() && version.toByteArray().size <= 256)
        val entries = root["capabilities"] as JsonArray
        require(entries.size <= 64)
        val revisions = linkedMapOf<String, Long>()
        entries.forEach { element ->
            val entry = element as JsonObject
            require(entry.keys == setOf("id", "revision"))
            val id = (entry["id"] as JsonPrimitive).also { require(it.isString) }.content
            require(id.length in 1..96 && idPattern.matches(id) && id in supported)
            val revision = entry["revision"] as JsonPrimitive
            require(!revision.isString && revision.content.matches(Regex("[1-9][0-9]*")))
            val number = revision.content.toLong()
            require(number in 1..4294967295L && revisions.put(id, number) == null)
        }
        Report(version, revisions)
    } catch (_: Exception) {
        refuse(AppErrorCode.CORE_DISCOVERY_INVALID)
    }

    fun refuse(code: AppErrorCode = AppErrorCode.CORE_REQUIREMENTS_INVALID): Nothing = throw AppException(code)
}

/** kotlinx JSON accepts duplicate object keys; validate the bounded token stream first. */
internal object StrictJson {
    fun check(text: String, maxDepth: Int = 12, maxNodes: Int = 2048) {
        var i = 0
        var nodes = 0
        fun whitespace() { while (i < text.length && text[i] in " \t\r\n") i++ }
        fun string(): String {
            val start = i
            require(text.getOrNull(i++) == '"')
            while (i < text.length) {
                val c = text[i++]
                if (c == '"') return Json.parseToJsonElement(text.substring(start, i)).jsonPrimitive.content
                require(c >= ' ')
                if (c == '\\') {
                    val escape = text.getOrNull(i++) ?: error("escape")
                    require(escape in "\"\\/bfnrtu")
                    if (escape == 'u') repeat(4) { require((text.getOrNull(i++) ?: error("unicode")) in "0123456789abcdefABCDEF") }
                }
            }
            error("unterminated string")
        }
        fun value(depth: Int) {
            require(depth <= maxDepth && ++nodes <= maxNodes)
            whitespace()
            when (text.getOrNull(i)) {
                '{' -> {
                    i++; whitespace()
                    val keys = mutableSetOf<String>()
                    if (text.getOrNull(i) != '}') while (true) {
                        whitespace(); require(keys.add(string())); whitespace()
                        require(text.getOrNull(i++) == ':'); value(depth + 1); whitespace()
                        if (text.getOrNull(i) != ',') break
                        i++
                    }
                    require(text.getOrNull(i++) == '}')
                }
                '[' -> {
                    i++; whitespace()
                    if (text.getOrNull(i) != ']') while (true) {
                        value(depth + 1); whitespace()
                        if (text.getOrNull(i) != ',') break
                        i++
                    }
                    require(text.getOrNull(i++) == ']')
                }
                '"' -> string()
                else -> {
                    val start = i
                    while (i < text.length && text[i] !in " \t\r\n,}]") i++
                    val token = text.substring(start, i)
                    require(token in setOf("true", "false", "null") ||
                        token.matches(Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")))
                }
            }
        }
        value(0); whitespace(); require(i == text.length)
    }
}
