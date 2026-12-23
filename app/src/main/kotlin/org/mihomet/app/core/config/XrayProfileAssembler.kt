package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Translates routing references and assembles the final Mihomo profile and safe report. */
internal object XrayProfileAssembler {
    fun assemble(model: XrayGraphModel): ConversionOutcome {
        val nodes = model.nodes
        val groups = model.groups
        val issues = model.issues.toMutableList()
        var importedRules = 0

        fun issue(code: ConversionIssueCode, path: String) {
            issues.add(ConversionIssue(code, path))
        }

        fun result(yaml: String): ConversionOutcome {
            val report = ConversionReport(
                format = "xray",
                sourceNodes = model.sourceNodes,
                importedNodes = nodes.keys.mapNotNull(model.nodeSignatures::get).distinct().size,
                duplicateNodes = model.duplicates,
                sourceRules = model.sourceRules,
                importedRules = importedRules,
                issues = issues.distinct(),
                alternativeRules = model.alternativeRules
            )
            val warnings = report.issues.map { ConversionWarning.XrayLoss(it) }.toMutableList<ConversionWarning>()
            if (nodes.isEmpty()) warnings.add(ConversionWarning.NoNodesXray)
            return ConversionOutcome(yaml, warnings, report, format = "xray")
        }

        if (nodes.isEmpty()) return result("")

        val routingScope = model.routingScope
        val mainName = model.nameAllocator.allocate("PROXY")
        val childProxies = groups.values
            .flatMap { (it["proxies"] as? List<*>).orEmpty() + listOfNotNull(it["fallback"]) }
            .mapTo(mutableSetOf()) { it.toString() }
        val firstScope = model.scopes.firstOrNull()
        val firstTarget = firstScope?.defaultTarget
        val balancerMembers = model.balancerGroups.flatMap { groupName ->
            (groups[groupName]?.get("proxies") as? List<*>).orEmpty().map { it.toString() }
        }.toSet()
        val balancedNodes = (balancerMembers + model.balancerGroups).flatMap(model::leafNodes).toSet()

        fun isBalancedTarget(target: String): Boolean {
            if (target in model.balancerGroups) return false
            if (target in balancerMembers || target in balancedNodes) return true
            val leaves = model.leafNodes(target)
            return leaves.isNotEmpty() && leaves.all { it in balancedNodes }
        }

        val defaultTarget = firstTarget?.takeIf {
            model.scopes.size == 1 && model.exists(it) && !isBalancedTarget(it)
        }
        val mainMembers = (
            listOfNotNull(defaultTarget) +
                groups.values.map { it["name"].toString() }.filterNot(::isBalancedTarget) +
                nodes.keys.filterNot { it in childProxies || it in balancedNodes }
            ).distinct()
        groups[mainName] = linkedMapOf("name" to mainName, "type" to "select", "proxies" to mainMembers)

        // Only materialize DNS for a rule in the winning routing scope. At this point
        // selectors, fallback and chains are final, and DNS cannot become a server.
        val dnsTargets = mutableMapOf<String, String>()
        val rules = linkedSetOf<String>()
        for (scope in model.scopes) {
            val routing = scope.item.obj("routing")
            val sourceRules = routing.array("rules")
            if (scope !== routingScope && sourceRules.isNotEmpty()) continue
            val asIs = routing["domainStrategy"]?.let(XraySourceFields::asIs) ?: true
            sourceRules.forEachIndexed { index, element ->
                val path = "configs[${scope.index}].routing.rules[$index]"
                val rule = element as? JsonObject
                val balancer = rule?.text("balancerTag")?.takeIf { it.isNotBlank() }
                val outbound = rule?.text("outboundTag")?.takeIf { it.isNotBlank() }
                val dnsIndex = scope.dnsOutbounds[outbound]
                if (dnsIndex != null && outbound != null) {
                    if (balancer != null) throw NativeMappingRejected(path)
                    val name = dnsTargets.getOrPut(outbound) {
                        val policyPath = dnsPolicyPath(scope, dnsIndex)
                        issue(ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED, policyPath)
                        model.nameAllocator.allocate("DNS").also {
                            nodes[it] = linkedMapOf("name" to it, "type" to "dns")
                        }
                    }
                    val translated = XrayRouting.convert(rule, name, asIs) ?: throw NativeMappingRejected(XrayRouting.unsupportedPath(rule, path))
                    if ("ruleTag" in rule) issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.ruleTag")
                    rules.add(translated)
                    importedRules++
                    return@forEachIndexed
                }
                val target = balancer?.let { scope.balancerTargets[it] } ?: outbound?.let { scope.targets[it] }
                if (balancer != null && outbound != null &&
                    (outbound in scope.rejectedProofTags || balancer in scope.unavailableBalancers)) {
                    throw NativeMappingRejected(path)
                }
                // A reference can disappear directly, or when pruning its dialer chain or group.
                // Preserve exactly the original predicate and order, or refuse the document.
                val lostTarget = scope.rejectedProofTags.isNotEmpty() && (
                    (target != null && !model.exists(target)) || balancer in scope.unavailableBalancers ||
                        (balancer == null && outbound in scope.rejectedProofTags)
                    )
                if (rule != null && lostTarget) {
                    val guard = XrayRouting.convert(rule, "REJECT", asIs) ?: throw NativeMappingRejected(path)
                    rules.add(guard)
                    issue(ConversionIssueCode.BLOCKED_RULE, path)
                    return@forEachIndexed
                }
                if (rule == null || target == null || !model.exists(target)) {
                    issue(ConversionIssueCode.UNRESOLVED_REFERENCE, path)
                } else {
                    for (field in listOf("ruleTag", "domainMatcher")) {
                        if (field in rule) issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.$field")
                    }
                    val translated = XrayRouting.convert(rule, target, asIs)
                    if (translated == null) issue(ConversionIssueCode.UNSUPPORTED_RULE, XrayRouting.unsupportedPath(rule, path))
                    else { rules.add(translated); importedRules++ }
                }
            }
            // IP rules already use no-resolve for AsIs. A malformed rules value, however,
            // must not look like an empty rule set just because array() returned an empty list.
            val rawRules = routing["rules"]
            if ("domainStrategy" in routing && (!asIs || "script" in routing ||
                    rawRules != null && rawRules !is JsonArray || sourceRules.any { it !is JsonObject })) {
                issue(ConversionIssueCode.UNSUPPORTED_FIELD, "configs[${scope.index}].routing.domainStrategy")
            }
            if (scope.item["dns"] != null) issue(ConversionIssueCode.UNSUPPORTED_FIELD, "configs[${scope.index}].dns")
        }
        if (rules.none { it.startsWith("MATCH,") }) rules.add("MATCH,$mainName")
        val output = linkedMapOf<String, Any>(
            "proxies" to nodes.values.toList(),
            "proxy-groups" to (listOf(groups.getValue(mainName)) + groups.filterKeys { it != mainName }.values),
            "rules" to rules.toList()
        )
        if (model.observatories.isNotEmpty()) output["xray-observatories"] = model.observatories
        org.mihomet.app.core.capabilities.CoreRequirements.apply(output)
        val yaml = MihomoYamlEmitter.emit(output)
        return result(yaml)
    }

