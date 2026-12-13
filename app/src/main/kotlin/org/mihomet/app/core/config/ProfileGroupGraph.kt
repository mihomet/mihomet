package org.mihomet.app.core.config

/** The server list and the route editor must agree on which nodes can be chosen individually. */
internal object ProfileGroupGraph {
    private val automatic = setOf("url-test", "fallback", "load-balance")
    private val manual = setOf("select", "selector")

    fun hiddenLeaves(config: Map<*, *>): Set<String> {
        val root = primaryProxyGroupName(config) ?: return emptySet()
        return hiddenLeaves(members(config), root)
    }

    fun members(config: Map<*, *>): Map<String, Pair<String, List<String>>> {
        val nodes = (config["proxies"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
        val groups = (config["proxy-groups"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
        val types = (nodes + groups).associate { it["name"].toString() to it["type"].toString().lowercase() }
        val names = nodes.mapNotNull { it["name"] as? String }
        val observers = config["xray-observatories"] as? Map<*, *>
        return groups.associate { group ->
            val explicit = (group["proxies"] as? List<*>).orEmpty().filterIsInstance<String>()
            val options = group["least-load"] as? Map<*, *>
            val observer = observers?.get(options?.get("observatory")) as? Map<*, *>
            val members = when {
                options != null && observer != null -> observedNodes(names, observer, options)
                else -> filteredMembers(group, explicit, names, types)
            }
            group["name"].toString() to (group["type"].toString().lowercase() to members)
        }
    }

    private fun filteredMembers(
        group: Map<*, *>, explicit: List<String>, nodes: List<String>, types: Map<String, String>
    ): List<String> {
        val all = group["include-all"] == true || group["include-all-proxies"] == true
        val positive = filters(group["filter"]) ?: return explicit
        val negative = filters(group["exclude-filter"]) ?: return explicit
        val excluded = (group["exclude-type"] as? String).orEmpty().lowercase().split('|').toSet()
        val names = linkedSetOf<String>()
        // Native compatible providers keep explicit entries even when a positive filter is set.
        if (group["strategy"] != "least-load" || positive.isEmpty()) names.addAll(explicit)
        else names.addAll(explicit.filter { name -> positive.any { it.containsMatchIn(name) } })
        if (all) {
            if (positive.isEmpty()) names.addAll(nodes)
            else for (filter in positive) nodes.filterTo(names, filter::containsMatchIn)
        }
        return names.filterNot { name ->
            val type = when (val id = types[name]) {
                "ss" -> "shadowsocks"
                "ssr" -> "shadowsocksr"
                "select" -> "selector"
                else -> id?.replace("-", "")
            }
            type in excluded || negative.any { it.containsMatchIn(name) }
        }
    }

    // Only evaluate simple name patterns locally. Leave complex regexp2 expressions and remote
    // provider contents to the core, without guessing which extra leaves to hide offline.
    private fun filters(raw: Any?): List<Regex>? {
        val value = (raw as? String)?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (value.length > 1024) return null
        return value.split('`').map { expression ->
            val pattern = expression.removePrefix("(?i)")
            val body = pattern.removePrefix("^").removeSuffix("$").removeSurrounding("(", ")").removePrefix("?:")
            if (body.any { it in "(){}+*?\\" }) return null
            try { Regex(expression) } catch (_: IllegalArgumentException) { return null }
        }
    }

    private fun observedNodes(nodes: List<String>, observer: Map<*, *>, options: Map<*, *>): List<String> {
        val entries = (observer["subject-map"] as? Map<*, *>)?.get("entries") as? List<*>
        val aliases = entries?.filterIsInstance<Map<*, *>>()?.associate { it["tag"].toString() to it["proxy"].toString() }
            ?: nodes.associateWith { it }
        val observed = (observer["subject-selector"] as? List<*>).orEmpty().filterIsInstance<String>()
        val selected = (options["selector"] as? List<*>).orEmpty().filterIsInstance<String>()
        return aliases.mapNotNull { (tag, name) ->
            name.takeIf { observed.any(tag::startsWith) && selected.any(tag::startsWith) }
        }
    }

    // Visit each group at most once per path kind, even with shared subgroups and cycles.
    fun hiddenLeaves(graph: Map<String, Pair<String, List<String>>>, root: String): Set<String> {
        val pooled = mutableSetOf<String>()
        val selectable = mutableSetOf<String>()
        val seen = mutableSetOf<Pair<String, Boolean>>()
        val queue = ArrayDeque(listOf(root to false))
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            if (!seen.add(path)) continue
            val (name, belowPool) = path
            val group = graph[name]
            if (group == null) {
                if (belowPool) pooled += name else selectable += name
                continue
            }
            val (type, children) = group
            if (!belowPool && type !in manual && type !in automatic) continue
            val pooledPath = belowPool || type in automatic
            children.forEach { queue.addLast(it to pooledPath) }
        }
        return pooled - selectable
    }
}
