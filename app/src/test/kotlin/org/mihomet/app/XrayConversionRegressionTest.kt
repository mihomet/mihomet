package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.yaml.snakeyaml.Yaml

@Suppress("UNCHECKED_CAST")
class XrayConversionRegressionTest {
    @Test fun localSniffingFollowsTheSelectedBranchThroughRuntimeGeneration() {
        fun source(tag: String, user: String, route: Boolean, extra: String = "") = """
            {"inbounds":[
              {"protocol":"socks","listen":"127.0.0.1","port":1080,"settings":{"udp":true},
               "sniffing":{"enabled":true,"routeOnly":$route,"destOverride":["tls","quic","http"]}},
              {"protocol":"http","listen":"127.0.0.1","port":1081,"settings":{},
               "sniffing":{"enabled":true,"routeOnly":false,"destOverride":["tls","http","quic"]}}],
             "outbounds":[${node(tag, user)}$extra],
             "routing":{"rules":[{"domain":["full:$tag.invalid"],"outboundTag":"$tag"}]}}
        """
        val first = source("primary", "11111111-2222-4333-8444-555555555555", true)
        val second = source("alternate", "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", false)
        val converted = outcome("[$first,$second]")
        val yaml = converted.yaml
        if (BuildConfig.LOCAL_AUTH && BuildConfig.LOCAL_SPLIT) {
            assertEquals(LocalProxyPorts(1080, 1081), converted.localPorts)
            for (changed in listOf(
                second.replace("1081", "1082"), second.replace("1081", "1080"),
                second.replace("1081", "80"), second.replace("1081", "65536"),
                second.replace("1081", "\"1081\""), second.replace("127.0.0.1", "0.0.0.0"),
                second.replace("http\",\"listen", "socks\",\"listen"),
                second.replace("\"udp\":true", "\"udp\":true,\"auth\":\"password\"")
            )) assertNull(outcome("[$first,$changed]").localPorts)
        } else assertNull(converted.localPorts)
        if (!BuildConfig.LOCAL_SNIFF || !BuildConfig.LOCAL_AUTH || !BuildConfig.XRAY_ROUTING_SCOPES) {
            assertFalse(yaml.contains(XrayLocalSniff.KEY))
            return
        }
        if (BuildConfig.LOCAL_SPLIT) {
            val report = requireNotNull(converted.report)
            assertEquals(2, report.settings.count { it.code == ConversionIssueCode.LOCAL_PROXY_OVERRIDE })
            assertEquals(report, ConversionReport.fromJson(report.toJson()))
            assertTrue(report.issues.none { it.code == ConversionIssueCode.LOCAL_PROXY_OVERRIDE })
            for (bad in listOf(second.replace("1081", "1082"), second.replace("quic", "unknown"))) {
                assertTrue(outcome("[$first,$bad]").report!!.issues.any { it.code == ConversionIssueCode.LOCAL_PROXY_OVERRIDE })
            }
        }
        if (BuildConfig.LOCAL_DNS) {
            val dns = source("primary", "11111111-2222-4333-8444-555555555555", true,
                """,{"protocol":"dns","tag":"resolver","settings":{"nonIPQuery":"skip"}}""")
                .replace(""""rules":[""", """"rules":[{"port":"53","outboundTag":"resolver"},""")
            val result = outcome(dns)
            assertTrue(result.report?.toJson(), result.yaml.contains("xray-local-skip: true"))
            assertTrue(result.report!!.settings.any { it.code == ConversionIssueCode.LOCAL_DNS_CONSENT })
            assertTrue(outcome(dns.replace("53", "54")).report!!.issues.any { it.code == ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED })
            val login = org.mihomet.app.data.preferences.LocalProxyLogin("ba".repeat(16))
            for (enabled in listOf(false, true)) for (auth in listOf(null, login)) {
                val options = org.mihomet.app.data.preferences.AppSettings(localProxy = auth, allowLocalDns = enabled)
                val runtime = ConfigGenerator.generateRuntimeConfig(result.yaml, options, 42)
                assertEquals(enabled && auth != null, "allow-original-dns: true" in runtime)
                assertEquals(enabled && auth != null, "mihomet.local.original-dns" in runtime)
            }
        }
        val prefs = org.mihomet.app.data.preferences.AppSettings(
            localProxy = org.mihomet.app.data.preferences.LocalProxyLogin("ab".repeat(16)),
            localProxySniff = true, mixedPort = 19080, controllerSecret = "separate"
        )
        for (tun in listOf(null, 42)) {
            val raw = ConfigGenerator.generateRuntimeConfig(yaml, prefs, tun)
            val root = Yaml().load<Map<String, Any>>(raw)
            val local = (root["sniffer"] as Map<*, *>)["xray-local"] as Map<*, *>
            assertEquals(mapOf("socks" to "route", "http" to "replace"), local["default"])
            val branches = local["branches"] as Map<*, *>
            assertEquals((root["sub-rules"] as Map<*, *>).keys, branches.keys)
            assertEquals(mapOf("socks" to "replace", "http" to "replace"), branches.values.single())
            assertTrue(raw.contains("mihomet.local.xray-sniff"))
        }
        assertFalse(outcome("[$first,${second.replace("quic", "unknown")}]").yaml.contains(XrayLocalSniff.KEY))
    }

