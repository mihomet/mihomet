package org.mihomet.app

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

    @Test fun `empty arrays keep a real condition and preserve its position and boolean grouping`() {
        val outcome = convert(
            """{"inboundTag":[],$domain,"outboundTag":"deny"}""",
            """{"domain":["full:second.example"],"protocol":[],"outboundTag":"hop1"}""",
            """{"type":"field","protocol":[],"domain":["full:a.example","full:b.example"],"inboundTag":[],"network":"tcp","outboundTag":"deny"}"""
        )
        assertEquals(listOf(
            "DOMAIN,shared.example,REJECT",
            "DOMAIN,second.example,hop1",
            "AND,((OR,((DOMAIN,a.example),(DOMAIN,b.example))),(NETWORK,TCP)),REJECT",
            fallback
        ), outcome.rules())
        assertEquals(3, outcome.report!!.importedRules)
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
