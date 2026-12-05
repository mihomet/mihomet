package org.mihomet.app.core.config

import kotlinx.serialization.json.*
import org.mihomet.app.core.CoreConstants
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/** sing-box tags are identities, not display labels; incompatible siblings are isolated. */
internal object SingBoxConverter {
    fun isSingBoxJson(str: String): Boolean = runCatching {
        val root = ConverterSupport.json.parseToJsonElement(str) as? JsonObject ?: return false
        root["outbounds"] is JsonArray && (root["outbounds"] as JsonArray).any {
            it is JsonObject && it["type"] is JsonPrimitive
        } || "route" in root && "outbounds" in root
    }.getOrDefault(false)

    fun convertSingBoxJsonToMihomoYaml(jsonStr: String, warnings: MutableList<ConversionWarning>? = null): String {
        val result = convert(jsonStr)
        warnings?.addAll(result.warnings)
        return result.yaml
    }

    fun convert(jsonStr: String): ConversionOutcome = try {
        Graph(ConverterSupport.json.parseToJsonElement(jsonStr).jsonObject).convert()
    } catch (_: Exception) {
        ConversionOutcome("", listOf(ConversionWarning.SingBoxError(null)), ConversionReport(format = "sing-box"), "sing-box")
    }

    private class Graph(val root: JsonObject) {
        val issues = mutableListOf<ConversionIssue>()
        val nodes = linkedMapOf<String, MutableMap<String, Any>>()
        val groups = linkedMapOf<String, MutableMap<String, Any>>()
        val targets = linkedMapOf<String, String>()
        val paths = mutableMapOf<String, String>()
        val names = ConversionNames()
        val source = root["outbounds"] as? JsonArray ?: JsonArray(emptyList())
        var sourceNodes = 0
        var importedRules = 0
        var duplicates = 0
        fun issue(code: ConversionIssueCode, path: String) { issues.add(ConversionIssue(code, path)) }
        fun text(obj: JsonObject, key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        fun exists(target: String) = target in nodes || target in groups || target in setOf("DIRECT", "REJECT")

        fun convert(): ConversionOutcome {
            val duplicateTags = source.filterIsInstance<JsonObject>().filter { text(it, "tag").isNotBlank() }
                .groupBy { text(it, "tag") }.filterValues { it.distinct().size > 1 }.keys
            val seen = hashSetOf<JsonObject>()
            source.forEachIndexed { index, el ->
                val path = "outbounds[$index]"
                val ob = el as? JsonObject
                val type = ob?.let { text(it, "type") }.orEmpty()
                if (type !in setOf("direct", "block", "dns", "selector", "urltest")) sourceNodes++
                if (ob == null || text(ob, "tag") in duplicateTags) {
                    issue(ConversionIssueCode.INVALID_NODE, path); return@forEachIndexed
                }
                if (ob in seen) {
                    if (type !in setOf("direct", "block", "dns", "selector", "urltest")) duplicates++
                    return@forEachIndexed
                }
                val tag = text(ob, "tag")
                when (type) {
                    "direct", "block" -> {
                        // Options changing direct dialing cannot be replaced by the built-in DIRECT.
                        if (ob.keys.any { it !in setOf("type", "tag") }) issue(ConversionIssueCode.UNSUPPORTED_FIELD, path)
                        else if (tag.isNotBlank()) targets[tag] = if (type == "direct") "DIRECT" else "REJECT"
                    }
                    "dns" -> issue(ConversionIssueCode.UNSUPPORTED_FIELD, path)
                    "selector", "urltest" -> {
                        val name = names.allocate(tag.ifBlank { "Group" })
                        if (tag.isNotBlank()) targets[tag] = name
                        paths[name] = path
                        groups[name] = linkedMapOf("name" to name, "type" to if (type == "selector") "select" else "url-test",
                            "proxies" to jsonStringList(ob["outbounds"]))
                        if (type == "urltest") {
                            groups.getValue(name).putAll(mapOf("url" to text(ob, "url").ifBlank { CoreConstants.AUTO_PROBE_URL },
                                "interval" to ConverterSupport.parseSeconds(text(ob, "interval"), 300),
                                "tolerance" to ((ob["tolerance"] as? JsonPrimitive)?.intOrNull ?: 50)))
                        }
                        if ("default" in ob) groups.getValue(name)["source-default"] = text(ob, "default")
                        ob.keys.filterNot { it in setOf("type", "tag", "outbounds", "default", "url", "interval", "tolerance") }
                            .forEach { issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.options") }
                    }
                    else -> {
                        val parsed = runCatching {
                            validateOutbound(ob)
                            parseSingBoxOutboundToMihomo(tag, type, ob)?.toMutableMap()?.also { map ->
                                applySingBoxTls(map, ob["tls"] as? JsonObject, text(ob, "server"))
                                applyMultiplex(map, ob["multiplex"] as? JsonObject)
                                if ((ob["network"] as? JsonPrimitive)?.contentOrNull == "tcp") map["udp"] = false
                            }
                        }
                        val proxy = parsed.getOrNull()
                        if (proxy == null || !MihomoProfileChecks.validNode(proxy + ("name" to "Node"))) {
                            val rejected = parsed.exceptionOrNull() as? ConversionRejected
                            issue(rejected?.code ?: ConversionIssueCode.INVALID_NODE, path + (rejected?.field?.let { ".$it" } ?: ""))
                            return@forEachIndexed
                        } else {
                            val name = names.allocate(tag.ifBlank { "Node" })
                            proxy["name"] = name
                            nodes[name] = proxy
                            paths[name] = path
                            if (tag.isNotBlank()) targets[tag] = name
                            text(ob, "detour").takeIf(String::isNotBlank)?.let { proxy["source-detour"] = it }
                            reportFields(ob) { issue(ConversionIssueCode.UNSUPPORTED_FIELD, "$path.$it") }
                        }
                    }
                }
                seen.add(ob)
            }
            nodes.values.forEach { node ->
                val detour = node.remove("source-detour") as? String ?: return@forEach
                node["dialer-proxy"] = targets[detour] ?: ""
            }
            groups.forEach { (name, group) ->
                val sourceMembers = (group["proxies"] as List<*>).map { it.toString() }
                val resolved = sourceMembers.mapNotNull { tag -> targets[tag].also {
                    if (it == null) issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${paths[name]}.outbounds")
                } }.distinct()
                val default = group.remove("source-default") as? String
                val resolvedDefault = default?.let { targets[it] }
                if (default != null && (resolvedDefault == null || resolvedDefault !in resolved)) issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${paths[name]}.default")
                group["proxies"] = if (resolvedDefault in resolved) listOf(requireNotNull(resolvedDefault)) + resolved.filterNot { it == resolvedDefault } else resolved
            }
            cleanGraph()
            if (nodes.isNotEmpty() && groups.isEmpty()) {
                val group = names.allocate("PROXY")
                groups[group] = linkedMapOf("name" to group, "type" to "select", "proxies" to nodes.keys.toList())
            }
            val route = root["route"] as? JsonObject ?: JsonObject(emptyMap())
            val sourceRules = route["rules"] as? JsonArray ?: JsonArray(emptyList())
            val rules = mutableListOf<String>()
            if (nodes.isNotEmpty()) {
                val finalTag = text(route, "final")
                var target = targets[finalTag]?.takeIf(::exists)
                if (finalTag.isNotEmpty() && target == null) issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "route.final")
                if (target == null && finalTag.isBlank()) target = (source.firstOrNull() as? JsonObject)?.let { targets[text(it, "tag")] }?.takeIf(::exists)
                if (target == null) target = groups.keys.firstOrNull() ?: nodes.keys.first()
                sourceRules.forEachIndexed { index, el ->
                    val rule = el as? JsonObject
                    val action = rule?.let { text(it, "action") }.orEmpty()
                    val outbound = when (action) {
                        "", "route" -> rule?.let { targets[text(it, "outbound")] }
                        "reject" -> "REJECT"
                        else -> null
                    }
                    val expression = if (rule != null && outbound != null && exists(outbound)) SingBoxRouting.convert(rule, outbound, route["rule_set"] as? JsonArray) else null
                    if (expression == null) issue(ConversionIssueCode.UNSUPPORTED_RULE, "route.rules[$index]")
                    else { rules.add(expression); importedRules++ }
                }
                if (rules.none { it.startsWith("MATCH,") }) rules.add("MATCH,$target")
            } else sourceRules.indices.forEach { issue(ConversionIssueCode.UNSUPPORTED_RULE, "route.rules[$it]") }
            root.keys.filter { it !in setOf("outbounds", "route", "log", "experimental") }.forEach { issue(ConversionIssueCode.UNSUPPORTED_FIELD, "config.options") }
            route.keys.filterNot { it in setOf("rules", "rule_set", "final", "auto_detect_interface") }.forEach { issue(ConversionIssueCode.UNSUPPORTED_FIELD, "route.options") }
            val report = ConversionReport("sing-box", sourceNodes, nodes.size, duplicateNodes = duplicates, sourceRules = sourceRules.size, importedRules = importedRules, issues = issues.distinct())
            val warnings = report.issues.map { ConversionWarning.ConversionLoss(it) }.toMutableList<ConversionWarning>()
            if (nodes.isEmpty()) warnings.add(ConversionWarning.NoNodesSingBox)
            val yaml = if (nodes.isEmpty()) "" else Yaml(DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK }).dump(linkedMapOf(
                "proxies" to nodes.values.toList(), "proxy-groups" to groups.values.toList(), "rules" to rules))
            return ConversionOutcome(yaml, warnings, report, "sing-box")
        }

