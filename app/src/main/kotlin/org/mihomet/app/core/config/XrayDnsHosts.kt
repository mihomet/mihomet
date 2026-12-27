package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/** Full-name Xray hosts only. Never reinterpret a pattern, alias or response code as a Mihomo wildcard. */
internal object XrayDnsHosts {
    const val MARKER = "x-mihomet-imported-hosts"
    private val label = Regex("[a-zA-Z0-9_](?:[a-zA-Z0-9_-]{0,61}[a-zA-Z0-9_])?")
    private val ipv6 = Regex("[a-fA-F0-9:.]{2,45}")

    fun read(source: JsonElement?, unsupported: () -> Unit): Map<String, List<String>> {
        if (source == null) return emptyMap()
        if (source !is JsonObject) {
            unsupported()
            return emptyMap()
        }
        val result = linkedMapOf<String, List<String>>()
        val seen = mutableSetOf<String>()
        var partial = false
        for ((key, value) in source) {
            val name = key.removePrefix("full:").lowercase()
            val addresses = if (value is JsonArray) value else listOf(value)
            val ips = addresses.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            if (!seen.add(name)) {
                result.remove(name)
                partial = true
            } else if (name.length > 253 || name == "localhost" || name.split('.').any { !label.matches(it) } ||
                ips.isEmpty() || ips.size != addresses.size || !ips.all(::literal)) {
                partial = true
            } else {
                result[name] = ips
            }
        }
        if (partial) unsupported()
        return result
    }

    private fun literal(value: String): Boolean {
        if (':' !in value) {
            if (value.length !in 7..15) return false
            val parts = value.split('.')
            return parts.size == 4 && parts.all {
                val n = it.toIntOrNull()
                n != null && n in 0..255 && n.toString() == it
            }
        }
        // Only a colon-containing numeric literal reaches the platform parser. No DNS lookups.
        if (!ipv6.matches(value)) return false
        return try {
            InetAddress.getByName(value) is Inet6Address
        } catch (_: UnknownHostException) {
            false
        }
    }
}
