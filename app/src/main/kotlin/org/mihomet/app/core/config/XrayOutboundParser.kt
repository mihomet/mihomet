package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Dispatches an already expanded Xray outbound to its protocol mapper. */
internal object XrayOutboundParser {
    fun parse(
        name: String,
        protocol: String,
        settings: JsonObject,
        streamSettings: JsonObject
    ): Map<String, Any>? {
        val rawNetwork = XrayTransportOptions.network(streamSettings)
        val network = when (rawNetwork) {
            "raw" -> "tcp"
            "websocket" -> "ws"
            else -> rawNetwork
        }
        val security = streamSettings.text("security")
        return when (protocol.lowercase()) {
            "vless" -> XrayV2RayOutboundMapper.vless(name, settings, streamSettings, network, security)
            "vmess" -> XrayV2RayOutboundMapper.vmess(name, settings, streamSettings, network, security)
            "hysteria" -> XrayDatagramOutboundMapper.hysteria(name, settings, streamSettings, network, security)
            "hysteria2" -> XrayDatagramOutboundMapper.hysteria2(name, settings, streamSettings, network, security)
            "tuic" -> XrayDatagramOutboundMapper.tuic(name, settings, streamSettings, network, security)
            "shadowsocks" -> XrayOtherOutboundMapper.shadowsocks(name, settings, streamSettings, network, security)
            "trojan" -> XrayOtherOutboundMapper.trojan(name, settings, streamSettings, network, security)
            "http" -> XrayOtherOutboundMapper.http(name, settings, streamSettings, network, security)
            "socks" -> XrayOtherOutboundMapper.socks(name, settings, streamSettings, network, security)
            "wireguard" -> XrayWireGuardOutboundMapper.parse(name, settings)
            else -> null
        }
    }
}
