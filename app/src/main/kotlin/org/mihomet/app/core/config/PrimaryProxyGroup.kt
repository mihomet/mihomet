package org.mihomet.app.core.config

/** The catch-all route owns the root; without one prefer an outer selector reaching real nodes. */
internal fun primaryProxyGroupName(config: Map<*, *>): String? {
    val groups = (config["proxy-groups"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
    val byName = groups.associateBy { it["name"]?.toString().orEmpty() }
    val matchTarget = (config["rules"] as? List<*>)?.filterIsInstance<String>()
        ?.firstOrNull { it.substringBefore(',').trim().equals("MATCH", ignoreCase = true) }
        ?.substringAfter(',')?.substringBefore(',')?.trim()
    if (matchTarget != null && matchTarget in byName) return matchTarget

    val proxyNames = (config["proxies"] as? List<*>)?.filterIsInstance<Map<*, *>>()
        ?.mapNotNull { it["name"]?.toString() }?.toSet().orEmpty()
    fun members(group: Map<*, *>): List<String> = (group["proxies"] as? List<*>)?.filterIsInstance<String>().orEmpty()
    fun leafCount(root: String): Int {
        val visited = mutableSetOf<String>()
        val leaves = mutableSetOf<String>()
        val pending = ArrayDeque<String>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val name = pending.removeLast()
            if (!visited.add(name)) continue
            val group = byName[name]
            if (group == null) {
                if (name in proxyNames) leaves.add(name)
            } else pending.addAll(members(group))
        }
        return leaves.size
    }
    val selectors = groups.filter { it["type"]?.toString()?.lowercase() in setOf("select", "selector") }
    val referenced = groups.flatMap(::members).toSet()
    val roots = selectors.filter { it["name"]?.toString() !in referenced }
    return roots.ifEmpty { selectors }.ifEmpty { groups }
        .maxByOrNull { leafCount(it["name"]?.toString().orEmpty()) }
        ?.get("name")?.toString()
}
