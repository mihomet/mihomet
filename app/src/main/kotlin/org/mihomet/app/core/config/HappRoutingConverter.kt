package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Happ routing deep-link / payload converter (`happ://routing/...`, the
 * base64 form, or the raw JSON with directSites/proxySites/blockSites fields):
 * produces a rules-only Mihomo YAML with DIRECT/REJECT/GLOBAL targets.
 */
internal object HappRoutingConverter {

    fun isHappRouting(str: String): Boolean {
        val trimmed = str.trim()
        if (trimmed.startsWith("happ://routing/", ignoreCase = true)) return true
        return runCatching {
            ConverterSupport.json.parseToJsonElement(trimmed).jsonObject.keys.any {
                it.lowercase() in setOf("directsites", "proxysites", "blocksites", "directip", "proxyip", "blockip")
            }
        }.getOrDefault(false)
    }

    fun convertHappRoutingToMihomoYaml(content: String): String = convert(content).yaml

    fun convert(content: String): ConversionOutcome = runCatching { convertPayload(content) }.getOrElse {
        ConversionOutcome("", listOf(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, "routing"))), ConversionReport(format = "happ-routing"), "happ-routing")
    }

    private fun convertPayload(content: String): ConversionOutcome {
        val trimmed = content.trim()
        val jsonPayload = if (trimmed.startsWith("happ://routing/", ignoreCase = true)) {
            val body = trimmed.substringAfter("://").substringAfter('/').substringBefore('#').substringBefore('?')
            val rawPart = if (body.substringBefore('/').lowercase() in setOf("add", "onadd")) body.substringAfter('/') else body
            val unescaped = runCatching { URLDecoder.decode(rawPart.replace("+", "%2B"), StandardCharsets.UTF_8.name()) }.getOrDefault(rawPart)
            if (unescaped.startsWith("{")) unescaped else ConverterSupport.decodeBase64(unescaped)
        } else if (trimmed.startsWith("{")) {
            trimmed
        } else {
            runCatching { ConverterSupport.decodeBase64(trimmed) }.getOrDefault(trimmed)
        }

        val root = runCatching {
            ConverterSupport.json.parseToJsonElement(jsonPayload).jsonObject
        }.getOrNull() ?: error("Invalid routing payload")

        val fields = root.entries.associate { (k, v) -> k.lowercase() to v }
        val rules = mutableListOf<String>()
        val issues = mutableListOf<ConversionIssue>()
        var sourceRules = 0
        var importedRules = 0

        fun addEntries(key: String, target: String) {
            val elem = fields[key] ?: return
            val candidates = when (elem) {
                is JsonArray -> elem.toList()
                is JsonPrimitive -> elem.content.split(',').map(::JsonPrimitive)
                else -> listOf(elem)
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
        if (isGlobal) {
            rules.add("MATCH,GLOBAL")
        } else {
            rules.add("MATCH,DIRECT")
        }

        val yamlMap = linkedMapOf<String, Any>(
            "rules" to rules
        )

        if (fields.keys.any { it !in setOf("name", "globalproxy", "directsites", "directip", "blocksites", "blockip", "proxysites", "proxyip") }) {
            issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "routing.options"))
        }
        val yaml = DumperOptions().let { opt ->
            opt.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            opt.isPrettyFlow = true
            Yaml(opt).dump(yamlMap)
        }
        val report = ConversionReport("happ-routing", sourceRules = sourceRules, importedRules = importedRules, issues = issues)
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