        private fun cleanGraph() {
            val edges = (nodes.mapValues { listOfNotNull(it.value["dialer-proxy"] as? String) } +
                groups.mapValues { (it.value["proxies"] as List<*>).map(Any?::toString) })
            val cycles = ConversionGraph.cycles(edges)
            cycles.forEach { issue(ConversionIssueCode.REFERENCE_CYCLE, paths.getValue(it)); nodes.remove(it); groups.remove(it) }
            do {
                var changed = false
                nodes.keys.toList().forEach { name ->
                    val target = nodes.getValue(name)["dialer-proxy"] as? String
                    if (target != null && !exists(target)) {
                        nodes.remove(name); issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${paths[name]}.detour"); changed = true
                    }
                }
                groups.keys.toList().forEach { name ->
                    val group = groups.getValue(name)
                    val members = (group["proxies"] as List<*>).map(Any?::toString)
                    val valid = members.filter(::exists)
                    if (valid != members) issue(ConversionIssueCode.UNRESOLVED_REFERENCE, "${paths[name]}.outbounds")
                    if (valid.isEmpty()) { groups.remove(name); changed = true } else group["proxies"] = valid
                }
            } while (changed)
        }
    }

    private fun validateOutbound(ob: JsonObject) {
        fun text(key: String) = (ob[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val type = text("type")
        require(text("server").isNotBlank())
        val rawServerPort = ob["server_port"]
        val serverPort = (rawServerPort as? JsonPrimitive)?.intOrNull
        if (rawServerPort == null && type == "hysteria2") {
            requirePortable(validServerPorts(ob["server_ports"]), "server_ports", ConversionIssueCode.INVALID_NODE)
        } else {
            require(serverPort in 1..65535)
        }
        if (rawServerPort != null && type == "hysteria2" && ob["server_ports"] != null) {
            requirePortable(validServerPorts(ob["server_ports"]), "server_ports", ConversionIssueCode.INVALID_NODE)
        }
        require(type != "shadowtls") // The pinned core has wrappers, not a standalone ShadowTLS outbound.
        val rawTls = ob["tls"]
        requirePortable(rawTls == null || rawTls is JsonObject, "tls")
        val tls = rawTls as? JsonObject
        requireBoolean(tls, "enabled", "tls")
        requireBoolean(tls, "insecure", "tls")
        requireBoolean(tls, "disable_sni", "tls")
        val enabled = (tls?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        if (type in setOf("trojan", "anytls")) requirePortable(enabled, "tls", ConversionIssueCode.UNSUPPORTED_TRANSPORT)
        if (type in setOf("shadowsocks", "wireguard", "ssh")) require(!enabled)
        if (enabled) {
            requireNotNull(tls)
            requirePortable(tls.keys.all { it in setOf("enabled", "server_name", "insecure", "alpn", "utls", "reality", "certificate", "disable_sni") }, "tls")
            if (tls["disable_sni"] == JsonPrimitive(true)) require(type == "tuic")
            // sing-box's certificate is a trust anchor; Mihomo's identically named field is a client keypair.
            requirePortable(jsonStringList(tls["certificate"]).isEmpty(), "tls.certificate")
            val rawReality = tls["reality"]
            requirePortable(rawReality == null || rawReality is JsonObject, "tls.reality")
            val reality = rawReality as? JsonObject
            requireBoolean(reality, "enabled", "tls.reality")
            if (reality?.get("enabled") == JsonPrimitive(true)) {
                require(type == "vless")
                require(reality.keys.all { it in setOf("enabled", "public_key", "short_id") })
                require(ConverterSupport.validReality((reality["public_key"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    (reality["short_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()))
            }
            val rawUtls = tls["utls"]
            requirePortable(rawUtls == null || rawUtls is JsonObject, "tls.utls")
            val utls = rawUtls as? JsonObject
            requirePortable(utls == null || utls.keys.all { it in setOf("enabled", "fingerprint") }, "tls.utls")
            requireBoolean(utls, "enabled", "tls.utls")
            if (utls?.get("enabled") == JsonPrimitive(true)) require(type in setOf("vless", "vmess", "trojan", "anytls"))
            if (type in setOf("http", "socks")) {
                val alpn = jsonStringList(tls["alpn"])
                require(alpn.isEmpty() || alpn == listOf("http/1.1"))
            }
            if (type == "socks") require((tls["server_name"] as? JsonPrimitive)?.contentOrNull.let { it.isNullOrBlank() || it == text("server") })
        }
        val rawTransport = ob["transport"]
        requirePortable(rawTransport == null || rawTransport is JsonObject, "transport")
        val transport = rawTransport as? JsonObject
        if (transport != null) {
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
        if (type in setOf("vless", "vmess")) requirePortable(text("packet_encoding") in setOf("", "xudp", "packetaddr"), "packet_encoding")
        if (type == "hysteria2") validateHysteriaObfs(ob["obfs"])
        if (type == "wireguard") {
            val addresses = jsonStringList(ob["local_address"])
            requirePortable(addresses.isNotEmpty() && addresses.all { MihomoRuleSyntax.ipTerm(false, it) != null } &&
                addresses.count { ':' in it } <= 1 && addresses.count { ':' !in it } <= 1, "local_address")
            val reserved = ob["reserved"]
            if (reserved != null) {
                val bytes = if (reserved is JsonArray) reserved.map { it.jsonPrimitive.int } else java.util.Base64.getDecoder().decode(reserved.jsonPrimitive.content).map { it.toInt() and 255 }
                requirePortable(bytes.size == 3 && bytes.all { it in 0..255 }, "reserved")
            }
        }
        if (type == "socks") require(text("version") in setOf("", "5"))
        if ("network" in ob) require(text("network") in setOf("", "tcp", "udp", "tcp,udp"))
        if (type == "shadowsocks") require(text("plugin") in setOf("", "obfs-local", "simple-obfs", "v2ray-plugin"))
        if (type == "vless") require(text("flow") in setOf("", "xtls-rprx-vision"))
        if (ob["udp_over_tcp"].let { it != null && it != JsonPrimitive(false) }) error("Incompatible UDP encapsulation")
        val mux = ob["multiplex"] as? JsonObject
        if (mux?.get("enabled") == JsonPrimitive(true)) {
            require(type in setOf("vless", "vmess", "trojan", "shadowsocks"))
            require(mux.keys.all { it in setOf("enabled", "protocol", "max_connections", "min_streams", "max_streams", "padding") })
            require((mux["protocol"] as? JsonPrimitive)?.contentOrNull in setOf(null, "", "smux", "yamux", "h2mux"))
        }
    }

    private fun requireBoolean(obj: JsonObject?, key: String, field: String) {
        val value = obj?.get(key)
        requirePortable(value == null || (value is JsonPrimitive && !value.isString && value.booleanOrNull != null), "$field.$key")
    }

    private fun validateHeaders(value: JsonElement?) {
        if (value == null) return
        val headers = value as? JsonObject ?: throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
        headers.entries.forEach { (_, header) ->
            val valid = when (header) {
                is JsonPrimitive -> header.isString
                is JsonArray -> header.size == 1 && (header.singleOrNull() as? JsonPrimitive)?.isString == true
                else -> false
            }
            requirePortable(valid, "transport.headers")
        }
    }

    private fun validServerPorts(value: JsonElement?): Boolean {
        val ports = when (value) {
            is JsonPrimitive -> if (value.isString) listOf(value.content) else return false
            is JsonArray -> {
                if (value.any { (it as? JsonPrimitive)?.isString != true }) return false
                value.map { it.jsonPrimitive.content }
            }
            else -> return false
        }
        return ports.isNotEmpty() && ports.all { parsePortRange(it) != null }
    }

    private fun parsePortRange(raw: String): IntRange? {
        val match = Regex("^(\\d+)(?::|-)(\\d+)$").matchEntire(raw.trim())
        if (match == null) return raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }?.let { it..it }
        val start = match.groupValues[1].toIntOrNull() ?: return null
        val end = match.groupValues[2].toIntOrNull() ?: return null
        return if (start in 1..65535 && end in start..65535) start..end else null
    }

    private fun validateHysteriaObfs(value: JsonElement?) {
        if (value == null) return
        requirePortable(value is JsonObject, "obfs")
        val obfs = value as JsonObject
        requirePortable(obfs.keys.all { it in setOf("type", "password", "min_packet_size", "max_packet_size") }, "obfs")
        val type = (obfs["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val min = (obfs["min_packet_size"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val max = (obfs["max_packet_size"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if ("min_packet_size" in obfs || "max_packet_size" in obfs) {
            requirePortable(type == "gecko" && min != null && max != null && min in 1..2048 && max in 1..2048 && min <= max, "obfs")
        }
    }

    private fun reportFields(ob: JsonObject, omitted: (String) -> Unit) {
        val mapped = setOf("type", "tag", "server", "server_port", "uuid", "flow", "password", "username", "user", "version",
            "tls", "transport", "multiplex", "detour", "packet_encoding", "alter_id", "security", "method", "plugin", "plugin_opts",
            "up_mbps", "down_mbps", "up", "down", "auth_str", "obfs", "server_ports", "congestion_control", "congestion_controller",
            "udp_relay_mode", "reduce_rtt", "private_key", "peer_public_key", "pre_shared_key", "local_address", "reserved", "mtu",
            "host_key", "host_key_algorithms", "private_key_path", "network", "udp_over_tcp", "global_padding", "authenticated_length")
        if (ob.keys.any { it !in mapped }) omitted("options")
        val transport = ob["transport"] as? JsonObject
        if (transport != null && transport.keys.any { it in setOf("idle_timeout", "ping_timeout", "permit_without_stream") }) omitted("transport.options")
    }

    private fun parseSingBoxOutboundToMihomo(tag: String, type: String, ob: JsonObject): Map<String, Any>? {
        val server = ob["server"]?.jsonPrimitive?.contentOrNull ?: return null
        val port: Int = (ob["server_port"]?.jsonPrimitive?.intOrNull
            ?: if (type == "hysteria2") jsonStringList(ob["server_ports"]).firstNotNullOfOrNull { parsePortRange(it)?.first }
            else null)
            ?: return null

        return when (type) {
            "vless" -> {
                val uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null
                val flow = ob["flow"]?.jsonPrimitive?.contentOrNull ?: ""
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "vless",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid
                )
                if (flow.isNotBlank()) map["flow"] = flow
                ob["packet_encoding"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["packet-encoding"] = it }

                applySingBoxTls(map, ob["tls"]
?.let { it as? JsonObject }, server)
                applySingBoxTransport(map, ob["transport"]
?.let { it as? JsonObject })
                applyMultiplex(map, ob["multiplex"]
?.let { it as? JsonObject })
                map
            }
            "hysteria2" -> {
                val pass = ob["password"]?.jsonPrimitive?.contentOrNull ?: ""
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "hysteria2",
                    "server" to server,
                    "port" to port,
                    "password" to pass,
                    "udp" to true
                )
                val tlsObj = ob["tls"]
?.let { it as? JsonObject }
                val sni = tlsObj?.get("server_name")?.jsonPrimitive?.contentOrNull
                    ?: if (!server.matches(Regex("^[0-9.]+$")) && !server.contains(":")) server else null
                if (!sni.isNullOrBlank()) map["sni"] = sni
                map["alpn"] = listOf("h3")

                val insecure = tlsObj?.get("insecure")?.jsonPrimitive?.booleanOrNull == true
                if (insecure) map["skip-cert-verify"] = true

                ob["up_mbps"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 }?.let { map["up"] = it }
                ob["down_mbps"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 }?.let { map["down"] = it }

                val serverPorts = jsonStringList(ob["server_ports"]).joinToString(",")
                if (serverPorts.isNotBlank()) {
                    map["ports"] = serverPorts.replace(":", "-")
                }

                val obfs = ob["obfs"]
?.let { it as? JsonObject }
                val obfsType = obfs?.get("type")?.jsonPrimitive?.contentOrNull
                val obfsPass = obfs?.get("password")?.jsonPrimitive?.contentOrNull
                if (!obfsType.isNullOrBlank() && !obfsPass.isNullOrBlank()) {
                    map["obfs"] = obfsType
                    map["obfs-password"] = obfsPass
                    val min = obfs["min_packet_size"]?.jsonPrimitive?.intOrNull
                    val max = obfs["max_packet_size"]?.jsonPrimitive?.intOrNull
                    if (min != null) map["obfs-min-packet-size"] = min
                    if (max != null) map["obfs-max-packet-size"] = max
                }
                map
            }
            "hysteria" -> {
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "hysteria",
                    "server" to server,
                    "port" to port,
                    // Text authentication maps to auth-str; auth is the binary form.
                    "auth-str" to (ob["auth_str"]?.jsonPrimitive?.contentOrNull
                        ?: ob["password"]?.jsonPrimitive?.contentOrNull ?: ""),
                    "udp" to true
                )
                val up = ob["up_mbps"]?.jsonPrimitive?.intOrNull?.let { "$it Mbps" }
                    ?: ob["up"]?.jsonPrimitive?.contentOrNull
                    ?: "50 Mbps"
                val down = ob["down_mbps"]?.jsonPrimitive?.intOrNull?.let { "$it Mbps" }
                    ?: ob["down"]?.jsonPrimitive?.contentOrNull
                    ?: "100 Mbps"
                map["up"] = up
                map["down"] = down
                val sni = ob["tls"]
?.let { it as? JsonObject }?.get("server_name")?.jsonPrimitive?.contentOrNull
                if (!sni.isNullOrBlank()) map["sni"] = sni
                map
            }
            "vmess" -> {
                val uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null
                val alterId = ob["alter_id"]?.jsonPrimitive?.intOrNull ?: 0
                val security = ob["security"]?.jsonPrimitive?.contentOrNull ?: "auto"
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "vmess",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid,
                    "alterId" to alterId,
                    "cipher" to security
                )
                ob["packet_encoding"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["packet-encoding"] = it }
                ob["global_padding"]?.let { map["global-padding"] = it.jsonPrimitive.booleanOrNull ?: false }
                ob["authenticated_length"]?.let { map["authenticated-length"] = it.jsonPrimitive.booleanOrNull ?: false }
                applySingBoxTls(map, ob["tls"]
?.let { it as? JsonObject }, server)
                applySingBoxTransport(map, ob["transport"]
?.let { it as? JsonObject })
                applyMultiplex(map, ob["multiplex"]
?.let { it as? JsonObject })
                map
            }
            "trojan" -> {
                val pass = ob["password"]?.jsonPrimitive?.contentOrNull ?: return null
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "trojan",
                    "server" to server,
                    "port" to port,
                    "password" to pass
                )
                applySingBoxTls(map, ob["tls"]
?.let { it as? JsonObject }, server)
                applySingBoxTransport(map, ob["transport"]
?.let { it as? JsonObject })
                applyMultiplex(map, ob["multiplex"]
?.let { it as? JsonObject })
                map
            }
            "shadowsocks" -> {
                val method = ob["method"]?.jsonPrimitive?.contentOrNull ?: return null
                val password = ob["password"]?.jsonPrimitive?.contentOrNull ?: return null
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "ss",
                    "server" to server,
                    "port" to port,
                    "cipher" to method,
                    "password" to password
                )
                val plugin = ob["plugin"]?.jsonPrimitive?.contentOrNull
                val pluginOpts = ob["plugin_opts"]?.jsonPrimitive?.contentOrNull
                if (!plugin.isNullOrBlank()) {
                    ShadowsocksPlugin.apply(map, plugin, pluginOpts.orEmpty())
                }
                map
            }
            "tuic" -> {
                val uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: ""
                val pass = ob["password"]?.jsonPrimitive?.contentOrNull ?: ""
                // sing-box renamed the field across versions: accept both spellings.
                val cc = ob["congestion_control"]?.jsonPrimitive?.contentOrNull
                    ?: ob["congestion_controller"]?.jsonPrimitive?.contentOrNull ?: "bbr"
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "tuic",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid,
                    "password" to pass,
                    "congestion-controller" to cc
                )
                ob["udp_relay_mode"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["udp-relay-mode"] = it }
                if (ob["reduce_rtt"]?.jsonPrimitive?.booleanOrNull == true) map["reduce-rtt"] = true
                val alpn = jsonStringList(ob["tls"]
?.let { it as? JsonObject }?.get("alpn"))
                if (alpn.isNotEmpty()) map["alpn"] = alpn
                val sni = ob["tls"]
?.let { it as? JsonObject }?.get("server_name")?.jsonPrimitive?.contentOrNull
                if (!sni.isNullOrBlank()) map["sni"] = sni
                map
            }
            "http" -> {
                // sing-box http outbound -> mihomo http proxy.
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "http",
                    "server" to server,
                    "port" to port
                )
                ob["username"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["username"] = it }
                ob["password"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
                applySingBoxTls(map, ob["tls"]
?.let { it as? JsonObject }, server)
                map
            }
            "anytls" -> {
                // mihomo supports the anytls protocol natively.
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "anytls",
                    "server" to server,
                    "port" to port,
                    "password" to (ob["password"]?.jsonPrimitive?.contentOrNull ?: "")
                )
                applySingBoxTls(map, ob["tls"]
?.let { it as? JsonObject }, server)
                applySingBoxTransport(map, ob["transport"]
?.let { it as? JsonObject })
                map
            }
            "wireguard" -> {
                val privateKey = ob["private_key"]?.jsonPrimitive?.contentOrNull ?: ""
                val peerPublicKey = ob["peer_public_key"]?.jsonPrimitive?.contentOrNull ?: ""
                val preSharedKey = ob["pre_shared_key"]?.jsonPrimitive?.contentOrNull
                // sing-box allows local_address as either an array or a single string
                val localAddress = jsonStringList(ob["local_address"])

                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "wireguard",
                    "server" to server,
                    "port" to port,
                    "private-key" to privateKey,
                    "public-key" to peerPublicKey
                )
                localAddress.firstOrNull { ':' !in it }?.let { map["ip"] = it.substringBefore('/') }
                localAddress.firstOrNull { ':' in it }?.let { map["ipv6"] = it.substringBefore('/') }
                if (!preSharedKey.isNullOrBlank()) map["pre-shared-key"] = preSharedKey
                // reserved: either a [n,n,n] array or a base64 string — mihomo
                // takes the array form
                when (val reserved = ob["reserved"]) {
                    is kotlinx.serialization.json.JsonArray -> {
                        val list = reserved.mapNotNull { it.jsonPrimitive.contentOrNull?.toIntOrNull() }
                        if (list.size == 3) map["reserved"] = list
                    }
                    is kotlinx.serialization.json.JsonPrimitive -> runCatching {
                        val bytes = java.util.Base64.getDecoder().decode(reserved.content)
                        if (bytes.size == 3) {
                            map["reserved"] = listOf(
                                bytes[0].toInt() and 0xFF,
                                bytes[1].toInt() and 0xFF,
                                bytes[2].toInt() and 0xFF
                            )
                        }
                    }
                    else -> {}
                }
                ob["mtu"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 }?.let { map["mtu"] = it }
                map
            }

            "ssh" -> {
                // mihomo supports the ssh protocol natively (same field names).
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "ssh",
                    "server" to server,
                    "port" to port,
                    "username" to (ob["user"]?.jsonPrimitive?.contentOrNull ?: "root")
                )
                ob["password"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
                ob["private_key"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["private-key"] = it }
                ob["private_key_path"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["private-key-path"] = it }
                jsonStringList(ob["host_key"]).takeIf { it.isNotEmpty() }?.let { map["host-key"] = it }
                val hk = ob["host_key_algorithms"]
?.let { it as? JsonArray }
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                if (!hk.isNullOrEmpty()) map["host-key-algorithms"] = hk
                map
            }

            "socks" -> {
                val map = mutableMapOf<String, Any>(
                    "name" to tag,
                    "type" to "socks5",
                    "server" to server,
                    "port" to port
                )
                ob["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it == "4" }
                    ?.let { map["version"] = "4" }
                ob["username"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["username"] = it }
                ob["password"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { map["password"] = it }
                applySingBoxTls(map, ob["tls"]
?.let { it as? JsonObject }, server)
                map
            }
            else -> null
        }
    }

    private fun applySingBoxTls(map: MutableMap<String, Any>, tls: JsonObject?, fallbackServer: String) {
        if (tls == null || tls["enabled"] != JsonPrimitive(true)) return
        map["tls"] = true
        val type = map["type"]
        val sniKey = if (type in setOf("vless", "vmess")) "servername" else "sni"
        map.remove(if (sniKey == "sni") "servername" else "sni")
        map[sniKey] = (tls["server_name"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { fallbackServer }
        if (tls["insecure"] == JsonPrimitive(true)) map["skip-cert-verify"] = true
        if (tls["disable_sni"] == JsonPrimitive(true)) map["disable-sni"] = true
        val alpn = jsonStringList(tls["alpn"])
        if (alpn.isNotEmpty()) map["alpn"] = alpn
        val utls = tls["utls"] as? JsonObject
        if (utls?.get("enabled") == JsonPrimitive(true)) {
            (utls["fingerprint"] as? JsonPrimitive)?.contentOrNull?.let { map["client-fingerprint"] = it }
        }
        val reality = tls["reality"] as? JsonObject
        if (reality?.get("enabled") == JsonPrimitive(true)) {
            map["reality-opts"] = ConverterSupport.realityOptions(
                (reality["public_key"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (reality["short_id"] as? JsonPrimitive)?.contentOrNull.orEmpty())
            map.putIfAbsent("client-fingerprint", "chrome")
        }
    }

    private fun applySingBoxTransport(map: MutableMap<String, Any>, transport: JsonObject?) {
        if (transport == null) return
        val tType = transport["type"]?.jsonPrimitive?.contentOrNull ?: return

        when (tType) {
            "ws" -> {
                map["network"] = "ws"
                val path = transport["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                val wsOpts = mutableMapOf<String, Any>("path" to path)
                val wsHeaders = transport["headers"]
?.let { it as? JsonObject }
                if (wsHeaders != null && wsHeaders.isNotEmpty()) {
                    wsOpts["headers"] = wsHeaders.entries.associate { (k, v) ->
                        k to headerValue(v)
                    }
                }
                val maxEarly = transport["max_early_data"]?.jsonPrimitive?.intOrNull
                if (maxEarly != null && maxEarly > 0) {
                    wsOpts["max-early-data"] = maxEarly
                    val earlyHeader = transport["early_data_header_name"]?.jsonPrimitive?.contentOrNull
                    if (!earlyHeader.isNullOrBlank()) wsOpts["early-data-header-name"] = earlyHeader
                }
                map["ws-opts"] = wsOpts
            }
            "httpupgrade" -> {
                map["network"] = "ws"
                val headers = (transport["headers"] as? JsonObject).orEmpty().mapValues { headerValue(it.value) }.toMutableMap()
                (transport["host"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.let { host ->
                    headers.keys.filter { it.equals("Host", true) }.forEach(headers::remove)
                    headers["Host"] = host
                }
                map["ws-opts"] = mutableMapOf<String, Any>("path" to ((transport["path"] as? JsonPrimitive)?.contentOrNull ?: "/"), "v2ray-http-upgrade" to true).apply {
                    if (headers.isNotEmpty()) put("headers", headers)
                }
            }
            "grpc" -> {
                map["network"] = "grpc"
                val svc = transport["service_name"]?.jsonPrimitive?.contentOrNull ?: ""
                if (svc.isNotBlank()) {
                    map["grpc-opts"] = mapOf("grpc-service-name" to svc)
                }
            }
            "http", "h2" -> {
                map["network"] = "h2"
                val path = transport["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                val host = jsonStringList(transport["host"])
                val h2Opts = mutableMapOf<String, Any>("path" to path)
                if (host.isNotEmpty()) h2Opts["host"] = host
                map["h2-opts"] = h2Opts
            }
        }

    }

    private fun headerValue(value: JsonElement): String = when (value) {
        is JsonPrimitive -> value.contentOrNull ?: throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
        is JsonArray -> (value.singleOrNull() as? JsonPrimitive)?.contentOrNull
            ?: throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
        else -> throw ConversionRejected(ConversionIssueCode.UNSUPPORTED_FIELD, "transport.headers")
    }

    /** Multiplex block (sing-box "multiplex") -> mihomo "smux". */
    private fun applyMultiplex(map: MutableMap<String, Any>, mux: JsonObject?) {
        if (mux?.get("enabled")?.jsonPrimitive?.booleanOrNull != true) return
        val smux = mutableMapOf<String, Any>("enabled" to true)
        mux["protocol"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { smux["protocol"] = it }
        mux["max_connections"]?.jsonPrimitive?.intOrNull?.let { smux["max-connections"] = it }
        mux["min_streams"]?.jsonPrimitive?.intOrNull?.let { smux["min-streams"] = it }
        mux["max_streams"]?.jsonPrimitive?.intOrNull?.let { smux["max-streams"] = it }
        if (mux["padding"]?.jsonPrimitive?.booleanOrNull == true) smux["padding"] = true
        if (smux.isNotEmpty()) map["smux"] = smux
    }

    /**
     * Reads a JSON field that panels emit either as an array of strings or as a
     * single string (both are legal in sing-box configs, e.g. "alpn": "h3").
     */
    private fun jsonStringList(el: JsonElement?): List<String> = when (el) {
        null -> emptyList()
        is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(el.contentOrNull)
        else -> emptyList()
    }
}
