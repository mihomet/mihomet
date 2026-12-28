package org.mihomet.app.core.config

import kotlinx.serialization.json.*

private val xrayServiceProtocols = setOf("freedom", "blackhole", "dns", "dokodemo-door", "api")

/** Builds nodes, aliases, balancers and resolves reference edges. */
internal class XrayGraphBuilder(private val scopes: List<XrayConfigScope>, invalidConfigs: List<Int>) {
    private val nodes = linkedMapOf<String, MutableMap<String, Any>>()
    private val nodeSignatures = mutableMapOf<String, Map<String, Any>>()
    private val observatories = linkedMapOf<String, Any>()
    private val groups = linkedMapOf<String, MutableMap<String, Any>>()
    private val nameAllocator = XrayNameAllocator()
    private val equivalent = hashMapOf<Map<String, Any>, String>()
    private val duplicateAliases = mutableMapOf<Pair<String, String>, String>()
    private val balancerGroups = mutableSetOf<String>()
    private val chains = mutableListOf<Triple<XrayConfigScope, String, String>>()
    private val issues = invalidConfigs.map { ConversionIssue(ConversionIssueCode.INVALID_NODE, "configs[$it]") }.toMutableList()
    private var sourceNodes = invalidConfigs.size
    private var duplicates = 0
    private var sourceRules = 0
    private var alternativeRules = 0

    private fun issue(code: ConversionIssueCode, path: String) {
        issues.add(ConversionIssue(code, path))
    }

    // A rejected document imports nothing. Keep the source counts and the concrete node loss.
    fun refusalReport(path: String): ConversionReport = ConversionReport(
        format = "xray",
        sourceNodes = sourceNodes,
        sourceRules = sourceRules,
        alternativeRules = alternativeRules,
        issues = (issues + ConversionIssue(ConversionIssueCode.NATIVE_CONTRACT_REJECTED, path)).distinct()
    )

    fun build(): XrayGraphModel {
        val routingScope = scopes.maxWithOrNull(compareBy<XrayConfigScope> { it.balancers.isNotEmpty() }
            .thenBy { it.item.obj("routing").array("rules").size })
        sourceRules = routingScope?.item?.obj("routing")?.array("rules")?.size ?: 0
        scopes.filter { it.item.array("inbounds").isNotEmpty() }
            .forEach {
                val code = if (org.mihomet.app.BuildConfig.LOCAL_AUTH && isLocalProxySet(it.item)) {
                    ConversionIssueCode.LOCAL_PROXY_OVERRIDE
                } else ConversionIssueCode.UNSUPPORTED_FIELD
                issue(code, "configs[${it.index}].inbounds")
            }
        alternativeRules = scopes.filter { it !== routingScope }
            .sumOf { it.item.obj("routing").array("rules").size }
        scopes.filter { it !== routingScope && it.item.obj("routing").array("rules").isNotEmpty() }
            .forEach { issue(ConversionIssueCode.ALTERNATIVE_RULES_NOT_MERGED, "configs[${it.index}].routing") }

        // Prefer individual Happ remarks when a separate balancer config repeats the same nodes.
        scopes.sortedBy { it.balancers.isNotEmpty() }.forEach { collectNodes(it, it === routingScope) }
        scopes.forEach(::collectBalancers)
        removeBrokenDependencies()
        if (observatories.size > 4 || scopes.sumOf { it.reservedRequests } > 8192 || scopes.sumOf { it.reservedSamples } > 65536 || balancerGroups.size > 32) {
            throw NativeMappingRejected("observatory")
        }

        return XrayGraphModel(
            scopes = scopes,
            nodes = nodes,
            nodeSignatures = nodeSignatures,
            groups = groups,
            balancerGroups = balancerGroups,
            observatories = observatories,
            issues = issues,
            sourceNodes = sourceNodes,
            duplicates = duplicates,
            sourceRules = sourceRules,
            alternativeRules = alternativeRules,
            routingScope = routingScope,
            nameAllocator = nameAllocator
        )
    }

