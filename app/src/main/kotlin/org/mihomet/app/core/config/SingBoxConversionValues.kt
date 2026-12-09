package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Small sing-box JSON value readers shared by outbound validation and mapping. */
internal object SingBoxConversionValues {
    fun jsonStringList(element: JsonElement?): List<String> = when (element) {
        null -> emptyList()
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(element.contentOrNull)
        else -> emptyList()
    }

    fun parsePortRange(raw: String): IntRange? {
        val match = Regex("^(\\d+)(?::|-)(\\d+)$").matchEntire(raw.trim())
        if (match == null) return raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }?.let { it..it }
        val start = match.groupValues[1].toIntOrNull() ?: return null
        val end = match.groupValues[2].toIntOrNull() ?: return null
        return if (start in 1..65535 && end in start..65535) start..end else null
    }
}
