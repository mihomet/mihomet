package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.core.network.NodePingTester
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation

class XrayDnsRoutingTest {
    private val nodes = """
        {"protocol":"socks","tag":"edge-a","settings":{"servers":[{"address":"127.0.0.1","port":8080}]}},
        {"protocol":"socks","tag":"edge-b","settings":{"servers":[{"address":"127.0.0.1","port":8081}]}},
        {"protocol":"freedom","tag":"local"}, {"protocol":"blackhole","tag":"deny"},
        {"protocol":"dns","tag":"dns-out","settings":{"nonIPQuery":"skip"}}
    """.trimIndent()
    private val dnsRule = """{"type":"field","port":"53","outboundTag":"dns-out"}"""
    private val input = """{
        "outbounds":[$nodes],
        "burstObservatory":{"subjectSelector":["edge-","edge-a"],"pingConfig":{
            "destination":"http://127.0.0.1:1/check","interval":"30s","timeout":"3s","sampling":2,"httpMethod":"HEAD"}},
        "routing":{"balancers":[{"tag":"choose","selector":["edge-","edge-a"],"fallbackTag":"local",
            "strategy":{"type":"leastLoad","settings":{"expected":1,"maxRTT":"4s","costs":[
                {"regexp":true,"match":"edge-a","value":1},{"regexp":true,"match":"edge-b","value":1e9}]}}}],
            "rules":[$dnsRule,{"network":"tcp,udp","balancerTag":"choose"}]}
    }""".trimIndent()

    private fun convert(source: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)

