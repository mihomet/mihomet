package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Project declared local proxy inputs onto the optional mixed listener. Never open source ports. */
internal class XrayInboundRoutes(config: JsonObject, nativeBitTorrent: Boolean) {
    private val listeners = config.array("inbounds")
    val canSniffBitTorrent = nativeBitTorrent && listeners.isNotEmpty() && listeners.all {
        val inbound = it as? JsonObject ?: return@all false
        val sniff = inbound.obj("sniffing")
        inbound.text("protocol") in setOf("http", "socks") &&
            sniff["enabled"] == JsonPrimitive(true) &&
            (sniff["metadataOnly"] ?: JsonPrimitive(false)) == JsonPrimitive(false)
    }

    private val byTag = mutableMapOf<String, Set<String>>()
    private val ambiguous = mutableSetOf<String>()
    private val reserved = buildSet {
        val dns = config.obj("dns")
        add(dns.text("tag"))
        dns.array("servers").forEach { add((it as? JsonObject)?.text("tag").orEmpty()) }
        add(config.obj("api").text("tag"))
        add("")
    }

    init {
        val seen = mutableSetOf<String>()
        for (element in listeners) {
            val inbound = element as? JsonObject ?: continue
            val tag = (inbound["tag"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            if (!seen.add(tag)) ambiguous.add(tag)
            val types = when (inbound.text("protocol")) {
                // Xray's SOCKS listener also dispatches HTTP and CONNECT. A partial selection
                // of overlapping listeners cannot be distinguished on a shared mixed port.
                "socks" -> setOf("SOCKS", "HTTP", "HTTPS")
                "http" -> setOf("HTTP", "HTTPS")
                else -> continue
            }
            if (tag in reserved || tag.isBlank() || !compatible(inbound)) ambiguous.add(tag)
            byTag[tag] = types
        }
    }

    private fun compatible(inbound: JsonObject): Boolean {
        if ("listen" in inbound && inbound.text("listen") !in setOf("127.0.0.1", "::1", "localhost")) return false
        if ("streamSettings" in inbound || "allocate" in inbound) return false
        if ("settings" in inbound && inbound["settings"] !is JsonObject) return false
        val settings = inbound.obj("settings")
        if ("accounts" in settings && settings["accounts"] != JsonArray(emptyList())) return false
        if ("auth" in settings && settings["auth"] != JsonPrimitive("noauth")) return false
        if ("allowTransparent" in settings && settings["allowTransparent"] != JsonPrimitive(false)) return false
        return inbound.text("protocol") != "socks" || settings["udp"] == JsonPrimitive(true)
    }

    fun match(tags: List<String>): String? {
        val selected = tags.toSet()
        if (selected.isEmpty() || selected.any { it !in byTag || it in ambiguous }) return null
        val types = selected.flatMapTo(mutableSetOf()) { byTag.getValue(it) }
        if (byTag.any { (tag, other) -> tag !in selected && other.any(types::contains) }) return null
        return "IN-TYPE," + listOf("SOCKS", "HTTP", "HTTPS").filter(types::contains).joinToString("/")
    }
}

// Only offer the app-owned equivalent for explicit loopback listeners. This never
// authorizes opening ports or trusting any credentials supplied by the profile.
internal fun isLocalProxySet(config: JsonObject): Boolean = config.array("inbounds").all { value ->
    val inbound = value as? JsonObject ?: return@all false
    val settings = inbound["settings"] as? JsonObject ?: return@all false
    inbound.text("listen") == org.mihomet.app.core.CoreConstants.LOOPBACK_IPV4 &&
        inbound.keys.all { it in setOf("listen", "port", "tag", "protocol", "settings", "sniffing") } &&
        when (inbound.text("protocol")) {
            "socks" -> settings.keys.all { it == "auth" || it == "udp" } &&
                (settings["auth"] ?: JsonPrimitive("noauth")) == JsonPrimitive("noauth") &&
                settings["udp"] == JsonPrimitive(true)
            "http" -> settings.keys.all { it == "allowTransparent" } &&
                (settings["allowTransparent"] ?: JsonPrimitive(false)) == JsonPrimitive(false)
            else -> false
        }
}
