package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConversionIssueCode
import org.mihomet.app.core.config.ConversionWarning
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml

@Suppress("UNCHECKED_CAST")
class XrayTrojanSecurityTest {
    private val good = """{"tag":"good","protocol":"vless","settings":{"address":"fixture.invalid","port":443,"id":"11111111-2222-4333-8444-555555555555"}}"""
    private fun trojan(stream: String? = null, flat: Boolean = false): String {
        val server = """{"address":"fixture.invalid","port":443,"password":"fixture-password"}"""
        val settings = if (flat) server else """{"servers":[$server]}"""
        val options = stream?.let { """, "streamSettings":$it""" }.orEmpty()
        return """{"tag":"trojan","protocol":"trojan","settings":$settings$options}"""
    }
    private fun convert(nodes: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome("""{"outbounds":[$nodes]}""")
    private fun proxies(yaml: String) = Yaml().load<Map<String, Any>>(yaml)["proxies"] as List<Map<String, Any>>

    @Test fun `plaintext Trojan never silently becomes TLS and compatible siblings remain`() {
        val streams = listOf(null, "null", "{}", """{"tlsSettings":{"serverName":"unused.invalid"}}""") +
            listOf("", "none").flatMap { security ->
                listOf("tcp", "raw", "ws", "websocket", "grpc", "httpupgrade").map { network ->
                    """{"network":"$network","security":"$security"}"""
                }
            }
        for (flat in listOf(false, true)) for (stream in streams) {
            val outcome = convert("$good,${trojan(stream, flat)}")
            val report = outcome.report!!
            assertEquals("flat=$flat, stream=$stream", 1, report.importedNodes)
            assertEquals(2, report.sourceNodes)
            assertEquals(1, report.skippedNodes)
            assertEquals(listOf("good"), proxies(outcome.yaml).map { it["name"] })
            assertTrue(report.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_TRANSPORT })
            assertFalse(report.toJson().contains("fixture-password"))
        }
    }

    @Test fun `TLS Trojan retains credentials SNI and transport in flat and server array forms`() {
        for (flat in listOf(false, true)) for (network in listOf("tcp", "raw", "ws", "websocket", "grpc", "httpupgrade")) {
            val outcome = convert(trojan("""{"network":"$network","security":"tls","tlsSettings":{"serverName":"certificate.fixture.invalid"}}""", flat))
            val proxy = proxies(outcome.yaml).single()
            val report = requireNotNull(outcome.report)
            assertEquals(1, report.importedNodes)
            assertEquals("trojan", proxy["type"])
            assertEquals("fixture-password", proxy["password"])
            assertEquals("certificate.fixture.invalid", proxy["sni"])
            assertEquals(when (network) { "raw" -> "tcp"; "websocket", "httpupgrade" -> "ws"; else -> network }, proxy["network"])
            assertFalse(report.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_TRANSPORT })
        }
    }

    @Test fun `plaintext rejection keeps the existing explicit legacy XTLS loss report`() {
        val outcome = convert(trojan("""{"security":"xtls"}"""))
        val report = requireNotNull(outcome.report)
        assertEquals(1, report.importedNodes)
        assertTrue(report.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_FIELD && it.path.endsWith(".streamSettings.security") })
    }

    @Test fun `rejected Trojan cannot remain in a dialer chain or balancer`() {
        val chained = good.replace("\"tag\":\"good\"", "\"tag\":\"chained\"").dropLast(1) +
            """, "streamSettings":{"sockopt":{"dialerProxy":"trojan"}}}"""
        val source = """{"outbounds":[$good,${trojan("""{"security":"none"}""")},$chained],
            "routing":{"balancers":[{"tag":"pool","selector":["good","trojan","chained"]}]}}"""
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        val report = requireNotNull(outcome.report)
        assertEquals(3, report.sourceNodes)
        assertEquals(1, report.importedNodes)
        assertEquals(2, report.skippedNodes)
        val output = Yaml().load<Map<String, Any>>(outcome.yaml)
        val groups = output["proxy-groups"] as List<Map<String, Any>>
        assertEquals(listOf("good"), groups.single { it["name"] == "pool" }["proxies"])
        assertEquals(listOf("good"), proxies(outcome.yaml).map { it["name"] })
        assertTrue(report.issues.any { it.code == ConversionIssueCode.UNRESOLVED_REFERENCE })
    }

    @Test fun `all incompatible Trojan nodes produce no usable YAML and a visible loss report`() {
        val outcome = convert(trojan("""{"network":"ws","security":"none"}"""))
        val report = requireNotNull(outcome.report)
        assertTrue(outcome.yaml.isBlank())
        assertFalse(ProfileValidation.isValid(outcome.yaml))
        assertEquals(1, report.sourceNodes)
        assertEquals(1, report.skippedNodes)
        assertTrue(outcome.warnings.any { it is ConversionWarning.XrayLoss })
        assertTrue(outcome.warnings.contains(ConversionWarning.NoNodesXray))
    }

    @Test fun `captured Remnawave plaintext Trojan is reported instead of counted as a working node`() {
        val source = javaClass.getResource("/panels/remnawave/subscription.xray.json")!!.readText()
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        val report = requireNotNull(outcome.report)
        assertEquals(3, report.sourceNodes)
        assertEquals(2, report.importedNodes)
        assertEquals(1, report.skippedNodes)
        assertTrue(proxies(outcome.yaml).none { it["type"] == "trojan" })
        assertTrue(report.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_TRANSPORT && it.path.startsWith("configs[2].") })
    }
}
