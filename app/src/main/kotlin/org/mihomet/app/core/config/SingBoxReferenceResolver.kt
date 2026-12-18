package org.mihomet.app.core.config

/** Resolves tag aliases and removes cyclic or transitively broken graph dependencies. */
internal object SingBoxReferenceResolver {
    fun resolve(graph: SingBoxGraph) {
        graph.detours.forEach { (name, detour) ->
            graph.nodes.getValue(name)["dialer-proxy"] = graph.targets[detour] ?: ""
        }
        resolveGroupMembers(graph)
        removeBrokenDependencies(graph)
    }

    private fun resolveGroupMembers(graph: SingBoxGraph) {
        graph.groups.forEach { (name, group) ->
            val sourceMembers = (group["proxies"] as List<*>).map(Any?::toString)
            val resolved = sourceMembers.mapNotNull { tag ->
                graph.targets[tag].also {
                    if (it == null) graph.issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${graph.paths[name]}.outbounds")
                }
            }.distinct()
            val sourceDefault = graph.groupDefaults[name]
            val resolvedDefault = sourceDefault?.let { graph.targets[it] }
            if (sourceDefault != null && (resolvedDefault == null || resolvedDefault !in resolved)) {
                graph.issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${graph.paths[name]}.default")
            }
            group["proxies"] = if (resolvedDefault in resolved) {
                listOf(requireNotNull(resolvedDefault)) + resolved.filterNot { it == resolvedDefault }
            } else {
                resolved
            }
        }
    }

    private fun removeBrokenDependencies(graph: SingBoxGraph) {
        val edges = graph.nodes.mapValues { listOfNotNull(it.value["dialer-proxy"] as? String) } +
            graph.groups.mapValues { (_, group) -> (group["proxies"] as List<*>).map(Any?::toString) }
        ConversionGraph.cycles(edges).forEach { name ->
            graph.issue(ConversionIssueCode.REFERENCE_CYCLE, graph.paths.getValue(name))
            graph.nodes.remove(name)
            graph.groups.remove(name)
        }
        do {
            var changed = false
            graph.nodes.keys.toList().forEach { name ->
                val target = graph.nodes.getValue(name)["dialer-proxy"] as? String
                if (target != null && !graph.exists(target)) {
                    graph.nodes.remove(name)
                    graph.issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${graph.paths[name]}.detour")
                    changed = true
                }
            }
            graph.groups.keys.toList().forEach { name ->
                val group = graph.groups.getValue(name)
                val members = (group["proxies"] as List<*>).map(Any?::toString)
                val valid = members.filter(graph::exists)
                if (valid != members) graph.issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${graph.paths[name]}.outbounds")
                if (valid.isEmpty()) {
                    graph.groups.remove(name)
                    changed = true
                } else {
                    group["proxies"] = valid
                }
            }
        } while (changed)
    }
}
