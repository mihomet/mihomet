package org.mihomet.app.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One Xray/Happ config owns an independent outbound tag namespace. */
internal class XrayConfigScope(val index: Int, val item: JsonObject) {
    // Outbound tags are arbitrary strings, including names like "balancer:foo".
    val targets = linkedMapOf<String, String>()
    val balancerTargets = linkedMapOf<String, String>()
    val members = linkedMapOf<String, List<String>>()
    // Route-only services have no server identity, dialer target or default selection.
    val pendingUseIp = mutableMapOf<String, String>()
    val dnsOutbounds = mutableMapOf<String, Int>()
    val rejectedProofTags = mutableSetOf<String>()
    val unavailableBalancers = mutableSetOf<String>()
    val outbounds = item.array("outbounds")
    val balancers = item.obj("routing").array("balancers").filterIsInstance<JsonObject>()
    var reservedRequests = 0L
    var reservedSamples = 0L
    var defaultTarget: String? = null

    fun isBalancerMember(tag: String): Boolean = balancers.any { balancer ->
        balancer.array("selector").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.any(tag::startsWith)
    }

    fun registerTarget(index: Int, tag: String, target: String) {
        if (index == 0) defaultTarget = target
        if (tag.isNotBlank()) targets[tag] = target
    }
}

internal data class XrayConversionInput(
    val scopes: List<XrayConfigScope>,
    val invalidConfigIndexes: List<Int>
)

/** Detects Xray payloads and normalizes single configs, config arrays and outbound arrays. */
internal object XrayInputReader {
    fun matches(root: JsonElement): Boolean {
        fun matchesConfig(config: JsonObject): Boolean = config["protocol"] is JsonPrimitive ||
            config.array("outbounds").any { (it as? JsonObject)?.get("protocol") is JsonPrimitive } ||
            config.keys.any { it in setOf("routing", "observatory", "burstObservatory") }
        return when (root) {
            is JsonObject -> matchesConfig(root)
            is JsonArray -> root.filterIsInstance<JsonObject>().any(::matchesConfig)
            else -> false
        }
    }

    fun read(root: JsonElement): XrayConversionInput {
        val elements = when (root) {
            is JsonObject -> listOf(root)
            is JsonArray -> root.toList()
            else -> emptyList()
        }
        val objects = elements.filterIsInstance<JsonObject>()
        val outboundArray = objects.isNotEmpty() && objects.all { it["protocol"] != null }
        val scopes = if (outboundArray) {
            listOf(XrayConfigScope(0, JsonObject(mapOf("outbounds" to JsonArray(elements)))))
        } else elements.mapIndexedNotNull { index, item -> (item as? JsonObject)?.let { XrayConfigScope(index, it) } }
        val invalidConfigs = if (outboundArray) emptyList()
            else elements.mapIndexedNotNull { index, item -> index.takeIf { item !is JsonObject } }
        return XrayConversionInput(scopes, invalidConfigs)
    }
}

/** Expands multi-server and multi-user outbound forms into independently checked candidates. */
internal object XrayOutboundExpander {
    fun expand(ob: JsonObject): Sequence<JsonObject?> {
        val settings = ob.obj("settings")
        val servers = settings["vnext"]
        if (servers != null && servers !is JsonNull) {
            if (servers !is JsonArray) return sequenceOf(null)
            return servers.asSequence().flatMap { element ->
                val server = element as? JsonObject ?: return@flatMap sequenceOf(null)
                val users = server["users"] as? JsonArray ?: return@flatMap sequenceOf(null)
                if (users.isEmpty()) return@flatMap sequenceOf(null)
                users.asSequence().map { user ->
                    if (user !is JsonObject) null else JsonObject((settings - "vnext") + (server - "users") + user)
                }
            }
        }
        val generic = settings["servers"]
        if (generic != null && generic !is JsonNull) {
            if (generic !is JsonArray) return sequenceOf(null)
            return generic.asSequence().flatMap { element ->
                val server = element as? JsonObject ?: return@flatMap sequenceOf(null)
                val userField = server["users"]
                if (userField != null && userField !is JsonNull && userField !is JsonArray) return@flatMap sequenceOf(null)
                val users = (userField as? JsonArray).orEmpty().ifEmpty { listOf(XrayJsonValues.empty) }
                users.asSequence().map { user ->
                    if (user !is JsonObject) return@map null
                    val merged = JsonObject(server + if (user.isEmpty()) emptyMap() else mapOf("users" to JsonArray(listOf(user))))
                    if (ob.text("protocol").lowercase() in setOf("trojan", "shadowsocks")) JsonObject(settings + ("servers" to JsonArray(listOf(merged))))
                    else JsonObject((settings - "servers") + merged)
                }
            }
        }
        val users = settings["users"]
        if (ob.text("protocol").lowercase() in setOf("http", "socks") && users != null && users !is JsonNull) {
            if (users !is JsonArray) return sequenceOf(null)
            if (users.isNotEmpty()) return users.asSequence().map { user ->
                if (user !is JsonObject) null else JsonObject(settings + ("users" to JsonArray(listOf(user))))
            }
        }
        return sequenceOf(settings)
    }
}

internal object XrayJsonValues {
    val empty = JsonObject(emptyMap())
}

internal fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: XrayJsonValues.empty
internal fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray)?.toList().orEmpty()
