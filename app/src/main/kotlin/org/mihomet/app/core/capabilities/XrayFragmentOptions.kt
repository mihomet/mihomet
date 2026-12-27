package org.mihomet.app.core.capabilities

/** Same compact grammar and limits as transport/xrayfragment in the patched core. */
internal object XrayFragmentOptions {
    fun valid(proxy: Map<*, *>, option: String): Boolean {
        if (proxy["network"] !in setOf(null, "", "tcp", "ws", "grpc")) return false
        if (proxy["type"] != "trojan" && !(proxy["type"] == "vless" && proxy["tls"] == true)) return false
        return validSetting(option)
    }

    fun validSetting(option: String): Boolean {
        if (option.length > 2048) return false
        val parts = option.split(':')
        return parts.size == 4 && parts[0] == "tlshello" &&
            series(parts[1], 65535) && !parts[1].substringAfterLast(',').startsWith('0') &&
            series(parts[2], 1000) && range(parts[3], 65535)
    }

    private fun series(value: String, limit: Int): Boolean {
        val fields = value.split(',')
        return fields.size <= 64 && fields.all { range(it, limit) }
    }

    fun range(value: String, limit: Int): Boolean {
        val left = value.substringBefore('-')
        val right = value.substringAfter('-')
        val min = left.toIntOrNull() ?: return false
        val max = right.toIntOrNull() ?: return false
        return min in 0..limit && max in min..limit && left == min.toString() && right == max.toString()
    }
}
