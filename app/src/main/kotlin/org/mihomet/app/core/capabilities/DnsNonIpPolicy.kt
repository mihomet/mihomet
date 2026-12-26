package org.mihomet.app.core.capabilities

import org.mihomet.app.core.config.MihomoProfileChecks

/** Revision 1 applies only to a named, static DNS outbound, never global DNS or providers. */
internal object DnsNonIpPolicy {
    const val KEY = "xray-non-ip-query"
    const val CAPTURE = "xray-dns-capture"
    private val modes = setOf("empty", "reject", "drop")
    private val fields = setOf("name", "type", KEY, "udp", "tfo", "mptcp", "interface-name", "routing-mark", "ip-version")

    // Recognize decoder aliases in order to reject them, not to silently enable the feature.
    fun matches(key: String?): Boolean = key != null && key.length == KEY.length &&
        key.replace('_', '-').equals(KEY, ignoreCase = true)

    fun matchesCapture(key: String?): Boolean = key != null && key.length == CAPTURE.length &&
        key.replace('_', '-').equals(CAPTURE, ignoreCase = true)

    // TUN hijack and root's loopback listener receive DNS before the normal route table.
    // Only an explicit, named binding extends an outbound policy to those two paths.
    fun capture(root: Map<*, *>, policies: Map<String, String>): String? {
        if (CAPTURE !in root) return null
        val name = root[CAPTURE] as? String ?: CoreCapabilities.refuse()
        val rules = root["rules"] as? List<*> ?: CoreCapabilities.refuse()
        if (name !in policies || name != name.trim() || ',' in name || "DST-PORT,53,$name" !in rules ||
            ("mode" in root && root["mode"] != "rule") ||
            (root["proxies"] as List<*>).count { it is Map<*, *> && it["name"] == name } != 1) {
            CoreCapabilities.refuse()
        }
        return name
    }

    fun policies(root: Map<*, *>): Map<String, String> = buildMap {
        for (proxy in root["proxies"] as? List<*> ?: return@buildMap) {
            if (proxy !is Map<*, *> || KEY !in proxy) continue
            val name = proxy["name"] as? String ?: CoreCapabilities.refuse()
            val mode = proxy[KEY] as? String ?: CoreCapabilities.refuse()
            if (proxy["type"] != "dns" || name.isBlank() || name in MihomoProfileChecks.builtins ||
                mode !in modes || proxy.keys.any { it !in fields } || ("udp" in proxy && proxy["udp"] != true) ||
                put(name, mode) != null) {
                CoreCapabilities.refuse()
            }
        }
    }
}
