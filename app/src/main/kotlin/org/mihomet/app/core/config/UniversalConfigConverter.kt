package org.mihomet.app.core.config

/**
 * Facade over the per-format converters ([HappRoutingConverter],
 * [ClashYamlConverter], [XrayJsonConverter], [SingBoxConverter],
 * [UriListConverter] / [UriListParser]). Keeps the single public entry points
 * the rest of the app (and the fixture tests) rely on:
 *
 * - [convertToMihomoYaml] / [convertToMihomoYamlWithOutcome] — any subscription
 *   content (Xray JSON, sing-box JSON, URI link list or Clash YAML) → Mihomo YAML
 * - [convertHappRoutingToMihomoYaml] — `happ://routing` deep-link payloads
 *
 * The format converters are internal; warnings flow out through
 * [ConversionOutcome] (see the warning contract documented there).
 */
object UniversalConfigConverter {

    /**
     * Converts any subscription content (Xray JSON, sing-box JSON, URI link list, or Clash YAML)
     * into Mihomo YAML, preserving compatible nodes and reporting conversion losses.
     */
    fun convertToMihomoYaml(content: String): String {
        return convertToMihomoYamlWithOutcome(content).yaml
    }

    /**
     * Same as [convertToMihomoYaml] but also reports non-fatal problems collected
     * during conversion so the caller can surface them to the user.
     */
    fun convertToMihomoYamlWithOutcome(content: String): ConversionOutcome {
        val trimmed = content.trim().removePrefix("\uFEFF").trim()
        if (trimmed.isBlank()) return ConversionOutcome(content, emptyList(), format = null)

        val warnings = mutableListOf<ConversionWarning>()

        // Check for Base64 encoded payload
        val decoded = if (ConverterSupport.isLikelyBase64(trimmed)) {
            runCatching {
                ConverterSupport.decodeBase64(trimmed)
            }.getOrDefault(trimmed)
        } else {
            trimmed
        }

        val payload = decoded.trim().removePrefix("\uFEFF").trim()
        val format: String
        val yaml = when {
            HappRoutingConverter.isHappRouting(trimmed) -> {
                return HappRoutingConverter.convert(trimmed)
            }
            HappRoutingConverter.isHappRouting(payload) -> {
                return HappRoutingConverter.convert(payload)
            }
            WireGuardConfParser.isWireGuardConf(payload) -> {
                return WireGuardConfParser.convert(payload)
            }
            XrayJsonConverter.isXrayJson(payload) -> {
                format = "xray"
                return XrayJsonConverter.convert(payload).copy(format = "xray")
            }
            SingBoxConverter.isSingBoxJson(payload) -> {
                return SingBoxConverter.convert(payload)
            }
            ClashYamlConverter.isClashYaml(payload) -> {
                return ClashYamlConverter.convert(payload)
            }
            UriListConverter.isUriList(payload) -> {
                return UriListConverter.convert(payload)
            }
            else -> {
                format = "unknown"
                warnings.add(ConversionWarning.UnknownFormat)
                payload
            }
        }
        return ConversionOutcome(yaml, warnings, format = format)
    }

    /**
     * Converts a Happ routing payload (deep link, base64 or raw JSON) into a
     * rules-only Mihomo YAML. Public for the deep-link import path.
     */
    fun convertHappRoutingToMihomoYaml(content: String): String =
        HappRoutingConverter.convertHappRoutingToMihomoYaml(content)
}
