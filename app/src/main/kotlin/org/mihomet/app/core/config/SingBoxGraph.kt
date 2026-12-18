package org.mihomet.app.core.config

/** Mutable conversion graph before references and routing are finalized. */
internal class SingBoxGraph(
    val nodes: LinkedHashMap<String, MutableMap<String, Any>> = linkedMapOf(),
    val groups: LinkedHashMap<String, MutableMap<String, Any>> = linkedMapOf(),
    val targets: MutableMap<String, String> = mutableMapOf(),
    val paths: MutableMap<String, String> = mutableMapOf(),
    val detours: MutableMap<String, String> = mutableMapOf(),
    val groupDefaults: MutableMap<String, String> = mutableMapOf(),
    val issues: MutableList<ConversionIssue> = mutableListOf(),
    val names: ConversionNames = ConversionNames(),
    var sourceNodes: Int = 0,
    var duplicates: Int = 0
) {
    fun issue(code: ConversionIssueCode, path: String) {
        issues.add(ConversionIssue(code, path))
    }

    fun exists(target: String): Boolean =
        target in nodes || target in groups || target == "DIRECT" || target == "REJECT"
}

internal data class SingBoxRouteResult(
    val rules: List<String>,
    val sourceRules: Int,
    val importedRules: Int
)
