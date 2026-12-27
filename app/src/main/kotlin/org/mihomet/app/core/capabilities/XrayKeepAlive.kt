package org.mihomet.app.core.capabilities

internal object XrayKeepAlive {
    fun valid(proxy: Map<*, *>, setting: String): Boolean {
        if (proxy["type"] !in setOf("vless", "trojan") || "dialer-proxy" in proxy ||
            proxy["network"] !in setOf(null, "", "tcp", "ws", "grpc") || setting.length > 23
        ) return false
        val idle = setting.substringBefore(':').toIntOrNull() ?: return false
        val interval = setting.substringAfter(':').toIntOrNull() ?: return false
        return setting == "$idle:$interval" && idle <= 32767 && interval <= 32767 && idle.toLong() * interval >= 0
    }
}
