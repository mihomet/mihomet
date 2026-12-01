package org.mihomet.app.core.config

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/** Native profiles retain their fields and order. Only invalid siblings/dependencies are removed. */
internal object ClashYamlConverter {
    private val keys = setOf("proxies", "proxy-groups", "proxy-providers", "rule-providers", "rules")
    fun isClashYaml(str: String): Boolean = runCatching {
        val root = ConverterSupport.newYaml().load<Any>(str) as? Map<*, *>
        root?.keys?.any { it in keys } == true
    }.getOrDefault(false) || Regex("(?m)^(?:proxies|proxy-groups|proxy-providers|rules)\\s*:").containsMatchIn(str)

    fun validateAndNormalizeYaml(yamlContent: String, warnings: MutableList<ConversionWarning>? = null): String {
        val outcome = convert(yamlContent)
        warnings?.addAll(outcome.warnings)
        return outcome.yaml
    }

    fun convert(content: String): ConversionOutcome {
        val root = runCatching { ConverterSupport.newYaml().load<Any>(content) as? Map<*, *> }.getOrNull()
            ?: return ConversionOutcome(content, listOf(ConversionWarning.YamlError(null)), ConversionReport(format = "clash-yaml"), "clash-yaml")
        if (MihomoProfileChecks.valid(root)) return outcome(content, root)
        val issues = mutableListOf<ConversionIssue>()
        val source = (root["proxies"] as? List<*>).orEmpty()
        val rawGroups = (root["proxy-groups"] as? List<*>).orEmpty()
        val names = (source + rawGroups).filterIsInstance<Map<*, *>>().groupBy { it["name"] }
        val conflicting = names.filterValues { siblings -> siblings.distinct().size > 1 }.keys
        val seen = hashSetOf<Any?>()
        var duplicates = 0
        val nodes = source.mapIndexedNotNull { index, value ->
            val node = value as? Map<*, *>
            if (node == null || !MihomoProfileChecks.validNode(node) || node["name"] in MihomoProfileChecks.builtins || node["name"] in conflicting) {
                issues.add(ConversionIssue(ConversionIssueCode.INVALID_NODE, "proxies[$index]")); null
            } else if (!seen.add(node["name"])) {
                duplicates++; null
            } else index to node
        }.toMap().toMutableMap()
        val groups = rawGroups.mapIndexedNotNull { index, value ->
            val group = value as? Map<*, *>
            if (group == null || !MihomoProfileChecks.validGroup(group) || group["name"] in MihomoProfileChecks.builtins ||
                group["name"] in conflicting || !seen.add(group["name"])) {
                issues.add(ConversionIssue(ConversionIssueCode.UNRESOLVED_REFERENCE, "proxy-groups[$index]")); null
            } else index to group
        }.toMap().toMutableMap()
        val edges = (nodes.values + groups.values).associate { item ->
            item["name"].toString() to (listOfNotNull(item["dialer-proxy"] as? String) + (item["proxies"] as? List<*>).orEmpty().map(Any?::toString))
        }
        val cycles = ConversionGraph.cycles(edges)
        nodes.filterValues { it["name"] in cycles }.keys.toList().forEach { index ->
            nodes.remove(index); issues.add(ConversionIssue(ConversionIssueCode.REFERENCE_CYCLE, "proxies[$index]"))
        }
        groups.filterValues { it["name"] in cycles }.keys.toList().forEach { index ->
            groups.remove(index); issues.add(ConversionIssue(ConversionIssueCode.REFERENCE_CYCLE, "proxy-groups[$index]"))
        }
        do {
            val targets = (nodes.values + groups.values).map { it["name"].toString() }.toSet() + MihomoProfileChecks.builtins
            val badNodes = nodes.filterValues { it["dialer-proxy"].let { ref -> ref != null && ref !in targets } }.keys
            groups.keys.toList().forEach { index ->
                val group = groups.getValue(index)
                val members = group["proxies"] as? List<*>
                val providers = group["use"] as? List<*>
                val validMembers = members?.filter { it in targets }
                val validProviders = providers?.filter { it in (root["proxy-providers"] as? Map<*, *>).orEmpty() }
                if (members != validMembers || providers != validProviders) {
                    groups[index] = group.toMutableMap().apply {
                        if (members != null) this["proxies"] = validMembers.orEmpty()
                        if (providers != null) this["use"] = validProviders.orEmpty()
                    }
                    issues.add(ConversionIssue(ConversionIssueCode.UNRESOLVED_REFERENCE, "proxy-groups[$index]"))
                }
            }
            val badGroups = groups.filterValues {
                (it["proxies"] as? List<*>).isNullOrEmpty() && (it["use"] as? List<*>).isNullOrEmpty() &&
                    it["include-all"] != true && it["include-all-proxies"] != true && it["include-all-providers"] != true
            }.keys
            badNodes.forEach { nodes.remove(it); issues.add(ConversionIssue(ConversionIssueCode.UNRESOLVED_REFERENCE, "proxies[$it].dialer-proxy")) }
            badGroups.forEach { groups.remove(it); issues.add(ConversionIssue(ConversionIssueCode.UNRESOLVED_REFERENCE, "proxy-groups[$it]")) }
        } while (badNodes.isNotEmpty() || badGroups.isNotEmpty())
        val targets = (nodes.values + groups.values).map { it["name"].toString() }.toSet() + MihomoProfileChecks.builtins
        val sourceRules = (root["rules"] as? List<*>).orEmpty()
        val rules = sourceRules.mapIndexedNotNull { index, value ->
            if (value is String && MihomoProfileChecks.validRule(value, targets, root)) value else {
                issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, "rules[$index]")); null
            }
        }
        val result = root.toMutableMap()
        if ("proxies" in root) result["proxies"] = nodes.values.toList()
        if ("proxy-groups" in root) result["proxy-groups"] = groups.values.toList()
        if ("rules" in root) result["rules"] = rules
        val valid = MihomoProfileChecks.valid(result) && (source.isEmpty() || nodes.isNotEmpty() || (root["proxy-providers"] as? Map<*, *>)?.isNotEmpty() == true)
        if (!valid) issues.add(ConversionIssue(ConversionIssueCode.UNRESOLVED_REFERENCE, "config"))
        val yaml = if (!valid) "" else Yaml(DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK }).dump(result)
        val report = ConversionReport("clash-yaml", source.size, if (valid) nodes.size else 0, duplicateNodes = duplicates, sourceRules = sourceRules.size,
            importedRules = if (valid) rules.size else 0, issues = issues.distinct())
        return ConversionOutcome(yaml, report.issues.map { ConversionWarning.ConversionLoss(it) }, report, "clash-yaml")
    }

    private fun outcome(content: String, root: Map<*, *>): ConversionOutcome {
        val nodes = (root["proxies"] as? List<*>).orEmpty().size
        val rules = (root["rules"] as? List<*>).orEmpty().size
        return ConversionOutcome(content, report = ConversionReport("clash-yaml", nodes, nodes, sourceRules = rules, importedRules = rules), format = "clash-yaml")
    }
}
