package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Detects and coordinates sing-box conversion stages. */
internal object SingBoxConverter {
    fun isSingBoxJson(str: String): Boolean = runCatching {
        isSingBoxJson(ConverterSupport.json.parseToJsonElement(str))
    }.getOrDefault(false)

    internal fun isSingBoxJson(root: JsonElement): Boolean {
        val rootObject = root as? JsonObject ?: return false
        return rootObject["outbounds"] is JsonArray && (rootObject["outbounds"] as JsonArray).any {
            it is JsonObject && it["type"] is JsonPrimitive
        } || "route" in rootObject && "outbounds" in rootObject
    }

    fun convertSingBoxJsonToMihomoYaml(jsonStr: String, warnings: MutableList<ConversionWarning>? = null): String {
        val result = convert(jsonStr)
        warnings?.addAll(result.warnings)
        return result.yaml
    }

    fun convert(jsonStr: String): ConversionOutcome {
        val root = runCatching { ConverterSupport.json.parseToJsonElement(jsonStr) }
            .getOrElse { return parseFailure() }
        return convert(root)
    }

    internal fun convert(root: JsonElement): ConversionOutcome {
        val source = root as? JsonObject ?: return parseFailure()
        return runCatching {
            val outbounds = source["outbounds"] as? JsonArray ?: JsonArray(emptyList())
            val graph = SingBoxOutboundGraphBuilder(outbounds).build()
            SingBoxReferenceResolver.resolve(graph)
            if (graph.nodes.isNotEmpty() && graph.groups.isEmpty()) {
                val name = graph.names.allocate("PROXY")
                graph.groups[name] = linkedMapOf("name" to name, "type" to "select", "proxies" to graph.nodes.keys.toList())
            }
            val route = SingBoxRouteConverter.convert(source, graph)
            SingBoxProfileAssembler.assemble(source, graph, route)
        }.getOrElse { parseFailure() }
    }

    private fun parseFailure() = ConversionOutcome(
        "",
        listOf(ConversionWarning.SingBoxError(null)),
        ConversionReport(format = "sing-box"),
        "sing-box"
    )
}