    private fun collectNodes(scope: XrayConfigScope, activeRules: Boolean) {
        fun allocateNode(label: String): String = nameAllocator.allocate(label, if (XrayNativeBalancer.enabled(scope)) 256 else Int.MAX_VALUE)
        val real = scope.outbounds.filter { (it as? JsonObject)?.text("protocol")?.lowercase() !in xrayServiceProtocols }
        scope.outbounds.forEachIndexed { index, element ->
            val path = "configs[${scope.index}].outbounds[$index]"
            val ob = element as? JsonObject
            if (ob == null) {
                sourceNodes++
                issue(ConversionIssueCode.INVALID_NODE, path)
                return@forEachIndexed
            }
            val tag = ob.text("tag")
            if (ob.text("protocol").lowercase() in xrayServiceProtocols) {
                ob["mux"]?.let { XraySourceFields.auditMux(it, "$path.mux", ::issue) }
            }
            when (ob.text("protocol").lowercase()) {
                "dns" -> {
                    if (index == 0 || tag.isBlank() || (ob["tag"] as? JsonPrimitive)?.isString != true ||
                        scope.dnsOutbounds.put(tag, index) != null) {
                        throw NativeMappingRejected("$path.tag")
                    }
                    return@forEachIndexed
                }
                "freedom" -> {
                    val settings = ob.obj("settings")
                    val useIp = XraySourceFields.strategy(settings["domainStrategy"], routing = false) == "UseIP" &&
                        "targetStrategy" !in settings && "targetStrategy" !in ob && "sockopt" !in ob.obj("streamSettings")
                    // Do not claim support for a direct target in an inactive routing scope.
                    val native = useIp && activeRules && org.mihomet.app.BuildConfig.XRAY_USE_IP
                    val subject = XrayNativeBalancer.enabled(scope)
                    val target = if (subject || native) {
                        val name = allocateNode(tag.ifBlank { "freedom" })
                        nodes[name] = linkedMapOf<String, Any>("name" to name, "type" to "direct").apply {
                            if (native) put("xray-use-ip", true)
                        }
                        if (subject) {
                            sourceNodes++
                            nodeSignatures[name] = mapOf("scope" to scope.index, "tag" to tag)
                            scope.members[tag] = listOf(name)
                        }
                        name
                    } else "DIRECT"
                    scope.registerTarget(index, tag, target)
                    if (useIp && !native) {
                        val field = "$path.settings.domainStrategy"
                        issue(ConversionIssueCode.DIRECT_DNS_APPROXIMATION, field)
                        if (!activeRules && tag.isNotBlank() && target == "DIRECT" && org.mihomet.app.BuildConfig.XRAY_USE_IP) {
                            scope.pendingUseIp[tag] = field
                        }
                    }
                    settings.filterNot { (key, value) ->
                        key == "domainStrategy" && (useIp || XraySourceFields.asIs(value)) ||
                            key == "userLevel" && (value as? JsonPrimitive)?.intOrNull == 0
                    }.keys.forEach { issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.settings.${XraySourceFields.safeName(it)}") }
                    return@forEachIndexed
                }
                "blackhole" -> {
                    val target = if (XrayNativeBalancer.enabled(scope)) {
                        sourceNodes++
                        val name = allocateNode(tag)
                        nodes[name] = linkedMapOf("name" to name, "type" to "reject")
                        nodeSignatures[name] = mapOf("scope" to scope.index, "tag" to tag)
                        scope.members[tag] = listOf(name)
                        name
                    } else "REJECT"
                    scope.registerTarget(index, tag, target)
                    if (ob.obj("settings").obj("response").text("type").let { it.isNotBlank() && it != "none" }) {
                        issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.settings.response")
                    }
                    return@forEachIndexed
                }
                in xrayServiceProtocols -> return@forEachIndexed
            }
            val names = mutableListOf<String>()
            val label = if (real.size == 1) scope.item.text("remarks").ifBlank { tag } else tag
            val expanded = XrayOutboundExpander.expand(ob)
            var variants = 0
            expanded.forEachIndexed { variant, settings ->
                variants++
                sourceNodes++
                val variantPath = "$path.settings[$variant]"
                if (settings == null) {
                    issue(ConversionIssueCode.INVALID_NODE, variantPath)
                    return@forEachIndexed
                }
                val map = try {
                    XrayNodeConverter.convert(ob, settings, label, variantPath, ::issue)
                } catch (error: InvalidRealityProof) {
                    issue(ConversionIssueCode.INVALID_NODE, "$path.${error.path}")
                    if (tag.isNotBlank()) scope.rejectedProofTags.add(tag)
                    null
                } ?: return@forEachIndexed
                val chain = map["dialer-proxy"] as? String
                val key = map.filterKeys { it != "name" } + (if (XrayNativeBalancer.enabled(scope)) mapOf("subject-scope" to scope.index, "subject-index" to index, "variant" to variant) else emptyMap()) + if (chain != null) mapOf("scope" to scope.index) else emptyMap()
                val existing = equivalent[key]
                if (existing != null) {
                    duplicates++
                    val existingName = nodes[existing]?.get("name")?.toString()
                    if (scope.isBalancerMember(tag)) {
                        // Keep balancer tag identities separate from named profile copies.
                        val balancerNode = allocateNode(label.ifBlank { "Node ${scope.index + 1}.${index + 1}" })
                        nodes[balancerNode] = map.toMutableMap().apply { this["name"] = balancerNode }
                        nodeSignatures[balancerNode] = key
                        names.add(balancerNode)
                        if (chain != null) chains.add(Triple(scope, balancerNode, chain))
                    } else if (label.isNotBlank() && label != existingName) {
                        val alias = duplicateAliases.getOrPut(existing to label) {
                            val aliasName = allocateNode(label)
                            nodes[aliasName] = map.toMutableMap().apply { this["name"] = aliasName }
                            nodeSignatures[aliasName] = key
                            if (chain != null) chains.add(Triple(scope, aliasName, chain))
                            aliasName
                        }
                        names.add(alias)
                    } else {
                        names.add(existing)
                    }
                }
                else {
                    val nodeName = allocateNode(label.ifBlank { "Node ${scope.index + 1}.${index + 1}" })
                    map["name"] = nodeName
                    nodes[nodeName] = map
                    nodeSignatures[nodeName] = key
                    equivalent[key] = nodeName
                    names.add(nodeName)
                    if (chain != null) chains.add(Triple(scope, nodeName, chain))
                }
            }
            if (variants == 0) {
                sourceNodes++
                issue(ConversionIssueCode.INVALID_NODE, "$path.settings")
            }
            if (names.isEmpty()) return@forEachIndexed
            scope.members[tag] = names.distinct()
            val target = if (names.distinct().size == 1) names.first() else {
                val groupName = nameAllocator.allocate(tag.ifBlank { label })
                groups[groupName] = linkedMapOf("name" to groupName, "type" to "select", "proxies" to names.distinct())
                groupName
            }
            scope.registerTarget(index, tag, target)
        }
    }

    private fun collectBalancers(scope: XrayConfigScope) {
        if (scope.dnsOutbounds.isNotEmpty()) {
            val seen = mutableSetOf<String>()
            for (element in scope.outbounds) {
                val tag = (element as? JsonObject)?.text("tag") ?: continue
                if (tag in scope.dnsOutbounds && !seen.add(tag)) {
                    throw NativeMappingRejected("configs[${scope.index}].outbounds.tag")
                }
            }
            scope.balancers.forEachIndexed { index, balancer ->
                val path = "configs[${scope.index}].routing.balancers[$index]"
                if (balancer.text("fallbackTag") in scope.dnsOutbounds) throw NativeMappingRejected("$path.fallbackTag")
                // Check the original prefixes, not just the intersection with observed nodes.
                val selectsDns = balancer.array("selector").filterIsInstance<JsonPrimitive>().any { prefix ->
                    scope.dnsOutbounds.keys.any { it.startsWith(prefix.content) }
                }
                if (selectsDns) throw NativeMappingRejected("$path.selector")
            }
        }
        // Never resolve a rejected tag to another outbound with the same name.
        if (scope.rejectedProofTags.any { it in scope.targets }) {
            throw NativeMappingRejected("configs[${scope.index}].outbounds.tag")
        }
        XrayNativeBalancer.collect(scope, nodes, groups, observatories, balancerGroups, ::issue) { nameAllocator.allocate(it) }
        XrayBalancerBuilder.collect(
            scope = scope,
            groups = groups,
            balancerGroups = balancerGroups,
            allocateName = { nameAllocator.allocate(it) },
            exists = ::exists,
            issue = ::issue
        )
    }

    private fun exists(target: String): Boolean =
        target == "DIRECT" || target == "REJECT" || target in nodes || target in groups

    private fun removeBrokenDependencies() {
        XrayReferenceResolver.resolve(nodes, groups, chains, observatories, ::issue)
    }
}
