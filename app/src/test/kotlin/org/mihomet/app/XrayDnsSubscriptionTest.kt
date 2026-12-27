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
            """{"outbounds":[${edge(n)},$services],"routing":{"rules":[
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

    @Test fun `resolver tags stay in DNS and follow the selected scope through runtime generation`() {
        val result = XrayJsonConverter.convert(splitSource())
        val report = requireNotNull(result.report)
        assertEquals(report.toJson(), 10, report.importedRules)
        assertEquals(2, report.issues.count { it.code == ConversionIssueCode.UNSUPPORTED_RULE })
        assertTrue(report.issues.any { it.code == ConversionIssueCode.DNS_ROUTING_APPROXIMATION })
        assertTrue(report.issues.any { it.path == "configs[0].dns.queryStrategy" })
        assertFalse(report.toJson().contains("resolver.invalid"))
        fun parse(yaml: String) = ConverterSupport.newYaml().load<Map<String, Any>>(yaml)
        val profile = parse(result.yaml)
        assertEquals(parse(XrayJsonConverter.convert(subscription()).yaml)["rules"], profile["rules"])
        val groups = (profile["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>()
        val pool = groups.single { it["type"] == "load-balance" }["name"]
        val proxies = (profile["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
        val local = proxies.single { it["type"] == "direct" }["name"]
        for (fd in listOf(null, 17)) {
            val runtime = parse(ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(), tunFd = fd))
            val dns = runtime["dns"] as Map<*, *>
            assertEquals(listOf("https://resolver.invalid/dns-query#$pool"), dns["nameserver"])
            val policy = (dns["nameserver-policy"] as Map<*, *>).entries.single()
            assertEquals("udp://192.0.2.52#$local", policy.value)
            val providers = runtime["rule-providers"] as Map<*, *>
            val provider = providers[policy.key.toString().removePrefix("rule-set:")] as Map<*, *>
            assertEquals(listOf("""DOMAIN-REGEX,(?-i:^(.+\.)?blue\.test$)""", "DOMAIN,green.test"), provider["payload"])
            val manual = AppSettings(customDns = "192.0.2.77")
            val custom = parse(ConfigGenerator.generateRuntimeConfig(result.yaml, manual, tunFd = fd))["dns"] as Map<*, *>
            assertEquals(listOf(manual.customDns), custom["nameserver"])
            assertFalse("nameserver-policy" in custom)
        }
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
        assertEquals(235, report.alternativeRules)
        assertEquals(4, report.issues.count { it.code == ConversionIssueCode.UNSUPPORTED_RULE })
        assertEquals(1, report.issues.count { it.code == ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED })
        val config = ConverterSupport.newYaml().load<Map<String, Any>>(result.yaml)
        val proxies = (config["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
        assertEquals(31, proxies.count { it["type"] == "vless" })
        val dns = proxies.single { it["type"] == "dns" }["name"]
        val rules = config["rules"] as List<*>
        assertEquals("DST-PORT,53,$dns", rules.first())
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
}
