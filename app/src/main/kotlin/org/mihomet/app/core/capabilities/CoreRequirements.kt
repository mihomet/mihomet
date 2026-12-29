package org.mihomet.app.core.capabilities

import org.mihomet.app.core.config.ConverterSupport
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.nodes.*
import org.yaml.snakeyaml.reader.StreamReader
import org.yaml.snakeyaml.scanner.ScannerImpl
import org.yaml.snakeyaml.tokens.KeyToken
import org.yaml.snakeyaml.tokens.ScalarToken
import org.yaml.snakeyaml.tokens.ValueToken
import java.io.StringReader

/** Storage is offline: retain requested semantics; executable admission happens on every use. */
internal object CoreRequirements {
    private val critical = setOf("required-capabilities", "xray-observatories")
    private val featureKeys = setOf("xray-local", "auth-associate", "auth-http-port", "allow-original-dns", "xray-local-skip", "xray-timeout-ms", "xray-skip-fallback", "xray-ipv4-only", "xray-scopes", "xray-use-ip", "xray-default-index", "required-capabilities", "xray-observatories", "least-load", "mldsa65-verify", "spider-path", "xray-mux", "xray-fragment", "xray-keep-alive", "xray-heartbeat")

    private fun isFeatureKey(key: String?) = key in featureKeys || DnsNonIpPolicy.matches(key) || DnsNonIpPolicy.matchesCapture(key)

    private fun isLeastLoad(key: String?, value: Node): Boolean =
        key == "least-load" || key == "strategy" && (value as? ScalarNode)?.value == "least-load"

    fun containsFeatureFields(yaml: String): Boolean {
        val root = runCatching { ConverterSupport.newYaml().compose(StringReader(yaml)) }.getOrNull()
        if (root == null) return containsFeatureKeyToken(yaml)
        val seen = mutableSetOf<Node>()
        fun visit(node: Node): Boolean {
            if (!seen.add(node)) return false
            return when (node) {
                is MappingNode -> node.value.any {
                    val key = (it.keyNode as? ScalarNode)?.value
                    isFeatureKey(key) || isLeastLoad(key, it.valueNode) || visit(it.valueNode)
                }
                is SequenceNode -> node.value.any(::visit)
                else -> false
            }
        }
        return visit(root)
    }

    /** Scanner tokens preserve key/value roles and ignore comments and quoted scalar contents. */
    private fun containsFeatureKeyToken(yaml: String): Boolean {
        var expectsKey = false
        var strategy = false
        return try {
            val scanner = ScannerImpl(StreamReader(yaml), LoaderOptions())
            while (scanner.checkToken()) {
                when (val token = scanner.getToken()) {
                    is KeyToken -> { expectsKey = true; strategy = false }
                    is ScalarToken -> {
                        if (expectsKey && isFeatureKey(token.value) || strategy && token.value == "least-load") return true
                        strategy = expectsKey && token.value == "strategy"
                        expectsKey = false
                    }
                    is ValueToken -> expectsKey = false
                    else -> strategy = false
                }
            }
            false
        } catch (_: org.yaml.snakeyaml.error.YAMLException) {
            false
        }
    }