    private fun node(tag: String = "proxy", user: String = "11111111-2222-4333-8444-555555555555", extra: String = ""): String =
        """{"tag":"$tag","protocol":"vless","settings":{"address":"example.com","port":443,"id":"$user"}$extra}"""
    private fun config(outbounds: String, routing: String = ""): String = """{"outbounds":[$outbounds]$routing}"""
    private fun outcome(source: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
    private fun map(source: String) = Yaml().load<Map<String, Any>>(outcome(source).yaml)
    private fun proxies(map: Map<String, Any>) = map["proxies"] as List<Map<String, Any>>

    @Test fun `outbound shape detects xray without routing or streamSettings`() {
        val source = """{"outbounds":[{"tag":"p","protocol":"socks","settings":{"servers":[{"address":"example.com","port":1080,"users":[{"user":"u","pass":"p"}]}]}}]}"""
        val result = outcome(source)
        assertEquals("xray", result.report?.format)
        val proxy = proxies(Yaml().load(result.yaml)).single()
        assertEquals("socks5", proxy["type"])
        assertEquals("u", proxy["username"])
    }

    @Test fun `jsonc comments do not corrupt URLs or quoted slash sequences`() {
        val source = "// client configuration\n" + config(node(extra = """, "streamSettings":{"network":"ws","wsSettings":{"path":"/a//b?url=https://example.com"}}"""))
            .replace("\"outbounds\":[", "\"outbounds\":[/* node */").replace("}]}", "},]}")
        val p = proxies(map(source)).single()
        assertEquals("/a//b?url=https://example.com", (p["ws-opts"] as Map<*, *>)["path"])
    }

    @Test fun `all config items survive with and without remarks`() {
        val source = "[" + config(node()).dropLast(1) + ",\"remarks\":\"Named\"}," + config(node(user = "different-user")) + "]"
        assertEquals(2, proxies(map(source)).size)
    }

    @Test fun `every vnext user is imported and same endpoint never merges different credentials`() {
        val source = """{"outbounds":[{"tag":"proxy","protocol":"vmess","settings":{"vnext":[
            {"address":"example.com","port":443,"users":[{"id":"a"},{"id":"b"}]},
            {"address":"example.net","port":8443,"users":[{"id":"c"}]}]}}]}"""
        val ps = proxies(map(source))
        assertEquals(setOf("a", "b", "c"), ps.map { it["uuid"] }.toSet())
        assertEquals(3, ps.map { it["name"] }.distinct().size)
    }

    @Test fun `identical outbounds keep each independent profile remark as a selectable alias`() {
        val first = config(node()).dropLast(1) + ",\"remarks\":\"First profile\"}"
        val second = config(node()).dropLast(1) + ",\"remarks\":\"Second profile\"}"
        val source = "[$first,$second]"
        val result = outcome(source)
        val output = map(source)
        val report = result.report!!
        val proxies = proxies(output)
        val groups = output["proxy-groups"] as List<Map<String, Any>>

        assertEquals(2, report.sourceNodes)
        assertEquals(1, report.importedNodes)
        assertEquals(1, report.duplicateNodes)
        assertEquals(2, proxies.size)
        assertEquals(setOf("First profile", "Second profile"), proxies.map { it["name"] }.toSet())
        assertEquals(setOf("First profile", "Second profile"),
            (groups.first { it["name"] == "PROXY" }["proxies"] as List<*>).toSet())
        assertFalse(groups.any { it["name"] == "Second profile" })
    }

    @Test fun `alternate profile names stay visible while duplicate leaves remain in Happ balancer`() {
        val balancerConfig = """{"outbounds":[${node("TIER1")}],"routing":{"balancers":[{"tag":"pool","selector":["TIER1"],"strategy":{"type":"leastPing"}}]}}"""
        val alternateConfig = """{"remarks":"Finland","outbounds":[${node("finland")}]}"""
        val source = "[$balancerConfig,$alternateConfig]"
        val result = outcome(source)
        val output = map(source)
        val outputNodes = proxies(output)
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        val root = groups.first { it["name"] == "PROXY" }

        assertEquals(1, result.report!!.importedNodes)
        assertEquals(1, result.report.duplicateNodes)
        assertEquals(setOf("TIER1", "Finland"), outputNodes.map { it["name"] }.toSet())
        assertEquals(listOf("TIER1"), groups.first { it["name"] == "pool" }["proxies"])
        assertEquals(setOf("pool", "Finland"), (root["proxies"] as List<*>).toSet())
    }

    @Test fun `balancer keeps tier leaves while alternate named profile stays selectable`() {
        val profile = """{"remarks":"Profile A","outbounds":[${node("proxy")}] }"""
        val balanced = config(
            node("TIER1-1"),
            """, "routing":{"balancers":[{"tag":"pool","selector":["TIER1-"],"strategy":{"type":"leastPing"}}]}"""
        )
        val source = "[$profile,$balanced]"
        val result = outcome(source)
        val output = map(source)
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        val root = groups.first { it["name"] == "PROXY" }

        assertEquals(1, result.report!!.importedNodes)
        assertEquals(1, result.report.duplicateNodes)
        assertEquals(setOf("Profile A", "TIER1-1"), proxies(output).map { it["name"] }.toSet())
        assertEquals(listOf("TIER1-1"), groups.first { it["name"] == "pool" }["proxies"])
        assertEquals(setOf("pool", "Profile A"), (root["proxies"] as List<*>).toSet())
    }

    @Test fun `duplicate tags in different Happ items resolve in their own namespace`() {
        val routing = """, "routing":{"rules":[{"domain":["full:example.net"],"outboundTag":"proxy"}]}"""
        val source = "[${config(node(user = "a"))},${config(node(user = "b"), routing)}]"
        val output = map(source)
        val second = proxies(output).first { it["uuid"] == "b" }["name"]
        assertTrue((output["rules"] as List<String>).contains("DOMAIN,example.net,$second"))
    }

    @Test fun `field rules keep AND between conditions and OR within lists`() {
        val rule = """, "routing":{"rules":[{"domain":["domain:example.com","full:example.net"],"port":"443","network":"tcp","outboundTag":"proxy"}]}"""
        val output = map(config(node(), rule))
        assertEquals("AND,((OR,((DOMAIN-SUFFIX,example.com),(DOMAIN,example.net))),(DST-PORT,443),(NETWORK,TCP)),proxy", (output["rules"] as List<String>).first())
    }

    @Test fun `unportable condition skips entire rule without broadening it`() {
        val source = config(node(), """, "routing":{"rules":[{"domain":["domain:example.com"],"protocol":["bittorrent"],"outboundTag":"proxy"}]}""")
        val result = outcome(source)
        assertEquals(1, result.report?.skippedRules)
        assertFalse(result.yaml.contains("DOMAIN-SUFFIX"))
        assertTrue(result.report!!.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_RULE })
    }

