package org.mihomet.app.core.config


/** Protocol-specific URI to Mihomo mappings. */
internal object UriShadowsocksParser {
    fun parseShadowsocksUri(uri: String, name: String): Map<String, Any>? {
        val noScheme = uri.removePrefix("ss://")
        return if (noScheme.contains("@")) {
            // SIP002: ss://userinfo@host:port — userinfo is either websafe-base64(cipher:password)
            // or, with SS2022 panels (3x-ui etc.), a percent-encoded plain "cipher:psk[:ipsk]"
            val atIdx = noScheme.lastIndexOf('@')
            val userinfo = noScheme.substring(0, atIdx)
            val rest = noScheme.substring(atIdx + 1)
            val (method, password) = decodeShadowsocksUserinfo(userinfo) ?: return null
            val qIdx = rest.indexOf('?')
            val hostPort = if (qIdx != -1) rest.substring(0, qIdx) else rest
            val (server, rawPort) = UriLinkSupport.parseHostPort(hostPort) ?: return null
            val map = mutableMapOf<String, Any>(
                "name" to name,
                "type" to "ss",
                "server" to server,
                "port" to (UriLinkSupport.parsePort(rawPort, 8388)),
                "cipher" to method,
                "password" to password,
                "udp" to true
            )
            // SIP003 plugin (simple-obfs / v2ray-plugin) -> mihomo plugin + plugin-opts
            if (qIdx != -1) {
                val params = UriLinkSupport.parseQueryParams(rest.substring(qIdx + 1))
                val pluginParam = params["plugin"]
                if (!pluginParam.isNullOrBlank()) {
                    ShadowsocksPlugin.apply(map, pluginParam.substringBefore(';'), pluginParam.substringAfter(';', ""))
                }
            }
            map
        } else {
            val decoded = ConverterSupport.decodeBase64(noScheme)
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx == -1) return null
            val userinfo = decoded.substring(0, atIdx)
            val hp = decoded.substring(atIdx + 1)
            val upParts = userinfo.split(":", limit = 2)
            val hostPort = UriLinkSupport.parseHostPort(hp) ?: return null
            if (upParts.size != 2) return null
            mutableMapOf(
                "name" to name,
                "type" to "ss",
                "server" to hostPort.first,
                "port" to (UriLinkSupport.parsePort(hostPort.second, 8388)),
                "cipher" to upParts[0],
                "password" to upParts[1]
            )
        }
    }

    /**
     * Decodes the SIP002 userinfo part of an ss:// link into (cipher, password).
     */

    fun decodeShadowsocksUserinfo(userinfo: String): Pair<String, String>? {
        val raw = UriLinkSupport.decodeComponent(userinfo)
        val decoded = if (':' in raw) raw else ConverterSupport.decodeBase64(raw)
        val method = decoded.substringBefore(':')
        val password = decoded.substringAfter(':', "")
        return if (method.isNotBlank() && password.isNotBlank()) method to password else null
    }

}
