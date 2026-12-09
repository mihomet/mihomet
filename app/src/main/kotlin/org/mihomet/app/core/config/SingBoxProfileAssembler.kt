package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonObject

/** Produces the stable public conversion report and final Mihomo YAML. */
internal object SingBoxProfileAssembler {
    fun assemble(root: JsonObject, graph: SingBoxGraph, route: SingBoxRouteResult): ConversionOutcome {
        root.keys.filter { it !in setOf("outbounds", "route", "log", "experimental") }
            .forEach { graph.issue(ConversionIssueCode.UNSUPPORTED_FIELD, "config.options") }
        (root["route"] as? JsonObject)?.keys.orEmpty()
            .filterNot { it in setOf("rules", "rule_set", "final", "auto_detect_interface") }
            .forEach { graph.issue(ConversionIssueCode.UNSUPPORTED_FIELD, "route.options") }
        val report = ConversionReport(
            format = "sing-box",
            sourceNodes = graph.sourceNodes,
            importedNodes = graph.nodes.size,
            duplicateNodes = graph.duplicates,
            sourceRules = route.sourceRules,
            importedRules = route.importedRules,
            issues = graph.issues.distinct()
        )
        val warnings = report.issues.map { ConversionWarning.ConversionLoss(it) }.toMutableList<ConversionWarning>()
        if (graph.nodes.isEmpty()) warnings.add(ConversionWarning.NoNodesSingBox)
        val yaml = if (graph.nodes.isEmpty()) "" else MihomoYamlEmitter.emit(
            linkedMapOf("proxies" to graph.nodes.values.toList(), "proxy-groups" to graph.groups.values.toList(), "rules" to route.rules)
        )
        return ConversionOutcome(yaml, warnings, report, "sing-box")
    }
}
