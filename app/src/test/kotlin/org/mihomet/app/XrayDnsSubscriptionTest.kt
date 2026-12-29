package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.config.*
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation
import java.nio.file.Files

/** Synthetic multi-profile regression. No subscription, real endpoints or exported data. */
class XrayDnsSubscriptionTest {
    private val services = """{"protocol":"freedom","tag":"local"},{"protocol":"blackhole","tag":"block"},
        {"protocol":"dns","tag":"dns-out","settings":{"nonIPQuery":"skip"}}"""

    private fun edge(n: Int): String {
        val transport = when (n) {
            in 7..10, 30 -> """"network":"tcp","security":"reality","realitySettings":{
                "publicKey":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","serverName":"site.invalid","shortId":"ab12"}"""
            in 11..14, in 26..29 -> """"network":"ws","security":"tls","wsSettings":{"path":"/ws"}"""
            31 -> """"network":"xhttp","security":"tls","xhttpSettings":{"path":"/http"}"""
            else -> """"network":"tcp","security":"tls""""
        }
        val tag = if (n <= 10) "first/$n/" else "second/$n/"
        return """{"protocol":"vless","tag":"$tag","settings":{"vnext":[{"address":"192.0.2.$n","port":443,
            "users":[{"id":"11111111-2222-4333-8444-555555555555","encryption":"none"}]}]},"streamSettings":{$transport}}"""
    }

    private fun subscription(): String {
        // Overlapping and unmatched prefixes must not inflate the measurement budget.
        val selectors = (listOf("first/", "second/", "absent/") + (1..10).map { "first/$it/" } +
            listOf("second/11/", "second/12/")).joinToString { "\"$it\"" }
        val primary = """{"outbounds":[${(1..14).joinToString { edge(it) }},$services],
            "burstObservatory":{"subjectSelector":[$selectors],"pingConfig":{"interval":"1m","timeout":"3s",
                "sampling":8,"connectivity":"","destination":"https://probe.invalid/check","httpMethod":"HEAD"}},
            "routing":{"balancers":[{"tag":"pool","selector":[$selectors],"fallbackTag":"local",
                "strategy":{"type":"leastLoad","settings":{"expected":1,"maxRTT":"4s","costs":[
                {"regexp":true,"match":"^first/","value":1},{"regexp":true,"match":"^second/","value":1000000000}]}}}],
            "rules":[{"type":"field","inboundTag":["one"],"outboundTag":"local"},
                {"type":"field","inboundTag":["two"],"balancerTag":"pool"},
                {"type":"field","port":"53","outboundTag":"dns-out"},
                {"type":"field","port":"443","network":"udp","outboundTag":"block"},
                {"type":"field","protocol":["bittorrent"],"outboundTag":"local"},
                {"type":"field","ip":["192.0.2.0/24"],"outboundTag":"local"},
                {"type":"field","domain":["full:a.invalid"],"outboundTag":"local"},
                {"domain":["domain:b.invalid"],"outboundTag":"local"},
                {"type":"field","ip":["198.51.100.0/24"],"outboundTag":"local"},
                {"type":"field","ip":["203.0.113.0/24"],"balancerTag":"pool"},
                {"type":"field","domain":["full:c.invalid"],"outboundTag":"local"},
                {"type":"field","network":"tcp,udp","inboundTag":["one","two"],"balancerTag":"pool"}]}}"""
        val others = (15..31).joinToString { n ->
            val rules = (1..if (n <= 26) 14 else 10).joinToString {
                """{"type":"field","domain":["full:other$it.invalid"],"outboundTag":"local"}"""
            }
            """{"outbounds":[${edge(n)},$services],"routing":{"domainMatcher":"hybrid","rules":[
                {"type":"field","port":"53","network":"tcp,udp","outboundTag":"dns-out"},$rules]}}"""
        }
        return "[$primary,$others]"
    }

