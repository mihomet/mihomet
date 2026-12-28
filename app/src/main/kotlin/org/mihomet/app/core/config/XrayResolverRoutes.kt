package org.mihomet.app.core.config

import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Resolver tags describe calls made by Xray itself. They must never become
 * packet rules. Only consume a complete, unambiguous prefix of routing rules.
 */
internal class XrayResolverRoutes private constructor(
    val count: Int,
    private val defaultServers: List<String>,
    private val defaultIndex: Int,
    private val timeouts: List<Long>,
    private val skipFallback: List<Boolean>,
    private val policies: Map<String, String>,
    private val providers: Map<String, Any>,
    private val scopedSettings: Map<String, Any>
) {
    val usesSystemDns = policies.keys.any { it.startsWith(SYSTEM_PREFIX) }
    val ordered = org.mihomet.app.BuildConfig.XRAY_DNS_ORDER && defaultServers.size + policies.size <= 32

    private fun settings() = buildMap<String, Any> {
        putAll(scopedSettings)
        put("nameserver", defaultServers)
        put("nameserver-policy", policies)
        if (timeouts.any { it != 0L }) put("xray-timeout-ms", timeouts)
        if (skipFallback.any { it }) put("xray-skip-fallback", skipFallback)
        if (ordered) put("xray-default-index", defaultIndex)
    }

    fun emit(output: MutableMap<String, Any>, branches: Map<String, XrayResolverRoutes>) {
        val dns = settings().toMutableMap()
        val combined = providers.toMutableMap()
        if (branches.isNotEmpty()) {
            dns["xray-scopes"] = branches.mapValues { it.value.settings() }
            branches.values.forEach { combined.putAll(it.providers) }
        }
        output["dns"] = dns
        output["rule-providers"] = combined
    }

    companion object {
        private const val PREFIX = "mihomet-xray-resolver-"
        private const val SYSTEM_PREFIX = "rule-set:${PREFIX}system-"
        private const val UNAVAILABLE = "rcode://server_failure"
        // A literal -! inside a list name (e.g. geolocation-!cn) is distinct from @!attr.
        private val geosite = Regex("geosite:[A-Za-z0-9_-]+(?:-![A-Za-z0-9_]+)?(?:@!?[A-Za-z0-9_-]+)?")
        // The parent cannot override cache/fallback flags here (read rejects those keys).
        // UseIP inherits the enabled address families. UseIPv4 can only be redundant on IPv4.
        private fun compatibleServer(server: JsonObject, dns: JsonObject): Boolean = server.all { (key, value) ->
            when (key) {
                "address", "tag", "domains", "timeoutMs" -> true
                "skipFallback" -> value == JsonPrimitive(false) ||
                    (org.mihomet.app.BuildConfig.XRAY_DNS_SKIP_FALLBACK && value == JsonPrimitive(true))
                "finalQuery", "disableCache", "serveStale" -> value == JsonPrimitive(false)
                "queryStrategy" -> when (XrayDnsStrategy.parse(value)) {
                    XrayDnsStrategy.IP -> true
                    XrayDnsStrategy.IPV4 -> XrayDnsStrategy.parse(dns["queryStrategy"]) == XrayDnsStrategy.IPV4
                    else -> false
                }
                else -> false
            }
        }

        private val ruleFields = setOf("type", "inboundTag", "outboundTag", "balancerTag")

        private fun scopedSettings(
            dns: JsonObject,
            primary: JsonObject,
            reject: (String) -> Nothing?
        ): Map<String, Any>? {
            if (dns["hosts"] == primary["hosts"] && dns["queryStrategy"] == primary["queryStrategy"]) return emptyMap()
            if (!org.mihomet.app.BuildConfig.XRAY_DNS_SCOPED_HOSTS) return null
            val strategy = if ("queryStrategy" in dns) XrayDnsStrategy.parse(dns["queryStrategy"]) else XrayDnsStrategy.IP
            if (strategy != XrayDnsStrategy.IP && strategy != XrayDnsStrategy.IPV4) return reject("queryStrategy")
            var invalid = false
            val hosts = XrayDnsHosts.read(dns["hosts"]) { invalid = true }
            if (invalid || hosts.size > 256 || hosts.values.any { it.size > 64 }) return reject("hosts")
            val ipv4 = strategy == XrayDnsStrategy.IPV4
            val records = if (ipv4) hosts.mapValues { (_, ips) -> ips.filterNot { ':' in it } } else hosts
            if (records.values.any { it.isEmpty() }) return reject("hosts")
            return mapOf("hosts" to records, "xray-ipv4-only" to ipv4)
        }

        fun read(
            scope: XrayConfigScope,
            model: XrayGraphModel,
            direct: Map<String, String> = emptyMap(),
            onRejected: (String) -> Unit = {}
        ): XrayResolverRoutes? {
            // Only static schema names and array offsets can reach the exported report.
            fun reject(path: String): Nothing? {
                onRejected("configs[${scope.index}].dns.$path")
                return null
            }
            val dns = scope.item.obj("dns")
            if (dns.keys.any { it !in setOf("servers", "hosts", "queryStrategy") }) return null
            val servers = dns.array("servers")
            val routing = scope.item.obj("routing")
            if (servers.size < 2 || "script" in routing) return null
            val listeners = scope.item.array("inbounds").mapNotNull { (it as? JsonObject)?.text("tag") }.toSet()
            val routes = mutableMapOf<String, String>()
            var ruleCount = 0
            for (element in routing.array("rules")) {
                if (routes.size == servers.size) break
                ruleCount++
                val rule = element as? JsonObject ?: return null
                if (rule.keys.any { it !in ruleFields } || ("type" in rule && rule.text("type") != "field")) return null
                val tags = rule.array("inboundTag")
                if (tags.isEmpty() || tags.size > servers.size - routes.size) return null
                val target = when {
                    "outboundTag" in rule && "balancerTag" !in rule -> {
                        val tag = rule.string("outboundTag") ?: return null
                        direct[tag] ?: scope.targets[tag]
                    }
                    "balancerTag" in rule && "outboundTag" !in rule -> scope.balancerTargets[rule.string("balancerTag") ?: return null]
                    else -> null
                } ?: return null
                // Mihomo interprets unknown names as interfaces, RULES as a directive,
                // and '&' or '=' as additional options after URL decoding.
                if ((!model.exists(target) && target !in direct.values) || target in setOf("RULES", "REJECT") ||
                    target.any { it.isISOControl() || it in "&=" }) return null
                for (value in tags) {
                    val tag = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                    if (tag.isBlank() || tag in listeners || tag == scope.item.obj("api").text("tag")) return null
                    if (routes.put(tag, target) != null) return null
                }
            }
            val policies = linkedMapOf<String, String>()
            val providers = linkedMapOf<String, Any>()
            val defaults = mutableListOf<String>()
            val timeouts = mutableListOf<Long>()
            val skip = mutableListOf<Boolean>()
            var defaultIndex = -1
            for ((index, element) in servers.withIndex()) {
                val server = element as? JsonObject ?: return reject("servers[$index]")
                if (!compatibleServer(server, dns)) return reject("servers[$index]")
                val timeout = if ("timeoutMs" !in server) 0L else {
                    val raw = server["timeoutMs"] as? JsonPrimitive ?: return reject("servers[$index].timeoutMs")
                    if (raw.isString) return reject("servers[$index].timeoutMs")
                    raw.content.toUIntOrNull()?.toLong() ?: return reject("servers[$index].timeoutMs")
                }
                if (timeout != 0L && !org.mihomet.app.BuildConfig.XRAY_DNS_TIMEOUT_MS) return reject("servers[$index].timeoutMs")
                timeouts.add(timeout)
                skip.add(server["skipFallback"] == JsonPrimitive(true))
                val target = server.string("tag")?.let(routes::remove) ?: return reject("servers[$index].tag")
                // Xray localhost calls the OS directly, outside the tag dispatcher. Only accept
                // domain-scoped entries with a real fallback. Keep the saved profile safe even
                // when used without the app. SERVFAIL advances the ordered resolver to the next slot.
                val rawAddress = server.string("address")
                val system = rawAddress.equals("localhost", ignoreCase = true) && "domains" in server &&
                    org.mihomet.app.BuildConfig.XRAY_DNS_ORDER
                val upstream = if (system) UNAVAILABLE else (rawAddress?.let(::endpoint)
                    ?: return reject("servers[$index].address")) + "#" + try {
                    URI(null, null, null, target).rawFragment
                } catch (_: URISyntaxException) {
                    return null
                }
                if ("domains" !in server) {
                    if (defaults.isEmpty()) defaultIndex = index
                    // A single insertion point cannot encode interleaved defaults.
                    if (index != defaultIndex + defaults.size) return null
                    defaults.add(upstream)
                    continue
                }
                val domains = server.array("domains")
                if (domains.isEmpty()) return reject("servers[$index].domains")
                val suffix = if (scope === model.routingScope) "$index" else "s${scope.index}-$index"
                val name = if (system) "${PREFIX}system-$suffix" else PREFIX + suffix
                val payload = domains.mapIndexed { position, item ->
                    fun invalid(): Nothing? = reject("servers[$index].domains[$position]")
                    val value = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return invalid()
                    if (value != value.trim() || value == "regexp:") return invalid()
                    if (value.startsWith("geosite:") && !geosite.matches(value)) return invalid()
                    XrayRouting.domainTerm(value) ?: return invalid()
                }
                providers[name] = mapOf("type" to "inline", "behavior" to "classical", "payload" to payload)
                policies["rule-set:$name"] = upstream
            }
            if (defaults.isEmpty() || policies.isEmpty() || routes.isNotEmpty()) return null
            val settings = if (scope === model.routingScope) emptyMap() else
                scopedSettings(dns, model.routingScope?.item?.obj("dns") ?: return null, ::reject) ?: return null
            val result = XrayResolverRoutes(ruleCount, defaults, defaultIndex, timeouts, skip, policies, providers, settings)
            if (result.usesSystemDns && (!result.ordered || skip.subList(defaultIndex, defaultIndex + defaults.size).all { it })) {
                return reject("servers")
            }
            return result.takeIf { it.ordered || (defaults.size == 1 && skip.none { it } && timeouts.all { it == 0L }) }
        }

        private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun endpoint(value: String): String? {
            val parts = value.split('.', limit = 5)
            if (parts.size == 4 && parts.all { part ->
                    val byte = part.toIntOrNull()
                    byte != null && byte in 0..255 && byte.toString() == part
                }) {
                return "udp://$value"
            }
            // Parse literals without invoking a resolver. Zones are local to the source device.
            if (':' in value && value.all { it in "0123456789abcdefABCDEF:." }) {
                return try {
                    URI("udp://[$value]").takeIf { it.host != null }?.toString()
                } catch (_: URISyntaxException) {
                    null
                }
            }
            val uri = try {
                URI(value)
            } catch (_: URISyntaxException) {
                return null
            }
            if (uri.host == null || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
                uri.rawAuthority.endsWith(':') || '%' in uri.host || uri.port != -1 && uri.port !in 1..65535
            ) return null
            return when (uri.scheme) {
                "https" -> value.takeIf { uri.rawPath == uri.path }
                "tcp" -> value.takeIf { uri.rawPath.isEmpty() }
                else -> null
            }
        }

        // Change only generated slots. Preserve policy order, fallback flags and per-server timeouts.
        fun enableSystemDns(dns: MutableMap<String, Any>) {
            fun policies(section: Map<*, *>): Map<*, *> {
                val current = section["nameserver-policy"] as? Map<*, *> ?: return section
                if ("xray-default-index" !in section) return section
                val updated = current.mapValues { (key, value) ->
                    if (key is String && key.startsWith(SYSTEM_PREFIX) && value == UNAVAILABLE) "system://" else value
                }
                return section.mapValues { (key, value) -> if (key == "nameserver-policy") updated else value }
            }
            policies(dns)["nameserver-policy"]?.let { dns["nameserver-policy"] = it }
            val branches = dns["xray-scopes"] as? Map<*, *> ?: return
            dns["xray-scopes"] = branches.mapValues { (_, value) -> if (value is Map<*, *>) policies(value) else value }
        }

        // A manual resolver supersedes both halves of a converted split DNS policy.
        fun runtimeServers(dns: MutableMap<String, Any>, custom: Boolean): List<String>? {
            val policies = dns["nameserver-policy"] as? Map<*, *> ?: return null
            val remaining = policies.filterKeys { it !is String || !it.startsWith("rule-set:$PREFIX") }
            if (remaining.size == policies.size) return null
            if (custom) {
                dns.remove("xray-ipv4-only")
                dns.remove("xray-scopes")
                dns.remove("xray-default-index")
                dns.remove("xray-skip-fallback")
                dns.remove("xray-timeout-ms")
                if (remaining.isEmpty()) dns.remove("nameserver-policy") else dns["nameserver-policy"] = remaining
                return null
            }
            val servers = dns["nameserver"] as? List<*> ?: return null
            if (servers.isEmpty() || servers.size > 1 && "xray-default-index" !in dns) return null
            return servers.map {
                val server = it as? String ?: return null
                val address = server.substringBefore('#')
                if (server.substringAfter('#', "").isBlank() || endpoint(address.removePrefix("udp://").removeSurrounding("[", "]")) != address) return null
                server
            }
        }
    }
}
