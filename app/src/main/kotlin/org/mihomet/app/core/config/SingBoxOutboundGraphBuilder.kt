package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import org.mihomet.app.core.CoreConstants

/** Converts source outbounds into named nodes and groups while preserving source tag identities. */
internal class SingBoxOutboundGraphBuilder(private val source: JsonArray) {
    fun build(): SingBoxGraph {
        val graph = SingBoxGraph()
        val duplicateTags = source.filterIsInstance<JsonObject>().filter { it.text("tag").isNotBlank() }
            .groupBy { it.text("tag") }.filterValues { it.distinct().size > 1 }.keys
        val seen = hashSetOf<JsonObject>()

        source.forEachIndexed { index, element ->
            val path = "outbounds[$index]"
            val outbound = element as? JsonObject
            val type = outbound?.text("type").orEmpty()
            if (type !in serviceTypes) graph.sourceNodes++
            if (outbound == null || outbound.text("tag") in duplicateTags) {
                graph.issue(ConversionIssueCode.INVALID_NODE, path)
                return@forEachIndexed
            }
            if (outbound in seen) {
                if (type !in serviceTypes) graph.duplicates++
                return@forEachIndexed
            }

            val tag = outbound.text("tag")
            when (type) {
                "direct", "block" -> addServiceTarget(graph, outbound, tag, path)
                "dns" -> graph.issue(ConversionIssueCode.UNSUPPORTED_FIELD, path)
                "selector", "urltest" -> addGroup(graph, outbound, tag, type, path)
                else -> if (!addNode(graph, outbound, tag, type, path)) return@forEachIndexed
            }
            seen.add(outbound)
        }
        return graph
    }

    private fun addServiceTarget(graph: SingBoxGraph, outbound: JsonObject, tag: String, path: String) {
        if (outbound.keys.any { it !in setOf("type", "tag") }) {
            graph.issue(ConversionIssueCode.UNSUPPORTED_FIELD, path)
        } else if (tag.isNotBlank()) {
            graph.targets[tag] = if (outbound.text("type") == "direct") "DIRECT" else "REJECT"
        }
    }

    private fun addGroup(graph: SingBoxGraph, outbound: JsonObject, tag: String, type: String, path: String) {
        val name = graph.names.allocate(tag.ifBlank { "Group" })
        if (tag.isNotBlank()) graph.targets[tag] = name
        graph.paths[name] = path
        val group = linkedMapOf<String, Any>(
            "name" to name,
            "type" to if (type == "selector") "select" else "url-test",
            "proxies" to SingBoxConversionValues.jsonStringList(outbound["outbounds"])
        )
        if (type == "urltest") {
            group.putAll(
                mapOf(
                    "url" to outbound.text("url").ifBlank { CoreConstants.AUTO_PROBE_URL },
                    "interval" to ConverterSupport.parseSeconds(outbound.text("interval"), 300),
                    "tolerance" to ((outbound["tolerance"] as? JsonPrimitive)?.intOrNull ?: 50)
                )
            )
        }
        if ("default" in outbound) graph.groupDefaults[name] = outbound.text("default")
        graph.groups[name] = group
        outbound.keys.filterNot {
            it in setOf("type", "tag", "outbounds", "default", "url", "interval", "tolerance")
        }.forEach { graph.issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.options") }
    }

    private fun addNode(graph: SingBoxGraph, outbound: JsonObject, tag: String, type: String, path: String): Boolean {
        val parsed = runCatching {
            SingBoxOutboundValidator.validate(outbound)
            SingBoxOutboundParser.parse(tag, type, outbound)?.toMutableMap()
        }
        val proxy = parsed.getOrNull()
        if (proxy == null || !MihomoProfileChecks.validNode(proxy + ("name" to "Node"))) {
            val rejection = parsed.exceptionOrNull() as? ConversionRejected
            graph.issue(rejection?.code ?: ConversionIssueCode.INVALID_NODE, path + (rejection?.field?.let { ".$it" } ?: ""))
            return false
        }

        val name = graph.names.allocate(tag.ifBlank { "Node" })
        proxy["name"] = name
        graph.nodes[name] = proxy
        graph.paths[name] = path
        if (tag.isNotBlank()) graph.targets[tag] = name
        outbound.text("detour").takeIf(String::isNotBlank)?.let { graph.detours[name] = it }
        SingBoxOutboundParser.reportFields(outbound) { graph.issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.$it") }
        return true
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private companion object {
        val serviceTypes = setOf("direct", "block", "dns", "selector", "urltest")
    }
}
