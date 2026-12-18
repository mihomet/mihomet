package org.mihomet.app.core.config

/** Same effective nodes and groups for the editor and the running core, after overrides and AUTO. */
internal data class RouteCatalog(
    val servers: Map<String, String>,
    val groups: Map<String, String>,
    val chainable: Set<String>
) {
    fun available(rule: ProfileRoute): Boolean = when (rule.target) {
        RouteTarget.SERVER -> rule.hops.singleOrNull() in servers
        RouteTarget.GROUP -> rule.hops.singleOrNull() in groups
        RouteTarget.CHAIN -> rule.hops.all { it in chainable }
        RouteTarget.DIRECT, RouteTarget.REJECT -> true
    }

    companion object {
        fun from(config: Map<*, *>): RouteCatalog {
            fun entries(key: String) = (config[key] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
            val nodes = entries("proxies")
            val hidden = ProfileGroupGraph.hiddenLeaves(config)
            val groups = entries("proxy-groups")
            val unique = (nodes + groups).groupingBy { it["name"] }.eachCount()
            fun name(item: Map<*, *>): String? = (item["name"] as? String)?.takeIf {
                it.isNotBlank() && it.none(Char::isISOControl) && it !in MihomoProfileChecks.builtins && unique[it] == 1
            }
            val servers = linkedMapOf<String, String>()
            val chainable = linkedSetOf<String>()
            for (node in nodes) {
                val id = name(node) ?: continue
                if (id in hidden) continue
                val type = node["type"] as? String ?: continue
                if (type in setOf("direct", "dns", "reject", "rematch")) continue
                servers[id] = type
                // A subscription may already route a server through another one. Never replace that link.
                if (node["dialer-proxy"].let { it == null || it == "" }) chainable += id
            }
            val policies = groups.mapNotNull { group ->
                val id = name(group) ?: return@mapNotNull null
                if (group["hidden"] == true) return@mapNotNull null
                id to group["type"].toString()
            }.toMap()
            return RouteCatalog(servers, policies, chainable)
        }
    }
}

/** Compile after all normal pools have been built, so extra dialers never join the default pool. */
internal object RouteCompiler {
    internal const val ROUTES_MARK = "x-mihomet-profile-routes"

    // Only the private root runtime file survives the app process. Never add package names to
    // the subscription or the exported source.
    fun rootOwners(runtime: Map<*, *>): Map<String, Int>? {
        val marker = runtime[ROUTES_MARK] ?: return emptyMap()
        if (marker == true) return emptyMap()
        if (marker !is Map<*, *> || marker.isEmpty() || runtime["find-process-mode"] != "strict") return null
        val requirements = runtime["required-capabilities"] as? List<*> ?: return null
        if (requirements.none { it is Map<*, *> && it["id"] == org.mihomet.app.core.capabilities.CoreCapabilities.ANDROID_OWNER &&
                it["revision"] == 1 }) return null
        val rules = (runtime["rules"] as? List<*>)?.filterIsInstance<String>() ?: return null
        val uidRules = rules.filter { it.startsWith("UID,") }.map { it.substringAfter(',').substringBefore(',').toIntOrNull() }.toSet()
        return marker.entries.associate { (name, uid) ->
            if (name !is String || name.isBlank() || uid !is Int || uid <= 0 || uid !in uidRules) return null
            name to uid
        }
    }

    // A fallback file may belong to a different profile and its UIDs may have been recycled.
    fun canRestore(saved: String, current: RuntimeRoutes): Boolean = current.rules.isEmpty() &&
        ROUTES_MARK !in ConverterSupport.newYaml().load<Map<String, Any>>(saved)

    fun apply(
        config: MutableMap<String, Any>, proxies: MutableList<MutableMap<String, Any>>,
        groups: MutableList<MutableMap<String, Any>>, routes: RuntimeRoutes
    ) {
        val catalog = RouteCatalog.from(config)
        val nodes = proxies.associateBy { it["name"] }
        val occupied = (nodes.keys + groups.map { it["name"] } +
            (config["proxy-providers"] as? Map<*, *>).orEmpty().keys).filterIsInstance<String>()
        val selectors = (config["xray-observatories"] as? Map<*, *>).orEmpty().values
            .filterIsInstance<Map<*, *>>().flatMap { (it["subject-selector"] as? List<*>).orEmpty() }
            .filterIsInstance<String>().filter(String::isNotEmpty)
        // Stay outside every unscoped observer prefix, even for a profile with broad selectors.
        val lead = (('a'..'z').asSequence() + ('\ue000'..'\uf8ff').asSequence())
            .first { letter -> selectors.none { it.first() == letter } }
        val prefix = generateSequence(1) { it + 1 }.map { "${lead}mihomet-route-$it-" }
            .first { key -> occupied.none { it.startsWith(key) } }
        val copies = mutableMapOf<Pair<String, String>, String>()
        val aliases = mutableMapOf<String, String>()
        fun chain(hops: List<String>): String = hops.drop(1).fold(hops.first()) { previous, next ->
            copies.getOrPut(previous to next) {
                val id = "${prefix}hop-${copies.size}"
                // Nested maps (e.g. REALITY) must not become YAML aliases shared with the source.
                val copy = copyNode(nodes.getValue(next))
                copy["name"] = id
                copy["dialer-proxy"] = previous
                proxies.add(copy)
                id
            }
        }
        fun destination(rule: ProfileRoute): String {
            if (!catalog.available(rule)) return "REJECT"
            return when (rule.target) {
                RouteTarget.DIRECT -> "DIRECT"
                RouteTarget.REJECT -> "REJECT"
                RouteTarget.CHAIN -> chain(rule.hops)
                RouteTarget.GROUP, RouteTarget.SERVER -> {
                    val name = rule.hops.single()
                    if (name == name.trim() && ',' !in name && name !in setOf("src", "dst", "no-resolve")) name
                    else aliases.getOrPut(name) {
                        val alias = "${prefix}alias-${aliases.size}"
                        groups.add(mutableMapOf("name" to alias, "type" to "select", "hidden" to true, "proxies" to listOf(name)))
                        alias
                    }
                }
            }
        }
        val compiled = mutableListOf<String>()
        var ownerChecked = false
        for (rule in routes.rules) {
            if (rule.match == RouteMatch.APPLICATION && !ownerChecked) {
                // Earlier explicit site rules keep priority. Never fall through to the profile if
                // Android cannot identify a captured flow. Internal DNS/probe traffic has no app.
                compiled += "AND,((IN-TYPE,TUN/TPROXY/REDIR),(NOT,((UID,1-2147483647)))),REJECT"
                ownerChecked = true
            }
            val condition = when (rule.match) {
                RouteMatch.EXACT -> "DOMAIN,${rule.value}"
                RouteMatch.SUFFIX -> "DOMAIN-SUFFIX,${rule.value}"
                RouteMatch.APPLICATION -> "UID,${routes.uids.getValue(rule.value)}"
                RouteMatch.ALL -> "MATCH"
            }
            val target = destination(rule)
            compiled += "$condition,$target"
            // Mihomo continues scanning rules if the matched adapter does not support UDP.
            if (target != "REJECT" && target != "DIRECT") compiled += "$condition,REJECT"
        }
        if (copies.isNotEmpty()) {
            for (group in groups) {
                if (group["include-all"] != true && group["include-all-proxies"] != true) continue
                val previous = (group["exclude-filter"] as? String).orEmpty()
                val exclude = "^$prefix"
                group["exclude-filter"] = if (previous.isEmpty()) exclude else "$previous`$exclude"
            }
        }
        config["rules"] = compiled + (config["rules"] as? List<*>).orEmpty()
    }

    private fun copyNode(node: Map<String, Any>): MutableMap<String, Any> {
        fun clone(value: Any?): Any? = when (value) {
            is Map<*, *> -> value.mapValues { clone(it.value) }
            is List<*> -> value.map { clone(it) }
            else -> value
        }
        return node.mapNotNull { (key, value) -> clone(value)?.let { key to it } }.toMap(linkedMapOf())
    }
}
