package org.mihomet.app.core.capabilities

import org.mihomet.app.core.config.XrayNativeBalancer

/** Checks the opt-in native subtree offline; the actual core parser remains the final barrier. */
internal object NativeFeatureValidation {
    fun validate(root: Map<*, *>) {
        fun need(value: Boolean) { if (!value) CoreCapabilities.refuse() }
        fun mapping(v: Any?): Map<*, *> = v as? Map<*, *> ?: CoreCapabilities.refuse()
        fun fields(map: Map<*, *>, names: String) { need(map.keys.all { it in names.split(' ') } && map.values.none { it == null }) }
        fun text(v: Any?): String = v as? String ?: CoreCapabilities.refuse()
        fun integer(v: Any?, default: Int): Int {
            if (v == null) return default
            need(v is Int || v is Long)
            return (v as Number).toLong().also { need(it in Int.MIN_VALUE..Int.MAX_VALUE) }.toInt()
        }
        fun number(v: Any?) { need(v is Number && v.toFloat().isFinite()) }
        fun nanos(v: Any?, default: Long): Long = if (v == null) default else
            runCatching { XrayNativeBalancer.durationNanos(text(v)) }.getOrElse { CoreCapabilities.refuse() }
        fun prefixes(v: Any?): List<String> {
            val list = v as? List<*> ?: CoreCapabilities.refuse()
            need(list.size in 1..64)
            val values = list.map { text(it).also { s -> need(s.toByteArray().size <= 256) } }
            need(values.distinct().size == values.size)
            return values
        }
        fun url(v: Any?) {
            val s = if (v == null) "" else text(v)
            if (s.isEmpty()) return
            val uri = runCatching { java.net.URI(s) }.getOrNull()
            need(s.toByteArray().size <= 2048 && uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null)
        }
        val groups = (root["proxy-groups"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
        val providers = (root["proxy-providers"] as? Map<*, *>).orEmpty()
        val inlineNodes = providers.values.filterIsInstance<Map<*, *>>().filter { it["type"] == "inline" }
            .flatMap { (it["payload"] as? List<*>).orEmpty() }.filterIsInstance<Map<*, *>>()
        val nodes = (root["proxies"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>() + inlineNodes
        val nodeNames = nodes.mapNotNull { it["name"] as? String }.toSet()
        val shadowedNames = nodes.groupBy { it["name"] }.filterValues { it.size > 1 }.keys
        val groupNames = groups.mapNotNull { it["name"] as? String }.toSet()
        val observers = if ("xray-observatories" in root) mapping(root["xray-observatories"]) else emptyMap<Any, Any>()
        need(observers.size <= 4)
        if (observers.isNotEmpty()) need(providers.size <= 16)
        var requests = 0L; var slots = 0L
        val subjectBindings = mutableMapOf<Pair<String, String>, String>()
        val runtimeBindings = mutableMapOf<String, Pair<String, String>>()
        val observed = mutableMapOf<String, Map<String, String>>()
        observers.forEach { (rawName, raw) ->
            val name = text(rawName); need(name.toByteArray().size in 1..128)
            val o = mapping(raw)
            fields(o, "mode subject-selector max-nodes subject-map probe-url probe-interval enable-concurrency ping-config")
            val selectors = prefixes(o["subject-selector"])
            val maxNodes = integer(o["max-nodes"], 256).let { if (it == 0) 256 else it }
            need(maxNodes in 1..256)
            val subjects = if ("subject-map" in o) {
                val m = mapping(o["subject-map"]); fields(m, "scope entries"); need(m.size == 2)
                val scope = text(m["scope"]); need(scope.toByteArray().size in 1..256)
                val entries = m["entries"] as? List<*> ?: CoreCapabilities.refuse(); need(entries.size in 1..256)
                val mapped = linkedMapOf<String, String>()
                entries.forEach { entry ->
                    val e = mapping(entry); fields(e, "tag proxy"); need(e.size == 2)
                    val tag = text(e["tag"]); val proxy = text(e["proxy"])
                    need(tag.toByteArray().size in 1..2048 && proxy.toByteArray().size in 1..256 && proxy in nodeNames && proxy !in groupNames && proxy !in shadowedNames)
                    need(mapped.put(tag, proxy) == null)
                    val key = scope to tag
                    need(subjectBindings.put(key, proxy).let { it == null || it == proxy })
                    need(runtimeBindings.put(proxy, key).let { it == null || it == key })
                }
                mapped
            } else nodeNames.associateWith { it }
            val pool = subjects.filterKeys { tag -> selectors.any(tag::startsWith) }
            need(pool.isNotEmpty() && pool.size <= maxNodes)
            observed[name] = pool
            var sampling = 1
            val interval: Long
            when (o["mode"]) {
                "basic" -> {
                    need("ping-config" !in o)
                    url(o["probe-url"])
                    interval = nanos(o["probe-interval"], 0).let { if (it == 0L) 10_000_000_000 else it }
                    need(interval >= 1_000_000_000)
                    val concurrency = o["enable-concurrency"] ?: false; need(concurrency is Boolean)
                    requests += if (concurrency == true) maxNodes else 1
                }
                "burst" -> {
                    need(listOf("probe-url", "probe-interval", "enable-concurrency").none { it in o })
                    val p = mapping(o["ping-config"]); fields(p, "destination connectivity interval sampling timeout http-method")
                    need((p["connectivity"]?.let(::text) ?: "").trim().isEmpty())
                    url(p["destination"])
                    need((p["http-method"]?.let(::text) ?: "HEAD").trim().ifEmpty { "HEAD" } in setOf("HEAD", "GET"))
                    interval = nanos(p["interval"], 0).let { if (it == 0L) 60_000_000_000 else it.coerceAtLeast(10_000_000_000) }
                    sampling = integer(p["sampling"], 0).let { if (it <= 0) 10 else it }; need(sampling <= 64)
                    val timeout = nanos(p["timeout"], 0).let { if (it <= 0) 5_000_000_000 else it }; need(timeout <= 300_000_000_000)
                    need(interval <= 3_600_000_000_000L)
                    val period = interval * sampling
                    requests += maxNodes * (1 + sampling * ((timeout + period - 1) / period + 2))
                }
                else -> CoreCapabilities.refuse()
            }
            need(interval in 1..3_600_000_000_000L)
            slots += maxNodes.toLong() * sampling
        }
        need(requests <= 8192 && slots <= 65536)
        val native = groups.filter { it["strategy"] == "least-load" || "least-load" in it }
        need(native.size <= 32)
        val used = mutableSetOf<String>()
        native.forEach { group ->
            need(group["type"] == "load-balance" && group["strategy"] == "least-load")
            fields(group, "name type strategy proxies use include-all include-all-proxies include-all-providers filter exclude-filter exclude-type hidden icon disable-udp least-load fallback")
            val name = text(group["name"])
            need(name.isNotBlank())
            for (key in listOf("hidden", "disable-udp", "include-all", "include-all-proxies", "include-all-providers")) {
                if (key in group) need(group[key] is Boolean)
            }
            need(group["disable-udp"] != true)
            for (key in listOf("icon", "filter", "exclude-filter", "exclude-type")) {
                if (key in group) text(group[key])
            }
            for (key in listOf("proxies", "use")) {
                if (key !in group) continue
                val names = group[key] as? List<*> ?: CoreCapabilities.refuse()
                need(names.toSet().size == names.size && names.all { it is String && it.isNotEmpty() })
            }
            if ("fallback" in group) {
                val fallback = text(group["fallback"])
                need(fallback.isNotEmpty() && fallback != name &&
                    (fallback in nodeNames || fallback in groupNames || fallback in setOf("DIRECT", "REJECT", "REJECT-DROP")))
            }
            val settings = mapping(group["least-load"])
            fields(settings, "observatory selector costs expected baselines max-rtt failure-ratio observer")
            settings["expected"]?.let { integer(it, 0) }
            settings["max-rtt"]?.let { nanos(it, 0) }
            settings["failure-ratio"]?.let(::number)
            settings["baselines"]?.let { raw -> val list = raw as? List<*> ?: CoreCapabilities.refuse(); need(list.size <= 64); list.forEach { nanos(it, 0) } }
            settings["costs"]?.let { raw ->
                val list = raw as? List<*> ?: CoreCapabilities.refuse(); need(list.size <= 64)
                list.forEach { value -> val cost = mapping(value); fields(cost, "match regexp value")
                    need(text(cost["match"] ?: "").toByteArray().size <= 2048)
                    cost["regexp"]?.let { need(it is Boolean) }; cost["value"]?.let(::number)
                }
            }
            if ("observatory" in settings) {
                need("observer" !in settings && listOf("proxies", "use", "include-all", "include-all-proxies", "include-all-providers", "filter", "exclude-filter", "exclude-type").none { it in group })
                val ref = text(settings["observatory"]); used.add(ref)
                val pool = observed[ref] ?: CoreCapabilities.refuse()
                val selectors = prefixes(settings["selector"])
                val fallback = text(group["fallback"])
                need(pool.none { (tag, proxy) -> proxy == fallback && selectors.any(tag::startsWith) })
            } else {
                need("selector" !in settings)
                validateInlineObserver(settings["observer"])
            }
        }
        need(used == observers.keys)
    }
    private fun validateInlineObserver(value: Any?) {
        fun need(ok: Boolean) { if (!ok) CoreCapabilities.refuse() }
        val observer = value as? Map<*, *> ?: CoreCapabilities.refuse()
        val allowed = "cadence url interval sampling timeout method expected-status lazy unified-delay connectivity".split(' ')
        need(observer.keys.all { it in allowed } && observer.values.none { it == null })
        fun text(key: String, default: String = ""): String = if (key in observer) observer[key] as? String ?: CoreCapabilities.refuse() else default
        fun duration(key: String): Long = runCatching { XrayNativeBalancer.durationNanos(text(key, "0")) }.getOrElse { CoreCapabilities.refuse() }
        need(text("cadence") == "bounded-burst" && duration("interval") in 10_000_000_000..3_600_000_000_000L)
        need(duration("timeout") in 1..300_000_000_000L)
        val sampling = observer["sampling"]
        need((sampling is Int || sampling is Long) && (sampling as Number).toLong() in 1..64)
        need(text("method", "HEAD").trim().ifEmpty { "HEAD" } == "HEAD" && text("connectivity").isEmpty())
        need(observer["unified-delay"] in setOf(null, false) && observer["lazy"] in setOf(null, false, true))
        val url = text("url").trim()
        val parsed = runCatching { java.net.URI(url) }.getOrNull()
        need(url.toByteArray().size <= 2048 && parsed != null && parsed.scheme in setOf("http", "https") && !parsed.host.isNullOrBlank() && parsed.fragment == null)
        val status = text("expected-status")
        if (status.isNotEmpty()) {
            val ranges = status.split('/')
            need(ranges.size <= 28)
            ranges.forEach { range ->
                val endpoints = range.split('-'); need(endpoints.size in 1..2)
                val numbers = endpoints.map { it.toIntOrNull() ?: CoreCapabilities.refuse() }
                need(numbers.all { it in 100..599 } && numbers.first() <= numbers.last())
            }
        }
    }

}
