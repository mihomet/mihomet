package org.mihomet.app.core.config

/** Converted graph plus source accounting needed by routing and output assembly. */
internal data class XrayGraphModel(
    val scopes: List<XrayConfigScope>,
    val nodes: LinkedHashMap<String, MutableMap<String, Any>>,
    val nodeSignatures: Map<String, Map<String, Any>>,
    val groups: LinkedHashMap<String, MutableMap<String, Any>>,
    val balancerGroups: Set<String>,
    val observatories: Map<String, Any>,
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
        val group = groups[target]
        if (group?.get("least-load") is Map<*, *>) return nativeMembers(group, observatories).toSet()
        val children = (group?.get("proxies") as? List<*>).orEmpty().map { it.toString() }
        return children.flatMap { leafNodes(it, path + target) }.toSet()
    }
}

/** Both dependency checks and manual visibility must use the core's actual selected pool. */
internal fun nativeMembers(group: Map<String, Any>, observatories: Map<String, Any>): List<String> {
    val least = group["least-load"] as? Map<*, *> ?: return emptyList()
    val declaration = observatories[least["observatory"]] as? Map<*, *> ?: return emptyList()
    val entries = (declaration["subject-map"] as? Map<*, *>)?.get("entries") as? List<*> ?: return emptyList()
    val selected = (least["selector"] as? List<*>)?.filterIsInstance<String>().orEmpty()
    val observed = (declaration["subject-selector"] as? List<*>)?.filterIsInstance<String>().orEmpty()
    return entries.filterIsInstance<Map<*, *>>().mapNotNull { entry ->
        val tag = entry["tag"] as? String ?: return@mapNotNull null
        if (observed.any(tag::startsWith) && selected.any(tag::startsWith)) entry["proxy"] as? String else null
    }
}

/** Allocates deterministic, YAML-safe names while reserving Mihomo built-ins. */
internal class XrayNameAllocator {
    private val used = MihomoProfileChecks.builtins.toMutableSet()

    fun allocate(raw: String, maxBytes: Int = Int.MAX_VALUE): String {
        val base = raw.filterNot { it.isISOControl() }.replace(',', '，').trim()
            .take(160).trimEnd { it.isHighSurrogate() }.ifBlank { "Node" }
        fun bounded(value: String, suffix: String): String {
            var end = value.length
            while (value.substring(0, end).toByteArray().size + suffix.toByteArray().size > maxBytes) {
                end = value.offsetByCodePoints(end, -1)
            }
            return value.substring(0, end) + suffix
        }
        var result = bounded(base, "")
        var index = 2
        while (!used.add(result)) result = bounded(base, " (${index++})")
        return result
    }
}
