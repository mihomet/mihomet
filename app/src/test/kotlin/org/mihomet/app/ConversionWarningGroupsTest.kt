package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConversionIssue
import org.mihomet.app.core.config.ConversionIssueCode.*
import org.mihomet.app.core.config.ConversionReport
import org.mihomet.app.core.config.ConversionWarning
import org.mihomet.app.ui.screens.profiles.ConversionDiagnostic
import org.mihomet.app.ui.screens.profiles.buildConversionDiagnosticText

class ConversionWarningGroupsTest {
    @Test fun `only numeric indices fold and group and detail order follow first occurrence`() {
        val first = ConversionIssue(UNSUPPORTED_FIELD, "configs[12].outbounds[3].tlsSettings.alpn")
        val second = first.copy(path = "configs[0].outbounds[4].tlsSettings.alpn")
        val other = first.copy(path = "configs[1].outbounds[3].realitySettings.alpn")
        val rule = first.copy(code = UNSUPPORTED_RULE)
        val issues = listOf(first, rule, second, other, first.copy(path = "configs[1].ipv4"), first.copy(path = "configs[1].ipv6"))
        val report = ConversionReport("xray", issues = issues)
        val live = ConversionDiagnostic(report, issues.map { ConversionWarning.XrayLoss(it) })
        val reopened = ConversionDiagnostic(ConversionReport.fromJson(report.toJson()))
        assertEquals(live.warningGroups, reopened.warningGroups)
        assertEquals(issues.size, live.safeWarnings.size)
        assertEquals(listOf(2, 1, 1, 1, 1), live.warningGroups.map { it.details.size })
        assertEquals(listOf(first, second).map { ConversionWarning.XrayLoss(it) }, live.warningGroups.first().details)
        assertEquals(ConversionWarning.XrayLoss(first.copy(path = "configs[*].outbounds[*].tlsSettings.alpn")), live.warningGroups.first().summary)
        assertEquals(ConversionWarning.XrayLoss(rule), live.warningGroups[1].summary)
    }

    @Test fun `mirrored reports do not double count and identical occurrences survive export`() {
        val issue = ConversionIssue(BLOCKED_RULE, "rules[4]")
        val warning = ConversionWarning.ConversionLoss(issue)
        val report = ConversionReport("sing-box", issues = listOf(issue, issue))
        val expected = listOf(warning, warning)
        for (warnings in listOf(emptyList(), listOf(warning), expected)) {
            val diagnostic = ConversionDiagnostic(report, warnings)
            assertEquals(expected, diagnostic.safeWarnings)
            assertEquals(expected, diagnostic.warningGroups.single().details)
            val saved = buildConversionDiagnosticText(diagnostic, "test", emptyList())
            assertEquals(2, saved.lineSequence().count { it == warning.toStableKey() })
            assertTrue(saved.contains(report.toJson()))
        }
    }

    @Test fun `explicit redaction precedes grouping and the ordinary export keeps all diagnostic paths only`() {
        val issues = List(28) { ConversionIssue(UNSUPPORTED_FIELD, "configs[$it].tlsSettings.enableSessionResumption") } +
            ConversionIssue(DNS_RESOLVER_SUBSTITUTED, "configs[0].outbounds[2].settings.nonIPQuery")
        val report = ConversionReport("xray", issues = issues)
        val diagnostic = ConversionDiagnostic(report, listOf(
            ConversionWarning.UnrecognizedNode("PRIVATE_URL"), ConversionWarning.ProxyParseError("PRIVATE_NODE", "PRIVATE_ERROR")
        ), sourcePayload = "PRIVATE_SOURCE")
        assertEquals(4, diagnostic.warningGroups.size)
        assertEquals(31, diagnostic.safeWarnings.size)
        assertFalse(diagnostic.warningGroups.toString().contains("PRIVATE"))
        val saved = buildConversionDiagnosticText(diagnostic, "test", emptyList())
        assertFalse(saved.contains("PRIVATE"))
        assertFalse(saved.contains("[*]"))
        assertEquals(issues.map { ConversionWarning.XrayLoss(it).toStableKey() }, saved.lines().filter { it.startsWith("xray_loss|") })
        assertTrue(ConversionDiagnostic().warningGroups.isEmpty())
    }
}
