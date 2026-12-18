package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Reads Happ routing links, raw routing JSON and their encoded payload form. */
internal object HappRoutingInputReader {
    private val routingKeys = setOf("directsites", "proxysites", "blocksites", "directip", "proxyip", "blockip")

    fun isDeepLink(content: String): Boolean = content.trim().startsWith("happ://routing/", ignoreCase = true)

    fun isRoutingObject(element: JsonElement): Boolean =
        (element as? JsonObject)?.keys?.any { it.lowercase() in routingKeys } == true

    fun read(content: String): JsonObject {
        val trimmed = content.trim()
        val jsonPayload = if (isDeepLink(trimmed)) {
            val body = trimmed.substringAfter("://").substringAfter('/').substringBefore('#').substringBefore('?')
            val rawPart = if (body.substringBefore('/').lowercase() in setOf("add", "onadd")) body.substringAfter('/') else body
            val unescaped = runCatching {
                URLDecoder.decode(rawPart.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrDefault(rawPart)
            if (unescaped.startsWith("{")) unescaped else ConverterSupport.decodeBase64(unescaped)
        } else if (trimmed.startsWith("{")) {
            trimmed
        } else {
            runCatching { ConverterSupport.decodeBase64(trimmed) }.getOrDefault(trimmed)
        }
        return ConverterSupport.json.parseToJsonElement(jsonPayload).jsonObject
    }
}
