package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object SingBoxTransportValidator {
    fun validate(type: String, rawTransport: JsonElement?) {
        requirePortable(rawTransport == null || rawTransport is JsonObject, "transport")
        val transport = rawTransport as? JsonObject ?: return
        val network = (transport["type"] as? JsonPrimitive)?.contentOrNull
        val allowed = when (type) {
            "vless", "vmess" -> setOf("ws", "httpupgrade", "grpc", "http", "h2")
            "trojan" -> setOf("ws", "httpupgrade", "grpc")
            else -> emptySet()
        }
        requirePortable(network in allowed, "transport", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        val fields = when (network) {
            "ws" -> setOf("type", "path", "headers", "max_early_data", "early_data_header_name")
            "httpupgrade" -> setOf("type", "path", "host", "headers")
            "grpc" -> setOf("type", "service_name", "idle_timeout", "ping_timeout", "permit_without_stream")
            else -> setOf("type", "path", "host")
        }
        require(transport.keys.all { it in fields })
        requirePortable(transport["type"] is JsonPrimitive, "transport.type")
        requirePortable(transport["path"] == null || transport["path"] is JsonPrimitive, "transport.path")
        requirePortable(transport["host"] == null || transport["host"] is JsonPrimitive || transport["host"] is JsonArray, "transport.host")
        validateHeaders(transport["headers"])
        if (network in setOf("http", "h2")) {
            // HTTP/1 without TLS differs; with TLS the pinned .3 core stalls against sing-box 1.14.7.
            // Re-enable only after the source-control + Android wire regression passes.
            throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_TRANSPORT, "transport")
        }
    }

    private fun validateHeaders(value: JsonElement?) {
        if (value == null) return
        val headers = value as? JsonObject ?: throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
        headers.values.forEach { header ->
            val valid = when (header) {
                is JsonPrimitive -> header.isString
                is JsonArray -> header.size == 1 && (header.singleOrNull() as? JsonPrimitive)?.isString == true
                else -> false
            }
            requirePortable(valid, "transport.headers")
        }
    }
}
