package org.mihomet.app.ui.screens.proxies

import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.data.api.MihomoApiClient
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.yaml.snakeyaml.Yaml

data class ProxyGroupUiModel(
    val name: String,
    val type: String,
    val selectedNode: String = "",
    val nodeNames: List<String> = emptyList(),
    val fixedNode: String = ""
)

internal fun ProxyGroupUiModel.canSelect(nodeName: String): Boolean =
    type in setOf("select", "selector", "url-test", "fallback") && nodeName in nodeNames

/** Follow only groups Mihomo can switch; preserve the surrounding routing graph. */
internal fun List<ProxyGroupUiModel>.selectionPath(
    nodeName: String, preferredGroup: String, mode: ProxyMode = ProxyMode.RULE
): List<Pair<String, String>>? {
    if (mode == ProxyMode.GLOBAL) return listOf("GLOBAL" to nodeName)
    val groups = associateBy { it.name }
    fun visit(name: String, visited: Set<String>): List<Pair<String, String>>? {
        val group = groups[name] ?: return null
        if (name in visited) return null
        if (name == nodeName && group.isAutomatic) return emptyList()
        if (group.canSelect(nodeName)) return listOf(name to nodeName)
        for (child in group.nodeNames) {
            if (!group.canSelect(child)) continue
            val path = visit(child, visited + name) ?: continue
            return listOf(name to child) + path
        }
        return null
    }
    val referenced = flatMap { it.nodeNames }.toSet()
    val roots = listOf(preferredGroup) + filter { it.name !in referenced }.map { it.name } + map { it.name }
    return roots.distinct().firstNotNullOfOrNull { visit(it, emptySet()) }
}

internal val ProxyGroupUiModel.isAutomatic: Boolean
    get() = type in setOf("url-test", "fallback", "load-balance")

/** Read the imported group graph with the same profile overrides as the service. */
internal fun proxyGroupsForUi(
    profileYaml: String, settings: AppSettings, overridePatch: String = ""
): List<ProxyGroupUiModel> {
    val runtime = ConfigGenerator.generateRuntimeConfig(profileYaml, settings, overridePatch = overridePatch)
    val parsed = Yaml().load<Map<String, Any>>(runtime)
    return (parsed["proxy-groups"] as? List<*>).orEmpty().mapNotNull { value ->
        val group = value as? Map<*, *> ?: return@mapNotNull null
        val name = group["name"] as? String ?: return@mapNotNull null
        val members = (group["proxies"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        ProxyGroupUiModel(name, group["type"].toString().lowercase(), members.firstOrNull().orEmpty(), members)
    }
}

/** A nested fallback and its health-check pool are one automatic choice. */
internal fun List<ProxyGroupUiModel>.automaticChoices(): List<ProxyGroupUiModel> {
    val automatic = filter { it.isAutomatic }
    val nested = automatic.flatMap { it.nodeNames }.toSet()
    return automatic.filter { it.name !in nested }
}

/** Keep the automatic choice selected while its live node changes. */
internal fun List<ProxyGroupUiModel>.selectedTarget(groupName: String, fallback: String = ""): String {
    val groups = associateBy { it.name }
    val visited = mutableSetOf<String>()
    var current = groupName
    while (visited.add(current)) {
        val group = groups[current] ?: return current
        if (group.isAutomatic && group.fixedNode.isBlank()) return current
        current = (if (group.isAutomatic) group.fixedNode else group.selectedNode).ifBlank { return fallback }
    }
    return fallback
}

/** Clear manual pins in the chosen automatic branch, children before parents. */
internal fun List<ProxyGroupUiModel>.automaticGroupsToReset(targetName: String): List<String> {
    val groups = associateBy { it.name }
    val visited = mutableSetOf<String>()
    val result = mutableListOf<String>()
    fun visit(name: String) {
        val group = groups[name]?.takeIf { it.isAutomatic } ?: return
        if (!visited.add(name)) return
        group.nodeNames.forEach(::visit)
        if (group.type != "load-balance") result.add(name)
    }
    visit(targetName)
    return result
}

/** Restore automatic behavior before making its branch active. */
internal suspend fun MihomoApiClient.applySelection(
    groups: List<ProxyGroupUiModel>, targetName: String, path: List<Pair<String, String>>
): Result<Unit> {
    for (automatic in groups.automaticGroupsToReset(targetName)) {
        val result = resetProxySelection(automatic)
        if (result.isFailure) return result
    }
    for ((group, target) in path.asReversed()) {
        val result = selectProxyNode(group, target)
        if (result.isFailure) return result
    }
    return Result.success(Unit)
}
