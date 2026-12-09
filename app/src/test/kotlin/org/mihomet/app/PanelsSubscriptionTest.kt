package org.mihomet.app

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mihomet.app.core.config.UniversalConfigConverter
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * Fixture-based converter tests against REAL subscription payloads captured from
 * live panels running in the docker test bench (compose lives outside the repo,
 * see /mnt/Data/mihomet-panel-bench and TODO.md "Panel Compatibility" milestone).
 *
 * Any fixture dropped into src/test/resources/panels/<panel>/ is picked up
 * automatically. The invariant under test: no node may be silently lost or
 * malformed by UniversalConfigConverter.
 */
class PanelsSubscriptionTest {

    private val panelsDir = File("src/test/resources/panels")

    // Schemes the URI parser is required to understand
    private val supportedSchemes = setOf(
        "vless", "vmess", "trojan", "ss", "hysteria2", "hy2", "hysteria", "tuic", "ssh", "snell", "wg"
    )

    @Test
    fun `test real panel fixtures convert without losing nodes`() {
        val panelDirs = panelsDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        assertTrue("No panel fixtures found under $panelsDir", panelDirs.isNotEmpty())

        val problems = mutableListOf<String>()
        var panelsWithData = 0
        for (panel in panelDirs.sortedBy { it.name }) {
            val fixtures = panel.listFiles()!!
                .filter { it.isFile }
                .filter { it.name.startsWith("subscription") }   // skip captured headers / user metadata
                .filterNot { it.name.endsWith(".info.json") }    // subscription-userinfo metadata, not a config
                .filter { it.length() > 0L }
            // Panel directory being populated by the test bench — skip while empty
            if (fixtures.isEmpty()) continue
            panelsWithData++

            for (fixture in fixtures) {
                val content = fixture.readText().trim()
                if (content.isEmpty()) continue
                runCatching { assertFixture(panel.name, fixture.name, content) }
                    .onFailure { problems.add("[${panel.name}/${fixture.name}] ${it.message}") }
            }
        }
        assertTrue(
            "Converter failed on real panel fixtures ($panelsWithData panels checked):\n${problems.joinToString("\n")}",
            problems.isEmpty()
        )
    }

    private fun assertFixture(panel: String, name: String, content: String) {
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(content)
        val parsed: Map<String, Any> = Yaml().load(outcome.yaml)
            ?: throw AssertionError("converter output is not a YAML mapping (warnings=${outcome.warnings})")

        val proxies = (parsed["proxies"] as? List<Map<String, Any>>).orEmpty()
        if (proxies.isEmpty()) {
            fail("no proxies produced (warnings=${outcome.warnings})")
        }

        // Every proxy must be structurally valid for mihomo
        for ((index, proxy) in proxies.withIndex()) {
            for (field in listOf("name", "type", "server", "port")) {
                if (proxy[field] == null) {
                    fail("proxy #$index is missing required field '$field'")
                }
            }
        }

        val report = requireNotNull(outcome.report) { "$panel/$name has no report" }
        if (report.format == "xray") {
            org.junit.Assert.assertEquals(report.importedNodes + report.duplicateNodes, proxies.size)
        } else {
            org.junit.Assert.assertEquals(proxies.size, report.importedNodes)
        }
        org.junit.Assert.assertEquals(report.sourceNodes, report.importedNodes + report.duplicateNodes + report.skippedNodes)
        assertTrue("Every skipped node needs a reason", report.skippedNodes == 0 || report.issues.isNotEmpty())
    }
}