    @Test fun `alternative config rules are reported separately from selected config rules`() {
        val selectedRules = (0 until 6).map {
            """{"domain":["full:main-$it.example"],"outboundTag":"proxy"}"""
        } + List(4) { """{"protocol":["bittorrent"],"outboundTag":"proxy"}""" }
        val alternativeRules = listOf(
            """{"domain":["full:alt-a.example"],"outboundTag":"alternate"}""",
            """{"domain":["full:alt-b.example"],"outboundTag":"alternate"}"""
        )
        val selected = """{"outbounds":[${node()}],"routing":{"rules":[${selectedRules.joinToString(",")}]}}"""
        val alternative = """{"outbounds":[${node("alternate", "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")}],"routing":{"rules":[${alternativeRules.joinToString(",")}]}}"""

        val result = outcome("[$selected,$alternative]")
        val report = result.report!!

        assertEquals(10, report.sourceRules)
        assertEquals(6, report.importedRules)
        assertEquals(4, report.skippedRules)
        val scoped = BuildConfig.XRAY_ROUTING_SCOPES
        assertEquals(if (scoped) 0 else 2, report.alternativeRules)
        assertEquals(!scoped, report.issues.any {
            it.code == ConversionIssueCode.ALTERNATIVE_RULES_NOT_MERGED && it.path == "configs[1].routing"
        })
        assertEquals(scoped, result.yaml.contains("alt-a.example"))
        assertEquals(scoped, result.yaml.contains("alt-b.example"))
        assertEquals(scoped, result.yaml.contains("mihomet.routing.xray-scopes"))
        if (scoped) {
            val root = Yaml().load<Map<String, Any>>(result.yaml)
            val rules = root["rules"] as List<String>
            assertEquals("XRAY-SCOPE,PROXY,REJECT", rules.first())
            assertFalse(rules.any { "alt-" in it })
            val branches = root["sub-rules"] as Map<String, List<String>>
            val (member, branch) = branches.entries.single()
            assertEquals(listOf("DOMAIN,alt-a.example,$member", "DOMAIN,alt-b.example,$member", "MATCH,$member"), branch)
        }

        for (invalid in listOf(
            alternative.substringBeforeLast("alternate") + "absent" + alternative.substringAfterLast("alternate"),
            alternative.replace("\"routing\"", "\"dns\":{},\"routing\"")
        )) {
            val rejected = outcome("[$selected,$invalid]")
            assertEquals(2, rejected.report!!.alternativeRules)
            assertFalse(rejected.yaml.contains("XRAY-SCOPE"))
            assertFalse(rejected.yaml.contains("alt-a.example"))
        }
    }

