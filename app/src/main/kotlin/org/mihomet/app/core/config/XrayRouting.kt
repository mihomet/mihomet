package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** A field rule is AND across fields, OR within each field's values. Never widen a partial rule. */
internal object XrayRouting {
    private val conditions = setOf("domain", "ip", "port", "sourcePort", "source", "network", "user")
    private val metadata = setOf("type", "outboundTag", "balancerTag", "ruleTag")
    private val unsupportedLists = listOf("inboundTag", "protocol")
    // BuildCondition tests the length of these lists. Port matchers instead
    // depend on the presence of a port list, even when it contains no ranges.
    private val optionalLists = unsupportedLists + setOf("domain", "ip", "source", "network", "user")
    private val preferredKeys = mapOf("domain" to "domains", "source" to "sourceIP")

    private fun JsonElement.isEmptyArray() = this is JsonArray && isEmpty()

    /** Report only fixed schema names, in a stable order even when both fields block one rule. */
    fun unsupportedPath(rule: JsonObject, path: String): String {
        val fields = unsupportedLists.filter { rule[it]?.isEmptyArray() == false }
        return when (fields.size) {
            0 -> path
            1 -> "$path.${fields.single()}"
            else -> fields.joinToString(",", "$path.{", "}")
        }
    }

    // Only a top-level leaf has a target, and it goes BEFORE any rule parameters.
    private data class Predicate(val body: String, val noResolve: Boolean = false) {
        fun render(target: String? = null) = buildString {
            append(body)
            if (target != null) append(",$target")
            if (noResolve) append(",no-resolve")
        }
    }

    private fun combine(operator: String, parts: List<Predicate>) = if (parts.size == 1) parts.single()
        else Predicate(parts.joinToString(",", "$operator,(", ")") { "(${it.render()})" })

    private fun predicate(field: String, value: String, asIs: Boolean, allIPs: Boolean): Predicate? {
        val body = term(field, value) ?: return null
        if (field != "ip") return Predicate(body)
        if (allIPs) {
            val kind = if (value.startsWith("geoip:!")) "XRAY-NOT-GEOIP," + value.removePrefix("geoip:!") else "XRAY-$body"
            return Predicate(kind, noResolve = asIs)
        }
        if (!value.startsWith("geoip:!")) return Predicate(body, noResolve = asIs)

        // Xray AnyMatch(empty) is false even for an inverted region. A bare NOT
        // would instead match every unresolved domain. The region is validated by ipTerm.
        val param = if (asIs) ",no-resolve" else ""
        val knownIp = "OR,((IP-CIDR,0.0.0.0/0$param),(IP-CIDR6,::/0$param))"
        val excluded = "GEOIP,${value.removePrefix("geoip:!")},no-resolve"
        return Predicate("AND,(($knownIp),(NOT,(($excluded))))")
    }

    fun convert(rule: JsonObject, target: String, asIs: Boolean, inbounds: XrayInboundRoutes? = null, allIPs: Boolean = false): String? {
        if ((rule["type"] as? JsonPrimitive)?.contentOrNull.let { it != null && it != "field" }) return null
        // domainMatcher changes how domain conditions are interpreted; importing
        // them without an equivalent Mihomo matcher would broaden the rule.
        if ("domainMatcher" in rule) return null
        val clauses = mutableListOf<Predicate>()
        var ignoredEmptyList = false
        // Xray parseFieldRule assigns domains after domain and falls back to
        // source only for an absent/null sourceIP, regardless of JSON key order.
        for ((key, value) in rule) {
            val preferred = preferredKeys[key]?.let(rule::get)
            if (preferred != null && preferred !is JsonNull) continue
            val field = when (key) {
                "domains" -> "domain"
                "sourceIP" -> "source"
                else -> key
            }
            // Xray adds no matcher for [], but [""] still installs a matcher that never succeeds.
            if ((field in optionalLists && value.isEmptyArray()) || (field != key && value is JsonNull)) {
                ignoredEmptyList = true
                continue
            }
            if (field in metadata) continue
            if (field == "protocol") {
                val protocols = strings(value) ?: return null
                if (inbounds?.canSniffBitTorrent != true || protocols.toSet() != setOf("bittorrent")) return null
                clauses.add(Predicate("XRAY-PROTOCOL,bittorrent"))
                continue
            }
            if (field == "inboundTag") {
                val tags = strings(value) ?: return null
                val names = if (value is JsonPrimitive) tags.single().split(',') else tags
                clauses.add(Predicate(inbounds?.match(names) ?: return null))
                continue
            }
            if (field !in conditions) return null
            val values = if (field in setOf("port", "sourcePort") && value is JsonPrimitive && value.intOrNull != null) {
                listOf(value.content)
            } else strings(value)?.ifEmpty { return null } ?: return null
            // StringList splits comma-separated scalar input only. Arrays may
            // contain regexes with literal commas.
            val split = field in setOf("port", "sourcePort", "network") || value is JsonPrimitive
            val terms = values.flatMap { if (split) it.split(',') else listOf(it) }
                .map { predicate(field, it.trim(), asIs, allIPs) ?: return null }
            clauses.add(combine("OR", terms))
        }
        if (clauses.isEmpty()) return if (ignoredEmptyList) null else "MATCH,$target"
        return combine("AND", clauses).render(target)
    }

    private fun strings(value: JsonElement): List<String>? = when (value) {
        is JsonPrimitive -> value.takeIf { it.isString }?.let { listOf(it.content) }
        is JsonArray -> if (value.all { it is JsonPrimitive && it.isString }) value.map { it.jsonPrimitive.content } else null
        else -> null
    }

    internal fun domainTerm(value: String): String? = term("domain", value)

    private fun term(field: String, value: String): String? {
        if (value.isBlank() || value.any { it.isISOControl() } || ',' in value && !(field == "domain" && value.startsWith("regexp:"))) return null
        if (field == "domain" && !value.startsWith("regexp:") &&
            (value.substringAfter(':').isBlank() || value.any { it == '(' || it == ')' })) return null
        return when (field) {
            "domain" -> when {
                value.startsWith("geosite:") -> "GEOSITE,${value.substringAfter(':')}"
                value.startsWith("domain:") -> "DOMAIN-SUFFIX,${value.substringAfter(':')}"
                value.startsWith("full:") -> "DOMAIN,${value.substringAfter(':')}"
                value.startsWith("keyword:") -> "DOMAIN-KEYWORD,${value.substringAfter(':')}"
                value.startsWith("regexp:") -> {
                    MihomoRuleSyntax.nativeRegex(value.substringAfter(':'))?.let { "DOMAIN-REGEX,$it" }
                }
                ':' in value -> null
                else -> "DOMAIN-KEYWORD,$value"
            }
            "ip", "source" -> MihomoRuleSyntax.ipTerm(field == "source", value)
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

}
