package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Maps a validated sing-box outbound into Mihomo proxy fields. */
internal object SingBoxOutboundParser {
    fun reportFields(ob: JsonObject, omitted: (String) -> Unit) {
        val mapped = setOf("type", "tag", "server", "server_port", "uuid", "flow", "password", "username", "user", "version",
            "tls", "transport", "multiplex", "detour", "packet_encoding", "alter_id", "security", "method", "plugin", "plugin_opts",
            "up_mbps", "down_mbps", "up", "down", "auth_str", "obfs", "server_ports", "congestion_control", "congestion_controller",
            "udp_relay_mode", "reduce_rtt", "private_key", "peer_public_key", "pre_shared_key", "local_address", "reserved", "mtu",
            "host_key", "host_key_algorithms", "private_key_path", "network", "udp_over_tcp", "global_padding", "authenticated_length")
        if (ob.keys.any { it !in mapped }) omitted("options")
        val transport = ob["transport"] as? JsonObject
        if (transport != null && transport.keys.any { it in setOf("idle_timeout", "ping_timeout", "permit_without_stream") }) omitted("transport.options")
    }

    fun parse(tag: String, type: String, ob: JsonObject): Map<String, Any>? {
        val server = ob["server"]?.jsonPrimitive?.contentOrNull ?: return null
        val port: Int = (ob["server_port"]?.jsonPrimitive?.intOrNull
            ?: if (type == "hysteria2") SingBoxConversionValues.jsonStringList(ob["server_ports"]).firstNotNullOfOrNull { SingBoxConversionValues.parsePortRange(it)?.first }
            else null)
            ?: return null
        val proxy = when (type) {
            "vless", "vmess", "trojan" -> SingBoxV2RayOutboundMapper.parse(type, tag, server, port, ob)
            "hysteria", "hysteria2", "tuic" -> SingBoxDatagramOutboundMapper.parse(type, tag, server, port, ob)
            "shadowsocks", "http", "anytls", "wireguard", "ssh", "socks" ->
                SingBoxOtherOutboundMapper.parse(type, tag, server, port, ob)
            else -> null
        }?.toMutableMap() ?: return null
        SingBoxOutboundSupport.applySingBoxTls(proxy, ob["tls"] as? JsonObject, server)
        SingBoxOutboundSupport.applySingBoxTransport(proxy, ob["transport"] as? JsonObject)
        SingBoxOutboundSupport.applyMultiplex(proxy, ob["multiplex"] as? JsonObject)
        if ((ob["network"] as? JsonPrimitive)?.contentOrNull == "tcp") proxy["udp"] = false
        return proxy
    }
}
