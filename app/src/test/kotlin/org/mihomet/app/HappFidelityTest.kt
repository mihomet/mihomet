package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.UniversalConfigConverter
import java.util.Base64

class HappFidelityTest {
    @Test fun `Happ counts source rules and drops malformed entries without parser excerpts`() {
        val source = """{"globalProxy":false,"directIp":["192.0.2.0/24","999.1.1.1/24"],"proxySites":["domain:example.invalid","unsupported:private-token",{},"regexp:^a\\\\.invalid$"]}"""
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        assertEquals(6, result.report!!.sourceRules)
        assertEquals(3, result.report!!.importedRules)
        assertEquals(3, result.report!!.issues.size)
        assertFalse(result.report!!.toJson().contains("private-token"))
        assertTrue(result.yaml.contains("MATCH,DIRECT"))
    }
    @Test fun `raw and add style routing links retain the same rules`() {
        val json = """{"directSites":["example.invalid"],"globalProxy":false}"""
        val payload = Base64.getEncoder().encodeToString(json.toByteArray())
        val expected = UniversalConfigConverter.convertToMihomoYaml(json)
        for (prefix in listOf("happ://routing/", "happ://routing/add/", "happ://routing/onadd/")) {
            assertEquals(expected, UniversalConfigConverter.convertToMihomoYaml(prefix + payload))
        }
    }
}
