package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** A field rule is AND across fields, OR within each field's values. Never widen a partial rule. */
internal object XrayRouting {
    private val conditions = setOf("domain", "ip", "port", "sourcePort", "source", "network", "user")
    private val metadata = setOf("type", "outboundTag", "balancerTag", "ruleTag")
    private val unsupportedLists = listOf("inboundTag", "protocol")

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

    fun convert(rule: JsonObject, target: String): String? {
        if ((rule["type"] as? JsonPrimitive)?.contentOrNull.let { it != null && it != "field" }) return null
        // domainMatcher changes how domain conditions are interpreted; importing
        // them without an equivalent Mihomo matcher would broaden the rule.
        if ("domainMatcher" in rule) return null
        val clauses = mutableListOf<String>()
        var ignoredEmptyList = false
        for ((field, value) in rule) {
            // Xray adds no matcher for [], but [""] still installs a matcher that never succeeds.
            if (field in unsupportedLists && value.isEmptyArray()) {
                ignoredEmptyList = true
                continue
            }
            if (field in metadata) continue
            if (field !in conditions) return null
            val values = if (field in setOf("port", "sourcePort") && value is JsonPrimitive && value.intOrNull != null) {
                listOf(value.content)
            } else strings(value)?.ifEmpty { return null } ?: return null
            val terms = values.flatMap { if (field in setOf("port", "sourcePort", "network")) it.split(',') else listOf(it) }
                .map { term(field, it.trim()) ?: return null }
            clauses.add(if (terms.size == 1) terms.first() else "OR,(${terms.joinToString(",") { "($it)" }})")
        }
        if (clauses.isEmpty()) return if (ignoredEmptyList) null else "MATCH,$target"
        return if (clauses.size == 1) "${clauses.first()},$target"
        else "AND,(${clauses.joinToString(",") { "($it)" }}),$target"
    }

    private fun strings(value: JsonElement): List<String>? = when (value) {
        is JsonPrimitive -> value.takeIf { it.isString }?.let { listOf(it.content) }
        is JsonArray -> if (value.all { it is JsonPrimitive && it.isString }) value.map { it.jsonPrimitive.content } else null
        else -> null
    }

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
