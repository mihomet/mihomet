package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Applies transport, socket and protocol options after protocol-specific fields are mapped. */
internal object XrayStreamOptionsMapper {
    private val knownStreamFields = setOf(
        "network", "method", "security", "tlsSettings", "xtlsSettings", "realitySettings", "tcpSettings", "rawSettings",
        "wsSettings", "grpcSettings", "xhttpSettings", "splithttpSettings", "httpSettings", "httpupgradeSettings",
        "kcpSettings", "mkcpSettings", "sockopt", "allowInsecure", "hysteriaSettings"
    )

    fun apply(
        proxy: MutableMap<String, Any>,
        protocol: String,
        settings: JsonObject,
        stream: JsonObject,
        omitted: (String) -> Unit
    ) {
        for (key in stream.keys) {
            if (key in knownStreamFields || key == "finalmask") continue
            omitted("streamSettings.${XraySourceFields.safeName(key)}")
        }
        XrayTlsOptionsMapper.apply(proxy, protocol, stream, omitted)
        XraySocketOptions.apply(proxy, stream.obj("sockopt"), omitted)

        val network = XrayTransportOptions.network(stream)
        val normalizedNetwork = when (network) {
            "raw" -> "tcp"
            "websocket" -> "ws"
            else -> network
        }
        if (protocol in setOf("vless", "vmess", "trojan")) {
            XrayStreamTransportMapper.apply(proxy, normalizedNetwork, stream)
        }
        stream["finalmask"]?.let { mask ->
            if (!XraySourceFields.emptyMask(mask) && !XrayFragment.apply(proxy, mask)) omitted("streamSettings.finalmask")
        }
        val packetEncoding = settings.text("packetEncoding")
        if (packetEncoding.isNotBlank()) {
            if (protocol in setOf("vless", "vmess")) proxy["packet-encoding"] = packetEncoding
            else omitted("settings.packetEncoding")
        }
        if (proxy["type"] == "vless" && proxy["flow"]?.toString()?.let { it.isNotEmpty() && it != "xtls-rprx-vision" } == true) {
            throw IllegalArgumentException("Unsupported VLESS flow")
        }

        val xhttp = stream.obj("xhttpSettings").ifEmpty { stream.obj("splithttpSettings") }
        if (network in setOf("xhttp", "splithttp") && xhttp.isNotEmpty()) {
            proxy["xhttp-opts"] = XrayXHttpOptions.convert(xhttp, omitted)
        }
        val tcp = stream.obj("tcpSettings").ifEmpty { stream.obj("rawSettings") }
        val tcpHeader = tcp.obj("header")
        if (network in setOf("tcp", "raw") && tcpHeader.isNotEmpty() && tcpHeader.text("type") !in setOf("", "none", "http")) {
            throw IllegalArgumentException("Unsupported TCP header")
        }
        if (network == "grpc" && (stream.obj("grpcSettings")["multiMode"] as? JsonPrimitive)?.booleanOrNull == true) {
            proxy["grpc-opts"] = (proxy["grpc-opts"] as? Map<*, *>).orEmpty().filterKeys { it != "grpc-multi-mode" }
            omitted("streamSettings.grpcSettings.multiMode")
        }
    }
}
