package org.mihomet.app.core.config

internal data class ClashYamlInspection(val matches: Boolean, val root: Map<*, *>?)

/** Recognition and compatibility facade for native Clash/Mihomo YAML. */
internal object ClashYamlConverter {
    fun isClashYaml(str: String): Boolean = inspect(str).matches

    internal fun inspect(str: String): ClashYamlInspection = ClashYamlInspector.inspect(str)

    fun validateAndNormalizeYaml(yamlContent: String, warnings: MutableList<ConversionWarning>? = null): String {
        val outcome = convert(yamlContent)
        warnings?.addAll(outcome.warnings)
        return outcome.yaml
    }

    fun convert(content: String): ConversionOutcome = convert(content, inspect(content))

    internal fun convert(content: String, inspection: ClashYamlInspection): ConversionOutcome =
        ClashYamlNormalizer.convert(content, inspection)
}

/** Parses YAML once and keeps the structural match result for dispatch. */
internal object ClashYamlInspector {
    private val keys = setOf("proxies", "proxy-groups", "proxy-providers", "rule-providers", "rules")
    private val rootKey = Regex("(?m)^(?:proxies|proxy-groups|proxy-providers|rules)\\s*:")

    fun inspect(content: String): ClashYamlInspection {
        val root = runCatching {
            ConverterSupport.newYaml().load<Any>(content) as? Map<*, *>
        }.getOrNull()
        val matches = root?.keys?.any { it in keys } == true || rootKey.containsMatchIn(content)
        return ClashYamlInspection(matches, root)
    }
}
