package org.mihomet.app.core.config

import kotlinx.serialization.json.*

/** Coordinates portability checks at the sing-box-to-Mihomo boundary. */
internal object SingBoxOutboundValidator {
    fun validate(outbound: JsonObject) {
        val type = outbound.text("type")
        require(outbound.text("server").isNotBlank())
        validateServerPort(outbound, type)
        require(type != "shadowtls") // The pinned core has wrappers, not a standalone ShadowTLS outbound.
        SingBoxTlsValidator.validate(type, outbound.text("server"), outbound["tls"])
        SingBoxTransportValidator.validate(type, outbound["transport"])
        SingBoxProtocolOptionsValidator.validate(outbound, type)
    }

    private fun validateServerPort(outbound: JsonObject, type: String) {
        val rawPort = outbound["server_port"]
        val port = (rawPort as? JsonPrimitive)?.intOrNull
        if (rawPort == null && type == "hysteria2") {
            requirePortable(SingBoxProtocolOptionsValidator.validServerPorts(outbound["server_ports"]), "server_ports", ConversionIssueCode.INVALID_NODE)
        } else {
            require(port in 1..65535)
        }
        if (rawPort != null && type == "hysteria2" && outbound["server_ports"] != null) {
            requirePortable(SingBoxProtocolOptionsValidator.validServerPorts(outbound["server_ports"]), "server_ports", ConversionIssueCode.INVALID_NODE)
        }
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
}
