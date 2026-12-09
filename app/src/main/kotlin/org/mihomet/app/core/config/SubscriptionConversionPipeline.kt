package org.mihomet.app.core.config

/** Owns format selection and conversion; individual converters only handle their source format. */
internal object SubscriptionConversionPipeline {

    fun convert(source: String): ConversionOutcome {
        val input = ConversionInputResolver.resolve(source)
        if (input.format == ConversionSourceFormat.EMPTY) return ConversionOutcome(source)

        val outcome = when (input.format) {
            ConversionSourceFormat.EMPTY -> error("Empty input was handled above")
            ConversionSourceFormat.HAPP_ROUTING -> HappRoutingConverter.convert(input.content)
            ConversionSourceFormat.WIREGUARD -> WireGuardConfParser.convert(input.content)
            ConversionSourceFormat.XRAY -> XrayJsonConverter.convert(requireNotNull(input.json))
            ConversionSourceFormat.SING_BOX -> SingBoxConverter.convert(requireNotNull(input.json))
            ConversionSourceFormat.CLASH_YAML -> ClashYamlConverter.convert(input.content, requireNotNull(input.clashYaml))
            ConversionSourceFormat.URI_LIST -> UriListConverter.convert(input.content)
            ConversionSourceFormat.UNKNOWN -> ConversionOutcome(
                input.content,
                listOf(ConversionWarning.UnknownFormat)
            )
        }
        return outcome.copy(format = input.format.outcomeKey)
    }
}
