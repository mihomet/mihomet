package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Converts the normalized routing object to native Mihomo rules and a safe loss report. */
internal object HappRoutingRulesConverter {
    private val acceptedKeys = setOf(
        "name", "globalproxy", "directsites", "directip", "blocksites", "blockip", "proxysites", "proxyip"
    )

    fun convert(root: JsonObject): ConversionOutcome {
        val fields = root.entries.associate { (key, value) -> key.lowercase() to value }
        val rules = mutableListOf<String>()
        val issues = mutableListOf<ConversionIssue>()
        var sourceRules = 0
        var importedRules = 0

        fun addEntries(key: String, target: String) {
            val element = fields[key] ?: return
            val candidates = when (element) {
                is JsonArray -> element.toList()
                is JsonPrimitive -> element.content.split(',').map(::JsonPrimitive)
                else -> listOf(element)
            }
            sourceRules += candidates.size
            candidates.forEachIndexed { index, item ->
                val value = (item as? JsonPrimitive)?.contentOrNull?.trim()
                val converted = value?.let { convertRule(it, target) }
                if (converted == null) issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, "$key[$index]"))
                else { rules.add(converted); importedRules++ }
            }
        }

        addEntries("directsites", "DIRECT")
        addEntries("directip", "DIRECT")
        addEntries("blocksites", "REJECT")
        addEntries("blockip", "REJECT")
        addEntries("proxysites", "GLOBAL")
        addEntries("proxyip", "GLOBAL")

        val isGlobal = fields["globalproxy"]?.jsonPrimitive?.contentOrNull?.lowercase() != "false"
        rules.add(if (isGlobal) "MATCH,GLOBAL" else "MATCH,DIRECT")
        if (fields.keys.any { it !in acceptedKeys }) {
            issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "routing.options"))
        }

        val yaml = MihomoYamlEmitter.emit(linkedMapOf("rules" to rules))
        val report = ConversionReport(
            "happ-routing",
            sourceRules = sourceRules,
            importedRules = importedRules,
            issues = issues
        )
        return ConversionOutcome(yaml, issues.map { ConversionWarning.ConversionLoss(it) }, report, "happ-routing")
    }

    private fun convertRule(value: String, target: String): String? {
        if (value.isBlank() || value.any { it.isISOControl() }) return null
        if (value.startsWith("regexp:", true)) {
            return MihomoRuleSyntax.nativeRegex(value.substringAfter(':'))?.let { "DOMAIN-REGEX,$it,$target" }
        }
        if (value.any { it in ",()" }) return null
        val prefix = value.substringBefore(':').lowercase()
        val body = value.substringAfter(':', value)
        return when (prefix) {
            "geosite", "geoip" -> if (body.matches(Regex("[a-zA-Z0-9_@!-]+"))) "${prefix.uppercase()},${body.uppercase()},$target" else null
            "full", "domain" -> body.takeIf(::validDomain)?.let { "DOMAIN,$it,$target" }
            "keyword" -> body.takeIf(String::isNotBlank)?.let { "DOMAIN-KEYWORD,$it,$target" }
            else -> if (':' in value || '/' in value || value.matches(Regex("[0-9.]+"))) {
                MihomoRuleSyntax.ipTerm(false, value)?.let { "$it,$target,no-resolve" }
            } else value.takeIf(::validDomain)?.let { "DOMAIN-SUFFIX,$it,$target" }
        }
    }

    private fun validDomain(value: String): Boolean = value.isNotBlank() &&
        value.length <= 253 && value.none { it.isWhitespace() || it in ":/?#" }
}