    @Test fun `IPv6 and regex rules remain exact`() {
        val source = config(node(), """, "routing":{"rules":[{"ip":["2001:db8::/32"],"outboundTag":"proxy"},{"domain":["regexp:^news\\.(com|net)$"],"outboundTag":"proxy"}]}""")
        val rules = map(source)["rules"] as List<String>
        assertTrue(rules.contains("IP-CIDR6,2001:db8::/32,proxy,no-resolve"))
        assertTrue(rules.contains("DOMAIN-REGEX,(?-i:^news\\.(com|net)$),proxy"))
    }

    @Test fun `regex quantifiers commas names and literal parentheses survive native logical syntax`() {
        val source = config(node(), """, "routing":{"rules":[
            {"domain":["regexp:^News\\(foo[)]{1,3}$","regexp:^(?P<label>www)\\.example$"],"port":"443","outboundTag":"proxy"}]}""")
        val result = outcome(source)
        assertEquals(1, result.report!!.importedRules)
        assertTrue(result.yaml.contains("\\x28"))
        assertTrue(result.yaml.contains("\\x29"))
        assertTrue(result.yaml.contains("{1,3}"))
        assertTrue(result.yaml.contains("(?<label>"))
        assertTrue(result.yaml.contains("(?-i:"))
    }

    @Test fun `balancer rules target the actual group and selectors match prefixes`() {
        val source = config(node("tier-a") + "," + node("not-tier-b", "b"), """, "routing":{"balancers":[{"tag":"fast","selector":["tier-"],"strategy":{"type":"leastPing"}}],"rules":[{"network":"tcp,udp","balancerTag":"fast"}]}""")
        val output = map(source)
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        assertEquals(listOf("tier-a"), groups.first { it["name"] == "fast" }["proxies"])
        assertTrue((output["rules"] as List<String>).first().endsWith(",fast"))
    }

    @Test fun `leastPing does not add a latency hysteresis absent from Xray`() {
        val source = config(
            node("node-a") + "," + node("node-b", "b"),
            """, "routing":{"balancers":[{"tag":"fast","selector":["node-"],"strategy":{"type":"leastPing"}}]}"""
        )
        val group = (map(source)["proxy-groups"] as List<Map<String, Any>>).first { it["name"] == "fast" }

        assertEquals("url-test", group["type"])
        assertEquals(0, group["tolerance"])
    }

    @Test fun `roundRobin maps exactly and leastLoad keeps selected tier tags while reporting losses`() {
        val roundRobin = config(
            node("node-a") + "," + node("node-b", "b"),
            """, "routing":{"balancers":[{"tag":"rr","selector":["node-"],"strategy":{"type":"roundRobin"}}]}"""
        )
        val roundRobinResult = outcome(roundRobin)
        val roundRobinGroup = (map(roundRobin)["proxy-groups"] as List<Map<String, Any>>).first { it["name"] == "rr" }

        assertEquals("load-balance", roundRobinGroup["type"])
        assertEquals("round-robin", roundRobinGroup["strategy"])
        assertFalse(roundRobinResult.report!!.issues.any { it.code == ConversionIssueCode.BALANCER_APPROXIMATION })

        val leastLoad = config(
            listOf(
                node("TIER1-11", "a"), node("TIER1-12", "b"), node("TIER1-13", "c"), node("TIER2-node", "d")
            ).joinToString(","),
            """, "routing":{"balancers":[{"tag":"tiers","selector":["TIER1","TIER2"],"strategy":{"type":"leastLoad","settings":{"costs":[{"match":"^TIER1","value":1,"regexp":true},{"match":"^TIER2","value":1000000000,"regexp":true}],"maxRTT":"4s","expected":1}}}]}"""
        )
        val result = outcome(leastLoad)
        val group = (map(leastLoad)["proxy-groups"] as List<Map<String, Any>>).first { it["name"] == "tiers" }

        assertEquals(listOf("TIER1-11", "TIER1-12", "TIER1-13", "TIER2-node"), group["proxies"])
        val root = (map(leastLoad)["proxy-groups"] as List<Map<String, Any>>).first { it["name"] == "PROXY" }
        assertEquals(listOf("tiers"), root["proxies"])
        assertTrue(result.report!!.issues.any {
            it.code == ConversionIssueCode.BALANCER_APPROXIMATION && it.path == "configs[0].routing.balancers[0].strategy"
        })
        assertTrue(result.report.issues.any {
            it.code == ConversionIssueCode.UNSUPPORTED_FIELD && it.path == "configs[0].routing.balancers[0].strategy.settings.costs"
        })
        assertTrue(result.report.issues.any {
            it.code == ConversionIssueCode.UNSUPPORTED_FIELD && it.path == "configs[0].routing.balancers[0].strategy.settings.expected"
        })
        assertTrue(result.report.issues.any {
            it.code == ConversionIssueCode.UNSUPPORTED_FIELD && it.path == "configs[0].routing.balancers[0].strategy.settings.maxRTT"
        })
    }

