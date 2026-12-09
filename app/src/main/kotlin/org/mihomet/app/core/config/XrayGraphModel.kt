package org.mihomet.app.core.config

/** Converted graph plus source accounting needed by routing and output assembly. */
internal data class XrayGraphModel(
    val scopes: List<XrayConfigScope>,
    val nodes: LinkedHashMap<String, MutableMap<String, Any>>,
    val nodeSignatures: Map<String, Map<String, Any>>,
    val groups: LinkedHashMap<String, MutableMap<String, Any>>,
    val balancerGroups: Set<String>,
    val issues: List<ConversionIssue>,
    val sourceNodes: Int,
    val duplicates: Int,
    val sourceRules: Int,
    val alternativeRules: Int,
    val routingScope: XrayConfigScope?,
    val nameAllocator: XrayNameAllocator
) {
    fun exists(target: String): Boolean = target == "DIRECT" || target == "REJECT" || target in nodes || target in groups

    fun leafNodes(target: String, path: Set<String> = emptySet()): Set<String> {
        if (target in nodes) return setOf(target)
        if (target in path) return emptySet()
        val children = (groups[target]?.get("proxies") as? List<*>).orEmpty().map { it.toString() }
        return children.flatMap { leafNodes(it, path + target) }.toSet()
    }
}

/** Allocates deterministic, YAML-safe names while reserving Mihomo built-ins. */
internal class XrayNameAllocator {
    private val used = mutableSetOf("DIRECT", "REJECT", "GLOBAL", "COMPATIBLE", "dns-out")

    fun allocate(raw: String): String {
        val base = raw.filterNot { it.isISOControl() }.replace(',', '，').trim()
            .take(160).trimEnd { it.isHighSurrogate() }.ifBlank { "Node" }
        var result = base
        var index = 2
        while (!used.add(result)) result = "$base (${index++})"
        return result
    }
}
