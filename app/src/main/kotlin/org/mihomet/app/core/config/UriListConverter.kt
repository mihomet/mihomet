package org.mihomet.app.core.config

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/** Each candidate is isolated; diagnostics use line indices, never share links. */
internal object UriListConverter {
    private val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val expiry = Regex("^[a-zA-Z0-9]+://.*--\\d{4}\\.\\d{2}\\.\\d{2}\\.time:\\d+")

    fun isUriList(str: String): Boolean = str.lineSequence().map(String::trim)
        .filter { it.isNotBlank() && !it.startsWith('#') }.any { scheme.containsMatchIn(it) }

    fun convertUriListToMihomoYaml(uriList: String, warnings: MutableList<ConversionWarning>? = null): String {
        val outcome = convert(uriList)
        warnings?.addAll(outcome.warnings)
        return outcome.yaml
    }

    fun convert(uriList: String): ConversionOutcome {
        val proxies = mutableListOf<Map<String, Any>>()
        val names = ConversionNames(setOf("PROXY"))
        val equivalent = hashSetOf<Map<String, Any>>()
        val issues = mutableListOf<ConversionIssue>()
        var candidates = 0
        var duplicates = 0
        uriList.lineSequence().forEachIndexed { index, line ->
            val uri = line.trim()
            if (uri.isBlank() || uri.startsWith('#') || expiry.containsMatchIn(uri)) return@forEachIndexed
            candidates++
            val path = "lines[$index]"
            val parserWarnings = mutableListOf<ConversionWarning>()
            val proxy = UriListParser.parseUriToMihomoProxy(uri, parserWarnings)
            if (proxy == null) {
                val issue = parserWarnings.filterIsInstance<ConversionWarning.ConversionLoss>().firstOrNull()?.issue
                issues.add(ConversionIssue(issue?.code ?: ConversionIssueCode.INVALID_NODE, path + issue?.path.orEmpty().removePrefix("uri")))
            } else if (!equivalent.add(proxy.filterKeys { it != "name" })) {
                duplicates++
            } else {
                proxies.add(proxy + ("name" to names.allocate(proxy["name"].toString())))
            }
            if (proxy != null) parserWarnings.filterIsInstance<ConversionWarning.ConversionLoss>().forEach {
                issues.add(it.issue.copy(path = path + it.issue.path.removePrefix("uri")))
            }
        }
        val report = ConversionReport("uri-list", candidates, proxies.size, duplicates, issues = issues)
        val warnings = issues.map { ConversionWarning.ConversionLoss(it) }.toMutableList<ConversionWarning>()
        if (proxies.isEmpty()) warnings.add(ConversionWarning.NoNodes)
        val yaml = if (proxies.isEmpty()) "" else Yaml(DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            indent = 2
        }).dump(linkedMapOf(
            "proxies" to proxies,
            "proxy-groups" to listOf(mapOf("name" to "PROXY", "type" to "select", "proxies" to proxies.map { it.getValue("name") })),
            "rules" to listOf("MATCH,PROXY")
        ))
        return ConversionOutcome(yaml, warnings, report, "uri-list")
    }
}