    fun read(yaml: String): Map<String, Long> = try {
        val root = ConverterSupport.newYaml().compose(StringReader(yaml)) as? MappingNode
            ?: CoreCapabilities.refuse()
        val result = linkedMapOf<String, Long>()
        fun requirements(node: Node) {
            require(node is SequenceNode && node.anchor == null && node.value.size <= 32)
            node.value.forEach { entry ->
                require(entry is MappingNode && entry.anchor == null && entry.value.size == 2)
                val fields = linkedMapOf<String, ScalarNode>()
                entry.value.forEach { tuple ->
                    val key = tuple.keyNode as? ScalarNode ?: CoreCapabilities.refuse()
                    val value = tuple.valueNode as? ScalarNode ?: CoreCapabilities.refuse()
                    require(key.tag == Tag.STR && key.anchor == null && value.anchor == null)
                    require(key.value in setOf("id", "revision") && fields.put(key.value, value) == null)
                }
                val id = fields["id"] ?: CoreCapabilities.refuse()
                val revision = fields["revision"] ?: CoreCapabilities.refuse()
                require(id.tag == Tag.STR && id.value.length in 1..96 && CoreCapabilities.idPattern.matches(id.value))
                require(revision.tag == Tag.INT && revision.value.matches(Regex("[1-9][0-9]*")))
                val number = revision.value.toLong()
                require(number in 1..4294967295L && id.value in CoreCapabilities.supported && number == 1L)
                require(result.put(id.value, number) == null)
            }
        }
        fun strict(node: Node, depth: Int, visited: MutableSet<Node>, budget: IntArray) {
            require(depth <= 10 && --budget[0] >= 0 && node.anchor == null && visited.add(node))
            when (node) {
                is MappingNode -> {
                    require(node.value.size <= 64)
                    val keys = mutableSetOf<String>()
                    node.value.forEach { tuple ->
                        val key = tuple.keyNode as? ScalarNode ?: CoreCapabilities.refuse()
                        require(key.tag == Tag.STR && key.anchor == null && keys.add(key.value))
                        strict(tuple.valueNode, depth + 1, visited, budget)
                    }
                }
                is SequenceNode -> { require(node.value.size <= 256); node.value.forEach { strict(it, depth + 1, visited, budget) } }
                is ScalarNode -> require(node.tag != Tag.NULL)
                else -> CoreCapabilities.refuse()
            }
        }
        fun rootFields(map: MappingNode, depth: Int = 0): Map<String, Node> {
            require(depth <= 8)
            val keys = mutableSetOf<String>()
            val inherited = linkedMapOf<String, Node>()
            val direct = linkedMapOf<String, Node>()
            map.value.forEach { tuple ->
                val key = tuple.keyNode as? ScalarNode ?: CoreCapabilities.refuse()
                require(keys.add(key.value))
                if (key.tag == Tag.MERGE) {
                    val merges = when (val merged = tuple.valueNode) {
                        is MappingNode -> listOf(merged)
                        is SequenceNode -> merged.value.map { it as MappingNode }
                        else -> CoreCapabilities.refuse()
                    }
                    merges.forEach { source -> rootFields(source, depth + 1).forEach { (name, node) -> inherited.putIfAbsent(name, node) } }
                } else direct[key.value] = tuple.valueNode
            }
            return inherited + direct
        }
        val effective = rootFields(root)
        effective["required-capabilities"]?.let(::requirements)
        critical.forEach { key -> effective[key]?.let { strict(it, 0, mutableSetOf(), intArrayOf(8192)) } }
        fun featureNodes(node: Node, depth: Int, remaining: IntArray, staticProxy: Boolean = false) {
            require(depth <= 32 && --remaining[0] >= 0)
            when (node) {
                is MappingNode -> {
                    node.value.forEach { tuple ->
                        val key = tuple.keyNode as? ScalarNode
                        if (DnsNonIpPolicy.matchesCapture(key?.value)) {
                            val target = tuple.valueNode as? ScalarNode ?: CoreCapabilities.refuse()
                            require(node === root && key?.value == DnsNonIpPolicy.CAPTURE && key.tag == Tag.STR &&
                                key.anchor == null && target.tag == Tag.STR && target.anchor == null)
                        }
                    }
                    if (node.value.any { (it.keyNode as? ScalarNode)?.value == "xray-use-ip" }) {
                        require(staticProxy)
                        strict(node, 0, mutableSetOf(), intArrayOf(8192))
                    }
                    if (node.value.any { (it.keyNode as? ScalarNode)?.value in setOf("xray-mux", "xray-fragment", "xray-keep-alive", "xray-heartbeat") }) {
                        strict(node, 0, mutableSetOf(), intArrayOf(8192))
                    }
                    if (node.value.any { DnsNonIpPolicy.matches((it.keyNode as? ScalarNode)?.value) }) {
                        // Check the source before YAML construction can collapse duplicate options or aliases.
                        require(staticProxy && node.value.all {
                            val key = (it.keyNode as? ScalarNode)?.value
                            !DnsNonIpPolicy.matches(key) || key == DnsNonIpPolicy.KEY
                        })
                        strict(node, 0, mutableSetOf(), intArrayOf(8192))
                    } else if (node.value.any { isLeastLoad((it.keyNode as? ScalarNode)?.value, it.valueNode) }) {
                        // Include strategy, fallback and group options before duplicate keys can collapse.
                        strict(node, 0, mutableSetOf(), intArrayOf(8192))
                    } else node.value.forEach { tuple ->
                        val child = tuple.valueNode
                        if ((tuple.keyNode as? ScalarNode)?.value == "reality-opts" && child is MappingNode &&
                            rootFields(child).keys.any { it == "mldsa65-verify" || it == "spider-path" }) {
                            rootFields(node)
                            strict(child, 0, mutableSetOf(), intArrayOf(8192))
                        } else featureNodes(child, depth + 1, remaining)
                    }
                }
                is SequenceNode -> node.value.forEach {
                    featureNodes(it, depth + 1, remaining, depth == 1 && node === effective["proxies"])
                }
                else -> Unit
            }
        }
        featureNodes(root, 0, intArrayOf(200_000))
        result
    } catch (e: org.mihomet.app.core.AppException) { throw e }
      catch (_: Exception) { CoreCapabilities.refuse() }

