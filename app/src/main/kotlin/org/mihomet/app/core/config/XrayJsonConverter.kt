package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Each Happ configuration has its own tag namespace; display names are never identifiers. */
internal object XrayJsonConverter {
    fun isXrayJson(str: String): Boolean = runCatching {
        XrayInputReader.matches(ConverterSupport.json.parseToJsonElement(str))
    }.getOrDefault(false)

    internal fun isXrayJson(root: JsonElement): Boolean = XrayInputReader.matches(root)

    fun convertXrayJsonToMihomoYaml(jsonStr: String, warnings: MutableList<ConversionWarning>? = null): String {
        val outcome = convert(jsonStr)
        warnings?.addAll(outcome.warnings)
        return outcome.yaml
    }

    fun convert(jsonStr: String): ConversionOutcome {
        val root = runCatching { ConverterSupport.json.parseToJsonElement(jsonStr) }.getOrElse { return parseFailure() }
        return convert(root)
    }

    internal fun convert(root: JsonElement): ConversionOutcome = try {
        val input = XrayInputReader.read(root)
        val graph = XrayGraphBuilder(input.scopes, input.invalidConfigIndexes).build()
        XrayProfileAssembler.assemble(graph)
    } catch (_: Exception) {
        // Parser exceptions can contain the original JSON, including passwords.
        parseFailure()
    }

    private fun parseFailure() = ConversionOutcome(
        yaml = "",
        warnings = listOf(ConversionWarning.XrayError(null)),
        report = ConversionReport(format = "xray"),
        format = "xray"
    )

}
