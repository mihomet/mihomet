package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Converts route rules only after outbound identities and dependencies have been resolved. */
internal object SingBoxRouteConverter {
    fun convert(root: JsonObject, graph: SingBoxGraph): SingBoxRouteResult {
        val route = root["route"] as? JsonObject ?: JsonObject(emptyMap())
        val sourceRules = route["rules"] as? JsonArray ?: JsonArray(emptyList())
        val rules = mutableListOf<String>()
        var importedRules = 0

        if (graph.nodes.isNotEmpty()) {
            val finalTag = route.text("final")
            var target = graph.targets[finalTag]?.takeIf(graph::exists)
            if (finalTag.isNotEmpty() && target == null) graph.issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "route.final")
            if (target == null && finalTag.isBlank()) {
                target = (root["outbounds"] as? JsonArray)?.firstOrNull()?.let { element ->
                    (element as? JsonObject)?.let { graph.targets[it.text("tag")] }
                }?.takeIf(graph::exists)
            }
            if (target == null) target = graph.groups.keys.firstOrNull() ?: graph.nodes.keys.first()

            sourceRules.forEachIndexed { index, element ->
                val rule = element as? JsonObject
                val action = rule?.text("action").orEmpty()
                val outbound = when (action) {
                    "", "route" -> rule?.let { graph.targets[it.text("outbound")] }
                    "reject" -> "REJECT"
                    else -> null
                }
                val expression = if (rule != null && outbound != null && graph.exists(outbound)) {
                    SingBoxRouting.convert(rule, outbound, route["rule_set"] as? JsonArray)
                } else {
                    null
                }
                if (expression == null) {
                    graph.issue(ConversionIssueCode.UNSUPPORTED_RULE, "route.rules[$index]")
                } else {
                    rules.add(expression)
                    importedRules++
                }
            }
            if (rules.none { it.startsWith("MATCH,") }) rules.add("MATCH,$target")
        } else {
            sourceRules.indices.forEach { graph.issue(ConversionIssueCode.UNSUPPORTED_RULE, "route.rules[$it]") }
        }

        return SingBoxRouteResult(rules, sourceRules.size, importedRules)
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
}
