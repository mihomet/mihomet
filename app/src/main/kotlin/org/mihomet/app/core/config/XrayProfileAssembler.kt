package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.mihomet.app.core.capabilities.DnsNonIpPolicy

/** Translates routing references and assembles the final Mihomo profile and safe report. */
internal object XrayProfileAssembler {
    fun assemble(
        model: XrayGraphModel,
        nativeBitTorrent: Boolean = org.mihomet.app.BuildConfig.XRAY_BITTORRENT
    ): ConversionOutcome {
        val nodes = model.nodes
        val groups = model.groups
        val issues = model.issues.toMutableList()
        val settings = mutableListOf<ConversionIssue>()
        var importedRules = 0
        var unmerged = model.alternativeRules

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
                settings = settings.distinct(),
                alternativeRules = unmerged
            )
            val warnings = report.issues.map { ConversionWarning.XrayLoss(it) }.toMutableList<ConversionWarning>()
            if (nodes.isEmpty()) warnings.add(ConversionWarning.NoNodesXray)
            val ports = if (yaml.isNotEmpty() && org.mihomet.app.BuildConfig.LOCAL_AUTH &&
                org.mihomet.app.BuildConfig.LOCAL_SPLIT
            ) LocalProxyPorts.common(model.scopes.map { it.item }) else null
            return ConversionOutcome(yaml, warnings, report, format = "xray", localPorts = ports)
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
                nodes.keys.filterNot { it in childProxies || it in balancedNodes || nodes[it]?.get("xray-use-ip") == true }
            ).distinct()
        groups[mainName] = linkedMapOf("name" to mainName, "type" to "select", "proxies" to mainMembers)

        // Only materialize DNS for a rule in the winning routing scope. At this point
        // selectors, fallback and chains are final, and DNS cannot become a server.
        val dnsTargets = mutableMapOf<String, String>()
        val resolvers = routingScope?.let { XrayResolverRoutes.read(it, model) }
        val selectedDns = routingScope?.item?.obj("dns")
        val hosts = XrayDnsHosts.read(selectedDns?.get("hosts")) {
            issue(ConversionIssueCode.UNSUPPORTED_FIELD, "configs[${routingScope?.index}].dns.hosts")
        }
        val strategy = XrayDnsStrategy.parse(selectedDns?.get("queryStrategy"))
        // Mihomo checks hosts before the DNS IPv6 switch. Never drop an IPv6-only record
        // and thereby cause an upstream lookup where Xray would give an empty answer.
        val ipv4Only = strategy == XrayDnsStrategy.IPV4 && hosts.values.all { ips -> ips.any { ':' !in it } }
        var capture: String? = null
        val rules = linkedSetOf<String>()
        val branchDns = linkedMapOf<String, XrayResolverRoutes>()
        val branches = linkedMapOf<String, List<String>>()
        // Resolve shared route-only services before processing any alternative, regardless of input order.
        for (scope in model.scopes.sortedBy { it !== routingScope }) {
            val routing = scope.item.obj("routing")
            val sourceRules = routing.array("rules")
            if (scope !== routingScope && sourceRules.isNotEmpty()) {
                val member = scope.defaultTarget
                if (capture == null && org.mihomet.app.BuildConfig.XRAY_ROUTING_SCOPES && member != null &&
                    member in mainMembers && member in model.nodeSignatures && branches.size < 256 &&
                    model.scopes.count { it.defaultTarget == member } == 1
                ) {
                    val tags = scope.outbounds.mapNotNull { (it as? JsonObject)?.text("tag") }.filter { it.isNotBlank() }
                    if (tags.distinct().size != tags.size) continue
                    val referenced = sourceRules.mapNotNull { (it as? JsonObject)?.text("outboundTag") }.toSet()
                    val direct = scope.pendingUseIp.keys.filter { it in referenced }.associateWith {
                        model.nameAllocator.allocate("UseIP")
                    }
                    val child = if ("dns" in scope.item || routingScope?.item?.containsKey("dns") == true) {
                        if (!org.mihomet.app.BuildConfig.XRAY_DNS_SCOPES || resolvers?.ordered != true ||
                            branchDns.size >= 64) continue
                        XrayResolverRoutes.read(scope, model, direct) { path ->
                            val code = ConversionIssueCode.ALTERNATIVE_RULES_NOT_MERGED
                            val index = issues.indexOf(ConversionIssue(code, "configs[${scope.index}].routing"))
                            if (index >= 0) issues[index] = ConversionIssue(code, path)
                        }?.takeIf { it.ordered } ?: continue
                    } else null
                    val shared = sharedDns(scope, routingScope, dnsTargets)
                    XrayScopeRules.translate(scope, member, nativeBitTorrent, child?.count ?: 0, direct + shared)?.let { branch ->
                        // Commit adapters only after the entire branch (including DNS routes) is usable.
                        for ((tag, name) in direct) {
                            nodes[name] = linkedMapOf("name" to name, "type" to "direct", "xray-use-ip" to true)
                            issues.remove(ConversionIssue(ConversionIssueCode.DIRECT_DNS_APPROXIMATION, scope.pendingUseIp.getValue(tag)))
                        }
                        for ((tag, adapter) in shared) {
                            if (nodes[adapter]?.get("xray-local-skip") == true && sourceRules.any {
                                    val rule = it as? JsonObject
                                    rule?.text("outboundTag") == tag && rule.text("port") != "53"
                                }) {
                                issue(ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED,
                                    "configs[${scope.index}].outbounds[${scope.dnsOutbounds.getValue(tag)}].settings.nonIPQuery")
                            }
                        }
                        if (child != null) branchDns[member] = child
                        branches[member] = branch
                        unmerged -= sourceRules.size
                        issues.remove(ConversionIssue(ConversionIssueCode.ALTERNATIVE_RULES_NOT_MERGED, "configs[${scope.index}].routing"))
                    }
                }
                continue
            }
            val routeStrategy = if ("domainStrategy" in routing)
                XraySourceFields.strategy(routing["domainStrategy"], routing = true) else "AsIs"
            val inbounds = XrayInboundRoutes(scope.item, nativeBitTorrent)
            val allIPs = org.mihomet.app.BuildConfig.XRAY_ROUTING_IPS &&
                (routeStrategy == "IPIfNonMatch" || routeStrategy == "IPOnDemand")
            val retry = linkedSetOf<String>()
            var resolves = false
            // Xray tries every rule without DNS first for IPIfNonMatch. Only destination
            // IP predicates can change on retry. Count the source rule exactly once.
            fun translate(rule: JsonObject, target: String): String? {
                val deferred = routeStrategy == "IPIfNonMatch"
                val first = XrayRouting.convert(rule, target, deferred || routeStrategy == "AsIs", inbounds, allIPs) ?: return null
                if ("ip" in rule && rule["ip"] != JsonArray(emptyList())) {
                    resolves = true
                    if (deferred) retry.add(XrayRouting.convert(rule, target, false, inbounds, allIPs) ?: return null)
                }
                return first
            }
            sourceRules.forEachIndexed { index, element ->
                val path = "configs[${scope.index}].routing.rules[$index]"
                if (scope === routingScope && resolvers != null && index < resolvers.count) {
                    importedRules++
                    return@forEachIndexed
                }
                val rule = element as? JsonObject
                val balancer = rule?.text("balancerTag")?.takeIf { it.isNotBlank() }
                val outbound = rule?.text("outboundTag")?.takeIf { it.isNotBlank() }
                val dnsIndex = scope.dnsOutbounds[outbound]
                if (dnsIndex != null && outbound != null) {
                    if (balancer != null) throw NativeMappingRejected(path)
                    val name = dnsTargets.getOrPut(outbound) {
                        val policy = dnsPolicy(scope, dnsIndex)
                        val localSkip = org.mihomet.app.BuildConfig.LOCAL_DNS && org.mihomet.app.BuildConfig.LOCAL_AUTH &&
                            policy.skip &&
                            scope.item.array("inbounds").isNotEmpty() && isLocalProxySet(scope.item) &&
                            sourceRules.filterIsInstance<JsonObject>().all {
                                it.text("outboundTag") != outbound || it.text("port") == "53"
                            }
                        when {
                            localSkip -> settings.add(ConversionIssue(ConversionIssueCode.LOCAL_DNS_CONSENT, policy.path))
                            policy.mode == null -> issue(ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED, policy.path)
                            else -> issue(ConversionIssueCode.DNS_POLICY_REQUIRED, policy.path)
                        }
                        model.nameAllocator.allocate("DNS").also {
                            val proxy = linkedMapOf<String, Any>("name" to it, "type" to "dns")
                            if (localSkip) proxy["xray-local-skip"] = true
                            if (policy.mode != null) proxy[DnsNonIpPolicy.KEY] = policy.mode
                            nodes[it] = proxy
                        }
                    }
                    val translated = translate(rule, name) ?: throw NativeMappingRejected(XrayRouting.unsupportedPath(rule, path))
                    if (DnsNonIpPolicy.KEY in nodes.getValue(name)) {
                        // Even a discarded earlier rule could have narrowed the original scope.
                        // A conditional DNS policy must never become a device-wide restriction.
                        if (index != 0 || rules.isNotEmpty() || translated != "DST-PORT,53,$name") {
                            throw NativeMappingRejected(path)
                        }
                        capture = name
                    }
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
                    val guard = translate(rule, "REJECT") ?: throw NativeMappingRejected(path)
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
                    val translated = translate(rule, target)
                    if (translated == null) issue(ConversionIssueCode.UNSUPPORTED_RULE, XrayRouting.unsupportedPath(rule, path))
                    else { rules.add(translated); importedRules++ }
                }
            }
            // IP rules already use no-resolve for AsIs. A malformed rules value, however,
            // must not look like an empty rule set just because array() returned an empty list.
            val rawRules = routing["rules"]
            rules.addAll(retry)
            if ("domainStrategy" in routing && (routeStrategy == null || "script" in routing ||
                    rawRules != null && rawRules !is JsonArray || sourceRules.any { it !is JsonObject })) {
                issue(ConversionIssueCode.UNSUPPORTED_FIELD, "configs[${scope.index}].routing.domainStrategy")
            } else if (resolves && !allIPs && routeStrategy != "AsIs") {
                issue(ConversionIssueCode.ROUTING_IP_APPROXIMATION, "configs[${scope.index}].routing.domainStrategy")
            }
            val dnsPath = "configs[${scope.index}].dns"
            if (scope === routingScope && !selectedDns.isNullOrEmpty()) {
                val remaining = selectedDns.keys.toMutableSet()
                remaining.remove("hosts")
                if (remaining.remove("queryStrategy") && !ipv4Only && strategy != XrayDnsStrategy.IP) {
                    issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$dnsPath.queryStrategy")
                }
                if (resolvers != null) {
                    if (!resolvers.ordered) issue(ConversionIssueCode.DNS_ROUTING_APPROXIMATION, "$dnsPath.servers")
                    remaining.remove("servers")
                }
                if (remaining.isNotEmpty()) issue(ConversionIssueCode.UNSUPPORTED_FIELD, dnsPath)
            } else if (scope.item["dns"] != null) issue(ConversionIssueCode.UNSUPPORTED_FIELD, dnsPath)
        }
        if (rules.none { it.startsWith("MATCH,") }) rules.add("MATCH,$mainName")
        val output = linkedMapOf<String, Any>(
            "proxies" to nodes.values.toList(),
            "proxy-groups" to (listOf(groups.getValue(mainName)) + groups.filterKeys { it != mainName }.values),
            "rules" to rules.toList()
        )
        if (org.mihomet.app.BuildConfig.LOCAL_SNIFF && org.mihomet.app.BuildConfig.LOCAL_AUTH) {
            XrayLocalSniff.profile(routingScope, model.scopes, branches.keys)?.let { output[XrayLocalSniff.KEY] = it }
        }
        if (XrayLocalSniff.KEY in output && org.mihomet.app.BuildConfig.LOCAL_SPLIT &&
            LocalProxyPorts.common(model.scopes.map { it.item }) != null
        ) {
            val managed = issues.filter { it.code == ConversionIssueCode.LOCAL_PROXY_OVERRIDE }
            settings.addAll(managed)
            issues.removeAll(managed.toSet())
        }
        if (branches.isNotEmpty()) {
            output["sub-rules"] = branches
            output["rules"] = listOf("XRAY-SCOPE,$mainName,REJECT") + rules
        }
        resolvers?.emit(output, branchDns)
        if (resolvers?.usesSystemDns == true || branchDns.values.any { it.usesSystemDns }) {
            settings.add(ConversionIssue(ConversionIssueCode.SYSTEM_DNS_CONSENT, "dns.servers"))
        }
        if (hosts.isNotEmpty() || ipv4Only) {
            val dns = (output["dns"] as? Map<*, *>).orEmpty().toMutableMap()
            if (hosts.isNotEmpty()) {
                output["hosts"] = if (ipv4Only) hosts.mapValues { (_, ips) -> ips.filterNot { ':' in it } } else hosts
                dns[XrayDnsHosts.MARKER] = true
            }
            if (ipv4Only) {
                if (branchDns.isNotEmpty() && org.mihomet.app.BuildConfig.XRAY_DNS_SCOPED_HOSTS) {
                    dns["xray-ipv4-only"] = true
                } else {
                    dns["ipv6"] = false
                    dns[XrayDnsStrategy.IPV4_MARKER] = true
                }
            }
            output["dns"] = dns
        }
        capture?.let { output[DnsNonIpPolicy.CAPTURE] = it }
        if (model.observatories.isNotEmpty()) output["xray-observatories"] = model.observatories
        org.mihomet.app.core.capabilities.CoreRequirements.apply(output)
        val yaml = MihomoYamlEmitter.emit(output)
        return result(yaml)
    }

    private data class DnsPolicy(val path: String, val mode: String? = null, val skip: Boolean = false)

    // A shared skip adapter keeps the primary substitution warning. Never alias a
    // rewrite, a conditional policy or a device-wide capture into a branch.
    private fun sharedDns(
        scope: XrayConfigScope,
        primary: XrayConfigScope?,
        targets: Map<String, String>
    ): Map<String, String> {
        if (primary == null || targets.isEmpty()) return emptyMap()
        fun skip(ob: JsonObject) = ob.obj("settings")["nonIPQuery"] == JsonPrimitive("skip")
        val adapter = targets.entries.firstOrNull { (tag, _) ->
            skip(primary.outbounds[primary.dnsOutbounds.getValue(tag)] as JsonObject)
        }?.value ?: return emptyMap()
        return buildMap {
            for ((tag, index) in scope.dnsOutbounds) {
                if (!skip(scope.outbounds[index] as JsonObject)) continue
                try {
                    if (dnsPolicy(scope, index).mode == null) put(tag, adapter)
                } catch (_: NativeMappingRejected) {
                    // A reference to this tag will reject the whole alternative.
                }
            }
        }
    }

    /** Xray's legacy defaults apply only when at least one of the two fields is non-null. */
    private fun dnsPolicy(scope: XrayConfigScope, index: Int): DnsPolicy {
        val ob = scope.outbounds[index] as JsonObject
        val path = "configs[${scope.index}].outbounds[$index]"
        if (ob.keys.any { it !in setOf("protocol", "tag", "settings") }) throw NativeMappingRejected(path)
        val settings = ob["settings"]?.takeUnless { it is JsonNull } ?: return DnsPolicy(path)
        if (settings !is JsonObject) throw NativeMappingRejected("$path.settings")
        val mode = settings["nonIPQuery"]?.takeUnless { it is JsonNull }
        val types = settings["blockTypes"]?.takeUnless { it is JsonNull }
        val legacy = mode != null || types != null
        for ((key, value) in settings) {
            when (key) {
                "nonIPQuery" -> if (mode != null && (mode !is JsonPrimitive || !mode.isString ||
                        mode.content !in setOf("", "reject", "drop", "skip"))) {
                    throw NativeMappingRejected("$path.settings.nonIPQuery")
                }
                "blockTypes" -> if (types != null && (types !is JsonArray || types.isNotEmpty())) {
                    throw NativeMappingRejected("$path.settings.blockTypes")
                }
                "rules" -> if (value !is JsonNull && (legacy || value !is JsonArray || value.isNotEmpty())) {
                    throw NativeMappingRejected("$path.settings.rules")
                }
                "userLevel" -> if (value != JsonPrimitive(0)) throw NativeMappingRejected("$path.settings.userLevel")
                "address", "port", "network", "rewriteAddress", "rewritePort", "rewriteNetwork" ->
                    throw NativeMappingRejected("$path.settings.$key")
                else -> throw NativeMappingRejected("$path.settings")
            }
        }
        if (!legacy) return DnsPolicy(path)
        val field = if (mode != null) "nonIPQuery" else "blockTypes"
        val policy = when (mode) {
            JsonPrimitive("skip") -> null
            JsonPrimitive("drop") -> "drop"
            else -> "reject" // Empty string or blockTypes: [] also means REFUSED, not NOERROR.
        }
        return DnsPolicy("$path.settings.$field", policy, skip = mode == JsonPrimitive("skip"))
    }
}
