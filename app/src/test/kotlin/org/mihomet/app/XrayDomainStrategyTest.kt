package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.config.*
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation
import java.io.File
import java.nio.file.Files

/** Routing predicates must not initiate a lookup just to decide where a domain goes. */
class XrayDomainStrategyTest {
    private fun convert(strategy: String?, predicates: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(
        """{"outbounds":[
            {"tag":"edge","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":1}]}},
            {"tag":"deny","protocol":"blackhole"},{"tag":"local","protocol":"freedom"}],
            "routing":{${strategy?.let { "\"domainStrategy\":$it," }.orEmpty()}"rules":[$predicates]}}"""
    )

    private fun rules(yaml: String) = ConverterSupport.newYaml().load<Map<*, *>>(yaml)["rules"] as List<*>
    private val single = """{"ip":["192.0.2.1"],"outboundTag":"deny"}"""
    private val nested = """{"network":"tcp","ip":["192.0.2.1","2001:db8::/32"],"outboundTag":"deny"}"""
    private val domain = """{"domain":["full:route.invalid"],"outboundTag":"local"}"""

    @Test fun `omitted and explicit AsIs mark only destination IP terms before and after runtime generation`() {
        val source = """$single,$nested,{"ip":["geoip:private"],"outboundTag":"local"},
            {"ip":["geoip:!cn"],"outboundTag":"deny"},{"source":["192.0.2.1"],"outboundTag":"local"},$domain"""
        val expected = listOf(
            "IP-CIDR,192.0.2.1/32,REJECT,no-resolve",
            "AND,((NETWORK,TCP),(OR,((IP-CIDR,192.0.2.1/32,no-resolve),(IP-CIDR6,2001:db8::/32,no-resolve)))),REJECT",
            "GEOIP,private,DIRECT,no-resolve",
            "AND,((OR,((IP-CIDR,0.0.0.0/0,no-resolve),(IP-CIDR6,::/0,no-resolve))),(NOT,((GEOIP,cn,no-resolve)))),REJECT",
            "SRC-IP-CIDR,192.0.2.1/32,DIRECT", "DOMAIN,route.invalid,DIRECT"
        )
        for (strategy in listOf(null, "\"\"", "\"AsIs\"", "\"aSiS\"")) {
            val result = convert(strategy, source)
            val report = requireNotNull(result.report)
            assertTrue(report.toJson(), report.issues.isEmpty())
            assertEquals(6, report.importedRules)
            assertEquals(expected, rules(result.yaml).take(6))
            assertTrue(ProfileValidation.isValidRuntime(result.yaml, AppSettings()))
            assertTrue(rules(ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings())).containsAll(expected))
        }
    }

    @Test fun `other strategies stay visible and do not inherit AsIs`() {
        for (strategy in listOf("\"IPOnDemand\"", "\" AsIs\"", "null", "false", "{}")) {
            val result = convert(strategy, "$single,$nested")
            val native = strategy == "\"IPOnDemand\"" && BuildConfig.XRAY_ROUTING_IPS
            assertEquals(strategy, !native, requireNotNull(result.report).issues.any { it.path == "configs[0].routing.domainStrategy" })
            assertEquals((if (native) "XRAY-" else "") + "IP-CIDR,192.0.2.1/32,REJECT", rules(result.yaml).first())
            assertFalse(result.yaml.contains("no-resolve"))
        }
    }

    @Test fun `IPIfNonMatch defers only destination lookups without inflating source totals`() {
        for (predicate in listOf(single, single.replace("[", "").replace("]", ""))) {
            val result = convert("\"ipIFnonMatch\"", "$predicate,$domain,$nested")
            val report = requireNotNull(result.report)
            assertEquals(3, report.importedRules)
            assertEquals(3, report.sourceRules)
            val prefix = if (BuildConfig.XRAY_ROUTING_IPS) {
                assertTrue(report.issues.toString(), report.issues.isEmpty())
                assertTrue(result.yaml.contains("mihomet.routing.xray-ips"))
                assertTrue(ProfileValidation.isValidRuntime(result.yaml, AppSettings()))
                "XRAY-"
            } else {
                assertEquals(ConversionIssueCode.ROUTING_IP_APPROXIMATION, report.issues.single().code)
                ""
            }
            val actual = rules(result.yaml)
            assertEquals(6, actual.size)
            assertTrue(actual[2].toString().contains(prefix + "IP-CIDR6,"))
            assertEquals(prefix + "IP-CIDR,192.0.2.1/32,REJECT,no-resolve", actual[0])
            assertEquals("DOMAIN,route.invalid,DIRECT", actual[1])
            assertEquals(prefix + "IP-CIDR,192.0.2.1/32,REJECT", actual[3])
            assertEquals(actual[2].toString().replace(",no-resolve", ""), actual[4])
            assertTrue(actual[5].toString().startsWith("MATCH,"))
        }
    }

    @Test fun `real core accepts standalone and nested destination IP rules`() = runBlocking {
        val core = System.getenv("MIHOMET_TEST_CORE") ?: return@runBlocking
        val directory = Files.createTempDirectory("xray-as-is").toFile()
        try {
            for ((name, predicate) in mapOf("simple" to single, "nested" to nested)) {
                for ((mode, strategy) in mapOf("asis" to null, "resolve" to "\"IPOnDemand\"")) {
                    val result = convert(strategy, "$predicate,$domain")
                    val file = directory.resolve("xray-$name-$mode.yaml")
                    file.writeText(result.yaml)
                    CapabilityDiscovery.checkConfig(listOf(core, "-t", "-d", directory.path, "-f", file.path))
                    System.getenv("MIHOMET_TEST_EVIDENCE")?.let { file.copyTo(File(it, file.name), overwrite = true) }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }
}