    @Test fun `balancer setting diagnostics never retain unknown keys or cost values`() {
        val secretKey = "SECRET_FIELD_MUST_NOT_BE_PERSISTED"
        val secretValue = "SECRET_VALUE_MUST_NOT_BE_PERSISTED"
        val source = config(
            node("node-a") + "," + node("node-b", "b"),
            """, "routing":{"balancers":[{"tag":"fast","selector":["node-"],"strategy":{"type":"leastLoad","settings":{"costs":[{"match":"$secretValue","value":10}],"maxRTT":"4s","$secretKey":"$secretValue"}}}]}"""
        )
        val report = requireNotNull(outcome(source).report)
        val persisted = report.toJson()

        assertFalse(persisted.contains(secretKey))
        assertFalse(persisted.contains(secretValue))
        assertEquals(2, report.importedNodes)
        for (field in listOf("costs", "maxRTT", "unmapped")) {
            assertTrue(report.issues.any {
                it.code == ConversionIssueCode.UNSUPPORTED_FIELD &&
                    it.path == "configs[0].routing.balancers[0].strategy.settings.$field"
            })
        }
    }

    @Test fun `balancer membership survives arbitrary prefixes and pool sizes`() {
        for (prefix in listOf("europe-", "pool.+[a]-", "узлы-", "東京-")) {
            for (count in listOf(1, 2, 7, 11, 37)) {
                val members = (1..count).map { "$prefix$it" }
                val nodes = members.mapIndexed { index, tag -> node(tag, "credential-$index") } + node("independent", "separate")
                val source = config(nodes.joinToString(","),
                    """, "routing":{"balancers":[{"tag":"chosen pool","selector":["$prefix"],"strategy":{"type":"leastPing"}}]}""")
                val result = outcome(source)
                val output = Yaml().load<Map<String, Any>>(result.yaml)
                val groups = output["proxy-groups"] as List<Map<String, Any>>
                assertEquals(members, groups.first { it["name"] == "chosen pool" }["proxies"])
                assertEquals(listOf("chosen pool", "independent"), groups.first { it["name"] == "PROXY" }["proxies"])
                assertEquals(count + 1, result.report!!.importedNodes)
                assertEquals(0, result.report.duplicateNodes)
                assertTrue(org.mihomet.app.data.subs.ProfileValidation.isValid(result.yaml))
            }
        }
    }

    @Test fun `balancer members and duplicate aliases stay inside the balancer`() {
        val tiers = (9..11).joinToString(",") { index ->
            node("TIER1-$index", "credential-$index").replace("example.com", "node-$index.example.com")
        }
        val source = config(
            "$tiers,${node("standalone", "standalone-credential")}",
            """, "routing":{"balancers":[{"tag":"tier1","selector":["TIER1-"],"strategy":{"type":"leastPing"}}]}"""
        )
        val output = map(source)
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        val tierGroup = groups.first { it["name"] == "tier1" }
        val root = groups.first { it["name"] == "PROXY" }

        assertEquals(listOf("TIER1-9", "TIER1-10", "TIER1-11"), tierGroup["proxies"])
        assertEquals(listOf("tier1", "standalone"), root["proxies"])
        assertEquals(setOf("TIER1-9", "TIER1-10", "TIER1-11", "standalone"), proxies(output).map { it["name"] }.toSet())
    }

    @Test fun `first outbound stays the default when it is also a balancer member`() {
        val source = config(
            "${node("node-a", "a")},${node("node-b", "b")}",
            """, "routing":{"balancers":[{"tag":"fast","selector":["node-"],"strategy":{"type":"leastPing"}}]}"""
        )
        val output = map(source)
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        val root = groups.first { it["name"] == "PROXY" }

        assertEquals(listOf("fast"), root["proxies"])
        assertEquals(listOf("node-a", "node-b"), groups.first { it["name"] == "fast" }["proxies"])
    }

    @Test fun `balancer fallbackTag is reported instead of silently dropped`() {
        val source = config(
            "${node("node-a", "a")},${node("node-b", "b")},${node("escape", "escape")}",
            """, "routing":{"balancers":[{"tag":"fast","selector":["node-"],"fallbackTag":"escape","strategy":{"type":"leastPing"}}]}"""
        )
        val result = outcome(source)
        val output = Yaml().load<Map<String, Any>>(result.yaml)
        val group = (output["proxy-groups"] as List<Map<String, Any>>).first { it["name"] == "fast" }

        assertEquals(listOf("node-a", "node-b"), group["proxies"])
        assertTrue(result.report!!.issues.any {
            it.code == ConversionIssueCode.UNSUPPORTED_FIELD &&
                it.path == "configs[0].routing.balancers[0].fallbackTag"
        })

        val missing = outcome(config(
            "${node("node-a", "a")},${node("node-b", "b")}",
            """, "routing":{"balancers":[{"tag":"fast","selector":["node-"],"fallbackTag":"missing","strategy":{"type":"leastPing"}}]}"""
        ))
        assertTrue(missing.report!!.issues.any {
            it.code == ConversionIssueCode.UNRESOLVED_REFERENCE &&
                it.path == "configs[0].routing.balancers[0].fallbackTag"
        })
    }

