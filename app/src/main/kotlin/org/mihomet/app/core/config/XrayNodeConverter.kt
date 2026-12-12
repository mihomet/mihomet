package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** Converts one already-expanded Xray outbound candidate into a Mihomo proxy. */
internal object XrayNodeConverter {
    fun convert(
        outbound: JsonObject,
        settings: JsonObject,
        label: String,
        path: String,
        issue: (ConversionIssueCode, String) -> Unit
    ): MutableMap<String, Any>? {
        val protocol = outbound.text("protocol").lowercase()
        if (!XraySourceFields.validShape(outbound)) {
            issue(ConversionIssueCode.INVALID_NODE, path)
            return null
        }
        val stream = outbound.obj("streamSettings")
        if (!XrayTransportOptions.validReality(stream)) {
            issue(ConversionIssueCode.INVALID_NODE, "$path.streamSettings.realitySettings")
            return null
        }
        if (settings["port"] != null && (settings["port"] as? JsonPrimitive)?.intOrNull !in 1..65535) {
            issue(ConversionIssueCode.INVALID_NODE, "$path.port")
            return null
        }
        if (!XrayTransportOptions.supported(protocol, stream)) {
            issue(ConversionIssueCode.UNSUPPORTED_TRANSPORT, "$path.streamSettings")
            return null
        }
        val proxy = runCatching {
            XrayOutboundParser.parse(label, protocol, settings, stream)?.toMutableMap()
        }.getOrNull()
        if (proxy == null || !MihomoProfileChecks.validNode(proxy + ("name" to "Node"))) {
            issue(ConversionIssueCode.INVALID_NODE, path)
            return null
        }
        try {
            XraySourceFields.reportUnmappedFields(outbound, settings) { field ->
                issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.$field")
            }
            XrayStreamOptionsMapper.apply(proxy, protocol, settings, stream) { field ->
                issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.$field")
            }
        } catch (_: IllegalArgumentException) {
            issue(ConversionIssueCode.UNSUPPORTED_TRANSPORT, path)
            return null
        }
        // Validate the converted node in its profile position so REALITY marker
        // placement is checked against an actual outbound, rather than treating
        // the node map itself as an arbitrary top-level document.
        if (runCatching {
                org.mihomet.app.core.capabilities.RealityVerification.validateTree(
                    mapOf("proxies" to listOf(proxy))
                )
            }.isFailure) {
            issue(ConversionIssueCode.UNSUPPORTED_TRANSPORT, "$path.streamSettings.realitySettings")
            return null
        }
        val mux = outbound.obj("mux")["enabled"]
        if (mux != null && (mux as? JsonPrimitive)?.booleanOrNull == null) {
            issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.mux.enabled")
        }
        if ((mux as? JsonPrimitive)?.booleanOrNull == true) {
            issue(ConversionIssueCode.MUX_UNSUPPORTED, "$path.mux")
        }
        val dialer = outbound.obj("proxySettings").text("tag")
            .ifBlank { stream.obj("sockopt").text("dialerProxy") }
        if (dialer.isNotBlank()) proxy["dialer-proxy"] = dialer
        if ((outbound.obj("proxySettings")["transportLayer"] as? JsonPrimitive)?.booleanOrNull == false) {
            issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.proxySettings.transportLayer")
        }
        return proxy
    }
}
