package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonElement

/** A normalized source payload and the format-specific parse result used by the pipeline. */
internal data class ConversionInput(
    val content: String,
    val format: ConversionSourceFormat,
    val json: JsonElement? = null,
    val clashYaml: ClashYamlInspection? = null
)

internal enum class ConversionSourceFormat(val outcomeKey: String?) {
    EMPTY(null),
    HAPP_ROUTING("happ-routing"),
    WIREGUARD("wireguard"),
    XRAY("xray"),
    SING_BOX("sing-box"),
    CLASH_YAML("clash-yaml"),
    URI_LIST("uri-list"),
    UNKNOWN("unknown")
}

/** Resolves text normalization, optional Base64, format detection and structured parsing once. */
internal object ConversionInputResolver {

    fun resolve(source: String): ConversionInput {
        val normalized = normalize(source)
        if (normalized.isBlank()) return ConversionInput(source, ConversionSourceFormat.EMPTY)
        if (normalized.startsWith("happ://routing/", ignoreCase = true)) {
            return ConversionInput(normalized, ConversionSourceFormat.HAPP_ROUTING)
        }

        if (ConverterSupport.isLikelyBase64(normalized)) {
            val decoded = runCatching { ConverterSupport.decodeBase64(normalized) }
                .getOrNull()?.let(::normalize)
            if (!decoded.isNullOrBlank()) {
                val decodedInput = resolvePayload(decoded)
                if (decodedInput.format != ConversionSourceFormat.UNKNOWN ||
                    decodedInput.json != null || decodedInput.clashYaml?.root != null || decodedInput.clashYaml?.matches == true
                ) {
                    return decodedInput
                }
            }
        }
        return resolvePayload(normalized)
    }

    private fun resolvePayload(content: String): ConversionInput {
        if (content.startsWith("happ://routing/", ignoreCase = true)) {
            return ConversionInput(content, ConversionSourceFormat.HAPP_ROUTING)
        }
        if (WireGuardConfParser.isWireGuardConf(content)) {
            return ConversionInput(content, ConversionSourceFormat.WIREGUARD)
        }

        val json = parseJsonCandidate(content)
        if (json != null && HappRoutingConverter.isHappRouting(json)) {
            return ConversionInput(content, ConversionSourceFormat.HAPP_ROUTING)
        }
        if (json != null && XrayJsonConverter.isXrayJson(json)) {
            return ConversionInput(content, ConversionSourceFormat.XRAY, json = json)
        }
        if (json != null && SingBoxConverter.isSingBoxJson(json)) {
            return ConversionInput(content, ConversionSourceFormat.SING_BOX, json = json)
        }

        val clash = ClashYamlConverter.inspect(content)
        if (clash.matches) {
            return ConversionInput(content, ConversionSourceFormat.CLASH_YAML, clashYaml = clash)
        }
        if (UriListConverter.isUriList(content)) {
            return ConversionInput(content, ConversionSourceFormat.URI_LIST)
        }
        return ConversionInput(content, ConversionSourceFormat.UNKNOWN, json = json, clashYaml = clash)
    }

    private fun normalize(content: String): String = content.trim().removePrefix("\uFEFF").trim()

    private fun parseJsonCandidate(content: String): JsonElement? {
        // JSONC may start with a comment, so include '/' in addition to JSON's root delimiters.
        if (content.firstOrNull() !in setOf('{', '[', '/')) return null
        return runCatching { ConverterSupport.json.parseToJsonElement(content) }.getOrNull()
    }
}
