package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** A field rule is AND across fields, OR within each field's values. Never widen a partial rule. */
internal object XrayRouting {
    private val known = setOf("type", "outboundTag", "balancerTag", "ruleTag", "domainMatcher", "domain", "domains", "ip", "port", "sourcePort", "source", "sourceIP", "network", "user")
    private val unicodeCategories = setOf("L", "Lu", "Ll", "Lt", "Lm", "Lo", "M", "Mn", "Mc", "Me", "N", "Nd", "Nl", "No",
        "P", "Pc", "Pd", "Ps", "Pe", "Pi", "Pf", "Po", "S", "Sm", "Sc", "Sk", "So", "Z", "Zs", "Zl", "Zp", "C", "Cc", "Cf", "Cs", "Co", "Cn")

    fun convert(rule: JsonObject, target: String): String? {
        if ((rule["type"] as? JsonPrimitive)?.contentOrNull.let { it != null && it != "field" }) return null
        // Xray's linear/hybrid choice changes the lookup implementation, not the conditions.
        if (rule["domainMatcher"] != null && rule["domainMatcher"] !is JsonNull &&
            (rule["domainMatcher"] as? JsonPrimitive)?.contentOrNull !in setOf("linear", "hybrid")
        ) return null
        if (rule.keys.any { it !in known }) return null
        val clauses = mutableListOf<String>()
        for ((field, value) in rule) {
            // Match Xray's aliases: domains replaces domain; sourceIP replaces source.
            if (value is JsonNull || field == "domain" && rule["domains"].let { it != null && it !is JsonNull } ||
                field == "source" && rule["sourceIP"].let { it != null && it !is JsonNull }
            ) continue
            if (field !in setOf("domain", "domains", "ip", "port", "sourcePort", "source", "sourceIP", "network", "user")) continue
            val values = if (field in setOf("port", "sourcePort") && value is JsonPrimitive && value.intOrNull != null) {
                listOf(value.content)
            } else strings(value)?.ifEmpty { return null } ?: return null
            val terms = values.flatMap { if (field in setOf("port", "sourcePort", "network")) it.split(',') else listOf(it) }
                .map(String::trim)
            val translated = if (field in setOf("ip", "source", "sourceIP")) {
                ipClause(field in setOf("source", "sourceIP"), terms)
            } else {
                terms.map { term(field, it) ?: return null }.let { translatedTerms ->
                    if (translatedTerms.size == 1) translatedTerms.first()
                    else "OR,(${translatedTerms.joinToString(",") { "($it)" }})"
                }
            } ?: return null
            clauses.add(translated)
        }
        if (clauses.isEmpty()) return "MATCH,$target"
        return if (clauses.size == 1) "${clauses.first()},$target"
        else "AND,(${clauses.joinToString(",") { "($it)" }}),$target"
    }

    private fun strings(value: JsonElement): List<String>? = when (value) {
        is JsonPrimitive -> value.takeIf { it.isString }?.let { listOf(it.content) }
        is JsonArray -> if (value.all { it is JsonPrimitive && it.isString }) value.map { it.jsonPrimitive.content } else null
        else -> null
    }

    private fun term(field: String, value: String): String? {
        if (value.isBlank() || value.any { it.isISOControl() } || ',' in value && !(field in setOf("domain", "domains") && value.startsWith("regexp:"))) return null
        if (field in setOf("domain", "domains") && !value.startsWith("regexp:") &&
            (value.substringAfter(':').isBlank() || value.any { it == '(' || it == ')' })) return null
        return when (field) {
            "domain", "domains" -> when {
                value.startsWith("geosite:") -> "GEOSITE,${value.substringAfter(':')}"
                value.startsWith("domain:") -> "DOMAIN-SUFFIX,${value.substringAfter(':')}"
                value.startsWith("full:") -> "DOMAIN,${value.substringAfter(':')}"
                value.startsWith("keyword:") -> "DOMAIN-KEYWORD,${value.substringAfter(':')}"
                value.startsWith("regexp:") -> {
                    nativeRegex(value.substringAfter(':'))?.let { "DOMAIN-REGEX,$it" }
                }
                ':' in value -> null
                else -> "DOMAIN-KEYWORD,$value"
            }
            "ip", "source", "sourceIP" -> ipTerm(field in setOf("source", "sourceIP"), value)
            "port", "sourcePort" -> {
                if (!value.matches(Regex("\\d{1,5}(?:-\\d{1,5})?"))) return null
                val ports = value.split('-').map { it.toInt() }
                if (ports.any { it !in 1..65535 } || ports.first() > ports.last()) return null
                "${if (field == "port") "DST-PORT" else "SRC-PORT"},$value"
            }
            "network" -> value.uppercase().takeIf { it == "TCP" || it == "UDP" }?.let { "NETWORK,$it" }
            // Xray user is an inbound email, not Mihomo's local user identity.
            else -> null
        }
    }