    private val ipRule = Regex("""(?:^|[(])\s*XRAY-(?:IP-CIDR6?|(?:NOT-)?GEOIP)\s*,""", RegexOption.IGNORE_CASE)
    private val protocolRule = Regex("""(?:^|[(])\s*XRAY-PROTOCOL\s*,""")

    fun derive(root: Map<*, *>): Map<String, Long> {
        val required = linkedMapOf<String, Long>()
        fun feature(id: String) { required[id] = 1L }
        fun needs(pattern: Regex): Boolean {
            fun matches(rules: Any?) = (rules as? List<*>)?.any { it is String && pattern.containsMatchIn(it) } == true
            return matches(root["rules"]) || (root["sub-rules"] as? Map<*, *>)?.values?.any(::matches) == true
        }
        for (listener in (root["listeners"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()) {
            if (listener["auth-associate"] == true) feature(CoreCapabilities.LOCAL_AUTH)
            if (listener["allow-original-dns"] == true) feature(CoreCapabilities.LOCAL_DNS)
            if ("auth-http-port" in listener) feature(CoreCapabilities.LOCAL_SPLIT)
        }
        if ((root["sniffer"] as? Map<*, *>)?.containsKey("xray-local") == true) feature(CoreCapabilities.LOCAL_SNIFF)
        if (needs(protocolRule)) feature(CoreCapabilities.BITTORRENT)
        if (needs(Regex("""^\s*XRAY-SCOPE\s*,"""))) feature(CoreCapabilities.ROUTING_SCOPES)
        if (needs(ipRule)) feature(CoreCapabilities.ROUTING_IPS)
        if (RealityVerification.validateTree(
                root, onHeartbeat = { feature(CoreCapabilities.XRAY_WS_HEARTBEAT) },
                onKeepAlive = { feature(CoreCapabilities.XRAY_KEEP_ALIVE) },
                onFragment = { feature(CoreCapabilities.XRAY_FRAGMENT) },
                onMux = { feature(CoreCapabilities.XRAY_MUX) }, onSpiderPath = { feature(CoreCapabilities.SPIDER_PATH) }
            )) feature(CoreCapabilities.REALITY)
        (root["proxies"] as? List<*>)?.filterIsInstance<Map<*, *>>()?.forEach { proxy ->
            if ("xray-use-ip" in proxy) {
                requireFeature(proxy["type"] == "direct" && proxy["xray-use-ip"] == true)
                feature(CoreCapabilities.USE_IP)
            }
        }
        val resolver = root["dns"] as? Map<*, *>
        fun ordered(section: Map<*, *>) {
            val position = section["xray-default-index"] as? Int ?: CoreCapabilities.refuse()
            val policies = section["nameserver-policy"] as? Map<*, *> ?: CoreCapabilities.refuse()
            requireFeature(policies.size in 1..31 && position in 0..policies.size)
            val servers = section["nameserver"] as? List<*> ?: CoreCapabilities.refuse()
            requireFeature(servers.size in 1..(32 - policies.size) && "fallback" !in section)
            if ("xray-timeout-ms" in section) {
                val times = section["xray-timeout-ms"] as? List<*> ?: CoreCapabilities.refuse()
                requireFeature(times.size == servers.size + policies.size && times.all {
                    (it is Int || it is Long) && (it as Number).toLong() in 0L..4294967295L
                })
                feature(CoreCapabilities.DNS_TIMEOUT_MS)
            }
            if ("xray-skip-fallback" in section) {
                val flags = section["xray-skip-fallback"] as? List<*> ?: CoreCapabilities.refuse()
                requireFeature(flags.size == servers.size + policies.size && flags.all { it is Boolean })
                feature(CoreCapabilities.DNS_SKIP_FALLBACK)
            }
            feature(CoreCapabilities.DNS_ORDER)
        }
        if (resolver != null && ("xray-default-index" in resolver || "xray-skip-fallback" in resolver || "xray-timeout-ms" in resolver)) ordered(resolver)
        if (resolver != null && "xray-scopes" in resolver) {
            val branches = resolver["xray-scopes"] as? Map<*, *> ?: CoreCapabilities.refuse()
            requireFeature(branches.size in 1..64 && branches.keys == (root["sub-rules"] as? Map<*, *>)?.keys)
            requireFeature(CoreCapabilities.ROUTING_SCOPES in required)
            branches.values.forEach {
                val section = it as? Map<*, *> ?: CoreCapabilities.refuse()
                ordered(section)
                if ("hosts" in section || "xray-ipv4-only" in section) feature(CoreCapabilities.DNS_SCOPED_HOSTS)
            }
            if ("xray-ipv4-only" in resolver) feature(CoreCapabilities.DNS_SCOPED_HOSTS)
            feature(CoreCapabilities.DNS_SCOPES)
        }
        val dns = DnsNonIpPolicy.policies(root)
        if (dns.isNotEmpty()) feature(CoreCapabilities.DNS_NON_IP)
        if (DnsNonIpPolicy.capture(root, dns) != null) feature(CoreCapabilities.DNS_CAPTURE)
        if ("xray-observatories" in root) {
            feature(CoreCapabilities.FINITE)
            val declarations = root["xray-observatories"] as? Map<*, *> ?: CoreCapabilities.refuse()
            requireFeature(declarations.size in 1..4)
            if (declarations.values.any { it is Map<*, *> && "subject-map" in it }) feature(CoreCapabilities.SCOPED)
        }
        (root["proxy-groups"] as? List<*>)?.filterIsInstance<Map<*, *>>()?.forEach { group ->
            if (group["strategy"] == "least-load" || "least-load" in group) {
                requireFeature(group["strategy"] == "least-load" && group["type"] == "load-balance")
                val options = group["least-load"] as? Map<*, *> ?: CoreCapabilities.refuse()
                feature(if ("observatory" in options) CoreCapabilities.FINITE else CoreCapabilities.NATIVE)
            }
        }
        NativeFeatureValidation.validate(root)
        return required
    }

    fun apply(root: MutableMap<String, Any>, retained: Map<String, Long> = emptyMap()): Map<String, Long> {
        val explicit = root["required-capabilities"]
        val requirements = linkedMapOf<String, Long>().apply { putAll(retained) }
        if (explicit != null) {
            requireFeature(explicit is List<*> && explicit.size <= 32)
            (explicit as List<*>).forEach { value ->
                val entry = value as? Map<*, *> ?: CoreCapabilities.refuse()
                requireFeature(entry.keys == setOf("id", "revision"))
                val id = entry["id"] as? String ?: CoreCapabilities.refuse()
                val revision = entry["revision"]
                requireFeature(id in CoreCapabilities.supported && (revision is Int || revision is Long) && (revision as Number).toLong() == 1L)
                requirements[id] = 1L
            }
        } else if ("required-capabilities" in root) CoreCapabilities.refuse()
        requirements.putAll(derive(root))
        if (requirements.isNotEmpty()) root["required-capabilities"] = requirements.map { (id, revision) -> mapOf("id" to id, "revision" to revision) }
        return requirements
    }

    internal fun parseValidated(yaml: String): Pair<Map<*, *>, Map<String, Long>> = try {
        val explicit = read(yaml)
        val root = ConverterSupport.newYaml().load<Any>(yaml) as? Map<*, *> ?: CoreCapabilities.refuse()
        root to (explicit + derive(root))
    } catch (error: org.mihomet.app.core.AppException) { throw error }
      catch (_: Exception) { CoreCapabilities.refuse() }

    fun forYaml(yaml: String): Map<String, Long> = parseValidated(yaml).second

    private fun requireFeature(value: Boolean) { if (!value) CoreCapabilities.refuse() }
}
