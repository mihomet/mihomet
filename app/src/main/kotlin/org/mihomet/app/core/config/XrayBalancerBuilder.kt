package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.mihomet.app.core.CoreConstants

/** Maps one Xray balancer and its selector prefixes into a native proxy group. */
internal object XrayBalancerBuilder {
    fun collect(
        scope: XrayConfigScope,
        groups: MutableMap<String, MutableMap<String, Any>>,
        balancerGroups: MutableSet<String>,
        allocateName: (String) -> String,
        exists: (String) -> Boolean,
        issue: (ConversionIssueCode, String) -> Unit
    ) {
        scope.balancers.forEachIndexed { index, balancer ->
            val path = "configs[${scope.index}].routing.balancers[$index]"
            val selectors = balancer.array("selector").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (balancer.obj("strategy").text("type") == "leastLoad" && XrayNativeBalancer.enabled(scope)) return@forEachIndexed
            val lostMember = scope.rejectedProofTags.any { tag -> selectors.any(tag::startsWith) }
            if (lostMember) issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "$path.selector")
            val members = scope.members.filterKeys { tag -> selectors.any(tag::startsWith) }.values.flatten().distinct()
            val fallbackTag = balancer.text("fallbackTag")
            val fallback = scope.targets[fallbackTag]
            if (fallbackTag.isNotBlank()) {
                if (fallback != null && exists(fallback)) {
                    if (!lostMember || members.isNotEmpty()) issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.fallbackTag")
                } else if (members.isNotEmpty()) {
                    issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "$path.fallbackTag")
                }
            }
            val selected = members.ifEmpty { if (fallback != null && exists(fallback)) listOf(fallback) else emptyList() }
            if (selected.isEmpty()) {
                if (lostMember || fallbackTag in scope.rejectedProofTags) scope.unavailableBalancers.add(balancer.text("tag"))
                issue(ConversionIssueCode.UNRESOLVED_REFERENCE, path)
                return@forEachIndexed
            }

            val strategyObject = balancer.obj("strategy")
            val strategy = strategyObject.text("type").ifBlank { "random" }
            if (strategy !in setOf("leastPing", "leastLoad", "random", "roundRobin")) {
                issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.strategy")
                return@forEachIndexed
            }
            val tag = balancer.text("tag").ifBlank { "balancer-${index + 1}" }
            val groupName = allocateName(
                scope.item.text("remarks").takeIf { scope.balancers.size == 1 }.orEmpty().ifBlank { tag }
            )
            val observatory = scope.item.obj("burstObservatory").ifEmpty { scope.item.obj("observatory") }
            val ping = observatory.obj("pingConfig")
            val usesLoadBalance = strategy == "random" || strategy == "roundRobin"
            val group = linkedMapOf<String, Any>(
                "name" to groupName,
                "type" to if (usesLoadBalance) "load-balance" else "url-test",
                "proxies" to selected,
                "url" to ping.text("destination").ifBlank {
                    observatory.text("probeURL").ifBlank { CoreConstants.AUTO_PROBE_URL }
                },
                "interval" to ConverterSupport.parseSeconds(
                    ping.text("interval").ifBlank { observatory.text("probeInterval") },
                    300
                ).coerceAtLeast(1)
            )
            if (usesLoadBalance) group["strategy"] = "round-robin"
            else group["tolerance"] = if (strategy == "leastPing") 0 else 50
            if (strategy == "random" || strategy == "leastLoad") {
                issue(ConversionIssueCode.BALANCER_APPROXIMATION, "$path.strategy")
            }

            val rawSettings = strategyObject["settings"]
            val settings = rawSettings as? JsonObject
            if (rawSettings != null && settings == null) {
                issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.strategy.settings")
            } else {
                settings?.keys?.forEach { key ->
                    issue(
                        ConversionIssueCode.UNSUPPORTED_FIELD,
                        "$path.strategy.settings.${XraySourceFields.safeName(key)}"
                    )
                }
            }
            groups[groupName] = group
            balancerGroups.add(groupName)
            scope.balancerTargets[tag] = groupName
        }
    }
}
