package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.ui.screens.profiles.anonymizeDiagnosticSource

/** Project-authored redaction regressions; no production subscription data. */
class DiagnosticSourceSemanticsTest {
    @Test fun `local listener modes remain testable without addresses or accounts`() {
        val source = """{"outbounds":[{"protocol":"blackhole"}],"inbounds":[
            {"protocol":"socks","listen":"localhost","settings":{"auth":"noauth","udp":true},
             "sniffing":{"enabled":true,"routeOnly":false,"destOverride":["tls","http","PRIVATE"]}},
            {"protocol":"http","listen":"10.12.34.56","settings":{"allowTransparent":false,
             "accounts":[{"user":"PRIVATE","pass":"PRIVATE"}],"PRIVATE":true}},
            {"protocol":"socks","listen":"PRIVATE","settings":{"auth":"PRIVATE","udp":"true"}}
        ]}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(output.contains("PRIVATE"))
        assertFalse(output.contains("10.12.34.56"))
        val entries = Json.parseToJsonElement(output).jsonObject.getValue("inbounds").jsonArray
        val socks = entries[0].jsonObject
        assertEquals(JsonPrimitive("127.0.0.1"), socks["listen"])
        assertEquals(JsonPrimitive("noauth"), socks.getValue("settings").jsonObject["auth"])
        val sniff = socks.getValue("sniffing").jsonObject
        assertEquals(JsonPrimitive(false), sniff["routeOnly"])
        assertEquals(JsonPrimitive("tls"), sniff.getValue("destOverride").jsonArray.first())
        val http = entries[1].jsonObject.getValue("settings").jsonObject
        assertEquals(JsonPrimitive(false), http["allowTransparent"])
        assertEquals(JsonPrimitive("[redacted]"), http["accounts"])
        assertEquals(JsonPrimitive("[redacted]"), entries[2].jsonObject.getValue("settings").jsonObject["udp"])
    }

    @Test fun `only public DNS strategy values survive export in DNS context`() {
        val source = """{"outbounds":[{"protocol":"blackhole"}],"dns":{"queryStrategy":"use_ip_v4"},
            "extra":{"queryStrategy":"PRIVATE"}}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(output.contains("PRIVATE"))
        assertEquals(JsonPrimitive("UseIPv4"), Json.parseToJsonElement(output).jsonObject["dns"]?.jsonObject?.get("queryStrategy"))
        assertFalse(requireNotNull(anonymizeDiagnosticSource(source.replace("use_ip_v4", "PRIVATE"))).contains("PRIVATE"))
    }

    @Test fun `DNS export exposes only fixed resolver categories`() {
        val source = """{"outbounds":[{"protocol":"blackhole"}],"dns":{"servers":[
            {"address":"https+local://PRIVATE:31337/PRIVATE?token=PRIVATE"},
            {"address":"PRIVATE://PRIVATE"},{"address":"localhost"},{"address":"2001:db8::1"}]}}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(listOf("PRIVATE", "31337", "token", "2001:db8", "localhost").any { it in output })
        val servers = Json.parseToJsonElement(output).jsonObject.getValue("dns").jsonObject.getValue("servers").jsonArray
        assertEquals(listOf("[https-local]", "[other]", "[system]", "[ipv6]").map { JsonPrimitive(it) },
            servers.map { it.jsonObject["address"] })
    }

    @Test fun `DNS server switches retain only typed public values in their own scope`() {
        val source = """{"outbounds":[{"protocol":"blackhole"}],"dns":{"enableParallelQuery":true,
            "servers":[{"queryStrategy":"UseIPv4","skipFallback":false,"finalQuery":"PRIVATE",
            "clientIp":"PRIVATE","timeoutMs":31337,"expectedIPs":["PRIVATE"],"headers":{"serveStale":true}},{"disableCache":true}]}}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(output.contains("PRIVATE"))
        assertFalse(output.contains("serveStale"))
        val dns = Json.parseToJsonElement(output).jsonObject.getValue("dns").jsonObject
        assertEquals(JsonPrimitive(true), dns["enableParallelQuery"])
        val servers = dns.getValue("servers").jsonArray
        assertEquals(JsonPrimitive("UseIPv4"), servers[0].jsonObject["queryStrategy"])
        assertEquals(JsonPrimitive(false), servers[0].jsonObject["skipFallback"])
        assertTrue(servers[0].jsonObject.keys.containsAll(listOf("clientIp", "timeoutMs", "expectedIPs")))
        assertFalse(output.contains("31337"))
        assertEquals(JsonPrimitive(true), servers[1].jsonObject["disableCache"])
    }

