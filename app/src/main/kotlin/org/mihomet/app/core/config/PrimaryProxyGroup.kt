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
    fun leaves(name: String, visited: Set<String>): Set<String> {
        if (name in visited) return emptySet()
        val group = byName[name] ?: return setOfNotNull(name.takeIf { it in proxyNames })
        return members(group).flatMapTo(mutableSetOf()) { leaves(it, visited + name) }
    }
    val selectors = groups.filter { it["type"]?.toString()?.lowercase() in setOf("select", "selector") }
    val referenced = groups.flatMap(::members).toSet()
    val roots = selectors.filter { it["name"]?.toString() !in referenced }
    return roots.ifEmpty { selectors }.ifEmpty { groups }
        .maxByOrNull { leaves(it["name"]?.toString().orEmpty(), emptySet()).size }
        ?.get("name")?.toString()
}
