package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.data.subs.ProfileValidation
import org.mihomet.app.data.preferences.AppSettings
import org.yaml.snakeyaml.Yaml

@Suppress("UNCHECKED_CAST")
class NativeProfileFidelityTest {
    private val node = "{name: n, type: socks5, server: 127.0.0.1, port: 1080}"
    @Test fun `correct YAML stays byte identical and providers do not count as nodes`() {
        val input = """
            # retain provider semantics and field order
            proxies: [$node]
            proxy-providers:
              source: {type: file, path: ./nodes.yaml}
            proxy-groups:
              - {name: s, type: select, proxies: [n], use: [source]}
            rules: ['MATCH,s']
        """.trimIndent()
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        assertEquals(input, result.yaml)
        assertEquals(1, result.report!!.sourceNodes)
        assertEquals(1, result.report!!.sourceRules)
        assertTrue(result.warnings.isEmpty())
    }
    @Test fun `structural detection accepts JSON Mihomo and routing or provider only native profiles`() {
        val inputs = listOf("""{"proxies":[{"name":"n","type":"socks5","server":"127.0.0.1","port":1080}]}""", "rules: ['MATCH,DIRECT']", "proxy-providers: {s: {type: file, path: ./nodes.yaml}}")
        inputs.forEach { input ->
            val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
            assertEquals("clash-yaml", result.format)
            assertTrue(ProfileValidation.isValid(result.yaml))
        }
    }
    @Test fun `invalid sibling and its dependent whole rule do not hide the valid node`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome("proxies: [$node, {name: bad, type: unknown}]\nrules: ['DOMAIN,a.invalid,bad', 'MATCH,n']")
        assertEquals(2, result.report!!.sourceNodes)
        assertEquals(1, result.report!!.importedNodes)
        assertEquals(2, result.report!!.sourceRules)
        assertEquals(1, result.report!!.importedRules)
        assertTrue(ProfileValidation.isValid(result.yaml))
    }
    @Test fun `all unsupported native proxies cannot masquerade as a routing only profile`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome("proxies: [{name: bad, type: unsupported}]\nrules: ['MATCH,DIRECT']")
        assertFalse(ProfileValidation.isValid(result.yaml))
        assertEquals(1, result.report!!.skippedNodes)
    }
    @Test fun `different nodes sharing a native name cannot silently retarget group references`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome("proxies: [$node, ${node.replace("1080", "1081")}]\nproxy-groups: [{name: s, type: select, proxies: [n]}]")
        assertFalse(ProfileValidation.isValid(result.yaml))
        assertEquals(2, result.report!!.skippedNodes)
    }
    @Test fun `cycles are rejected without discarding independent native nodes`() {
        val input = "proxies: [$node, {name: bad, type: socks5, server: 127.0.0.1, port: 1081, dialer-proxy: bad}]"
        assertFalse(ProfileValidation.isValid(input))
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        assertTrue(ProfileValidation.isValid(result.yaml))
        assertEquals(1, result.report!!.skippedNodes)
        assertTrue(result.report!!.issues.any { it.code == ConversionIssueCode.REFERENCE_CYCLE })
    }
    @Test fun `runtime respects explicit UDP restrictions and keeps valid source references`() {
        val input = "proxies: [${node.replace("1080}", "1080, udp: false}")}]\nproxy-groups: [{name: s, type: select, proxies: [n], udp: false}]\nrules: ['MATCH,s']"
        val runtime = ConfigGenerator.generateRuntimeConfig(input, AppSettings(autoBalancerEnabled = false))
        val parsed = Yaml().load<Map<String, Any>>(runtime)
        assertEquals(false, (parsed["proxies"] as List<Map<String, Any>>).single()["udp"])
        assertEquals(false, (parsed["proxy-groups"] as List<Map<String, Any>>).single()["udp"])
        assertTrue(ProfileValidation.isValid(runtime))
    }
    @Test(timeout = 15000) fun `large repeated label input keeps every distinct connection deterministically`() {
        val input = (1..5000).joinToString("\n") { "vless://user$it@node.invalid:443#Same" }
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        assertEquals(5000, result.report!!.sourceNodes)
        assertEquals(5000, result.report!!.importedNodes)
        assertEquals(0, result.report!!.duplicateNodes)
        assertEquals(result.yaml, UniversalConfigConverter.convertToMihomoYaml(input))
        assertTrue(ProfileValidation.isValid(result.yaml))
    }
    @Test fun `identical native name duplicates are counted and do not break references`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome("proxies: [$node, $node]\nrules: ['MATCH,n']")
        assertEquals(1, result.report!!.importedNodes)
        assertEquals(1, result.report!!.duplicateNodes)
        assertEquals(0, result.report!!.skippedNodes)
        assertTrue(ProfileValidation.isValid(result.yaml))
    }
    @Test fun `invalid native groups and rule providers do not turn into apparent success`() {
        val input = "proxies: [$node]\nproxy-groups: [{name: bad, type: relay, proxies: [n]}, {name: s, type: select, proxies: [n, missing]}]\nrules: ['BOGUS,x,n', 'RULE-SET,missing,n', 'MATCH,s']"
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        assertEquals(1, result.report!!.importedRules)
        assertTrue(ProfileValidation.isValid(result.yaml))
        assertFalse(result.yaml.contains("missing"))
        assertTrue(result.report!!.issues.any { it.path == "proxy-groups[0]" })
    }

    @Test fun `native Mieru port ranges and rematch do not require a synthetic endpoint`() {
        val input = "proxies: [{name: m, type: mieru, server: 127.0.0.1, port-range: 2000-2010, transport: TCP, username: u, password: p}, {name: r, type: rematch, target-rematch-name: again}]\nrules: ['MATCH,m']"
        assertTrue(ProfileValidation.isValid(input))
        assertEquals(input, UniversalConfigConverter.convertToMihomoYaml(input))
    }

}
