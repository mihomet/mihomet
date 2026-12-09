package org.mihomet.app

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.config.ConversionSourceFormat
import org.mihomet.app.core.config.UniversalConfigConverter

class ConversionPipelineTest {

    @Test
    fun `resolver normalizes bom and decodes url-safe base64 subscription once`() {
        val links = "vless://uuid@node.example:443#Node\r\n"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(links.toByteArray())
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome("\uFEFF  $encoded  ")

        assertEquals("uri-list", outcome.format)
        assertTrue(outcome.yaml.contains("node.example"))
        assertTrue(outcome.warnings.isEmpty())
    }

    @Test
    fun `empty and unknown inputs keep their explicit pipeline outcomes`() {
        val empty = UniversalConfigConverter.convertToMihomoYamlWithOutcome("\uFEFF \r\n ")
        assertEquals(null, empty.format)
        assertTrue(empty.warnings.isEmpty())

        val unknown = UniversalConfigConverter.convertToMihomoYamlWithOutcome("unrecognized payload")
        assertEquals(ConversionSourceFormat.UNKNOWN.outcomeKey, unknown.format)
        assertEquals("unrecognized payload", unknown.yaml)
        assertEquals(1, unknown.warnings.size)
    }

    @Test
    fun `resolver distinguishes Happ routing and both JSON subscription formats`() {
        val happ = """{"directSites":["example.com"]}"""
        val xray = """{"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"node.example","port":443,"users":[{"id":"uuid"}]}]}}]}"""
        val singBox = """{"outbounds":[{"type":"vless","tag":"node","server":"node.example","server_port":443,"uuid":"uuid"}]}"""

        assertEquals("happ-routing", UniversalConfigConverter.convertToMihomoYamlWithOutcome(happ).format)
        assertEquals("xray", UniversalConfigConverter.convertToMihomoYamlWithOutcome(xray).format)
        assertEquals("sing-box", UniversalConfigConverter.convertToMihomoYamlWithOutcome(singBox).format)
    }

    @Test
    fun `JSONC Xray and Base64 text that is not a subscription are classified safely`() {
        val jsonc = "// panel export\n{\"outbounds\":[{\"protocol\":\"vless\",\"settings\":{\"vnext\":[{\"address\":\"node.example\",\"port\":443,\"users\":[{\"id\":\"uuid\"}]}]}}]}"
        assertEquals("xray", UniversalConfigConverter.convertToMihomoYamlWithOutcome(jsonc).format)

        val text = "YWJjZGVmZ2hpamtsbW5vcA"
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(text)
        assertEquals(text, outcome.yaml)
        assertEquals("unknown", outcome.format)

        val nativeConfig = "mixed-port: 7890\nmode: rule"
        val encodedNative = Base64.getEncoder().encodeToString(nativeConfig.toByteArray())
        val decodedNative = UniversalConfigConverter.convertToMihomoYamlWithOutcome(encodedNative)
        assertEquals(nativeConfig, decodedNative.yaml)
        assertEquals("unknown", decodedNative.format)
    }

    @Test
    fun `malformed recognized yaml keeps source and reports a format error`() {
        val source = "proxies: [broken"
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)

        assertEquals("clash-yaml", outcome.format)
        assertEquals(source, outcome.yaml)
        assertTrue(outcome.warnings.any { it is org.mihomet.app.core.config.ConversionWarning.YamlError })
    }
}
