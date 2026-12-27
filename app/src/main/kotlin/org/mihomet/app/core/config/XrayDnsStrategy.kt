package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

internal enum class XrayDnsStrategy(val wireName: String) {
    IP("UseIP"), IPV4("UseIPv4"), IPV6("UseIPv6"), SYSTEM("UseSystem");

    companion object {
        const val IPV4_MARKER = "x-mihomet-dns-ipv4-only"

        // Match Xray's resolveQueryStrategy aliases. Unknown input must still produce a report.
        fun parse(value: JsonElement?): XrayDnsStrategy? {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            return when (text.lowercase()) {
                "useip", "use_ip", "use-ip" -> IP
                "useip4", "useipv4", "use_ip4", "use_ipv4", "use_ip_v4", "use-ip4", "use-ipv4", "use-ip-v4" -> IPV4
                "useip6", "useipv6", "use_ip6", "use_ipv6", "use_ip_v6", "use-ip6", "use-ipv6", "use-ip-v6" -> IPV6
                "usesys", "usesystem", "use_sys", "use_system", "use-sys", "use-system" -> SYSTEM
                else -> null
            }
        }
    }
}
