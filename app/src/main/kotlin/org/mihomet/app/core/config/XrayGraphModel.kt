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
        val least = group?.get("least-load") as? Map<*, *>
        if (least != null) {
            val declaration = observatories[least["observatory"]] as? Map<*, *>
            val entries = ((declaration?.get("subject-map") as? Map<*, *>)?.get("entries") as? List<*>).orEmpty()
            val selected = (least["selector"] as? List<*>)?.filterIsInstance<String>().orEmpty()
            val observed = (declaration?.get("subject-selector") as? List<*>)?.filterIsInstance<String>().orEmpty()
            return entries.filterIsInstance<Map<*, *>>().filter { entry ->
                val tag = entry["tag"] as? String ?: return@filter false
                observed.any(tag::startsWith) && selected.any(tag::startsWith)
            }
                .mapNotNull { it["proxy"] as? String }.toSet()
        }
        val children = (group?.get("proxies") as? List<*>).orEmpty().map { it.toString() }
        return children.flatMap { leafNodes(it, path + target) }.toSet()
    }
}

/** Allocates deterministic, YAML-safe names while reserving Mihomo built-ins. */
internal class XrayNameAllocator {
    private val used = mutableSetOf("DIRECT", "REJECT", "GLOBAL", "COMPATIBLE", "dns-out")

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