    private fun splitSource(): String {
        val dns = """{"queryStrategy":"UseIPv4","servers":[
            {"tag":"one","address":"192.0.2.52","domains":["regexp:^(.+\\.)?blue\\.test$","full:green.test"]},
            {"tag":"two","address":"https://resolver.invalid/dns-query"}]}"""
        return subscription().replaceFirst(""""burstObservatory":""", """"dns":$dns,"burstObservatory":""")
    }

    @Test fun `IPv4 query strategy restricts DNS and static answers only and manual DNS takes precedence`() {
        val source = splitSource().replace("UseIPv4", "use_ip_v4")
            .replaceFirst(""""servers":""", """"hosts":{"one.test":["192.0.2.1","2001:db8::1"]},"servers":""")
        val result = XrayJsonConverter.convert(source)
        assertFalse(requireNotNull(result.report).issues.any { it.path.endsWith("queryStrategy") })
        for (manual in listOf("", "192.0.2.3")) {
            val settings = AppSettings(ipv6Enabled = true, customDns = manual)
            val runtime = ConverterSupport.newYaml().load<Map<String, Any>>(ConfigGenerator.generateRuntimeConfig(result.yaml, settings))
            assertEquals(true, runtime["ipv6"])
            val dns = runtime["dns"] as Map<*, *>
            assertEquals(manual.isNotBlank(), dns["ipv6"])
            assertFalse(XrayDnsStrategy.IPV4_MARKER in dns)
            if (manual.isBlank()) assertEquals(mapOf("one.test" to listOf("192.0.2.1")), runtime["hosts"])
            else assertNull(runtime["hosts"])
        }
        for (unsupported in listOf("UseIPv6", "UseSys", "unknown")) {
            val report = requireNotNull(XrayJsonConverter.convert(source.replace("use_ip_v4", unsupported)).report)
            assertTrue(report.issues.any { it.path.endsWith(".dns.queryStrategy") })
        }
        val onlyV6 = XrayJsonConverter.convert(source.replace("""["192.0.2.1","2001:db8::1"]""", """["2001:db8::1"]"""))
        assertTrue(requireNotNull(onlyV6.report).issues.any { it.path.endsWith(".dns.queryStrategy") })
    }

