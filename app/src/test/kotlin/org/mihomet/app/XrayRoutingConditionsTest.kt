package org.mihomet.app

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.mihomet.app.core.capabilities.CapabilityDiscovery

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.ui.screens.profiles.ConversionDiagnostic
import org.mihomet.app.ui.screens.profiles.buildConversionDiagnosticText
import org.yaml.snakeyaml.Yaml

class XrayRoutingConditionsTest {
    private val path = "configs[0].routing.rules"
    private val fallback = "MATCH,PROXY"
    private val domain = """"domain":["full:shared.example"]"""

    private fun source(vararg rules: String, nodes: Int = 1): String {
        val proxies = (1..nodes).joinToString { index ->
            """{"tag":"hop$index","protocol":"socks","settings":{"address":"192.0.2.$index","port":1080}}"""
        }
        return """{"outbounds":[$proxies,{"tag":"deny","protocol":"blackhole"}],"routing":{"rules":[${rules.joinToString()}]}}"""
    }

    private fun convert(vararg rules: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source(*rules))
    private fun ConversionOutcome.rules() = Yaml().load<Map<String, Any>>(yaml).getValue("rules")

    @Test fun `native bittorrent requires inspected inputs and advertised support`() {
        val input = source(
            """{"protocol":["bittorrent"],"network":"udp","outboundTag":"deny"}""",
            """{"protocol":"bittorrent","outboundTag":"hop1"}""",
            """{"protocol":["bittorrent","tls"],"outboundTag":"deny"}"""
        ).replaceFirst("{", """{"inbounds":[{"protocol":"http","sniffing":{"enabled":true}}],""")
        fun assemble(raw: String, enabled: Boolean): ConversionOutcome {
            val parsed = XrayInputReader.read(Json.parseToJsonElement(raw))
            val model = XrayGraphBuilder(parsed.scopes, parsed.invalidConfigIndexes).build()
            return XrayProfileAssembler.assemble(model, enabled)
        }
        val result = assemble(input, true)
        assertEquals(listOf(
            "AND,((XRAY-PROTOCOL,bittorrent),(NETWORK,UDP)),REJECT",
            "XRAY-PROTOCOL,bittorrent,hop1", fallback
        ), result.rules())
        assertEquals(1, requireNotNull(result.report).skippedRules)
        val required = org.mihomet.app.core.capabilities.CoreRequirements.forYaml(result.yaml)
        assertEquals(1L, required["mihomet.routing.xray-bittorrent"])
        assertEquals(listOf(fallback), assemble(input, false).rules())
        assertEquals(listOf(fallback), assemble(input.replace("true", "false"), true).rules())
        assertEquals(listOf(fallback), assemble(input.replace("true", """true,"metadataOnly":true"""), true).rules())
    }

    @Test fun `loopback proxy option never silently imports profile listeners`() {
        val inbound = """{"listen":"127.0.0.1","port":1080,"protocol":"socks","settings":{"udp":true}}"""
        fun checkProxy(listener: String, local: Boolean) {
            val input = source("""{"network":"tcp","outboundTag":"deny"}""")
                .replaceFirst("{", """{"inbounds":[$listener],""")
            val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
            val loss = requireNotNull(result.report).issues.single { it.path.endsWith(".inbounds") }
            val expected = if (local && BuildConfig.LOCAL_AUTH) ConversionIssueCode.LOCAL_PROXY_OVERRIDE
                else ConversionIssueCode.UNSUPPORTED_FIELD
            assertEquals(expected, loss.code)
            assertFalse(result.yaml.contains("listeners:"))
        }
        checkProxy(inbound, true)
        checkProxy(inbound.replace("127.0.0.1", "0.0.0.0"), false)
        checkProxy(inbound.replace("true", """true,"accounts":[{}]"""), false)
    }

