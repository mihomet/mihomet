package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.mihomet.app.BuildConfig

/** A partially translated alternative must never shadow the primary policy. */
internal object XrayScopeRules {
    fun translate(
        scope: XrayConfigScope,
        member: String,
        nativeBitTorrent: Boolean,
        resolverRules: Int,
        services: Map<String, String>
    ): List<String>? {
        val routing = scope.item.obj("routing")
        if (routing.keys.any { it !in setOf("rules", "domainStrategy", "domainMatcher") }) return null
        // Legacy lookup backend selection does not change domain predicates.
        routing["domainMatcher"]?.let {
            if (it !is JsonPrimitive || !it.isString || it.content !in setOf("hybrid", "linear")) return null
        }
        val strategy = if ("domainStrategy" in routing)
            XraySourceFields.strategy(routing["domainStrategy"], routing = true) ?: return null else "AsIs"
        val inbound = XrayInboundRoutes(scope.item, nativeBitTorrent)
        val initial = mutableListOf<String>()
        val retry = mutableListOf<String>()
        val allIPs = strategy != "AsIs" && BuildConfig.XRAY_ROUTING_IPS
        for (entry in routing.array("rules").drop(resolverRules)) {
            val rule = entry as? JsonObject ?: return null
            if ("balancerTag" in rule || "ruleTag" in rule) return null
            val tag = (rule["outboundTag"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val target = services[tag] ?: scope.targets[tag]?.takeIf {
                it == member || it == "DIRECT" || it == "REJECT"
            } ?: return null
            initial += XrayRouting.convert(rule, target, strategy != "IPOnDemand", inbound, allIPs) ?: return null
            if ("ip" in rule && strategy != "AsIs") {
                if (!allIPs) return null
                if (strategy == "IPIfNonMatch") retry += XrayRouting.convert(rule, target, false, inbound, true) ?: return null
            }
        }
        return initial + retry + "MATCH,$member"
    }
}