    @Test fun `DNS is routable but never a server, probe, fallback or auto group member`() {
        val result = convert(input)
        val report = requireNotNull(result.report)
        assertTrue(report.toJson(), result.yaml.isNotBlank())
        assertEquals(2, report.importedRules)
        assertEquals(4, report.importedNodes)
        val service = report.issues.single { it.code == ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED }
        assertEquals("configs[0].outbounds[4].settings.nonIPQuery", service.path)
        val warning = ConversionWarning.XrayLoss(service)
        assertTrue(warning in result.warnings)
        assertEquals(warning, ConversionWarning.fromStableKey(warning.toStableKey()))
        assertEquals(R.string.conv_xray_dns_resolver, WarningLocalizer.resolve(warning).first)
        assertFalse(report.issues.any { it.code == ConversionIssueCode.BALANCER_APPROXIMATION })
        assertTrue(ProfileValidation.isValidRuntime(result.yaml, AppSettings()))
        val runtime = ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings())
        for (yaml in listOf(result.yaml, runtime)) {
            val config = ConverterSupport.newYaml().load<Map<String, Any>>(yaml)
            val nodes = (config["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
            val dns = nodes.single { it["type"] == "dns" }["name"] as String
            assertNotEquals("dns-out", dns)
            assertTrue("DST-PORT,53,$dns" in (config["rules"] as List<*>))
            assertEquals(2, NodePingTester.parseNodesFromYaml(yaml).size)
            val groups = (config["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>()
            assertTrue(groups.none { dns in (it["proxies"] as? List<*>).orEmpty() || it["fallback"] == dns })
            val observer = (config["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
            val entries = (observer["subject-map"] as Map<*, *>)["entries"] as List<*>
            assertEquals(listOf("edge-a", "edge-b", "local", "deny"), entries.map { (it as Map<*, *>)["tag"] })
            assertEquals(2, observer["max-nodes"])
            assertEquals("local", groups.single { it["strategy"] == "least-load" }["fallback"])
        }
    }

    @Test fun `ordinary DNS stays compatible but unsupported blocking and upstream overrides refuse`() {
        val source = input.replace("\"settings\":{\"nonIPQuery\":\"skip\"}", "\"settings\":SETTINGS")
        for (settings in listOf("null", "{}", """{"rules":[],"userLevel":0}""", """{"nonIPQuery":null,"blockTypes":null}""")) {
            val result = convert(source.replace("SETTINGS", settings))
            val report = requireNotNull(result.report)
            assertTrue(report.toJson(), ProfileValidation.isValid(result.yaml))
            assertEquals(1, report.issues.count { it.code == ConversionIssueCode.DNS_RESOLVER_SUBSTITUTED })
        }
        for (settings in listOf(
            """{"nonIPQuery":"REJECT"}""", """{"nonIPQuery":"empty"}""", """{"nonIPQuery":"drop","rules":[]}""",
            """{"nonIPQuery":"skip","rules":[]}""", """{"nonIPQuery":["skip"]}""", """{"blockTypes":[16]}""",
            """{"blockTypes":[],"rules":[]}""", """{"nonIPQuery":"reject","blockTypes":[1]}""",
            """{"rules":[{"action":"drop"}]}""", """{"userLevel":1}""", """{"port":5353}""",
            """{"address":"PRIVATE"}""", """{"PRIVATE":true}""", "[]"
        )) {
            assertRefused(source.replace("SETTINGS", settings), "outbounds[4].settings")
        }
    }

    @Test fun `DNS references cannot widen predicates or leak into a native or legacy selector`() {
        val includeDns = input.replace("\"selector\":[", "\"selector\":[\"dns\",")
        assertRefused(includeDns, "balancers[0].selector")
        assertRefused(includeDns.replace("leastLoad", "random"), "balancers[0].selector")
        assertRefused(input.replace("\"port\":\"53\"", "\"port\":\"53\",\"inboundTag\":[\"PRIVATE\"]"), "rules[0].inboundTag")
        assertRefused(input.replace("\"port\":\"53\"", "\"port\":\"53\",\"balancerTag\":\"choose\""), "rules[0]")
    }

    @Test fun `rejection names the burst field without exposing source data`() {
        assertRefused(input.replace("HEAD", "PRIVATE"), "burstObservatory.pingConfig.httpMethod")
        assertRefused(input.replace("30s", "PRIVATE"), "burstObservatory.pingConfig.interval")
        assertRefused(input.replace("3s", "301s"), "burstObservatory.pingConfig.timeout")
        assertRefused(input.replace("4s", "PRIVATE"), "strategy.settings.maxRTT")
        assertRefused(input.replace("httpMethod", "PRIVATE"), "burstObservatory.pingConfig")
        assertRefused(input.replace("HEAD", "\\u001cGET"), "burstObservatory.pingConfig.httpMethod")
        assertRefused(input.replace("HEAD", "get"), "burstObservatory.pingConfig.httpMethod")
    }

    @Test fun `burst follows Xray whitespace and default method semantics`() {
        for ((raw, expected) in listOf("\\u0085GET\\u00a0" to "GET", "\\t \\u0085" to "HEAD")) {
            val result = convert(input.replace("HEAD", raw))
            val config = ConverterSupport.newYaml().load<Map<String, Any>>(result.yaml)
            val observer = (config["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
            assertEquals(expected, (observer["ping-config"] as Map<*, *>)["http-method"])
        }
    }

    @Test fun `default and dialer routes may not point to the DNS service`() {
        assertRefused(input.replace("\"protocol\":\"socks\",\"tag\":\"edge-a\"", "\"protocol\":\"dns\",\"tag\":\"service\""), "outbounds[0]")
        assertRefused(input.replace("\"tag\":\"edge-b\"", "\"tag\":\"edge-b\",\"proxySettings\":{\"tag\":\"dns-out\"}"), "dialer-proxy")
    }

    private fun assertRefused(source: String, field: String) {
        val result = convert(source)
        assertTrue(result.yaml.isEmpty())
        val report = requireNotNull(result.report)
        assertEquals(0, report.importedNodes)
        assertEquals(0, report.importedRules)
        val issue = report.issues.single { it.code == ConversionIssueCode.NATIVE_CONTRACT_REJECTED }
        assertTrue(issue.path, field in issue.path)
        assertFalse(report.toJson().contains("PRIVATE"))
    }

    @Test fun `an unrelated service is not a reason to relax native checks`() {
        val inputs = listOf(
            input.replace("\"subjectSelector\":[", "\"subjectSelector\":[\"dns\","),
            input.replace("\"fallbackTag\":\"local\"", "\"fallbackTag\":\"dns-out\""),
            input.replace("\"dns-out\"", "\"edge-a\""),
            input.replace("\"dns\"", "\"unknown\""),
            input.replace("\"nonIPQuery\":\"skip\"", "\"rules\":[{\"action\":\"drop\"}]"),
            input.replace("\"nonIPQuery\":\"skip\"", "\"rewriteAddress\":\"private.invalid\"")
        )
        for (source in inputs) {
            val rejected = convert(source)
            assertEquals("", rejected.yaml)
            assertFalse(rejected.report!!.toJson().contains("private.invalid"))
        }
    }

    @Test fun `alternative scopes do not inject DNS copies or steal the winning rule`() {
        val other = """{"outbounds":[$nodes],"routing":{"rules":[$dnsRule]}}"""
        val result = convert("[$other,$input,$other]")
        val report = requireNotNull(result.report)
        assertTrue(report.toJson(), ProfileValidation.isValid(result.yaml))
        assertEquals(2, report.alternativeRules)
        val config = ConverterSupport.newYaml().load<Map<String, Any>>(result.yaml)
        assertEquals(1, (config["proxies"] as List<*>).count { (it as Map<*, *>)["type"] == "dns" })
        assertEquals(2, report.importedRules)
    }
}
