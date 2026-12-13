package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Each Happ configuration has its own tag namespace; display names are never identifiers. */
internal object XrayJsonConverter {
    private val verificationKey = Regex("mldsa65Verify".map { char ->
        "(?:$char|\\\\u${char.code.toString(16).padStart(4, '0')})"
    }.joinToString("", postfix = "\\\"?\\s*:"), RegexOption.IGNORE_CASE)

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
        // Inspect source keys as well as the parsed tree. A duplicate parent can hide a
        // complete verification block before the lenient parser returns its last value.
        val native = XrayInputReader.read(root).scopes.any { "observatory" in it.item || "burstObservatory" in it.item } ||
            verificationKey.containsMatchIn(jsonStr)
        if (native && runCatching {
            require(jsonStr.length <= 16 * 1024 * 1024)
            org.mihomet.app.core.capabilities.StrictJson.check(jsonStr, maxDepth = 64, maxNodes = 200_000)
        }.isFailure) return nativeFailure("configs")
        return convert(root)
    }

    internal fun convert(root: JsonElement): ConversionOutcome = try {
        val input = XrayInputReader.read(root)
        val graph = XrayGraphBuilder(input.scopes, input.invalidConfigIndexes).build()
        XrayProfileAssembler.assemble(graph)
    } catch (error: NativeMappingRejected) {
        nativeFailure(error.schemaPath)
    } catch (_: org.mihomet.app.core.AppException) {
        nativeFailure("capability-contract")
    } catch (_: Exception) {
        // Parser exceptions can contain the original JSON, including passwords.
        parseFailure()
    }

    private fun nativeFailure(path: String): ConversionOutcome {
        val issue = ConversionIssue(ConversionIssueCode.NATIVE_CONTRACT_REJECTED, path)
        return ConversionOutcome("", listOf(ConversionWarning.XrayLoss(issue)),
            ConversionReport(format = "xray", issues = listOf(issue)), "xray")
    }

    private fun parseFailure() = ConversionOutcome(
        yaml = "",
        warnings = listOf(ConversionWarning.XrayError(null)),
        report = ConversionReport(format = "xray"),
        format = "xray"
    )

}
