package org.mihomet.app.core.config

/** Structural checks before persistence. Native -t remains the protocol-level authority. */
internal object MihomoProfileChecks {
    val builtins = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "GLOBAL", "COMPATIBLE", "dns-out")

    private val proxyTypes = setOf("ss", "ssr", "socks5", "http", "vmess", "vless", "snell", "trojan", "hysteria", "hysteria2", "wireguard", "tuic", "shadowquic", "gost-relay", "direct", "dns", "reject", "rematch", "ssh", "mieru", "anytls", "sudoku", "masque")
    fun validNode(node: Map<*, *>): Boolean {
        if (node["type"] !in proxyTypes) return false
        if ((node["name"] as? String).isNullOrBlank() || (node["type"] as? String).isNullOrBlank()) return false
        if (node["type"] in setOf("direct", "reject", "dns")) return true
        if (node["type"] == "wireguard" && (node["peers"] as? List<*>)?.isNotEmpty() == true) {
            return !(node["private-key"] as? String).isNullOrBlank() && (node["peers"] as List<*>).all {
                it is Map<*, *> && endpoint(it) && !(it["public-key"] as? String).isNullOrBlank()
            }
        }
        if (node["type"] == "rematch") return node["target-rematch-name"] is String || node["target-sub-rule"] is String
        if (node["type"] == "mieru" && !(node["port-range"] as? String).isNullOrBlank()) {
            return !(node["server"] as? String).isNullOrBlank() && !(node["username"] as? String).isNullOrBlank() &&
                !(node["password"] as? String).isNullOrBlank()
        }
        if (!endpoint(node)) return false
        if (node["type"] == "ss" && node["cipher"].toString().startsWith("2022-")) {
            val length = when (node["cipher"]) {
                "2022-blake3-aes-128-gcm" -> 16
                "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305" -> 32
                else -> return false
            }
            if (node["password"].toString().split(':').any { key ->
                runCatching { java.util.Base64.getDecoder().decode(key).size }.getOrNull() != length
            }) return false
        }
        if (node["type"] == "snell" && node["version"] != null && node["version"].toString().toIntOrNull() !in 1..5) return false
        val credentials = when (node["type"]) {
            "vless", "vmess" -> listOf("uuid")
            "ss" -> listOf("cipher", "password")
            "trojan", "anytls" -> listOf("password")
            "wireguard" -> listOf("private-key", "public-key")
            "snell" -> listOf("psk")
            else -> emptyList()
        }
        return credentials.all { !(node[it] as? String).isNullOrBlank() }
    }

    private fun endpoint(node: Map<*, *>): Boolean = !(node["server"] as? String).isNullOrBlank() &&
        node["port"].toString().toIntOrNull() in 1..65535

    private val groupTypes = setOf("select", "url-test", "fallback", "load-balance")
    fun validGroup(group: Map<*, *>): Boolean = !(group["name"] as? String).isNullOrBlank() &&
        group["type"] in groupTypes && listOf("proxies", "use").all { key ->
            group[key].let { it == null || it is List<*> && it.all { value -> value is String } }
        }

    private val ruleTypes = setOf("DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX", "DOMAIN-WILDCARD",
        "GEOSITE", "GEOIP", "SRC-GEOIP", "IP-ASN", "SRC-IP-ASN", "IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR",
        "IP-SUFFIX", "SRC-IP-SUFFIX", "SRC-PORT", "DST-PORT", "IN-PORT", "DSCP", "PROCESS-NAME", "PROCESS-PATH",
        "PROCESS-NAME-REGEX", "PROCESS-PATH-REGEX", "PROCESS-NAME-WILDCARD", "PROCESS-PATH-WILDCARD", "NETWORK",
        "UID", "IN-TYPE", "IN-USER", "IN-NAME", "REMATCH-NAME", "SUB-RULE", "AND", "OR", "NOT", "RULE-SET", "MATCH")
    fun validRule(rule: String, targets: Set<String>, root: Map<*, *>): Boolean {
        val fields = rule.split(',').map(String::trim)
        val type = fields.firstOrNull()
        if (type !in ruleTypes || fields.size < if (type == "MATCH") 2 else 3) return false
        if (type == "SUB-RULE") return ruleTarget(rule) in (root["sub-rules"] as? Map<*, *>).orEmpty()
        if (ruleTarget(rule) !in targets) return false
        if (type == "RULE-SET" && fields[1] !in (root["rule-providers"] as? Map<*, *>).orEmpty()) return false
        return true
    }

    fun valid(root: Map<*, *>): Boolean {
        val rawNodes = root["proxies"]
        if (rawNodes != null && rawNodes !is List<*>) return false
        val nodes = (rawNodes as? List<*>).orEmpty()
        if (nodes.any { it !is Map<*, *> || !validNode(it) }) return false
        val providers = root["proxy-providers"] as? Map<*, *>
        if (root["proxy-providers"] != null && providers == null) return false
        if (providers?.any { (key, value) -> key !is String || value !is Map<*, *> || value["type"] !in setOf("http", "file", "inline") } == true) return false
        val rawGroups = root["proxy-groups"]
        if (rawGroups != null && rawGroups !is List<*>) return false
        val groups = (rawGroups as? List<*>).orEmpty()
        if (groups.any { it !is Map<*, *> || !validGroup(it) }) return false
        val names = (nodes + groups).map { (it as Map<*, *>)["name"].toString() }
        if (names.size != names.toSet().size || names.any { it in builtins }) return false
        val edges = (nodes + groups).filterIsInstance<Map<*, *>>().associate { item ->
            item["name"].toString() to (listOfNotNull(item["dialer-proxy"] as? String) + (item["proxies"] as? List<*>).orEmpty().map(Any?::toString))
        }
        if (ConversionGraph.cycles(edges).isNotEmpty()) return false
        val targets = names.toSet() + builtins
        for (node in nodes.filterIsInstance<Map<*, *>>()) {
            if (node["dialer-proxy"].let { it != null && it !in targets }) return false
        }
        for (group in groups.filterIsInstance<Map<*, *>>()) {
            if ((group["proxies"] as? List<*>)?.any { it !in targets } == true) return false
            if ((group["use"] as? List<*>)?.any { it !in providers.orEmpty() } == true) return false
            if ((group["proxies"] as? List<*>).isNullOrEmpty() && (group["use"] as? List<*>).isNullOrEmpty() && group["include-all"] != true && group["include-all-proxies"] != true && group["include-all-providers"] != true) return false
        }
        val rules = root["rules"] as? List<*>
        if (root["rules"] != null && rules == null) return false
        if (rules?.any { it !is String || !validRule(it, targets, root) } == true) return false
        return nodes.isNotEmpty() || !providers.isNullOrEmpty() || !rules.isNullOrEmpty()
    }

    fun ruleTarget(rule: String): String = rule.split(',').dropLastWhile {
        it.trim() in setOf("no-resolve", "src", "dst")
    }.lastOrNull().orEmpty().trim()
}