    private fun nativeRegex(expression: String): String? {
        val normalized = StringBuilder()
        var inClass = false
        var index = 0
        while (index < expression.length) {
            val char = expression[index++]
            if (char == '\\' && index < expression.length) {
                val escaped = expression[index++]
                if (escaped == 'Q') return null // The pinned core's regexp2 dialect has no quoted-literal blocks.
                if (escaped in setOf('p', 'P') && expression.getOrNull(index) == '{') {
                    val end = expression.indexOf('}', index)
                    if (end < 0 || expression.substring(index + 1, end) !in unicodeCategories) return null
                }
                if (escaped == '(' || escaped == ')') normalized.append(if (escaped == '(') "\\x28" else "\\x29")
                else normalized.append('\\').append(escaped)
            } else if (char == '(' && !inClass && expression.startsWith("?P<", index)) {
                normalized.append("(?<")
                index += 3
            } else {
                if (char == '[') inClass = true
                if (char == ']') inClass = false
                if (inClass && (char == '(' || char == ')')) normalized.append(if (char == '(') "\\x28" else "\\x29")
                else normalized.append(char)
            }
        }
        val pattern = normalized.toString()
        if (Regex("""\(\?[imsU-]*U[imsU-]*[:)]""").containsMatchIn(pattern) || pattern.contains("[:") || runCatching { Regex(pattern) }.isFailure) return null
        // Native logical rules count literal parentheses, and DOMAIN-REGEX otherwise forces ignore-case.
        return "(?-i:$pattern)"
    }

    private fun ipTerm(source: Boolean, value: String): String? =
        ipClausePart(source, value)?.let { if (it.negated) "NOT,((${it.expression}))" else it.expression }

    private data class IpClause(val expression: String, val negated: Boolean, val geoip: Boolean = false)

    private fun ipClause(source: Boolean, values: List<String>): String? {
        val parsed = values.map { ipClausePart(source, it) ?: return null }
        fun or(terms: List<String>): String = if (terms.size == 1) terms.single()
            else "OR,(${terms.joinToString(",") { "($it)" }})"
        val groups = mutableListOf<String>()
        parsed.filterNot { it.negated }.map { it.expression }.takeIf { it.isNotEmpty() }?.let { groups.add(or(it)) }
        // Xray unions custom CIDRs separately from GeoIP datasets before negating each set.
        for ((geoip, negative) in parsed.filter { it.negated }.groupBy { it.geoip }) {
            val inverted = "NOT,((${or(negative.map { it.expression })}))"
            if (geoip) {
                groups.add(inverted)
            } else {
                // An IPv4-only inverted set still does not match IPv6 in Xray (and vice versa).
                val families = negative.map { ':' in it.expression.substringAfter(',').substringBefore('/') }.distinct()
                val family = if (families.size == 2) null else {
                    val type = if (source) "SRC-IP-CIDR" else if (families.single()) "IP-CIDR6" else "IP-CIDR"
                    "$type,${if (families.single()) "::/0" else "0.0.0.0/0"}"
                }
                groups.add(if (family == null) inverted else "AND,(($family),($inverted))")
            }
        }
        return groups.takeIf { it.isNotEmpty() }?.let(::or)
    }

    private fun ipClausePart(source: Boolean, raw: String): IpClause? {
        var value = raw
        var negated = false
        while (value.startsWith('!')) {
            negated = !negated
            value = value.drop(1)
        }
        if (value.startsWith("geoip:") || value.startsWith("ext:") || value.startsWith("ext-ip:")) {
            val region = when {
                value.startsWith("geoip:") -> value.substringAfter(':')
                value.startsWith("ext:") -> value.removePrefix("ext:").substringAfter(':', "")
                else -> value.removePrefix("ext-ip:").substringAfter(':', "")
            }
            if ((value.startsWith("ext:") || value.startsWith("ext-ip:")) &&
                !value.removePrefix(if (value.startsWith("ext:") ) "ext:" else "ext-ip:").substringBefore(':').equals("geoip.dat", ignoreCase = true)
            ) return null
            var name = region
            while (name.startsWith('!')) {
                negated = !negated
                name = name.drop(1)
            }
            if (!name.matches(Regex("[a-zA-Z0-9_-]+"))) return null
            return IpClause("${if (source) "SRC-GEOIP" else "GEOIP"},$name", negated, geoip = true)
        }
        val address = value.substringBefore('/')
        val ipv6 = ':' in address
        if (!address.matches(if (ipv6) Regex("[0-9a-fA-F:.]+") else Regex("(?:\\d{1,3}\\.){3}\\d{1,3}"))) return null
        if (ipv6 && runCatching { java.net.InetAddress.getByName(address) }.isFailure) return null
        if (!ipv6 && address.split('.').any { it.toInt() > 255 }) return null
        val prefix = value.substringAfter('/', if (ipv6) "128" else "32").toIntOrNull() ?: return null
        if (prefix !in 0..if (ipv6) 128 else 32) return null
        return IpClause("${if (source) "SRC-IP-CIDR" else if (ipv6) "IP-CIDR6" else "IP-CIDR"},$address/$prefix", negated)
    }

}
