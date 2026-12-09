package org.mihomet.app.core.config

import kotlinx.serialization.json.*

internal object XrayV2RayOutboundMapper {

    fun vless(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
        // Standard Xray form: settings.vnext[i] = {address, port, users:[{id, flow}]},
        // plus the flat 3x-ui export form: settings = {address, port, id, flow} directly.
        val vnextItem = (settings["vnext"] as? JsonArray)?.firstOrNull() as? JsonObject
        val record: JsonObject? =
            (vnextItem?.get("users") as? JsonArray)?.firstOrNull() as? JsonObject
        val address = (vnextItem?.get("address") ?: settings["address"])?.jsonPrimitive?.contentOrNull
            ?: return null
        val port = (vnextItem?.get("port") ?: settings["port"])?.jsonPrimitive?.intOrNull ?: 443
        val uuid = (record?.get("id") ?: settings["id"])?.jsonPrimitive?.contentOrNull ?: return null
        val flow = (record?.get("flow") ?: settings["flow"])?.jsonPrimitive?.contentOrNull ?: ""

        val map = mutableMapOf<String, Any>(
            "name" to name,
            "type" to "vless",
            "server" to address,
            "port" to port,
            "uuid" to uuid,
            "network" to if (net == "splithttp") "xhttp" else net
        )
        val encryption = (record?.get("encryption") ?: settings["encryption"])?.jsonPrimitive?.contentOrNull
        if (encryption != null && encryption != "none") map["encryption"] = encryption
        if (flow.isNotBlank()) map["flow"] = flow
        map

    }

    fun vmess(
        name: String,
        settings: JsonObject,
        streamSettings: JsonObject,
        net: String,
        security: String
    ): Map<String, Any>? = run {
            // Standard vnext[] form + flat 3x-ui export form (see vless note).
            val vnextItem = (settings["vnext"] as? JsonArray)?.firstOrNull() as? JsonObject
            val record: JsonObject? =
                (vnextItem?.get("users") as? JsonArray)?.firstOrNull() as? JsonObject
            val address = (vnextItem?.get("address") ?: settings["address"])?.jsonPrimitive?.contentOrNull
                ?: return null
            val port = (vnextItem?.get("port") ?: settings["port"])?.jsonPrimitive?.intOrNull ?: 443
            val uuid = (record?.get("id") ?: settings["id"])?.jsonPrimitive?.contentOrNull ?: return null
            val alterId = (record?.get("alterId") ?: settings["alterId"])?.jsonPrimitive?.intOrNull ?: 0
            val cipher = (record?.get("security") ?: settings["security"])?.jsonPrimitive?.contentOrNull
                ?: "auto"

            val map = mutableMapOf<String, Any>(
                "name" to name,
                "type" to "vmess",
                "server" to address,
                "port" to port,
                "uuid" to uuid,
                "alterId" to alterId,
                "cipher" to cipher,
                "network" to if (net == "splithttp") "xhttp" else net
            )
        map

    }

}
