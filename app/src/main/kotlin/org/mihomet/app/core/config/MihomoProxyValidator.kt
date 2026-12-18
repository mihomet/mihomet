package org.mihomet.app.core.config

/** Structural validation for Mihomo proxy node maps before YAML emission. */
internal object MihomoProxyValidator {
    private val proxyTypes = setOf(
        "ss", "ssr", "socks5", "http", "vmess", "vless", "snell", "trojan", "hysteria", "hysteria2",
        "wireguard", "tuic", "shadowquic", "gost-relay", "direct", "dns", "reject", "rematch", "ssh",
        "mieru", "anytls", "sudoku", "masque"
    )

    fun valid(node: Map<*, *>): Boolean {
        if (node["type"] !in proxyTypes) return false
        if ((node["name"] as? String).isNullOrBlank() || (node["type"] as? String).isNullOrBlank()) return false
        if (node["type"] in setOf("direct", "reject", "dns")) return true
        if (node["type"] == "wireguard" && (node["peers"] as? List<*>)?.isNotEmpty() == true) {
            return !(node["private-key"] as? String).isNullOrBlank() && (node["peers"] as List<*>).all {
                it is Map<*, *> && endpoint(it) && !(it["public-key"] as? String).isNullOrBlank()
            }
        }
        if (node["type"] == "rematch") return node["target-rematch-name"] is String || node["target-sub-rule"] is String
        if (node["type"] == "mieru" && !(node["port-range"] as? String).isNullOrBlank()) {
            return !(node["server"] as? String).isNullOrBlank() && !(node["username"] as? String).isNullOrBlank() &&
                !(node["password"] as? String).isNullOrBlank()
        }
        if (!endpoint(node)) return false
        if (node["type"] == "ss" && node["cipher"].toString().startsWith("2022-")) {
            val keyLength = when (node["cipher"]) {
                "2022-blake3-aes-128-gcm" -> 16
                "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305" -> 32
                else -> return false
            }
            if (node["password"].toString().split(':').any { key ->
                runCatching { java.util.Base64.getDecoder().decode(key).size }.getOrNull() != keyLength
            }) return false
        }
        if (node["type"] == "vless" && !validVlessEncryption(node["encryption"])) return false
        if (node["type"] == "snell" && !validSnell(node)) return false
        val credentials = when (node["type"]) {
            "vless", "vmess" -> listOf("uuid")
            "ss" -> listOf("cipher", "password")
            "trojan", "anytls" -> listOf("password")
            "wireguard" -> listOf("private-key", "public-key")
            "snell" -> listOf("psk")
            else -> emptyList()
        }
        return credentials.all { !(node[it] as? String).isNullOrBlank() }
    }

    /** Structural counterpart of the pinned VLESS encryption factory and padding parser. */
    private fun validVlessEncryption(value: Any?): Boolean {
        if (value == null || value == "" || value == "none") return true
        if (value !is String) return false
        val parts = value.split('.')
        if (parts.size < 4 || parts[0] != "mlkem768x25519plus" ||
            parts[1] !in setOf("native", "xorpub", "random") || parts[2] !in setOf("0rtt", "1rtt")) return false
        val (keys, padding) = parts.drop(3).partition { it.length >= 20 }
        if (keys.isEmpty() || keys.any { key ->
            !key.matches(Regex("[A-Za-z0-9_-]+")) ||
                runCatching { java.util.Base64.getUrlDecoder().decode(key).size }.getOrNull() !in setOf(32, 1184)
        }) return false
        var maxPadding = 0L
        padding.forEachIndexed { index, block ->
            val numbers = block.split('-').map { it.toIntOrNull() }
            if (numbers.size != 3 || numbers.any { it == null || it < 0 }) return false
            val probability = requireNotNull(numbers[0])
            val min = requireNotNull(numbers[1])
            val max = requireNotNull(numbers[2])
            if (index == 0 && (probability < 100 || min < 35 || max < 35)) return false
            if (index % 2 == 0) maxPadding += maxOf(min, max)
        }
        return maxPadding <= 65553
    }

    private fun validSnell(node: Map<*, *>): Boolean {
        val version = node["version"]?.toString()?.toIntOrNull() ?: if (node["version"] == null) 1 else return false
        if (version !in 1..6 || version < 3 && node["udp"] == true) return false
        val mode = node["mode"]?.toString().orEmpty()
        if (mode.isNotEmpty() && (version != 6 || mode !in setOf("default", "unshaped", "unsafe-raw"))) return false
        // ClientID support is newer than our pin; never silently discard per-user authentication.
        if (!node["userkey"]?.toString().isNullOrEmpty()) return false
        return version != 6 || ((node["psk"] as? String)?.toByteArray(Charsets.UTF_8)?.size in 12..255 &&
            (node["obfs-opts"] as? Map<*, *>)?.get("mode") !in setOf("http", "tls"))
    }

    private fun endpoint(node: Map<*, *>): Boolean = !(node["server"] as? String).isNullOrBlank() &&
        node["port"].toString().toIntOrNull() in 1..65535
}