    @Test fun `declared local proxy union preserves constraints without covering transparent traffic`() {
        val listeners = """[{"protocol":"socks","tag":"a","settings":{"udp":true}},{"protocol":"http","tag":"b"}]"""
        val input = source(
            """{"inboundTag":["b","a"],"network":"tcp,udp","outboundTag":"deny"}""",
            """{"inboundTag":"a,b",$domain,"outboundTag":"hop1"}""",
            """{"inboundTag":["a"],"outboundTag":"deny"}""",
            """{"inboundTag":["b","unknown"],"outboundTag":"deny"}"""
        ).replaceFirst("{", """{"inbounds":$listeners,""")
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        val local = "IN-TYPE,SOCKS/HTTP/HTTPS"
        assertEquals(listOf(
            "AND,(($local),(OR,((NETWORK,TCP),(NETWORK,UDP)))),REJECT",
            "AND,(($local),(DOMAIN,shared.example)),hop1", fallback
        ), result.rules())
        val report = requireNotNull(result.report)
        assertEquals(2, report.importedRules)
        assertEquals(2, report.skippedRules)
        assertFalse(result.yaml.contains("mixed-port"))
        assertTrue(report.issues.any { it.path.endsWith(".inbounds") })
    }

    @Test fun `never guess inbound types from names or conflate DNS and listener tags`() {
        val base = source("""{"inboundTag":["socks"],"outboundTag":"deny"}""")
        fun withFields(fields: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(
            base.replaceFirst("{", """{$fields,""")
        )
        val http = """{"protocol":"http","tag":"socks"}"""
        assertEquals(listOf("IN-TYPE,HTTP/HTTPS,REJECT", fallback), withFields(""""inbounds":[$http]""").rules())
        for (fields in listOf(
            """"inbounds":[$http,$http]""",
            """"inbounds":[$http],"dns":{"servers":[{"tag":"socks"}]}""",
            """"inbounds":[{"protocol":"socks","tag":"socks","settings":{"udp":false}}]""",
            """"inbounds":[{"protocol":"http","tag":"socks","settings":{"accounts":[{}]}}]"""
        )) assertEquals(listOf(fallback), withFields(fields).rules())
    }

    @Test fun `preferred Xray fields replace legacy fields in either order and preserve OR inside AND`() = runBlocking {
        val result = convert(
            """{"domain":["full:old.example"],"domains":"full:a.example,domain:b.example","network":"udp","outboundTag":"deny"}""",
            """{"domains":["full:c.example"],"domain":["full:old.example"],"outboundTag":"hop1"}""",
            """{"source":"192.0.2.1","sourceIP":["198.51.100.0/24","2001:db8::1"],"port":443,"outboundTag":"deny"}""",
            """{"sourceIP":"192.0.2.2,192.0.2.3","source":"192.0.2.1","outboundTag":"hop1"}""",
            """{"sourceIP":null,"source":"192.0.2.4","domains":null,$domain,"outboundTag":"deny"}"""
        )
        assertEquals(listOf(
            "AND,((OR,((DOMAIN,a.example),(DOMAIN-SUFFIX,b.example))),(NETWORK,UDP)),REJECT",
            "DOMAIN,c.example,hop1",
            "AND,((OR,((SRC-IP-CIDR,198.51.100.0/24),(SRC-IP-CIDR,2001:db8::1/128))),(DST-PORT,443)),REJECT",
            "OR,((SRC-IP-CIDR,192.0.2.2/32),(SRC-IP-CIDR,192.0.2.3/32)),hop1",
            "AND,((SRC-IP-CIDR,192.0.2.4/32),(DOMAIN,shared.example)),REJECT",
            fallback
        ), result.rules())
        assertEquals(5, result.report!!.importedRules)
        assertTrue(result.warnings.isEmpty())
        val core = System.getenv("MIHOMET_TEST_CORE") ?: return@runBlocking
        val directory = Files.createTempDirectory("xray-routing-fields").toFile()
        try {
            val file = directory.resolve("routing.yaml")
            file.writeText(result.yaml + "\ndns: {enable: false}\nprofile: {store-selected: false}\n")
            CapabilityDiscovery.checkConfig(listOf(core, "-t", "-d", directory.path, "-f", file.path))
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun `invalid preferred fields never fall back to a legacy matcher or unconditional action`() {
        val result = convert(
            """{$domain,"domains":[],"outboundTag":"deny"}""",
            """{$domain,"domains":["full:a.example","ext:missing.dat:test"],"outboundTag":"deny"}""",
            """{"sourceIP":["192.0.2.1","bad"],"source":"192.0.2.2","outboundTag":"deny"}""",
            """{"source":"192.0.2.2","sourceIP":[],"outboundTag":"deny"}""",
            """{"sourceIP":null,"domains":null,"outboundTag":"deny"}""",
            """{"domains":["full:a.example"],"protocol":["http"],"outboundTag":"deny"}"""
        )
        assertEquals(listOf(fallback), result.rules())
        assertEquals(6, result.report!!.skippedRules)
    }

    @Test fun `empty arrays keep a real condition and preserve its position and boolean grouping`() {
        val outcome = convert(
            """{"inboundTag":[],$domain,"outboundTag":"deny"}""",
            """{"domain":["full:second.example"],"protocol":[],"outboundTag":"hop1"}""",
            """{"type":"field","protocol":[],"domain":["full:a.example","full:b.example"],"inboundTag":[],"network":"tcp","outboundTag":"deny"}""",
            """{"ip":[],"user":[],"sourceIP":[],"network":[],"domains":[],"port":443,"outboundTag":"hop1"}"""
        )
        assertEquals(listOf(
            "DOMAIN,shared.example,REJECT",
            "DOMAIN,second.example,hop1",
            "AND,((OR,((DOMAIN,a.example),(DOMAIN,b.example))),(NETWORK,TCP)),REJECT",
            "DST-PORT,443,hop1",
            fallback
        ), outcome.rules())
        assertEquals(4, outcome.report!!.importedRules)
        assertTrue(outcome.warnings.isEmpty())
    }

    @Test fun `empty lists alone never create an unconditional target or mask other failures`() {
        val outcome = convert(
            """{"protocol":[],"outboundTag":"deny"}""",
            """{"inboundTag":[],"type":"field","outboundTag":"deny"}""",
            """{"inboundTag":[],"protocol":[],"outboundTag":"deny"}""",
            """{"protocol":[],"domain":[],"outboundTag":"deny"}""",
            """{"inboundTag":[],$domain,"PRIVATE_KEY":true,"outboundTag":"deny"}""",
            """{"inboundTag":[],"domainMatcher":"hybrid",$domain,"outboundTag":"deny"}""",
            """{"protocol":[],"user":["PRIVATE_USER"],$domain,"outboundTag":"deny"}""",
            """{"protocol":[],$domain,"outboundTag":"absent"}""",
            """{"inboundTag":["PRIVATE_INPUT"],"balancerTag":"absent"}""",
            """{$domain,"outboundTag":"hop1"}"""
        )
        assertEquals(listOf("DOMAIN,shared.example,hop1", fallback), outcome.rules())
        val report = requireNotNull(outcome.report)
        assertEquals(9, report.skippedRules)
        assertEquals(7, report.issues.count { it.code == ConversionIssueCode.UNSUPPORTED_RULE })
        assertEquals(listOf("$path[7]", "$path[8]"), report.issues.filter { it.code == ConversionIssueCode.UNRESOLVED_REFERENCE }.map { it.path })
        assertFalse(report.toJson().contains("PRIVATE"))
    }

    @Test fun `only literal empty arrays are inactive and a populated sibling still blocks the rule`() {
        for ((field, other) in listOf("inboundTag" to "protocol", "protocol" to "inboundTag")) {
            for (value in listOf("null", "{}", "false", "0", "\"\"", "\"PRIVATE\"", "[\"\"]", "[null]", "[[]]", "[\"PRIVATE\",1]", "[\"PRIVATE\"]")) {
                val result = convert("""{"$other":[],$domain,"$field":$value,"outboundTag":"deny"}""")
                assertEquals(listOf(fallback), result.rules())
                val report = requireNotNull(result.report)
                assertEquals(1, report.skippedRules)
                assertEquals(ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, "$path[0].$field"), report.issues.single())
            }
        }
    }

    @Test fun `three inbound rules and one protocol rule retain six of ten and name each loss once`() {
        val input = source(
            """{"inboundTag":["PRIVATE_A"],$domain,"outboundTag":"deny"}""",
            """{$domain,"outboundTag":"hop1"}""",
            """{"inboundTag":"PRIVATE_B,PRIVATE_C","outboundTag":"deny"}""",
            """{"domain":["full:two.example"],"outboundTag":"hop1"}""",
            """{"inboundTag":["PRIVATE_C"],"domain":["full:lost.example"],"outboundTag":"deny"}""",
            """{"domain":["full:three.example"],"outboundTag":"hop1"}""",
            """{"protocol":["bittorrent"],"outboundTag":"deny"}""",
            """{"domain":["full:four.example"],"outboundTag":"hop1"}""",
            """{"domain":["full:five.example"],"outboundTag":"hop1"}""",
            """{"domain":["full:six.example"],"outboundTag":"hop1"}""",
            nodes = 37
        )
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        val report = requireNotNull(result.report)
        assertEquals(37, report.sourceNodes)
        assertEquals(37, report.importedNodes)
        assertEquals(10, report.sourceRules)
        assertEquals(6, report.importedRules)
        assertEquals(4, report.skippedRules)
        val kept = listOf("shared", "two", "three", "four", "five", "six").map { "DOMAIN,$it.example,hop1" }
        assertEquals(kept + fallback, result.rules())
        val paths = listOf("$path[0].inboundTag", "$path[2].inboundTag", "$path[4].inboundTag", "$path[6].protocol")
        assertEquals(paths.map { ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, it) }, report.issues)
        assertEquals(paths.map { "xray_loss|UNSUPPORTED_RULE|$it" }, result.warnings.map { it.toStableKey() })
    }

    @Test fun `both blockers survive report reload localization and anonymized export without source values`() {
        val input = source("""{"protocol":["PRIVATE_PROTO"],"PRIVATE_FIELD":"PRIVATE_VALUE","inboundTag":["PRIVATE_IN"],$domain,"outboundTag":"deny"}""")
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        val report = requireNotNull(outcome.report)
        assertEquals(listOf(fallback), outcome.rules())
        assertEquals(1, report.skippedRules)
        val restored = requireNotNull(ConversionReport.fromJson(report.toJson()))
        assertEquals(report, restored)
        val diagnostic = ConversionDiagnostic(restored, outcome.warnings, sourcePayload = input)
        val warning = diagnostic.safeWarnings.single()
        assertEquals(warning, ConversionDiagnostic(restored).safeWarnings.single())
        assertEquals(warning, ConversionWarning.fromStableKey(warning.toStableKey()))
        val expected = "$path[0].{inboundTag,protocol}"
        assertEquals("xray_loss|UNSUPPORTED_RULE|$expected", warning.toStableKey())
        val pairOnly = convert("""{"inboundTag":["a"],"protocol":["http"],"outboundTag":"deny"}""")
        assertEquals(listOf(fallback), pairOnly.rules())
        assertEquals(listOf(warning), pairOnly.warnings)
        val (res, args) = WarningLocalizer.resolve(warning)
        assertEquals(R.string.conv_xray_rule, res)
        assertEquals(listOf(expected), args)
        for (includeSource in listOf(false, true)) {
            val text = buildConversionDiagnosticText(diagnostic, "test", emptyList(), includeSource)
            assertTrue(text.contains(warning.toStableKey()))
            assertFalse(text.contains("PRIVATE"))
        }
    }

    @Test fun `anonymized attachment hides rule protocols even when they are known node types`() {
        val input = source("""{"inboundTag":["PRIVATE_IN"],"protocol":["http"],"outboundTag":"deny"}""")
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(outcome.report, sourcePayload = input), "test", emptyList(), includeSource = true
        )
        assertTrue(export.contains("xray_loss|UNSUPPORTED_RULE|$path[0].{inboundTag,protocol}"))
        val sanitized = Json.parseToJsonElement(export.substringAfter("Source payload (anonymized):\n")).jsonObject
        val rule = sanitized.getValue("routing").jsonObject.getValue("rules").jsonArray.single().jsonObject
        assertFalse(export.contains("PRIVATE_IN"))
        assertEquals("[redacted]", rule.getValue("protocol").jsonArray.single().jsonPrimitive.content)
        assertEquals("socks", sanitized.getValue("outbounds").jsonArray.first().jsonObject.getValue("protocol").jsonPrimitive.content)
    }

    @Test fun `legacy rule paths and unrelated unsupported fields keep their original form`() {
        val legacy = """{"format":"xray","sourceRules":1,"issues":[{"code":"UNSUPPORTED_RULE","path":"$path[0]"}]}"""
        val stored = ConversionDiagnostic(ConversionReport.fromJson(legacy)).safeWarnings.single()
        assertEquals("xray_loss|UNSUPPORTED_RULE|$path[0]", stored.toStableKey())
        assertEquals(stored, ConversionWarning.fromStableKey(stored.toStableKey()))
        val result = convert("""{"PRIVATE_FIELD":true,$domain,"outboundTag":"deny"}""")
        assertEquals(stored, result.warnings.single())
        val explicitDefault = convert("""{"type":"field","outboundTag":"deny"}""")
        assertEquals(listOf("MATCH,REJECT"), explicitDefault.rules())
        assertEquals(listOf(fallback), result.rules())
    }
}
