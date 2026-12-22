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
