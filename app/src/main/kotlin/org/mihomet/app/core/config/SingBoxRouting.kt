package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** sing-box groups destination domain/IP alternatives together, unlike Xray. */
internal object SingBoxRouting {
    private val destination = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex", "geosite", "geoip", "ip_cidr", "ip_is_private")
    private val source = setOf("source_geoip", "source_ip_cidr", "source_ip_is_private")
    private val controls = setOf("type", "mode", "rules", "invert", "outbound", "action")
    private val known = destination + source + controls + setOf("port", "port_range", "source_port", "source_port_range", "network", "rule_set")

    fun convert(rule: JsonObject, target: String, sets: JsonArray?): String? = runCatching {
        val ruleSets = sets.orEmpty().filterIsInstance<JsonObject>().groupBy { (it["tag"] as? JsonPrimitive)?.contentOrNull }
        "${expression(rule, ruleSets, 0)},$target"
    }.getOrNull()

    private fun strings(value: JsonElement?): List<String> = when (value) {
        null -> emptyList()
        is JsonArray -> value.map { requireNotNull((it as? JsonPrimitive)?.contentOrNull) }
        is JsonPrimitive -> listOf(requireNotNull(value.contentOrNull))
        else -> error("Invalid condition")
    }

    private fun combine(type: String, terms: List<String>): String = when (terms.size) {
        0 -> "MATCH"
        1 -> terms.single()
        else -> "$type,(${terms.joinToString(",") { "($it)" }})"
    }

    private fun expression(input: JsonObject, sets: Map<String?, List<JsonObject>>, depth: Int): String {
        require(depth < 64 && input.keys.all { it in known })
        val type = (input["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if ("rule_set" in input) {
            val tags = strings(input["rule_set"])
            require(tags.isNotEmpty())
            val outer = input.filterKeys { it !in setOf("rule_set", "invert") }
            val branches = tags.map { tag ->
                val set = sets[tag]?.singleOrNull() ?: error("Unresolved rule set")
                require((set["type"] as? JsonPrimitive)?.contentOrNull == "inline")
                val rules = requireNotNull(set["rules"] as? JsonArray)
                require(rules.isNotEmpty())
                val single = rules.singleOrNull() as? JsonObject
                if (single != null && (single["type"] as? JsonPrimitive)?.contentOrNull.let { it == null || it == "default" } &&
                    single["invert"] != JsonPrimitive(true) && "rule_set" !in single) {
                    val merged = outer.toMutableMap()
                    single.filterKeys { it !in setOf("type", "invert") }.forEach { (key, value) ->
                        require(key !in controls)
                        merged[key] = if (key.endsWith("is_private")) {
                            require(value is JsonPrimitive && value.booleanOrNull != null)
                            JsonPrimitive(merged[key] == JsonPrimitive(true) || value.booleanOrNull == true)
                        } else merged[key]?.let { JsonArray((strings(it) + strings(value)).map(::JsonPrimitive)) } ?: value
                    }
                    expression(JsonObject(merged), sets, depth + 1)
                } else {
                    val outerExpression = expression(JsonObject(outer), sets, depth + 1)
                    val alternatives = rules.map { expression(it.jsonObject, sets, depth + 1) }
                    require(alternatives.none { it == "MATCH" })
                    combine("AND", listOf(outerExpression, combine("OR", alternatives)).filter { it != "MATCH" })
                }
            }
            require(branches.none { it == "MATCH" })
            val result = combine("OR", branches)
            return if (input["invert"] == JsonPrimitive(true)) "NOT,(($result))" else result
        }
        val rule = input
        val result = if (type == "logical") {
            require(rule.keys.all { it in controls })
            val mode = (rule["mode"] as? JsonPrimitive)?.contentOrNull
            require(mode == "and" || mode == "or")
            val children = requireNotNull(rule["rules"] as? JsonArray)
            require(children.isNotEmpty())
            val expressions = children.map { expression(it.jsonObject, sets, depth + 1) }
            require(expressions.none { it == "MATCH" })
            combine(mode.uppercase(), expressions)
        } else {
            require(type.isBlank() || type == "default")
            val groups = linkedMapOf<String, MutableList<String>>()
            rule.forEach { (field, value) ->
                if (field in controls) return@forEach
                val group = when (field) {
                    in destination -> "destination"
                    in source -> "source"
                    "port", "port_range" -> "port"
                    "source_port", "source_port_range" -> "source_port"
                    else -> field
                }
                val terms = if (field.endsWith("is_private")) {
                    require(value is JsonPrimitive && value.booleanOrNull != null)
                    if (value.booleanOrNull == true) listOf(if (field == "ip_is_private") "GEOIP,private" else "SRC-GEOIP,private") else emptyList()
                } else strings(value).map { term(field, it) }
                if (terms.isNotEmpty()) groups.getOrPut(group) { mutableListOf() }.addAll(terms)
            }
            val conditions = groups.values.map { combine("OR", it) }
            combine("AND", conditions)
        }
        return if (rule["invert"] == JsonPrimitive(true)) {
            require(result != "MATCH")
            "NOT,(($result))"
        } else result
    }

    private fun term(field: String, raw: String): String {
        require(raw.isNotBlank() && raw.none { it.isISOControl() })
        if (field != "domain_regex") require(raw.none { it in ",()" })
        return when (field) {
            "domain" -> "DOMAIN,$raw"
            "domain_suffix" -> {
                // A leading dot excludes the apex in sing-box; Mihomo's suffix includes it.
                if (raw.startsWith('.')) "DOMAIN-REGEX,${requireNotNull(MihomoRuleSyntax.nativeRegex("(?i).*\\." + raw.drop(1).flatMap { char -> if (char in "\\.^$|?*+[]{}()") listOf('\\', char) else listOf(char) }.joinToString("") + "$"))}"
                else "DOMAIN-SUFFIX,$raw"
            }
            "domain_keyword" -> "DOMAIN-KEYWORD,$raw"
            "domain_regex" -> "DOMAIN-REGEX,${requireNotNull(MihomoRuleSyntax.nativeRegex(raw))}"
            "geosite" -> "GEOSITE,$raw"
            "geoip", "source_geoip" -> "${if (field.startsWith("source")) "SRC-GEOIP" else "GEOIP"},$raw"
            "ip_cidr", "source_ip_cidr" -> requireNotNull(MihomoRuleSyntax.ipTerm(field.startsWith("source"), raw))
            "port", "source_port", "port_range", "source_port_range" -> {
                val range = raw.replace(':', '-')
                require(range.matches(Regex("\\d{1,5}(?:-\\d{1,5})?")))
                val ports = range.split('-').map(String::toInt)
                require(ports.all { it in 1..65535 } && ports.first() <= ports.last())
                "${if (field.startsWith("source")) "SRC-PORT" else "DST-PORT"},$range"
            }
            "network" -> { require(raw in setOf("tcp", "udp")); "NETWORK,${raw.uppercase()}" }

            else -> error("Unsupported condition")
        }
    }
}