    @Test fun `routing source aliases retain CIDR shape without exposing addresses`() {
        val text = """{"outbounds":[{"protocol":"blackhole","tag":"deny"}],"routing":{"rules":[{
            "source":"10.12.34.56","sourceIP":["172.20.16.0/20","fd42:abcd::1/64"],
            "domains":["full:PRIVATE.example"],"outboundTag":"deny"}]}}"""
        val output = requireNotNull(anonymizeDiagnosticSource(text))
        for (privateValue in listOf("10.12.34.56", "172.20.16.0", "fd42", "PRIVATE")) {
            assertFalse(output.contains(privateValue))
        }
        val routing = Json.parseToJsonElement(output).jsonObject.getValue("routing").jsonObject
        val rule = routing.getValue("rules").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("192.0.2.1"), rule["source"])
        assertEquals(Json.parseToJsonElement("""["192.0.2.1/20","2001:db8::1/64"]"""), rule["sourceIP"])
    }

    @Test fun `only DNS settings expose bounded non-IP policy modes, never resolver or rule data`() {
        for (mode in listOf("skip", "reject", "drop", "")) {
            val text = """[{"outbounds":[{"protocol":"dns","settings":{"nonIPQuery":"$mode",
                "rewriteAddress":"PRIVATE_RESOLVER","rules":[{"domain":"PRIVATE_DOMAIN"}],"blockTypes":[],
                "PRIVATE_KEY":"PRIVATE_VALUE"}}]}]"""
            val output = requireNotNull(anonymizeDiagnosticSource(text))
            assertFalse(output.contains("PRIVATE"))
            val settings = Json.parseToJsonElement(output).jsonArray.single().jsonObject.getValue("outbounds")
                .jsonArray.single().jsonObject.getValue("settings").jsonObject
            assertEquals(JsonPrimitive(mode), settings["nonIPQuery"])
            assertEquals(JsonArray(emptyList()), settings["blockTypes"])
            assertEquals(JsonPrimitive("[redacted]"), settings["rules"])
        }
        val dns = """{"protocol":"dns","settings":{"nonIPQuery":"skip"}}"""
        val invalid = """[{"outbounds":[$dns,${dns.replace("dns", "vless")},${dns.replace("protocol", "type")}]},
            {"outbounds":$dns},{"outbounds":[[$dns]]},{"PRIVATE_TREE":{"outbounds":[$dns]}}]"""
        val output = requireNotNull(anonymizeDiagnosticSource(invalid))
        assertEquals(1, Regex("\"skip\"").findAll(output).count())
        for (value in listOf("\"skip PRIVATE\"", "[\"skip\"]", "{\"PRIVATE\":\"skip\"}", "987654321")) {
            val malformed = requireNotNull(anonymizeDiagnosticSource("""{"outbounds":[${dns.replace("\"skip\"", value)}]}"""))
            assertFalse(malformed.contains("skip") || malformed.contains("PRIVATE") || malformed.contains("987654321"))
        }
    }

    @Test fun `unknown subtrees never promote familiar numeric or enum keys into public schema`() {
        val source = """{"outbounds":[{"tag":"private-node","protocol":"vless"}],"privateMetadata":{"value":9876543210123,"nested":{"expected":9876543210123,"v":9876543210123,"version":"9876543210123","enabled":true,"protocol":"vless","tag":"private-tag"}}}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(output.contains("9876543210123"))
        assertFalse(output.contains("privateMetadata"))
        assertFalse(output.contains("private-tag"))
        val root = Json.parseToJsonElement(output).jsonObject
        val metadata = root.entries.single { it.key != "outbounds" }.value.jsonObject
        assertTrue(metadata.values.filterIsInstance<JsonPrimitive>().all { it.content == "[redacted]" })
        assertEquals("vless", root["outbounds"]!!.jsonArray.single().jsonObject["protocol"]!!.jsonPrimitive.content)
    }

    @Test fun `familiar numeric fields in VLESS settings stay private outside their schema paths`() {
        val canary = "9876543210123"
        val source = """{"outbounds":[{"tag":"fixture-leaf","protocol":"vless","settings":{"id":"11111111-2222-4333-8444-555555555555","value":$canary,"expected":$canary,"version":"$canary","mtu":$canary,"interval":$canary,"v":$canary,"costs":[{"match":"fixture-leaf","value":$canary}]},"streamSettings":{"wsSettings":{"headers":{"version":"$canary","value":$canary,"type":"vless"}}}}]}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse("A familiar key in the wrong context leaked its value", output.contains(canary))
        val outbound = Json.parseToJsonElement(output).jsonObject["outbounds"]!!.jsonArray.single().jsonObject
        val settings = outbound["settings"]!!.jsonObject
        for (key in listOf("value", "expected", "version", "mtu", "interval", "v")) {
            assertEquals(key, "[redacted]", settings[key]!!.jsonPrimitive.content)
        }
        assertFalse("Misplaced costs must not generate public numeric metadata", settings.containsKey("_mihometDiagnosticCosts"))
        val headers = outbound["streamSettings"]!!.jsonObject["wsSettings"]!!.jsonObject["headers"]!!.jsonObject
        assertTrue(headers.values.all { it.jsonPrimitive.content == "[redacted]" })
        assertEquals("vless", outbound["protocol"]!!.jsonPrimitive.content)
    }

    @Test fun `public numbers keep their meaning in actual strategy WireGuard and group contexts`() {
        val source = """{"outbounds":[{"tag":"private-wg","protocol":"wireguard","settings":{"mtu":1420}}],"routing":{"balancers":[{"strategy":{"type":"leastLoad","settings":{"expected":2,"maxRTT":1500,"tolerance":0.25,"costs":[{"match":"private-wg","value":2.5}]}}}]},"proxies":[{"name":"private-snell","type":"snell","version":"3"},{"name":"private-wg","type":"wireguard","mtu":1280}],"proxy-groups":[{"name":"private-group","type":"url-test","interval":45,"tolerance":50}]}"""
        val root = Json.parseToJsonElement(requireNotNull(anonymizeDiagnosticSource(source))).jsonObject
        val strategy = settings(root)
        assertEquals(2, strategy["expected"]!!.jsonPrimitive.int)
        assertEquals(1500, strategy["maxRTT"]!!.jsonPrimitive.int)
        assertEquals(0.25, strategy["tolerance"]!!.jsonPrimitive.double, 0.0)
        assertEquals(2.5, strategy["costs"]!!.jsonArray.single().jsonObject["value"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1420, root["outbounds"]!!.jsonArray.single().jsonObject["settings"]!!.jsonObject["mtu"]!!.jsonPrimitive.int)
        assertEquals("3", root["proxies"]!!.jsonArray[0].jsonObject["version"]!!.jsonPrimitive.content)
        assertEquals(1280, root["proxies"]!!.jsonArray[1].jsonObject["mtu"]!!.jsonPrimitive.int)
        val group = root["proxy-groups"]!!.jsonArray.single().jsonObject
        assertEquals(45, group["interval"]!!.jsonPrimitive.int)
        assertEquals(50, group["tolerance"]!!.jsonPrimitive.int)
    }

    @Test fun `Xray burst probes keep safe timing and method without breaking selector and fallback links`() {
        for (method in listOf("GET", "HEAD")) {
            val source = """[{
                "burstObservatory":{"subjectSelector":["PRIVATE_POOL/"],"pingConfig":{
                    "destination":"https://203.0.113.77/PRIVATE_PATH?token=PRIVATE_TOKEN",
                    "interval":"1m30s","timeout":"1.5s","sampling":4,"httpMethod":"$method"}},
                "outbounds":[{"tag":"PRIVATE_POOL/one","protocol":"trojan","settings":{
                    "servers":[{"address":"PRIVATE_HOST","password":"PRIVATE_PASSWORD"}]}},
                    {"tag":"PRIVATE_OTHER","protocol":"freedom"}],
                "routing":{"balancers":[{"tag":"PRIVATE_BALANCER","selector":["PRIVATE_POOL/"],
                    "fallbackTag":"PRIVATE_OTHER","strategy":{"type":"leastLoad","settings":{
                        "maxRTT":"750ms","baselines":["250ms","500ms"]}}}],
                    "rules":[{"balancerTag":"PRIVATE_BALANCER"}]}
            }]"""
            val output = requireNotNull(anonymizeDiagnosticSource(source))
            assertFalse(output.contains("PRIVATE"))
            assertFalse(output.contains("203.0.113.77"))
            val root = Json.parseToJsonElement(output).jsonArray.single().jsonObject
            val observer = root.getValue("burstObservatory").jsonObject
            val ping = observer.getValue("pingConfig").jsonObject
            assertEquals(JsonPrimitive(method), ping["httpMethod"])
            assertEquals(JsonPrimitive("1m30s"), ping["interval"])
            assertEquals(JsonPrimitive("1.5s"), ping["timeout"])
            assertEquals(JsonPrimitive(4), ping["sampling"])
            assertEquals(JsonPrimitive("750ms"), settings(root)["maxRTT"])
            assertEquals(Json.parseToJsonElement("""["250ms","500ms"]"""), settings(root)["baselines"])
            val routing = root.getValue("routing").jsonObject
            val balancer = routing.getValue("balancers").jsonArray.single().jsonObject
            val tags = root.getValue("outbounds").jsonArray.map { it.jsonObject.getValue("tag").jsonPrimitive.content }
            val prefix = observer.getValue("subjectSelector").jsonArray.single().jsonPrimitive.content
            assertEquals(observer["subjectSelector"], balancer["selector"])
            assertTrue(tags.first().startsWith(prefix))
            assertFalse(tags.last().startsWith(prefix))
            assertEquals(JsonPrimitive(tags.last()), balancer["fallbackTag"])
            assertEquals(balancer.getValue("tag"), routing.getValue("rules").jsonArray.single().jsonObject["balancerTag"])
        }
    }

    @Test fun `Xray timings respect probe bounds and defaults`() {
        val source = """[
            {"observatory":{"probeURL":"https://PRIVATE.invalid/","probeInterval":"1h","enableConcurrency":true}},
            {"burstObservatory":{"pingConfig":{"interval":"3600s","timeout":"5m","sampling":64}}},
            {"burstObservatory":{"pingConfig":{"interval":"0","timeout":"0","sampling":0}}}
        ]"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(output.contains("PRIVATE"))
        val configs = Json.parseToJsonElement(output).jsonArray
        val basic = configs[0].jsonObject.getValue("observatory").jsonObject
        assertEquals(JsonPrimitive("1h"), basic["probeInterval"])
        assertEquals(JsonPrimitive(true), basic["enableConcurrency"])
        val original = Json.parseToJsonElement(source).jsonArray
        assertEquals(original.drop(1), configs.drop(1))
    }

    @Test fun `Xray probes reject malformed or misplaced values and private fields`() {
        val padded = "0".repeat(100) + "1s"
        val source = """{
            "burstObservatory":{"pingConfig":{"httpMethod":"GET PRIVATE_AUTH","timeout":"301s",
                "interval":"3601s","sampling":65,"connectivity":"https://PRIVATE.example/",
                "PRIVATE_FIELD":{"httpMethod":"GET","interval":"53s"},"protocol":"vless"}},
            "observatory":{"probeInterval":"999ms","enableConcurrency":"true"},
            "routing":{"balancers":[{"strategy":{"type":"leastLoad","settings":{
                "maxRTT":"9876543210123","baselines":["2s","$padded","-3s","1sPRIVATE",["37s"],"999h",9876543210123]}}}]},
            "outbounds":[{"settings":{"httpMethod":"HEAD","timeout":"23s","maxRTT":"31ms"}}],
            "PRIVATE_TREE":{"burstObservatory":{"pingConfig":{"httpMethod":"GET","interval":"11s"}}}
        }"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        for (hidden in listOf("PRIVATE", "GET", "HEAD", "301s", "3601s", "53s", "vless", "999ms", "true",
            "9876543210123", padded, "-3s", "37s", "999h", "23s", "31ms", "11s")) {
            assertFalse(hidden, output.contains(hidden))
        }
        val root = Json.parseToJsonElement(output).jsonObject
        val ping = root.getValue("burstObservatory").jsonObject.getValue("pingConfig").jsonObject
        assertEquals(JsonPrimitive("[redacted]"), ping["httpMethod"])
        assertEquals(JsonPrimitive("[redacted]"), ping["sampling"])
        val baselines = settings(root).getValue("baselines").jsonArray
        assertEquals(7, baselines.size)
        assertEquals(JsonPrimitive("2s"), baselines.first())
    }

    @Test fun `Xray probes never promote wrong shapes or near matches to public values`() {
        val tooMany = JsonArray(List(65) { JsonPrimitive("27ms") })
        val source = """[
            {"burstObservatory":{"pingConfig":{"httpMethod":["GET"],"interval":["17s"],"timeout":9876543210123,"sampling":"44"}}},
            {"burstObservatory":{"pingConfig":{"httpMethod":"POST","interval":"4s\n","timeout":"1.2.3.4s"}}},
            {"burstObservatory":{"pingConfig":{"httpMethod":"head","interval":"1e2s","timeout":" 3s"}}},
            {"burstObservatory":{"ping-config":{"httpMethod":"HEAD","interval":"18s"}}},
            {"burstObservatory":{"pingConfig":[{"httpMethod":"GET","interval":"19s"}]}},
            {"burstObservatory":[{"pingConfig":{"httpMethod":"HEAD","interval":"20s"}}]},
            {"routing":{"balancers":[{"strategy":{"settings":{"maxRTT":["21s"],"baselines":"22s"}}}]}},
            {"routing":{"balancers":{"strategy":{"settings":{"maxRTT":"23s"}}}}},
            {"routing":{"balancers":[{"strategy":{"settings":[{"baselines":["25s"]}]}}]}},
            {"routing":{"balancers":[[{"strategy":{"settings":{"maxRTT":"26s"}}}]]}},
            {"routing":{"balancers":[{"strategy":{"type":"leastLoad","settings":{"maxRTT":3600001,"baselines":$tooMany}}}]}},
            [{"burstObservatory":{"pingConfig":{"httpMethod":"HEAD"}}}]
        ]"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        for (hidden in listOf("GET", "HEAD", "POST", "head", "17s", "9876543210123", "44", "4s", "1.2.3.4s",
            "1e2s", " 3s", "18s", "19s", "20s", "21s", "22s", "23s", "25s", "26s", "27ms", "3600001")) {
            assertFalse(hidden, output.contains(hidden))
        }
    }

    @Test fun `native YAML uses its own probe keys and keeps the observer reference`() {
        val source = """
            proxies: [{name: PRIVATE_ALIAS, type: socks5, server: PRIVATE_HOST}]
            xray-observatories:
              PRIVATE_OBSERVER:
                mode: burst
                max-nodes: 2
                subject-selector: [PRIVATE_TAG]
                subject-map: {scope: PRIVATE_SCOPE, entries: [{tag: PRIVATE_TAG_one, proxy: PRIVATE_ALIAS}]}
                ping-config: {http-method: HEAD, interval: 10s, timeout: 2s, sampling: 5, httpMethod: GET}
              PRIVATE_OTHER:
                mode: burst
                max-nodes: 9876543210123
                ping-config: {http-method: POST, interval: 2h, timeout: 6m, sampling: 9876543210123}
            proxy-groups:
              - name: PRIVATE_GROUP
                type: load-balance
                strategy: least-load
                least-load: {observatory: PRIVATE_OBSERVER, max-rtt: 400ms, baselines: [100ms, 200ms]}
        """.trimIndent()
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        for (hidden in listOf("PRIVATE", "GET", "POST", "2h", "6m", "9876543210123")) {
            assertFalse(hidden, output.contains(hidden))
        }
        val root = Json.parseToJsonElement(output).jsonObject
        val least = root.getValue("proxy-groups").jsonArray.single().jsonObject.getValue("least-load").jsonObject
        val name = least.getValue("observatory").jsonPrimitive.content
        val observer = root.getValue("xray-observatories").jsonObject.getValue(name).jsonObject
        assertEquals(JsonPrimitive(2), observer["max-nodes"])
        val entry = observer.getValue("subject-map").jsonObject.getValue("entries").jsonArray.single().jsonObject
        val prefix = observer.getValue("subject-selector").jsonArray.single().jsonPrimitive.content
        assertTrue(entry.getValue("tag").jsonPrimitive.content.startsWith(prefix))
        assertEquals(root.getValue("proxies").jsonArray.single().jsonObject.getValue("name"), entry["proxy"])
        val ping = observer.getValue("ping-config").jsonObject
        assertEquals(JsonPrimitive("HEAD"), ping["http-method"])
        assertEquals(JsonPrimitive("10s"), ping["interval"])
        assertEquals(JsonPrimitive("2s"), ping["timeout"])
        assertEquals(JsonPrimitive(5), ping["sampling"])
        assertEquals(JsonPrimitive("400ms"), least["max-rtt"])
        assertEquals(Json.parseToJsonElement("""["100ms","200ms"]"""), least["baselines"])
    }

    @Test fun `Xray user and client array entries keep public schema keys`() {
        for (container in listOf("users", "clients")) {
            val source = """{"outbounds":[{"tag":"private-node","protocol":"vless","settings":{"vnext":[{"address":"private.example","port":443,"$container":[{"id":"11111111-2222-4333-8444-555555555555","flow":"xtls-rprx-vision","encryption":"none","private-field":89123456789}]}]}}]}"""
            val output = requireNotNull(anonymizeDiagnosticSource(source))
            val entry = Json.parseToJsonElement(output).jsonObject["outbounds"]!!.jsonArray.single()
                .jsonObject["settings"]!!.jsonObject["vnext"]!!.jsonArray.single()
                .jsonObject[container]!!.jsonArray.single().jsonObject
            assertTrue(entry.keys.containsAll(listOf("id", "flow", "encryption")))
            assertEquals("xtls-rprx-vision", entry["flow"]!!.jsonPrimitive.content)
            assertEquals("none", entry["encryption"]!!.jsonPrimitive.content)
            listOf("11111111-2222-4333-8444-555555555555", "private-field", "89123456789", "private.example").forEach {
                assertFalse(output.contains(it))
            }
        }
    }

    @Test fun `undefined references never resolve to a defined tag regardless of traversal order`() {
        val references = """"routing":{"rules":[{"outboundTag":"undefined-private"},{"outboundTag":"defined-private"},{"outboundTag":"undefined-other"},{"outboundTag":"undefined-private"}]}"""
        val definitions = """"outbounds":[{"tag":"defined-private","protocol":"vless"},{"tag":"second-private","protocol":"vless"}]"""
        for (source in listOf("{$references,$definitions}", "{$definitions,$references}")) {
            val root = Json.parseToJsonElement(requireNotNull(anonymizeDiagnosticSource(source))).jsonObject
            val tags = root["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
            val refs = root["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject["outboundTag"]!!.jsonPrimitive.content }
            assertEquals(2, tags.distinct().size)
            assertEquals(tags[0], refs[1])
            assertFalse(tags.contains(refs[0]))
            assertFalse(tags.contains(refs[2]))
            assertNotEquals(refs[0], refs[2])
            assertEquals(refs[0], refs[3])
        }
    }

    @Test fun `automatic cost metadata retains effective first match weights including fractions and zero`() {
        val tags = listOf("private-pool-12", "private-pool-2.75", "private-pool-0", "private-pool-word",
            "other-12", "private-node-99", "nomatch", "fraction-3.625", "implicit-8")
        val costs = """[
            {"match":"pool-12","regexp":false,"value":0},
            {"match":"pool-(?:[0-9]+(?:\\.[0-9]+)?|word)","regexp":true,"value":0},
            {"match":"private-node","regexp":false,"value":4.5},
            {"match":"12","regexp":false,"value":8},
            {"match":"fraction-[0-9]+\\.[0-9]+","regexp":true,"value":-1},
            {"match":"implicit-8","regexp":false},
            {"match":"","value":77},
            {"match":"$","regexp":true,"value":42}
        ]"""
        val root = redactCosts(tags, costs)
        val settings = settings(root)
        val metadata = settings["_mihometDiagnosticCosts"]!!.jsonObject
        assertEquals("AUTOMATIC_COST_TEXT_REDACTED", metadata["limitation"]!!.jsonPrimitive.content)
        val weights = metadata["effectiveWeights"]!!.jsonArray.map { it.jsonObject }
        assertEquals(root["outbounds"]!!.jsonArray.map { it.jsonObject["tag"] }, weights.map { it["tag"] })
        assertEquals(listOf(12.0, 2.75, 0.0, 1.0, 8.0, 4.5, 1.0, 3.625, 8.0),
            weights.map { it["weight"]!!.jsonPrimitive.double })
        assertEquals(listOf(0, 1, 1, 1, 3, 2, null, 4, 5),
            weights.map { (it["ruleIndex"] as? JsonPrimitive)?.intOrNull })
        assertFalse(root.toString().contains("private-pool"))
        assertFalse(root.toString().contains("fraction-3.625"))
    }

    @Test fun `literal and regexp auto costs expose original effective values instead of renamed ordinals`() {
        for (regexp in listOf(false, true)) {
            val root = redactCosts(listOf("private-12", "private-0", "private-2.5", "private-word"),
                if (regexp) """[{"match":"[0-9]+(?:\\.[0-9]+)?","regexp":true,"value":0}]"""
                else """[{"match":"12","regexp":false,"value":0}]""")
            val weights = settings(root)["_mihometDiagnosticCosts"]!!.jsonObject["effectiveWeights"]!!.jsonArray
                .map { it.jsonObject["weight"]!!.jsonPrimitive.double }
            assertEquals(if (regexp) listOf(12.0, 0.0, 2.5, 1.0) else listOf(12.0, 1.0, 1.0, 1.0), weights)
        }
        val explicit = redactCosts(listOf("private-12"), """[{"match":"12","value":2.5}]""")
        assertFalse(settings(explicit).containsKey("_mihometDiagnosticCosts"))
    }

    private fun redactCosts(tags: List<String>, costs: String): JsonObject {
        val outbounds = JsonArray(tags.map { buildJsonObject { put("tag", it); put("protocol", "vless") } })
        val source = """{"outbounds":$outbounds,"routing":{"balancers":[{"selector":["private-"],"strategy":{"type":"leastLoad","settings":{"costs":$costs}}}]}}"""
        return Json.parseToJsonElement(requireNotNull(anonymizeDiagnosticSource(source))).jsonObject
    }

    private fun settings(root: JsonObject): JsonObject = root["routing"]!!.jsonObject["balancers"]!!.jsonArray.single()
        .jsonObject["strategy"]!!.jsonObject["settings"]!!.jsonObject
}
