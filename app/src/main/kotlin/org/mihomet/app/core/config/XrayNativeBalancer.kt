package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import java.math.BigDecimal

/** Stage7 preserves source tags for math and resolves traffic through unique runtime adapters. */
internal object XrayNativeBalancer {
    fun enabled(scope: XrayConfigScope): Boolean = scope.balancers.any { it.obj("strategy").text("type") == "leastLoad" } &&
        ("observatory" in scope.item || "burstObservatory" in scope.item)

    fun collect(scope: XrayConfigScope, nodes: Map<String, Map<String, Any>>, groups: MutableMap<String, MutableMap<String, Any>>,
        observers: MutableMap<String, Any>, balancerGroups: MutableSet<String>,
        issue: (ConversionIssueCode, String) -> Unit, allocate: (String) -> String) {
        if (!enabled(scope)) return
        fun reject(): Nothing = throw NativeMappingRejected("configs[${scope.index}].routing.balancers")
        fun need(value: Boolean) { if (!value) reject() }
        fun fields(obj: JsonObject, allowed: Set<String>) { need(obj.keys.all { it in allowed }) }
        fun objectValue(parent: JsonObject, key: String, default: Boolean = false): JsonObject = when (val value = parent[key]) {
            null -> if (default) XrayJsonValues.empty else reject()
            is JsonObject -> value
            else -> reject()
        }
        fun text(obj: JsonObject, key: String, default: String = ""): String = when (val value = obj[key]) {
            null -> default
            is JsonPrimitive -> if (value.isString) value.content else reject()
            else -> reject()
        }
        fun integer(obj: JsonObject, key: String, default: Int = 0): Int = when (val v = obj[key]) {
            null -> default
            is JsonPrimitive -> if (!v.isString && v.content.matches(Regex("-?(0|[1-9][0-9]*)"))) v.intOrNull ?: reject() else reject()
            else -> reject()
        }
        fun number(obj: JsonObject, key: String): Float = when (val v = obj[key]) {
            null -> 0f
            is JsonPrimitive -> if (!v.isString) v.floatOrNull?.takeIf { it.isFinite() } ?: reject() else reject()
            else -> reject()
        }
        fun boolean(obj: JsonObject, key: String): Boolean = when (val v = obj[key]) {
            null -> false
            is JsonPrimitive -> if (!v.isString) v.booleanOrNull ?: reject() else reject()
            else -> reject()
        }
        fun prefixes(obj: JsonObject, key: String): List<String> {
            val list = obj[key] as? JsonArray ?: reject()
            need(list.size in 1..64)
            val result = list.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: reject() }
            need(result.distinct().size == result.size && result.all { it.toByteArray().size <= 256 })
            return result
        }
        fun duration(obj: JsonObject, key: String, path: String): Long = try {
            durationNanos(text(obj, key, "0"))
        } catch (_: Exception) {
            throw NativeMappingRejected("$path.$key")
        }
        need(("observatory" in scope.item) != ("burstObservatory" in scope.item))
        val declarations = scope.item.obj("routing").array("balancers")
        need(scope.balancers.size == declarations.size)
        val balancerTags = mutableSetOf<String>()
        scope.balancers.forEach { balancer ->
            val tag = text(balancer, "tag")
            need(tag.isNotBlank() && balancerTags.add(tag))
        }
        val burst = "burstObservatory" in scope.item
        val observer = if (burst) "burstObservatory" else "observatory"
        val observerPath = "configs[${scope.index}].$observer"
        val source = at(observerPath) {
            objectValue(scope.item, observer).also {
                fields(it, if (burst) setOf("subjectSelector", "pingConfig") else setOf("subjectSelector", "probeURL", "probeInterval", "enableConcurrency"))
            }
        }
        val subjectSelector = at("$observerPath.subjectSelector") { prefixes(source, "subjectSelector") }
        need(scope.outbounds.size in 1..256)
        val seen = mutableSetOf<String>()
        val entries = scope.outbounds.mapNotNull { value ->
            val ob = value as? JsonObject ?: reject()
            val tag = text(ob, "tag")
            need(tag.toByteArray().size in 1..2048 && seen.add(tag))
            // Keep DNS out of the subject map without silently narrowing an observer.
            if (tag in scope.dnsOutbounds) {
                if (subjectSelector.any(tag::startsWith)) {
                    throw NativeMappingRejected("$observerPath.subjectSelector")
                }
                return@mapNotNull null
            }
            // Check original cardinality, including rejected variants; flattening would invent semantics.
            need(XrayOutboundExpander.expand(ob).take(2).count() == 1)
            if (tag in scope.rejectedProofTags) return@mapNotNull null
            val names = scope.members[tag] ?: reject()
            need(names.size == 1 && names.single() in nodes && names.single().toByteArray().size <= 256)
            mapOf("tag" to tag, "proxy" to names.single())
        }
        val observed = entries.filter { e -> subjectSelector.any(e.getValue("tag")::startsWith) }
        need(observed.isNotEmpty())
        val observerName = "xray-${scope.index + 1}"
        val declaration = linkedMapOf<String, Any>("mode" to if (burst) "burst" else "basic",
            "subject-selector" to subjectSelector, "max-nodes" to observed.size,
            "subject-map" to linkedMapOf("scope" to "xray-source-${scope.index + 1}", "entries" to entries))
        var sampling = 1
        var interval = 0L
        var timeout = 5_000_000_000L
        var requests = 1L
        if (burst) {
            val path = "$observerPath.pingConfig"
            val ping = at(path) {
                objectValue(source, "pingConfig", default = true).also {
                    fields(it, setOf("destination", "connectivity", "interval", "sampling", "timeout", "httpMethod"))
                }
            }
            at("$path.connectivity") { need(trimBurstField(text(ping, "connectivity")).isEmpty()) }
            interval = duration(ping, "interval", path).let { if (it == 0L) 60_000_000_000 else it.coerceAtLeast(10_000_000_000) }
            sampling = at("$path.sampling") { integer(ping, "sampling").let { if (it <= 0) 10 else it }.also { need(it <= 64) } }
            timeout = duration(ping, "timeout", path).let { if (it <= 0) 5_000_000_000 else it }
            if (interval > 3_600_000_000_000L) throw NativeMappingRejected("$path.interval")
            if (timeout > 300_000_000_000) throw NativeMappingRejected("$path.timeout")
            val method = at("$path.httpMethod") {
                trimBurstField(text(ping, "httpMethod")).ifEmpty { "HEAD" }.also { need(it == "GET" || it == "HEAD") }
            }
            val url = at("$path.destination") { trimBurstField(text(ping, "destination")).also(::validateUrl) }
            declaration["ping-config"] = linkedMapOf("destination" to url, "interval" to "${interval}ns", "sampling" to sampling,
                "timeout" to "${timeout}ns", "http-method" to method)
            val period = interval * sampling
            requests = observed.size.toLong() * (1 + sampling * ((timeout + period - 1) / period + 2))
        } else {
            interval = duration(source, "probeInterval", observerPath).let { if (it == 0L) 10_000_000_000 else it }
            if (interval !in 1_000_000_000L..3_600_000_000_000L) throw NativeMappingRejected("$observerPath.probeInterval")
            val url = at("$observerPath.probeURL") { text(source, "probeURL").also(::validateUrl) }
            val concurrency = at("$observerPath.enableConcurrency") { boolean(source, "enableConcurrency") }
            requests = if (concurrency) observed.size.toLong() else 1
            declaration["probe-url"] = url
            declaration["probe-interval"] = "${interval}ns"
            declaration["enable-concurrency"] = concurrency
        }
        need(interval in 1..3_600_000_000_000L && requests <= 8192)
        val slots = observed.size.toLong() * sampling
        scope.reservedRequests = requests; scope.reservedSamples = slots
        observers[observerName] = declaration
        scope.balancers.forEachIndexed { index, balancer ->
            val strategy = objectValue(balancer, "strategy")
            if (text(strategy, "type") != "leastLoad") return@forEachIndexed
            fields(balancer, setOf("tag", "selector", "fallbackTag", "strategy"))
            fields(strategy, setOf("type", "settings"))
            val tag = text(balancer, "tag")
            val selector = prefixes(balancer, "selector")
            val fallbackTag = text(balancer, "fallbackTag")
            val path = "configs[${scope.index}].routing.balancers[$index]"
            if (fallbackTag in scope.rejectedProofTags) throw NativeMappingRejected("$path.fallbackTag")
            if (scope.rejectedProofTags.any { lost -> subjectSelector.any(lost::startsWith) && selector.any(lost::startsWith) }) {
                issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "$path.selector")
            }
            val fallback = scope.targets[fallbackTag] ?: reject()
            need(fallbackTag.isNotEmpty() && observed.none { it["proxy"] == fallback && selector.any(it.getValue("tag")::startsWith) })
            val sourceSettings = objectValue(strategy, "settings", default = true)
            fields(sourceSettings, setOf("costs", "expected", "baselines", "maxRTT", "tolerance"))
            val settings = linkedMapOf<String, Any>("observatory" to observerName, "selector" to selector)
            settings["expected"] = integer(sourceSettings, "expected").coerceAtLeast(0)
            settings["max-rtt"] = "${duration(sourceSettings, "maxRTT", "$path.strategy.settings").coerceAtLeast(0)}ns"
            settings["failure-ratio"] = number(sourceSettings, "tolerance").coerceIn(0f, 1f)
            sourceSettings["baselines"]?.let { value ->
                val list = value as? JsonArray ?: reject(); need(list.size <= 64)
                settings["baselines"] = list.mapNotNull { d ->
                    val p = d as? JsonPrimitive ?: reject(); need(p.isString)
                    val n = try { durationNanos(p.content) } catch (_: Exception) { reject() }
                    n.takeIf { it > 0 }?.let { "${it}ns" }
                }
            }
            sourceSettings["costs"]?.let { value ->
                val list = value as? JsonArray ?: reject(); need(list.size <= 64)
                settings["costs"] = list.map { item ->
                    val rule = item as? JsonObject ?: reject()
                    fields(rule, setOf("match", "regexp", "value"))
                    val match = text(rule, "match"); need(match.toByteArray().size <= 2048)
                    linkedMapOf("match" to match, "regexp" to boolean(rule, "regexp"), "value" to number(rule, "value"))
                }
            }
            val name = allocate(scope.item.text("remarks").takeIf { scope.balancers.size == 1 }.orEmpty().ifBlank { tag })
            groups[name] = linkedMapOf("name" to name, "type" to "load-balance", "strategy" to "least-load", "fallback" to fallback, "least-load" to settings)
            balancerGroups.add(name)
            scope.balancerTargets[tag] = name
        }
    }

    // Always report a fixed schema path, never a source key, URL or parser message.
    private inline fun <T> at(path: String, read: () -> T): T = try {
        read()
    } catch (_: NativeMappingRejected) {
        throw NativeMappingRejected(path)
    }

    // Xray uses Go strings.TrimSpace for burst probes. Kotlin also strips U+001C..1F
    // and misses U+0085, which can change whether a method or connectivity URL is accepted.
    internal fun trimBurstField(value: String): String = value.trim {
        it in '\t'..'\r' || it == '\u0085' || Character.isSpaceChar(it)
    }

    private fun validateUrl(text: String) {
        if (text.isEmpty()) return
        val uri = runCatching { java.net.URI(text) }.getOrNull()
        if (text.toByteArray().size > 2048 || uri == null || uri.scheme !in setOf("http", "https") ||
            uri.host.isNullOrEmpty() || uri.userInfo != null || uri.fragment != null) throw NativeMappingRejected("observatory")
    }

    internal fun durationNanos(text: String): Long {
        require(text.length <= 2048 && text.toByteArray().size <= 2048)
        if (text in setOf("0", "+0", "-0")) return 0
        var rest = text
        val sign = if (rest.startsWith('-')) -1 else 1
        if (rest.startsWith('-') || rest.startsWith('+')) rest = rest.substring(1)
        require(rest.isNotEmpty())
        var result = BigDecimal.ZERO
        val pattern = Regex("^(?:(?:[0-9]+(?:\\.[0-9]*)?)|(?:\\.[0-9]+))(ns|us|µs|μs|ms|s|m|h)")
        while (rest.isNotEmpty()) {
            val match = pattern.find(rest) ?: error("duration")
            val unit = match.groupValues[1]
            val scale = when (unit) { "ns" -> 1L; "us", "µs", "μs" -> 1000L; "ms" -> 1000000L; "s" -> 1000000000L; "m" -> 60000000000L; else -> 3600000000000L }
            result += match.value.removeSuffix(unit).toBigDecimal().multiply(scale.toBigDecimal()).setScale(0, java.math.RoundingMode.DOWN)
            rest = rest.substring(match.value.length)
        }
        return result.multiply(sign.toBigDecimal()).longValueExact()
    }
}

internal class NativeMappingRejected(val schemaPath: String) : IllegalStateException("Unsupported finite Xray mapping")