    @Test fun `invalid transport and cyclic or missing chains cannot produce fake usable nodes`() {
        val badTransport = outcome(config(node(extra = """, "streamSettings":{"network":"kcp"}""")))
        assertEquals("", badTransport.yaml)
        val cycle = outcome(config(node("a", extra = """, "proxySettings":{"tag":"b"}""") + "," + node("b", "b", """, "proxySettings":{"tag":"a"}""")))
        assertEquals("", cycle.yaml)
        assertTrue(cycle.report!!.issues.any { it.code == ConversionIssueCode.REFERENCE_CYCLE })
        assertEquals("", outcome(config(node(extra = """, "proxySettings":{"tag":"missing"}"""))).yaml)
    }

    @Test fun `Xray Mux is not silently translated to a different server protocol`() {
        val result = outcome(config(node(extra = """, "mux":{"enabled":true,"concurrency":8}""")))
        assertFalse(result.yaml.contains("smux"))
        assertEquals(!BuildConfig.XRAY_MUX, result.report!!.issues.any { it.code == ConversionIssueCode.MUX_UNSUPPORTED })
        assertEquals(BuildConfig.XRAY_MUX, result.yaml.contains("mihomet.vless.xray-mux"))
    }

    @Test fun `first rejecting outbound remains the default instead of silently proxying`() {
        val output = map(config("""{"tag":"block","protocol":"blackhole"},${node()}"""))
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        assertEquals("REJECT", (groups.first()["proxies"] as List<String>).first())
    }

    @Test fun `freedom redirect is reported as a conversion loss`() {
        val result = outcome(config("""${node()},{"tag":"direct","protocol":"freedom","settings":{"redirect":"127.0.0.1:8080"}}"""))
        assertTrue(result.report!!.issues.any { it.path.endsWith(".settings.redirect") })
    }

    @Test fun `untagged outbounds keep the first default even when direct follows it`() {
        val source = """{"outbounds":[{"protocol":"socks","settings":{"address":"example.com","port":1080}},{"protocol":"freedom"}]}"""
        val output = map(source)
        val proxyName = proxies(output).single()["name"]
        assertEquals(proxyName, ((output["proxy-groups"] as List<Map<String, Any>>).first()["proxies"] as List<String>).first())
    }

    @Test fun `commas in tags cannot inject extra native rule parameters`() {
        val source = config(node("proxy,city"), """, "routing":{"rules":[{"network":"tcp","outboundTag":"proxy,city"}]}""")
        val output = map(source)
        assertEquals("proxy，city", proxies(output).single()["name"])
        assertEquals("NETWORK,TCP,proxy，city", (output["rules"] as List<String>).first())
    }

    @Test fun `malformed optional fields in one outbound cannot discard compatible siblings`() {
        val result = outcome(config(node(extra = """, "mux":{"enabled":[]}""") +
            """,{"tag":"direct","protocol":"freedom","settings":{"domainStrategy":{}}},{"tag":"bad","protocol":"vless","settings":{"vnext":[null]}}"""))
        assertEquals(1, result.report!!.importedNodes)
        assertEquals(1, result.report!!.skippedNodes)
        assertTrue(result.report!!.issues.any { it.path.endsWith("mux.enabled") })
    }

    @Test fun `unsupported TLS trust requirements never degrade to ordinary verification`() {
        for (requirement in listOf("\"pinnedPeerCertificateChainSha256\":[\"fixture-pin\"]", "\"disableSystemRoot\":true",
            "\"certificates\":[{\"usage\":\"verify\",\"certificate\":[\"fixture-cert\"]}]", "\"certificates\":{}",
            "\"pinnedPeerCertSha256\":\"fixture-pin\"")) {
            val bad = node("pinned", extra = """, "streamSettings":{"security":"tls","tlsSettings":{$requirement}}""")
            val result = outcome(config(bad + "," + node("compatible")))
            assertEquals(requirement, 1, result.report!!.importedNodes)
            assertEquals(requirement, 1, result.report!!.skippedNodes)
        }
    }

    @Test fun `unused TLS and Reality blocks do not enable encryption by themselves`() {
        val source = config(node(extra = """, "streamSettings":{"security":"none","tlsSettings":{"serverName":"unused.example"},"realitySettings":{"publicKey":"unused"}}"""))
        val proxy = proxies(map(source)).single()
        assertNull(proxy["tls"])
        assertNull(proxy["reality-opts"])
    }

