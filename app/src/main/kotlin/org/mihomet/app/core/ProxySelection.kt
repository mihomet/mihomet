package org.mihomet.app.core

import org.mihomet.app.core.config.primaryProxyGroupName
import org.mihomet.app.data.api.ProxyGroupOrNode

internal fun inferRootProxyGroup(proxies: Map<String, ProxyGroupOrNode>): ProxyGroupOrNode? {
    val controllerRoot = primaryProxyGroupName(mapOf(
        "proxy-groups" to proxies.filter { (name, proxy) -> name != "GLOBAL" && proxy.all != null }.map { (name, proxy) ->
            mapOf("name" to name, "type" to proxy.type, "proxies" to proxy.all.orEmpty())
        },
        "proxies" to proxies.filterValues { it.all == null }.keys.map { mapOf("name" to it) }
    ))
    return proxies[controllerRoot] ?: proxies["GLOBAL"]
}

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

// A rejected provider entry is deliberately absent from the remaining usable members.
private val ProxyGroupOrNode.rejectedSelection: Boolean
    get() = now == "REJECT" && now !in all.orEmpty()

internal fun ProxyGroupOrNode.restorableSelection(preferred: String): String? = preferred.takeIf {
    !rejectedSelection && it.isNotBlank() && type.lowercase() in setOf("select", "selector") && it in all.orEmpty()
}

internal fun ProxyGroupOrNode.globalTarget(global: ProxyGroupOrNode): String? {
    val options = global.all.orEmpty()
    // Provider nodes may exist only inside their group. Following the group also allows it to recover.
    if (name != global.name && name in options && (now == "REJECT" || now !in options)) return name
    if (rejectedSelection) return now?.takeIf { it in options }
    return listOfNotNull(now, all?.firstOrNull()).firstOrNull { it in options }
}

/** Returns the effective leaf selected by [rootName], following nested groups' live `now` values. */
fun resolveSelectedProxyName(
    proxies: Map<String, ProxyGroupOrNode>,
    rootName: String,
    preferred: String
): String {
    val root = proxies[rootName] ?: return preferred
    val selected = root.now?.takeIf { root.rejectedSelection || it in root.all.orEmpty() }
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
