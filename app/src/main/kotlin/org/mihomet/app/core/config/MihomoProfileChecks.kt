package org.mihomet.app.core.config

/** Whole-profile validation composed from the node, group, rule and dependency checks. */
internal object MihomoProfileChecks {
    val builtins = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "PASS-RULE", "GLOBAL", "COMPATIBLE", "dns-out")

    fun validNode(node: Map<*, *>): Boolean = MihomoProxyValidator.valid(node)

    fun validGroup(group: Map<*, *>): Boolean = MihomoGroupValidator.valid(group)

    fun validRule(rule: String, targets: Set<String>, root: Map<*, *>): Boolean =
        MihomoRuleValidator.valid(rule, targets, root)

    fun ruleTarget(rule: String): String = MihomoRuleValidator.target(rule)

    fun valid(root: Map<*, *>): Boolean {
        if (runCatching { org.mihomet.app.core.capabilities.CoreRequirements.derive(root) }.isFailure) return false
        val rawNodes = root["proxies"]
        if (rawNodes != null && rawNodes !is List<*>) return false
        val nodes = rawNodes.orEmpty()
        if (nodes.any { it !is Map<*, *> || !validNode(it) }) return false
        val providers = root["proxy-providers"] as? Map<*, *>
        if (root["proxy-providers"] != null && providers == null) return false
        if (providers?.any { (key, value) ->
                key !is String || value !is Map<*, *> || value["type"] !in setOf("http", "file", "inline")
            } == true) return false
        val rawGroups = root["proxy-groups"]
        if (rawGroups != null && rawGroups !is List<*>) return false
        val groups = rawGroups.orEmpty()
        if (groups.any { it !is Map<*, *> || !validGroup(it) }) return false
        val names = (nodes + groups).map { (it as Map<*, *>)["name"].toString() }
        if (names.size != names.toSet().size || names.any { it in builtins }) return false
        val edges = (nodes + groups).filterIsInstance<Map<*, *>>().associate { item ->
            item["name"].toString() to (
                listOfNotNull(item["dialer-proxy"] as? String, item["fallback"] as? String) +
                    (item["proxies"] as? List<*>).orEmpty().map(Any?::toString)
                )
        }
        if (ConversionGraph.cycles(edges).isNotEmpty()) return false
        val targets = names.toSet() + builtins
        for (node in nodes.filterIsInstance<Map<*, *>>()) {
            if (node["dialer-proxy"].let { it != null && it !in targets }) return false
        }
        for (group in groups.filterIsInstance<Map<*, *>>()) {
            if (group["fallback"].let { it != null && it !in targets }) return false
            if (group["strategy"] == "least-load" && (group["least-load"] as? Map<*, *>)?.get("observatory") is String) continue
            if ((group["proxies"] as? List<*>)?.any { it !in targets } == true) return false
            if ((group["use"] as? List<*>)?.any { it !in providers.orEmpty() } == true) return false
            if ((group["proxies"] as? List<*>).isNullOrEmpty() &&
                (group["use"] as? List<*>).isNullOrEmpty() &&
                group["include-all"] != true && group["include-all-proxies"] != true &&
                group["include-all-providers"] != true
            ) return false
        }
        val rules = root["rules"] as? List<*>
        if (root["rules"] != null && rules == null) return false
        if (rules?.any { it !is String || !validRule(it, targets, root) } == true) return false
        return nodes.isNotEmpty() || !providers.isNullOrEmpty() || !rules.isNullOrEmpty()
    }
}