    /** Only the route is portable. Never turn an explicit block or upstream override into a lookup. */
    private fun dnsPolicyPath(scope: XrayConfigScope, index: Int): String {
        val ob = scope.outbounds[index] as JsonObject
        val path = "configs[${scope.index}].outbounds[$index]"
        if (ob.keys.any { it !in setOf("protocol", "tag", "settings") }) throw NativeMappingRejected(path)
        val settings = ob["settings"]?.takeUnless { it is JsonNull } ?: return path
        if (settings !is JsonObject) throw NativeMappingRejected("$path.settings")
        val legacy = settings["nonIPQuery"]?.takeUnless { it is JsonNull }
        for ((key, value) in settings) {
            when (key) {
                "nonIPQuery" -> if (legacy != null && legacy != JsonPrimitive("skip")) {
                    throw NativeMappingRejected("$path.settings.nonIPQuery")
                }
                // In Xray even an empty blockTypes enables legacy REFUSED, whereas rules: []
                // keeps the default policy and cannot be mixed with a non-null legacy field.
                "blockTypes" -> if (value !is JsonNull) throw NativeMappingRejected("$path.settings.blockTypes")
                "rules" -> if (value !is JsonNull && (legacy != null || value !is JsonArray || value.isNotEmpty())) {
                    throw NativeMappingRejected("$path.settings.rules")
                }
                "userLevel" -> if (value != JsonPrimitive(0)) throw NativeMappingRejected("$path.settings.userLevel")
                "address", "port", "network", "rewriteAddress", "rewritePort", "rewriteNetwork" ->
                    throw NativeMappingRejected("$path.settings.$key")
                else -> throw NativeMappingRejected("$path.settings")
            }
        }
        return if (legacy != null) "$path.settings.nonIPQuery" else path
    }
}