    @Test fun `exact hosts support single and multiple IPs without overriding manual DNS or patch`() {
        val records = """{"full:ONE.test":"192.0.2.1","two.test":["192.0.2.2","2001:db8::2"]}"""
        val result = XrayJsonConverter.convert(splitSource().replace("UseIPv4", "UseIP").replaceFirst(""""servers":""", """"hosts":$records,"servers":"""))
        assertFalse(requireNotNull(result.report).issues.any { it.path.endsWith(".hosts") })
        for (fd in listOf(null, 17)) {
            fun runtime(custom: String = "", patch: String = "") = ConverterSupport.newYaml().load<Map<String, Any>>(
                ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(customDns = custom), tunFd = fd, overridePatch = patch)
            )
            val profile = runtime()
            val hosts = profile["hosts"] as Map<*, *>
            assertEquals(listOf("192.0.2.1"), hosts["one.test"])
            assertEquals(listOf("192.0.2.2", "2001:db8::2"), hosts["two.test"])
            assertFalse(XrayDnsHosts.MARKER in (profile["dns"] as Map<*, *>))
            assertNull(runtime("192.0.2.5")["hosts"])
            assertEquals(mapOf("patch.test" to "192.0.2.10"), runtime("192.0.2.5", "hosts: {patch.test: 192.0.2.10}")["hosts"])
        }
    }

    @Test fun `ambiguous names invalid arrays and patterns stay out of hosts and reports`() {
        val source = """{"outbounds":[${edge(1)}],"dns":{"hosts":{"ok.test":"192.0.2.8",
            "domain:private.test":"192.0.2.1","a.test":"192.0.2.2","full:A.test":"192.0.2.3",
            "bad.test":["192.0.2.1","bad"],"*.wild.test":"192.0.2.1","empty.test":[],
            "broken.test":"2001:::1","alias.test":"lan","octal.test":"010.0.0.1"}}}"""
        val result = XrayJsonConverter.convert(source)
        val profile = ConverterSupport.newYaml().load<Map<String, Any>>(result.yaml)
        assertEquals(mapOf("ok.test" to listOf("192.0.2.8")), profile["hosts"])
        val report = requireNotNull(result.report)
        assertEquals(1, report.issues.count { it.path == "configs[0].dns.hosts" })
        assertFalse(report.toJson().contains("private.test"))
    }

    @Test fun `resolver tags stay in DNS and follow the selected scope through runtime generation`() {
        val result = XrayJsonConverter.convert(splitSource())
        val report = requireNotNull(result.report)
        assertEquals(report.toJson(), 10, report.importedRules)
        assertEquals(2, report.issues.count { it.code == ConversionIssueCode.UNSUPPORTED_RULE })
        assertEquals(!BuildConfig.XRAY_DNS_ORDER, report.issues.any { it.code == ConversionIssueCode.DNS_ROUTING_APPROXIMATION })
        assertEquals(BuildConfig.XRAY_DNS_ORDER, "mihomet.dns.xray-order" in result.yaml)
        assertFalse(report.issues.any { it.path == "configs[0].dns.queryStrategy" })
        assertFalse(report.toJson().contains("resolver.invalid"))
        fun parse(yaml: String) = ConverterSupport.newYaml().load<Map<String, Any>>(yaml)
        val profile = parse(result.yaml)
        // Only the primary has a resolver policy. A branch without its own DNS must
        // not inherit this policy, even when the packet rules would be translatable.
        assertEquals(235, report.alternativeRules)
        assertFalse("sub-rules" in profile)
        val plain = parse(XrayJsonConverter.convert(subscription()).yaml)["rules"] as List<*>
        if (BuildConfig.XRAY_ROUTING_SCOPES) assertEquals("XRAY-SCOPE,PROXY,REJECT", plain.first())
        assertEquals(if (BuildConfig.XRAY_ROUTING_SCOPES) plain.drop(1) else plain, profile["rules"])
        val groups = (profile["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>()
        val pool = groups.single { it["type"] == "load-balance" }["name"]
        val proxies = (profile["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
        val local = proxies.single { it["type"] == "direct" }["name"]
        for (fd in listOf(null, 17)) {
            val runtime = parse(ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(), tunFd = fd))
            val dns = runtime["dns"] as Map<*, *>
            assertEquals(listOf("https://resolver.invalid/dns-query#$pool"), dns["nameserver"])
            assertEquals(if (BuildConfig.XRAY_DNS_ORDER) 1 else null, dns["xray-default-index"])
            val policy = (dns["nameserver-policy"] as Map<*, *>).entries.single()
            assertEquals("udp://192.0.2.52#$local", policy.value)
            val providers = runtime["rule-providers"] as Map<*, *>
            val provider = providers[policy.key.toString().removePrefix("rule-set:")] as Map<*, *>
            assertEquals(listOf("""DOMAIN-REGEX,(?-i:^(.+\.)?blue\.test$)""", "DOMAIN,green.test"), provider["payload"])
            val manual = AppSettings(customDns = "192.0.2.77")
            val custom = parse(ConfigGenerator.generateRuntimeConfig(result.yaml, manual, tunFd = fd))["dns"] as Map<*, *>
            assertEquals(listOf(manual.customDns), custom["nameserver"])
            assertFalse("nameserver-policy" in custom)
            assertFalse("xray-default-index" in custom)
        }
    }

    @Test fun `grouped resolver tags preserve rule counts and consecutive default order`() {
        val grouped = splitSource()
            .replace(""""inboundTag":["one"]""", """"inboundTag":["one","four"]""")
            .replace(""""inboundTag":["two"]""", """"inboundTag":["two","three"]""")
            .replace("""dns-query"}]}""", """dns-query"},
                {"tag":"three","address":"192.0.2.53"},
                {"tag":"four","address":"192.0.2.54","domains":["geosite:fixture"]}]}""")
        val result = XrayJsonConverter.convert(grouped)
        val report = requireNotNull(result.report)
        if (!BuildConfig.XRAY_DNS_ORDER) {
            assertFalse("nameserver-policy" in result.yaml)
            assertTrue(report.issues.any { it.path == "configs[0].dns" })
            return
        }
        assertEquals(report.toJson(), 10, report.importedRules)
        fun parse(yaml: String) = ConverterSupport.newYaml().load<Map<String, Any>>(yaml)
        val profile = parse(result.yaml)
        assertEquals(parse(XrayJsonConverter.convert(splitSource()).yaml)["rules"], profile["rules"])
        val groups = (profile["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>()
        val pool = groups.single { it["type"] == "load-balance" }["name"]
        val proxies = (profile["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
        val local = proxies.single { it["type"] == "direct" }["name"]
        for (fd in listOf(null, 17)) {
            val runtime = parse(ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(), tunFd = fd))
            val dns = runtime["dns"] as Map<*, *>
            assertEquals(1, dns["xray-default-index"])
            assertEquals(listOf("https://resolver.invalid/dns-query#$pool", "udp://192.0.2.53#$pool"), dns["nameserver"])
            assertEquals(listOf("udp://192.0.2.52#$local", "udp://192.0.2.54#$local"),
                (dns["nameserver-policy"] as Map<*, *>).values.toList())
        }
        val providers = profile["rule-providers"] as Map<*, *>
        assertEquals(listOf("GEOSITE,fixture"), (providers.values.last() as Map<*, *>)["payload"])
        for (bad in listOf(
            grouped.replace("four", "one"), grouped.replace("three", "two"),
            grouped.replace("geosite:fixture", "geosite:"),
            grouped.replace("geosite:fixture", "geosite:fixture,other")
        )) {
            assertNotEquals(grouped, bad)
            assertFalse("nameserver-policy" in XrayJsonConverter.convert(bad).yaml)
        }
    }

    @Test fun `per-server defaults preserve resolver order only with equivalent parent options`() {
        val base = splitSource()
        fun withOptions(options: String) = base.replaceFirst(""""tag":"one"""", """"tag":"one",$options""")
        val restricted = XrayJsonConverter.convert(withOptions(""""skipFallback":true"""))
        val supported = BuildConfig.XRAY_DNS_ORDER && BuildConfig.XRAY_DNS_SKIP_FALLBACK
        assertEquals(supported, "mihomet.dns.xray-skip-fallback" in restricted.yaml)
        assertEquals(supported, "nameserver-policy" in restricted.yaml)
        if (supported) {
            fun flags(custom: String) = ConverterSupport.newYaml().load<Map<String, Any>>(
                ConfigGenerator.generateRuntimeConfig(restricted.yaml, AppSettings(customDns = custom))
            ).let { (it["dns"] as Map<*, *>)["xray-skip-fallback"] }
            assertEquals(listOf(true, false), flags(""))
            assertNull(flags("192.0.2.3"))
        }
        val timed = XrayJsonConverter.convert(withOptions(""""timeoutMs":137"""))
        val canTime = BuildConfig.XRAY_DNS_ORDER && BuildConfig.XRAY_DNS_TIMEOUT_MS
        assertEquals(canTime, "mihomet.dns.xray-timeout-ms" in timed.yaml)
        assertEquals(canTime, "nameserver-policy" in timed.yaml)
        if (canTime) {
            fun times(custom: String) = ConverterSupport.newYaml().load<Map<String, Any>>(
                ConfigGenerator.generateRuntimeConfig(timed.yaml, AppSettings(customDns = custom))
            ).let { (it["dns"] as Map<*, *>)["xray-timeout-ms"] }
            assertEquals(listOf(137, 0), times(""))
            assertNull(times("192.0.2.3"))
        }
        val expected = XrayJsonConverter.convert(base).yaml
        assertEquals(expected, XrayJsonConverter.convert(withOptions(""""timeoutMs":0""")).yaml)
        for (strategy in listOf("UseIP", "use_ip_v4")) {
            val source = withOptions(
                """"queryStrategy":"$strategy","skipFallback":false,"finalQuery":false,"disableCache":false,"serveStale":false"""
            )
            assertNotEquals(base, source)
            assertEquals(expected, XrayJsonConverter.convert(source).yaml)
        }
        for (option in listOf(
            """"timeoutMs":-1""", """"timeoutMs":4294967296""", """"timeoutMs":"1"""", """"timeoutMs":1.5""",
            """"queryStrategy":"UseIPv6"""", """"queryStrategy":"UseSystem"""", """"disableCache":true""",
            """"serveStale":true""", """"skipFallback":"false"""", """"finalQuery":true"""
        )) {
            val invalid = XrayJsonConverter.convert(withOptions(option))
            assertFalse("nameserver-policy" in invalid.yaml)
            assertTrue(invalid.report!!.issues.any { it.path == "configs[0].dns" })
        }
        val mismatch = withOptions(""""queryStrategy":"UseIPv4"""").replaceFirst("UseIPv4", "UseIP")
        assertFalse("nameserver-policy" in XrayJsonConverter.convert(mismatch).yaml)
    }

    @Test fun `incomplete ambiguous or conditional DNS routes never install a partial policy`() {
        val source = splitSource()
        for (invalid in listOf(
            source.replace(""""tag":"one"""", """"tag":"two""""),
            source.replace(""""inboundTag":["one"]""", """"inboundTag":["one"],"network":"udp""""),
            source.replace(""""inboundTag":["two"]""", """"inboundTag":["two","other"]"""),
            source.replace(""""tag":"two"""", """"tag":"other""""),
            source.replace("dns-query", "dns-query#DIRECT"),
            source.replace("full:green.test", "regexp:["),
            source.replaceFirst(""""dns":""", """"inbounds":[{"tag":"one","protocol":"http"}],"dns":"""),
            source.replace(""""queryStrategy":"UseIPv4"""", """"disableFallback":true""")
        )) {
            assertNotEquals(source, invalid)
            val result = XrayJsonConverter.convert(invalid)
            assertFalse(result.yaml.contains("nameserver-policy"))
            assertFalse(result.yaml.contains("resolver.invalid"))
            assertEquals(8, requireNotNull(result.report).importedRules)
        }
    }

    @Test fun `18 scopes retain one DNS route and 14 measured servers without widening rules`() = runBlocking {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(subscription())
        val report = requireNotNull(result.report)
        assertTrue(report.toJson(), ProfileValidation.isValidRuntime(result.yaml, AppSettings()))
        assertEquals(33, report.sourceNodes)
        assertEquals(33, report.importedNodes) // 31 endpoints plus named direct and reject adapters.
        assertEquals(12, report.sourceRules)
        assertEquals(8, report.importedRules)
        val scoped = BuildConfig.XRAY_ROUTING_SCOPES
        assertEquals(report.toJson(), if (scoped) 0 else 235, report.alternativeRules)
        assertEquals(4, report.issues.count { it.code == ConversionIssueCode.UNSUPPORTED_RULE })
        assertEquals(1, report.issues.count { it.code == ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED })
        val config = ConverterSupport.newYaml().load<Map<String, Any>>(result.yaml)
        val proxies = (config["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
        assertEquals(31, proxies.count { it["type"] == "vless" })
        val dns = proxies.single { it["type"] == "dns" }["name"]
        val rules = config["rules"] as List<*>
        assertEquals("DST-PORT,53,$dns", rules[if (scoped) 1 else 0])
        if (scoped) {
            assertTrue(rules.first().toString().startsWith("XRAY-SCOPE,"))
            val branches = config["sub-rules"] as Map<*, *>
            assertEquals(17, branches.size)
            assertEquals(235, branches.values.sumOf { (it as List<*>).size - 1 })
            for ((member, branch) in branches) {
                val entries = branch as List<*>
                assertTrue(entries.first().toString().contains("DST-PORT,53"))
                assertTrue(entries.first().toString().endsWith(",$dns"))
                assertEquals("MATCH,$member", entries.last())
            }
        }
        assertEquals(1, rules.count { it.toString().startsWith("MATCH,") })
        val observer = (config["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        assertEquals(14, observer["max-nodes"])
        val core = System.getenv("MIHOMET_TEST_CORE") ?: return@runBlocking
        val directory = Files.createTempDirectory("xray-dns-array").toFile()
        try {
            val file = directory.resolve("multi-dns.yaml")
            file.writeText(result.yaml + "\ndns: {enable: false}\nprofile: {store-selected: false}\n")
            CapabilityDiscovery.checkConfig(listOf(core, "-t", "-d", directory.path, "-f", file.path))
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let { file.copyTo(java.io.File(it, file.name), overwrite = true) }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun `unsafe alternative DNS and unknown matchers do not shadow main routing`() {
        val template = subscription()
        for (invalid in listOf(
            template.replace("hybrid", "unknown"),
            template.replace(""""hybrid"""", "true"),
            template.replace(""""skip"""", """"drop"""").replaceFirst(""""drop"""", """"skip""""),
            template.replace(""""skip"""", """"skip","port":5353""").replaceFirst(""","port":5353""", "")
        )) {
            assertNotEquals(template, invalid)
            val result = XrayJsonConverter.convert(invalid)
            assertEquals(235, result.report!!.alternativeRules)
            assertFalse("XRAY-SCOPE" in result.yaml)
        }
    }

    @Test fun `alternative resolver routes and caches are scoped to a manual node`() {
        fun source(n: Int) = """{"outbounds":[${edge(n)},$services],
            "dns":{"servers":[{"address":"192.0.2.5$n","tag":"preferred","domains":["full:shared.test"]},
              {"address":"192.0.2.6$n","tag":"default"}]},
            "routing":{"rules":[{"inboundTag":["preferred"],"outboundTag":"local"},
              {"inboundTag":["default"],"outboundTag":"first/$n/"},
              {"domain":["full:edge-$n.test"],"outboundTag":"block"}]}}"""
        val result = XrayJsonConverter.convert("[${source(1)},${source(2)}]")
        val report = requireNotNull(result.report)
        val enabled = BuildConfig.XRAY_DNS_SCOPES && BuildConfig.XRAY_DNS_ORDER && BuildConfig.XRAY_ROUTING_SCOPES
        assertEquals(report.toJson(), if (enabled) 0 else 3, report.alternativeRules)
        assertEquals(enabled, "mihomet.dns.xray-scopes" in result.yaml)
        if (!enabled) return
        fun runtime(custom: String) = ConverterSupport.newYaml().load<Map<String, Any>>(
            ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(customDns = custom))
        )
        val profile = runtime("")
        val member = (profile["sub-rules"] as Map<*, *>).keys.single()
        val dns = profile["dns"] as Map<*, *>
        val branch = (dns["xray-scopes"] as Map<*, *>)[member] as Map<*, *>
        assertEquals(listOf("udp://192.0.2.62#$member"), branch["nameserver"])
        assertEquals("udp://192.0.2.52#DIRECT", (branch["nameserver-policy"] as Map<*, *>).values.single())
        assertFalse("xray-scopes" in (runtime("192.0.2.77")["dns"] as Map<*, *>))
        val geo = source(2).replace("full:shared.test", "geosite:geolocation-!cn")
        val mappedGeo = XrayJsonConverter.convert("[${source(1)},$geo]")
        assertEquals(0, mappedGeo.report!!.alternativeRules)
        for (tun in listOf(null, 17)) {
            val yaml = ConfigGenerator.generateRuntimeConfig(mappedGeo.yaml, AppSettings(), tun)
            assertTrue("GEOSITE,geolocation-!cn" in yaml)
            assertTrue("XRAY-SCOPE" in yaml)
        }
        for (bad in listOf("private,!test", "!private", "private-!", "private-!!cn")) {
            val invalid = geo.replace("geolocation-!cn", bad)
            val rejected = XrayJsonConverter.convert("[${source(1)},$invalid]")
            val failure = requireNotNull(rejected.report)
            assertEquals(3, failure.alternativeRules)
            assertEquals("configs[1].dns.servers[0].domains[0]",
                failure.issues.single { it.code == ConversionIssueCode.ALTERNATIVE_RULES_NOT_MERGED }.path)
            assertFalse("private" in failure.toJson())
            assertFalse("XRAY-SCOPE" in rejected.yaml)
        }
        val alternateSource = source(2)
        val local = alternateSource.replace("192.0.2.52", "localhost")
        val convertedLocal = XrayJsonConverter.convert("[${source(1)},$local]")
        val localReport = requireNotNull(convertedLocal.report)
        assertEquals(0, localReport.alternativeRules)
        assertEquals(listOf("dns.servers"), localReport.settings.filter { it.code.name == "SYSTEM_DNS_CONSENT" }.map { it.path })
        val consent = AppSettings(allowXraySystemDns = true)
        fun slot(settings: AppSettings, fd: Int?): Any? {
            val yaml = ConfigGenerator.generateRuntimeConfig(convertedLocal.yaml, settings, fd)
            val root = ConverterSupport.newYaml().load<Map<String, Any>>(yaml)
            val scoped = (root["dns"] as Map<*, *>)["xray-scopes"] as Map<*, *>
            return ((scoped.values.single() as Map<*, *>)["nameserver-policy"] as Map<*, *>).values.single()
        }
        for (fd in listOf(null, 42)) {
            assertEquals("rcode://server_failure", slot(AppSettings(), fd))
            assertEquals("system://", slot(consent, fd))
        }
        assertFalse("system://" in ConfigGenerator.generateProbeConfig(convertedLocal.yaml, consent))
        val manual = ConverterSupport.newYaml().load<Map<String, Any>>(
            ConfigGenerator.generateRuntimeConfig(convertedLocal.yaml, consent.copy(customDns = "192.0.2.77"))
        )
        val manualDns = manual["dns"] as Map<*, *>
        assertFalse("xray-scopes" in manualDns)
        assertEquals(listOf("192.0.2.77"), manualDns["nameserver"])
        assertEquals(setOf<Any?>(member), (manual["sub-rules"] as Map<*, *>).keys)
        val unsafe = alternateSource.replace("192.0.2.62", "localhost")
        assertEquals(3, XrayJsonConverter.convert("[${source(1)},$unsafe]").report!!.alternativeRules)

        for ((resolver, expected) in mapOf(
            "tcp://192.0.2.10:5353" to "tcp://192.0.2.10:5353",
            "2001:db8::53" to "udp://[2001:db8::53]",
            "https://dns.test" to "https://dns.test"
        )) {
            val variant = alternateSource.replace("192.0.2.52", resolver)
            val converted = XrayJsonConverter.convert("[${source(1)},$variant]")
            assertEquals(0, converted.report!!.alternativeRules)
            assertTrue("$expected#DIRECT" in converted.yaml)
        }
        for (invalid in listOf("tcp+local://dns.test", "tcp://dns.test#DIRECT", "https://user@dns.test", "tcp://dns.test:0", "https://dns.test?token=x", "2001:::1")) {
            val variant = alternateSource.replace("192.0.2.52", invalid)
            assertEquals(3, XrayJsonConverter.convert("[${source(1)},$variant]").report!!.alternativeRules)
        }
        for ((malformed, path) in listOf(
            alternateSource.replace("192.0.2.52", "private.invalid") to "servers[0].address",
            alternateSource.replaceFirst(""""tag":"preferred"""", """"tag":"preferred","timeoutMs":-1""") to "servers[0].timeoutMs",
            alternateSource.replace("\"servers\"", "\"hosts\":{\"private.invalid\":\"alias.invalid\"},\"servers\"") to "hosts"
        )) {
            if (path == "hosts" && !BuildConfig.XRAY_DNS_SCOPED_HOSTS) continue
            val rejected = XrayJsonConverter.convert("[${source(1)},$malformed]")
            val failure = requireNotNull(rejected.report)
            assertEquals(3, failure.alternativeRules)
            assertTrue(failure.issues.any { it.path == "configs[1].dns.$path" })
            assertFalse("private" in failure.toJson())
        }
        val restricted = source(2).replace(""""tag":"default"""", """"tag":"default","skipFallback":true""")
        val alternate = XrayJsonConverter.convert("[${source(1)},$restricted]")
        assertEquals(BuildConfig.XRAY_DNS_SKIP_FALLBACK, "mihomet.dns.xray-skip-fallback" in alternate.yaml)
        assertEquals(if (BuildConfig.XRAY_DNS_SKIP_FALLBACK) 0 else 3, alternate.report!!.alternativeRules)
        val timed = restricted.replace(""""tag":"preferred"""", """"tag":"preferred","timeoutMs":250""")
        val combined = XrayJsonConverter.convert("[${source(1)},$timed]")
        val both = BuildConfig.XRAY_DNS_TIMEOUT_MS && BuildConfig.XRAY_DNS_SKIP_FALLBACK
        assertEquals(if (both) 0 else 3, combined.report!!.alternativeRules)
        if (both) {
            val parsed = ConverterSupport.newYaml().load<Map<String, Any>>(combined.yaml)
            val scopes = (parsed["dns"] as Map<*, *>)["xray-scopes"] as Map<*, *>
            val child = scopes.values.single() as Map<*, *>
            assertEquals(listOf(250, 0), child["xray-timeout-ms"])
            assertEquals(listOf(false, true), child["xray-skip-fallback"])
        }
        val different = source(2).replace("\"servers\":", "\"hosts\":{\"fixed.test\":\"192.0.2.3\"},\"queryStrategy\":\"UseIPv4\",\"servers\":")
        val scoped = XrayJsonConverter.convert("[${source(1)},$different]")
        assertEquals(BuildConfig.XRAY_DNS_SCOPED_HOSTS, "mihomet.dns.xray-scoped-hosts" in scoped.yaml)
        val useIp = source(2).replace(""""tag":"local"""", """"tag":"local","settings":{"domainStrategy":"UseIP"}""")
            .replace(""""outboundTag":"block"""", """"outboundTag":"local"""")
        val mapped = XrayJsonConverter.convert("[${source(1)},$useIp]")
        assertEquals(!BuildConfig.XRAY_USE_IP, mapped.report!!.issues.any {
            it.code == ConversionIssueCode.DIRECT_DNS_APPROXIMATION
        })
        if (BuildConfig.XRAY_USE_IP) {
            val actual = ConverterSupport.newYaml().load<Map<String, Any>>(
                ConfigGenerator.generateRuntimeConfig(mapped.yaml, AppSettings())
            )
            val name = (actual["proxies"] as List<*>).filterIsInstance<Map<*, *>>().single { it["xray-use-ip"] == true }["name"]
            val routes = (actual["sub-rules"] as Map<*, *>)[member] as List<*>
            assertEquals("DOMAIN,edge-2.test,$name", routes.first())
            val scopes = (actual["dns"] as Map<*, *>)["xray-scopes"] as Map<*, *>
            val policy = (scopes[member] as Map<*, *>)["nameserver-policy"] as Map<*, *>
            assertEquals("udp://192.0.2.52#$name", policy.values.single())
            val groups = (actual["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>()
            assertTrue(groups.none { name in (it["proxies"] as? List<*>).orEmpty() })
        }
        val incompatible = source(2).replace("\"servers\":", "\"queryStrategy\":\"UseIPv6\",\"servers\":")
        val rejected = XrayJsonConverter.convert("[${source(1)},$incompatible]")
        assertEquals(3, rejected.report!!.alternativeRules)
        assertFalse("XRAY-SCOPE" in rejected.yaml)
    }
}
