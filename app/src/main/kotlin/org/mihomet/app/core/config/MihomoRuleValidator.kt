package org.mihomet.app.core.config

/** Validates native Mihomo rule syntax, targets, sub-rules and rule-set references. */
internal object MihomoRuleValidator {
    private val ipTypes = setOf("XRAY-GEOIP", "XRAY-NOT-GEOIP", "XRAY-IP-CIDR", "XRAY-IP-CIDR6")
    private val ruleTypes = setOf(
        "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX", "DOMAIN-WILDCARD", "GEOSITE", "GEOIP",
        "SRC-GEOIP", "IP-ASN", "SRC-IP-ASN", "IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR", "IP-SUFFIX",
        "SRC-IP-SUFFIX", "SRC-PORT", "DST-PORT", "IN-PORT", "DSCP", "PROCESS-NAME", "PROCESS-PATH",
        "PROCESS-NAME-REGEX", "PROCESS-PATH-REGEX", "PROCESS-NAME-WILDCARD", "PROCESS-PATH-WILDCARD",
        "XRAY-SCOPE", "XRAY-PROTOCOL", "NETWORK", "UID", "IN-TYPE", "IN-USER", "IN-NAME", "REMATCH-NAME", "SUB-RULE", "AND", "OR",
        "NOT", "RULE-SET", "MATCH"
    ) + ipTypes

    fun valid(rule: String, targets: Set<String>, root: Map<*, *>): Boolean {
        val fields = rule.split(',').map(String::trim)
        val type = fields.firstOrNull()
        if (type !in ruleTypes || fields.size < if (type == "MATCH") 2 else 3) return false
        if (type in ipTypes && (fields[1].isEmpty() || fields.size != 3 &&
                (fields.size != 4 || fields.last() != "no-resolve"))) return false
        if (type == "XRAY-PROTOCOL" && (fields.size != 3 || fields[1] != "bittorrent")) return false
        if (type == "XRAY-SCOPE") {
            if (fields.size != 3 || fields.last() != "REJECT") return false
            val group = (root["proxy-groups"] as? List<*>)?.filterIsInstance<Map<*, *>>()
                ?.singleOrNull { it["name"] == fields[1] && it["type"] == "select" } ?: return false
            val members = group["proxies"] as? List<*> ?: return false
            val branches = root["sub-rules"] as? Map<*, *> ?: return false
            return branches.size in 1..256 && branches.all { (name, rules) ->
                name in members && (rules as? List<*>)?.lastOrNull() == "MATCH,$name"
            }
        }
        if (type == "SUB-RULE") return target(rule) in (root["sub-rules"] as? Map<*, *>).orEmpty()
        if (target(rule) !in targets) return false
        if (type == "RULE-SET" && fields[1] !in (root["rule-providers"] as? Map<*, *>).orEmpty()) return false
        return true
    }

    fun target(rule: String): String = rule.split(',').dropLastWhile {
        it.trim() in setOf("no-resolve", "src", "dst")
    }.lastOrNull().orEmpty().trim()
}