    @Test fun `bare Shadowsocks cannot silently drop an Xray TLS transport wrapper`() {
        val result = outcome(config("""{"protocol":"shadowsocks","settings":{"servers":[{"address":"example.com","port":443,"method":"aes-128-gcm","password":"fixture"}]},"streamSettings":{"security":"tls"}}"""))
        assertEquals("", result.yaml)
        assertTrue(result.report!!.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_TRANSPORT })
    }

    @Test fun `HTTPS proxy keeps explicitly allowed self-signed TLS and SNI`() {
        val result = map(config("""{"protocol":"http","settings":{"address":"203.0.113.1","port":443},"streamSettings":{"security":"tls","tlsSettings":{"serverName":"fixture.invalid","allowInsecure":true}}}"""))
        val proxy = proxies(result).single()
        assertEquals("fixture.invalid", proxy["sni"])
        assertEquals(true, proxy["skip-cert-verify"])
    }

    @Test fun `Base64 wrapped UTF8 BOM is normalized before JSON detection`() {
        val source = java.util.Base64.getEncoder().encodeToString(("\uFEFF" + config(node())).toByteArray())
        assertEquals(1, outcome(source).report!!.importedNodes)
    }

    @Test fun `invalid IPv6 cannot poison a profile but mapped IPv6 is preserved`() {
        val result = outcome(config(node(), """, "routing":{"rules":[{"ip":["2001:db8:bad"],"outboundTag":"proxy"},{"ip":["::ffff:192.0.2.1/128"],"outboundTag":"proxy"}]}"""))
        assertEquals(1, result.report!!.skippedRules)
        assertTrue(result.yaml.contains("IP-CIDR6,::ffff:192.0.2.1/128,proxy"))
    }

    @Test fun `persistent reports never retain source credentials or parser excerpts`() {
        val secret = "SUPER_SECRET_credential_12345"
        val result = outcome(config(node(user = secret, extra = """, "streamSettings":{"network":"tcp","unknownOption":"$secret"}""")))
        val report = result.report!!
        assertFalse(report.toJson().contains(secret))
        assertEquals(report, ConversionReport.fromJson(report.toJson()))
        assertFalse(outcome("""{"outbounds":[{"protocol":"vless","settings":"$secret"}]}""").report!!.toJson().contains(secret))
        assertNull(ConversionReport.fromJson("broken"))
    }

    @Test fun `older conversion reports default alternative rule count to zero`() {
        val legacy = """{"format":"xray","sourceRules":3,"importedRules":2,"issues":[]}"""
        assertEquals(0, ConversionReport.fromJson(legacy)?.alternativeRules)
    }

    @Test fun `official public XTLS fixtures yield supported nodes or an explicit unsupported transport report`() {
        val names = listOf("vless-reality", "vless-xhttp", "vmess-ws", "vless-grpc", "trojan-tls", "vless-kcp-unsupported")
        for (name in names) {
            val source = javaClass.getResourceAsStream("/xray-public/$name.jsonc")!!.bufferedReader().use { it.readText() }
            val result = outcome(source)
            assertEquals(name, "xray", result.report?.format)
            if (name.endsWith("unsupported")) assertTrue(result.report!!.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_TRANSPORT })
            else assertTrue("$name: ${result.warnings}", result.report!!.importedNodes > 0)
        }
    }
    @Test fun `Trojan uses the actual core sni key instead of ignored servername`() {
        val result = map(config("""{"tag":"proxy","protocol":"trojan","settings":{"servers":[{"address":"203.0.113.1","port":443,"password":"fixture"}]},
            "streamSettings":{"security":"tls","tlsSettings":{"serverName":"example.com"}}}"""))
        assertEquals("example.com", proxies(result).single()["sni"])
        assertNull(proxies(result).single()["servername"])
    }

    @Test fun `invalid Reality keys and unsupported extra server verification are not weakened`() {
        val stream = """, "streamSettings":{"security":"reality","realitySettings":{"serverName":"example.com","publicKey":"invalid"}}"""
        assertEquals("", outcome(config(node(extra = stream))).yaml)
        val secure = stream.replace("invalid", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
            .replace("\"serverName\":", "\"mldsa65Verify\":\"signature-key\",\"serverName\":")
        assertEquals("", outcome(config(node(extra = secure))).yaml)
    }

    @Test fun `Xray and URI Reality retain modern key shares and a default client fingerprint`() {
        val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val json = config(node(extra = """, "streamSettings":{"security":"reality","realitySettings":{"publicKey":"$key","shortId":"ab12"}}"""))
        val uri = "vless://11111111-2222-4333-8444-555555555555@example.com:443?security=reality&pbk=$key&sid=ab12"
        for (source in listOf(json, uri)) {
            val proxy = proxies(map(source)).single()
            assertEquals("chrome", proxy["client-fingerprint"])
            val options = proxy["reality-opts"] as Map<*, *>
            assertEquals(key.trimEnd('='), options["public-key"])
            assertEquals(true, options["support-x25519mlkem768"])
        }
    }

    @Test fun `case insensitive Trojan protocol expands every server`() {
        val source = config("""{"protocol":"Trojan","settings":{"servers":[
            {"address":"a.example","port":443,"password":"a"},{"address":"b.example","port":443,"password":"b"}]},
            "streamSettings":{"security":"tls"}}""")
        assertEquals(setOf("a.example", "b.example"), proxies(map(source)).map { it["server"] }.toSet())
    }

    @Test fun `method overrides network as in Xray and unused transport blocks stay inactive`() {
        val source = config(node(extra = """, "streamSettings":{"network":"kcp","method":"RAW",
            "xhttpSettings":{"extra":{"downloadSettings":false}},"grpcSettings":{"multiMode":[]}}"""))
        val proxy = proxies(map(source)).single()
        assertEquals("tcp", proxy["network"])
        assertNull(proxy["xhttp-opts"])
    }

    @Test fun `XHTTP extra replaces optional fields but retains outer host path and mode`() {
        val source = config(node(extra = """, "streamSettings":{"network":"xhttp","xhttpSettings":{
            "host":"outer.example","path":"/outer","mode":"stream-up","xPaddingBytes":"1-2",
            "extra":{"host":"ignored.example","path":"/ignored","mode":"stream-one","sessionIDKey":"sid","sessionIDPlacement":"header"}}}"""))
        val options = proxies(map(source)).single()["xhttp-opts"] as Map<*, *>
        assertEquals("outer.example", options["host"])
        assertEquals("/outer", options["path"])
        assertEquals("stream-up", options["mode"])
        assertNull(options["x-padding-bytes"])
        assertEquals("sid", options["session-key"])
        assertEquals("header", options["session-placement"])
    }

    private fun downloadConfig(security: String = "none", fields: String = "", network: String = "xhttp"): String =
        config(node(extra = """, "streamSettings":{"network":"xhttp","security":"tls","tlsSettings":{"allowInsecure":true},
            "xhttpSettings":{"path":"/upload","headers":{"X-Upload":"only"},"extra":{"downloadSettings":{
                "address":"download.example","port":8443,"network":"$network","security":"$security"$fields}}}}"""))

    private fun downloadOptions(source: String): Map<*, *> =
        (proxies(map(source)).single()["xhttp-opts"] as Map<*, *>)["download-settings"] as Map<*, *>

    @Test fun `separate XHTTP download never inherits upload TLS headers path or certificate bypass`() {
        val options = downloadOptions(downloadConfig(fields = """, "tlsSettings":{"allowInsecure":true,"certificates":["inactive"]},"realitySettings":{"publicKey":"inactive"}"""))
        assertEquals(false, options["tls"])
        assertEquals(false, options["skip-cert-verify"])
        assertEquals("/", options["path"])
        assertEquals(emptyMap<String, String>(), options["headers"])
        assertEquals(mapOf("public-key" to ""), options["reality-opts"])
        assertEquals(6, (options["reuse-settings"] as Map<*, *>).size)
    }

    @Test fun `separate XHTTP TLS preserves its fingerprint and reports unportable options`() {
        val source = downloadConfig("tls", """, "tlsSettings":{"serverName":"cdn.example","fingerprint":"firefox","alpn":["h2"],"enableSessionResumption":true},
            "xhttpSettings":{"path":"/download","mode":"stream-one"}""")
        val options = downloadOptions(source)
        assertEquals(true, options["tls"])
        assertEquals(false, options["skip-cert-verify"])
        assertEquals("firefox", options["client-fingerprint"])
        assertEquals("cdn.example", options["servername"])
        assertEquals(listOf("h2"), options["alpn"])
        assertEquals("/download", options["path"])
        val issues = outcome(source).report!!.issues
        assertTrue(issues.any { it.path.endsWith("downloadSettings.tlsSettings.enableSessionResumption") })
        assertTrue(issues.any { it.path.endsWith("downloadSettings.xhttpSettings.mode") })
    }

    @Test fun `download transport and trust mismatches reject only the affected node`() {
        val sources = listOf(downloadConfig(network = "ws"), downloadConfig("xtls"),
            downloadConfig("tls", """, "tlsSettings":{"pinnedPeerCertSha256":"fixture-pin"}"""),
            downloadConfig("reality", """, "realitySettings":{"publicKey":"invalid"}"""))
        for (source in sources) {
            val root = Json.parseToJsonElement(source).jsonObject
            val withSibling = JsonObject(root + ("outbounds" to JsonArray(root.getValue("outbounds").jsonArray + Json.parseToJsonElement(node("compatible")))))
            val result = outcome(withSibling.toString())
            assertEquals(1, result.report!!.importedNodes)
            assertEquals(1, result.report!!.skippedNodes)
        }
    }

    @Test fun `Xray WireGuard peers preserve endpoints addresses and the core preshared key spelling`() {
        val source = config("""{"tag":"wg","protocol":"wireguard","settings":{"secretKey":"private-key",
            "address":["10.0.0.2/32","fd00::2/128"],"mtu":1400,
            "peers":[{"endpoint":"[2001:db8::1]:51820","publicKey":"public-key","preSharedKey":"psk","allowedIPs":["0.0.0.0/0"]}]}}""")
        val proxy = proxies(map(source)).single()
        assertEquals("2001:db8::1", proxy["server"])
        assertEquals("10.0.0.2", proxy["ip"])
        assertEquals("fd00::2", proxy["ipv6"])
        assertEquals("psk", proxy["pre-shared-key"])
    }

}
