package org.mihomet.app.core

import org.mihomet.app.data.api.ProxyGroupOrNode

/** Returns true when [target] is a direct or nested member of [rootName]. */
fun proxyTreeContains(
    proxies: Map<String, ProxyGroupOrNode>,
    rootName: String,
    target: String
): Boolean {
    fun visit(name: String, visited: Set<String>): Boolean {
        if (name == target) return true
        if (name in visited) return false
        val nextVisited = visited + name
        val group = proxies[name] ?: return false
        return group.all.orEmpty().any { child ->
            child == target || (child in proxies && visit(child, nextVisited))
        }
    }
    return visit(rootName, emptySet())
}

/** Returns the effective leaf selected by [rootName], following nested groups' live `now` values. */
fun resolveSelectedProxyName(
    proxies: Map<String, ProxyGroupOrNode>,
    rootName: String,
    preferred: String
): String {
    val root = proxies[rootName] ?: return preferred
    val selected = root.now?.takeIf { it in root.all.orEmpty() }
        ?: preferred.takeIf { it in root.all.orEmpty() }
        ?: root.all?.firstOrNull().orEmpty()
    var current = selected
    val visited = mutableSetOf<String>()
    while (current.isNotBlank() && visited.add(current)) {
        val next = proxies[current]?.now?.takeIf { it.isNotBlank() && it != current } ?: return current
        current = next
    }
    return current
}
