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

/** A suggestion for an existing authenticated listener. No credentials or bind addresses are imported. */
data class LocalProxyPorts internal constructor(val socks: Int, val http: Int) {
    override fun toString() = "LocalProxyPorts([private])"

    internal companion object {
        fun common(configs: List<JsonObject>): LocalProxyPorts? {
            var common: LocalProxyPorts? = null
            for (config in configs) {
                if (!isLocalProxySet(config)) return null
                val ports = mutableMapOf<String, Int>()
                for (value in config.array("inbounds")) {
                    val inbound = value as? JsonObject ?: return null
                    val raw = inbound["port"] as? JsonPrimitive ?: return null
                    val port = raw.content.toIntOrNull() ?: return null
                    if (raw != JsonPrimitive(port) || port !in 1024..65535 ||
                        ports.put(inbound.text("protocol"), port) != null
                    ) return null
                }
                val next = LocalProxyPorts(ports["socks"] ?: return null, ports["http"] ?: return null)
                if (next.socks == next.http || common != null && common != next) return null
                common = next
            }
            return common
        }
    }
}

internal object XrayLocalSniff {
    const val KEY = "xray-local-sniff"
    private val protocols = setOf("http", "socks")
    private val overrides = setOf("http", "tls", "quic").map { JsonPrimitive(it) }.toSet()

    fun modes(config: JsonObject): Map<String, String>? {
        if (!isLocalProxySet(config)) return null
        val modes = mutableMapOf<String, String>()
        for (value in config.array("inbounds")) {
            val inbound = value as? JsonObject ?: return null
            val sniff = inbound.obj("sniffing")
            val destinations = sniff["destOverride"] as? JsonArray ?: return null
            if (sniff.keys.any { it !in setOf("enabled", "destOverride", "routeOnly") } ||
                sniff["enabled"] != JsonPrimitive(true) || destinations.size != overrides.size ||
                destinations.toSet() != overrides
            ) return null
            val mode = when (sniff["routeOnly"]) {
                JsonPrimitive(true) -> "route"
                null, JsonPrimitive(false) -> "replace"
                else -> return null
            }
            if (modes.put(inbound.text("protocol"), mode) != null) return null
        }
        return modes.takeIf { it.keys == protocols }
    }

    fun profile(primary: XrayConfigScope?, scopes: List<XrayConfigScope>, keys: Set<String>): Map<String, Any>? {
        if (primary == null || scopes.size != keys.size + 1) return null
        val default = modes(primary.item) ?: return null
        val branches = keys.associateWith { key ->
            val scope = scopes.singleOrNull { it.defaultTarget == key } ?: return null
            if (scope === primary) return null
            modes(scope.item) ?: return null
        }
        return mapOf("default" to default, "branches" to branches)
    }

    fun runtime(value: Any?, rules: Any?): Map<String, Any>? {
        val source = value as? Map<*, *> ?: return null
        val branches = source["branches"] as? Map<*, *> ?: return null
        if (source.keys != setOf("default", "branches") || branches.size > 256 ||
            branches.keys != (rules as? Map<*, *>).orEmpty().keys
        ) return null
        fun valid(raw: Any?) = raw is Map<*, *> && raw.keys == protocols &&
            raw.values.all { it == "route" || it == "replace" }
        val default = source["default"] ?: return null
        if (!valid(default) || branches.any { it.key !is String || !valid(it.value) }) return null
        return mapOf("listener" to "mihomet-local", "default" to default, "branches" to branches)
    }
}
