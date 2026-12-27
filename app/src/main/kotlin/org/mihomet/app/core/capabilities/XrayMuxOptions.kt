package org.mihomet.app.core.capabilities

internal object XrayMuxOptions {
    fun valid(proxy: Map<*, *>, option: String): Boolean {
        if (option.length !in 9..18 || proxy["type"] != "vless" ||
            proxy["network"] !in setOf(null, "", "tcp", "ws") || proxy["flow"] !in setOf(null, "") ||
            listOf("packet-encoding", "packet-addr", "smux", "xudp").any { it in proxy }
        ) return false
        val parts = option.split(':')
        return parts.size == 3 && parts.last() in setOf("reject", "allow") &&
            parts.take(2).all { it.toShortOrNull()?.let { n -> n >= 0 && n.toString() == it } == true }
    }
}
