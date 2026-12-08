package org.mihomet.app.core.config

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/** INI interfaces become one native WireGuard outbound with all representable peers. */
object WireGuardConfParser {
    fun isWireGuardConf(content: String): Boolean =
        Regex("(?im)^\\s*\\[interface]\\s*(?:[#;].*)?$").containsMatchIn(content)

    fun parse(content: String, name: String): Map<String, Any> = read(content, name, mutableListOf())
        ?: throw IllegalArgumentException("Invalid WireGuard interface")

    internal fun convert(content: String): ConversionOutcome {
        val issues = mutableListOf<ConversionIssue>()
        val proxy = runCatching { read(content, "WireGuard", issues) }.getOrNull()
        if (proxy == null && issues.isEmpty()) issues.add(ConversionIssue(ConversionIssueCode.INVALID_NODE, "interface"))
        val report = ConversionReport("wireguard", 1, if (proxy == null) 0 else 1, issues = issues.distinct())
        val yaml = if (proxy == null) "" else Yaml(DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK })
            .dump(mapOf("proxies" to listOf(proxy)))
        return ConversionOutcome(yaml, report.issues.map { ConversionWarning.ConversionLoss(it) }, report, "wireguard")
    }

    private fun read(content: String, name: String, issues: MutableList<ConversionIssue>): Map<String, Any>? {
        val iface = linkedMapOf<String, String>()
        val peers = mutableListOf<MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null
        content.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isBlank() || line.startsWith(';')) return@forEach
            when {
                line.equals("[Interface]", true) -> current = iface
                line.equals("[Peer]", true) -> current = linkedMapOf<String, String>().also(peers::add)
                line.startsWith('[') -> { current = null; issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "sections")) }
                '=' in line -> current?.let { fields ->
                    val key = line.substringBefore('=').trim().lowercase()
                    val value = line.substringAfter('=').trim()
                    fields[key] = if (key in setOf("address", "allowedips", "dns") && key in fields) fields[key] + "," + value else value
                }
            }
        }
        val key = iface["privatekey"]?.takeIf(String::isNotBlank) ?: return null
        val addresses = iface["address"].orEmpty().split(',').map(String::trim).filter(String::isNotBlank)
        if (addresses.isEmpty() || addresses.any { MihomoRuleSyntax.ipTerm(false, it) == null }) return null
        if (addresses.count { ':' in it } > 1 || addresses.count { ':' !in it } > 1) {
            issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "interface.address"))
        }
        val map = linkedMapOf<String, Any>("name" to name, "type" to "wireguard", "private-key" to key, "udp" to true)
        addresses.firstOrNull { ':' !in it }?.let { map["ip"] = it.substringBefore('/') }
        addresses.firstOrNull { ':' in it }?.let { map["ipv6"] = it.substringBefore('/') }
        iface["mtu"]?.let { map["mtu"] = requireNotNull(it.toIntOrNull()).also { mtu -> require(mtu > 0) } }
        iface["dns"]?.let { map["dns"] = it.split(',').map(String::trim) }
        val awgKeys = setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3", "itime")
        val awg = iface.filterKeys { it in awgKeys }.mapValues { (k, v) ->
            if (k in setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "itime")) requireNotNull(v.toIntOrNull()) else v
        }
        if (awg.isNotEmpty()) map["amnezia-wg-option"] = awg
        iface.keys.filterNot { it in setOf("privatekey", "address", "mtu", "dns", "persistentkeepalive") + awgKeys }
            .forEach { issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "interface.options")) }
        val valid = peers.mapIndexedNotNull { index, peer ->
            val node = runCatching {
                val endpoint = requireNotNull(peer["endpoint"])
                val host = endpoint.substringBeforeLast(':').removeSurrounding("[", "]")
                val port = endpoint.substringAfterLast(':').toIntOrNull()
                require(':' in endpoint && host.isNotBlank() && port in 1..65535)
                val publicKey = requireNotNull(peer["publickey"]?.takeIf(String::isNotBlank))
                val allowed = requireNotNull(peer["allowedips"]).split(',').map(String::trim)
                require(allowed.isNotEmpty() && allowed.all { MihomoRuleSyntax.ipTerm(false, it) != null })
                linkedMapOf<String, Any>("server" to host, "port" to requireNotNull(port), "public-key" to publicKey, "allowed-ips" to allowed).apply {
                    peer["presharedkey"]?.let { put("pre-shared-key", it) }
                }
            }.getOrNull()
            if (node == null) issues.add(ConversionIssue(ConversionIssueCode.INVALID_NODE, "peers[$index]"))
            peer.keys.filterNot { it in setOf("endpoint", "publickey", "presharedkey", "allowedips", "persistentkeepalive") }
                .forEach { issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "peers[$index].options")) }
            node?.let { it to (peer["persistentkeepalive"] ?: iface["persistentkeepalive"] ?: "0") }
        }
        if (valid.isEmpty()) return null
        // The pinned adapter has one global keepalive; differing per-peer intervals cannot be preserved.
        val keepalive = valid.map { (_, interval) ->
            if (interval.equals("off", ignoreCase = true)) 0 else interval.toIntOrNull()
        }.distinct()
        if (keepalive.size != 1 || keepalive.single() !in 0..65535) {
            issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "peers.persistentKeepalive")); return null
        }
        map["persistent-keepalive"] = requireNotNull(keepalive.single())
        map["peers"] = valid.map { it.first }
        return map
    }
}
