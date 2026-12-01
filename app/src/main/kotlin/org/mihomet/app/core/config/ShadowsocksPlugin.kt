package org.mihomet.app.core.config

/** SIP003 options shared by URI and sing-box; unrepresentable plugin behavior rejects the node. */
internal object ShadowsocksPlugin {
    fun apply(map: MutableMap<String, Any>, plugin: String, raw: String) {
        val options = raw.split(';').filter(String::isNotBlank).associate {
            it.substringBefore('=') to it.substringAfter('=', "")
        }
        val output = linkedMapOf<String, Any>()
        when (plugin) {
            "obfs-local", "simple-obfs" -> {
                requirePortable(options.keys.all { it in setOf("obfs", "obfs-host") }, "plugin")
                val mode = options["obfs"] ?: "http"
                requirePortable(mode in setOf("http", "tls"), "plugin", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
                map["plugin"] = "obfs"
                output["mode"] = mode
                options["obfs-host"]?.let { output["host"] = it }
            }
            "v2ray-plugin" -> {
                requirePortable(options.keys.all { it in setOf("mode", "host", "path", "tls", "mux") }, "plugin")
                requirePortable(options["mode"].let { it == null || it == "websocket" }, "plugin", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
                map["plugin"] = plugin
                output["mode"] = "websocket"
                listOf("host", "path").forEach { key -> options[key]?.let { output[key] = it } }
                for (key in listOf("tls", "mux")) if (key in options) {
                    requirePortable(options[key] in setOf("", "true", "false", "1", "0"), "plugin")
                    output[key] = options[key] in setOf("", "true", "1")
                }
            }
            else -> throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_TRANSPORT, "plugin")
        }
        map["plugin-opts"] = output
    }
}
