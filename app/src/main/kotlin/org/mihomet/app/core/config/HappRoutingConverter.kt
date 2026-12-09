package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonElement

/** Public compatibility facade for Happ routing conversion. */
internal object HappRoutingConverter {
    fun isHappRouting(content: String): Boolean {
        if (HappRoutingInputReader.isDeepLink(content)) return true
        return runCatching { HappRoutingInputReader.isRoutingObject(ConverterSupport.json.parseToJsonElement(content.trim())) }
            .getOrDefault(false)
    }

    internal fun isHappRouting(element: JsonElement): Boolean = HappRoutingInputReader.isRoutingObject(element)

    fun convertHappRoutingToMihomoYaml(content: String): String = convert(content).yaml

    fun convert(content: String): ConversionOutcome = try {
        HappRoutingRulesConverter.convert(HappRoutingInputReader.read(content))
    } catch (_: Exception) {
        ConversionOutcome(
            "",
            listOf(ConversionWarning.ConversionLoss(ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, "routing"))),
            ConversionReport(format = "happ-routing"),
            "happ-routing"
        )
    }
}
