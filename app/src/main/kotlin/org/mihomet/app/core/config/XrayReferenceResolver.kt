package org.mihomet.app.core.config

/** Resolves outbound chains and prunes cyclic or dangling groups without leaking source values. */
internal object XrayReferenceResolver {
    fun resolve(
        nodes: MutableMap<String, MutableMap<String, Any>>,
        groups: MutableMap<String, MutableMap<String, Any>>,
        chains: List<Triple<XrayConfigScope, String, String>>,
        observatories: Map<String, Any>,
        issue: (ConversionIssueCode, String) -> Unit
    ) {
        fun exists(target: String): Boolean =
            target == "DIRECT" || target == "REJECT" || target in nodes || target in groups

        for ((scope, node, tag) in chains) {
            val target = scope.targets[tag]
            when {
                target == "DIRECT" -> nodes[node]?.remove("dialer-proxy")
                target != null && exists(target) -> nodes[node]?.set("dialer-proxy", target)
                else -> {
                    nodes.remove(node)
                    issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "configs[${scope.index}].dialer-proxy")
                }
            }
        }

        fun nativeMembers(group: Map<String, Any>): List<String> {
            val least = group["least-load"] as? Map<*, *> ?: return emptyList()
            val observer = observatories[least["observatory"]] as? Map<*, *> ?: return emptyList()
            val entries = ((observer["subject-map"] as? Map<*, *>)?.get("entries") as? List<*>).orEmpty()
            val prefixes = (least["selector"] as? List<*>).orEmpty().filterIsInstance<String>()
            return entries.filterIsInstance<Map<*, *>>().filter { entry -> prefixes.any(entry["tag"].toString()::startsWith) }
                .map { it["proxy"].toString() }
        }
        fun dependencies(target: String): List<String> {
            nodes[target]?.get("dialer-proxy")?.let { return listOf(it.toString()) }
            val group = groups[target] ?: return emptyList()
            return (group["proxies"] as? List<*>)?.map { it.toString() }.orEmpty() +
                nativeMembers(group) + listOfNotNull(group["fallback"] as? String)
        }

        val all = (nodes.keys + groups.keys).toSet()
        val remaining = all.associateWith { target ->
            dependencies(target).count { dependency -> dependency in all }
        }.toMutableMap()
        val parents = mutableMapOf<String, MutableList<String>>()
        for (target in all) for (dependency in dependencies(target)) {
            if (dependency in all) parents.getOrPut(dependency) { mutableListOf() }.add(target)
        }
        val ready = ArrayDeque(remaining.filterValues { it == 0 }.keys)
        while (ready.isNotEmpty()) {
            val done = ready.removeFirst()
            for (parent in parents[done].orEmpty()) {
                val count = remaining.getValue(parent) - 1
                remaining[parent] = count
                if (count == 0) ready.addLast(parent)
            }
        }
        val cyclic = remaining.filterValues { it > 0 }.keys
        if (cyclic.isNotEmpty()) {
            if (observatories.isNotEmpty()) throw NativeMappingRejected("outbounds.dialer-proxy")
            cyclic.forEach { nodes.remove(it); groups.remove(it) }
            issue(ConversionIssueCode.REFERENCE_CYCLE, "outbounds.dialer-proxy")
        }
        do {
            var changed = false
            val invalidNodes = nodes.filterValues { proxy ->
                (proxy["dialer-proxy"] as? String)?.let { !exists(it) } == true
            }.keys
            invalidNodes.forEach { nodes.remove(it); changed = true }
            for ((_, group) in groups) {
                if (group["strategy"] == "least-load") {
                    if (dependencies(group["name"].toString()).any { !exists(it) }) throw NativeMappingRejected("outbounds.dependencies")
                    continue
                }
                val members = (group["proxies"] as List<*>).map { it.toString() }
                val valid = members.filter(::exists)
                if (valid != members) { group["proxies"] = valid; changed = true }
            }
            val emptyGroups = groups.filterValues { it["strategy"] != "least-load" && (it["proxies"] as List<*>).isEmpty() }.keys.toList()
            emptyGroups.forEach { groups.remove(it); changed = true }
            if (changed) issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "outbounds.dependencies")
        } while (changed)
        observatories.values.filterIsInstance<Map<*, *>>().forEach { observer ->
            val entries = ((observer["subject-map"] as? Map<*, *>)?.get("entries") as? List<*>).orEmpty()
            if (entries.filterIsInstance<Map<*, *>>().any { it["proxy"] !in nodes }) throw NativeMappingRejected("outbounds.dependencies")
        }
    }
}
