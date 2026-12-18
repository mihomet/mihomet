package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.ui.screens.profiles.anonymizeDiagnosticSource

class CoreFeatureDiagnosticTest {
    @Test fun `feature override constructor failure has no parser excerpt in the editor`() {
        val error = runCatching {
            org.mihomet.app.core.config.ConfigGenerator.parseOverride("required-capabilities: []\nother: !!int PRIVATE_VALUE")
        }.exceptionOrNull()
        assertEquals(org.mihomet.app.core.AppErrorCode.CORE_REQUIREMENTS_INVALID,
            (error as? org.mihomet.app.core.AppException)?.code)
        assertFalse(requireNotNull(error).stackTraceToString().contains("PRIVATE"))
    }

    @Test fun `all verification source forms retain the marker but omit credentials and private endpoints`() {
        val cases = listOf(
            "vless://PRIVATE_ID@PRIVATE_HOST:443?security=reality&sni=PRIVATE_SNI&pqv=PRIVATE_PROOF#PRIVATE_LABEL" to "mldsa65Verify",
            """{"outbounds":[{"streamSettings":{"realitySettings":{"mldsa65Verify":"PRIVATE_PROOF","serverName":"PRIVATE_SNI"}}}]}""" to "mldsa65Verify",
            "proxies: [{name: PRIVATE_ALIAS, type: vless, server: PRIVATE_HOST, reality-opts: {mldsa65-verify: PRIVATE_PROOF}}]" to "mldsa65-verify"
        )
        for ((source, marker) in cases) {
            val output = requireNotNull(anonymizeDiagnosticSource(source))
            assertFalse(output.contains("PRIVATE"))
            assertTrue(marker, output.contains("\"$marker\": \"[redacted]\""))
        }
    }

    @Test fun `native requirements mapping selectors ordered costs and cardinality remain safe and useful`() {
        val input = """{"required-capabilities":[{"id":"mihomet.least-load.scoped-subjects","revision":1}],"proxies":[{"name":"PRIVATE_ALIAS","type":"socks5","server":"PRIVATE_HOST","username":"PRIVATE_USER","password":"PRIVATE_PASS"}],"xray-observatories":{"PRIVATE_OBSERVER":{"mode":"basic","subject-selector":["PRIVATE_TAG"],"subject-map":{"scope":"PRIVATE_SCOPE","entries":[{"tag":"PRIVATE_TAG x0","proxy":"PRIVATE_ALIAS"}]},"max-nodes":1,"probe-url":"https://PRIVATE_URL.example/token","probe-interval":"10s"}},"proxy-groups":[{"name":"PRIVATE_GROUP","type":"load-balance","strategy":"least-load","fallback":"PRIVATE_FALLBACK","least-load":{"observatory":"PRIVATE_OBSERVER","selector":["PRIVATE_TAG"],"costs":[{"match":"PRIVATE_TAG","regexp":false,"value":0}],"expected":1,"baselines":["2s","1s"]}}],"secret":"PRIVATE_SECRET","token":"PRIVATE_TOKEN","hwid":"PRIVATE_HWID","logerror":"PRIVATE_LOG"}"""
        val text = requireNotNull(anonymizeDiagnosticSource(input))
        assertFalse(text.contains("PRIVATE"))
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals(1, root["required-capabilities"]!!.jsonArray.single().jsonObject["revision"]!!.jsonPrimitive.int)
        assertEquals("mihomet.least-load.scoped-subjects", root["required-capabilities"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        val observer = root["xray-observatories"]!!.jsonObject.entries.single()
        val entry = observer.value.jsonObject["subject-map"]!!.jsonObject["entries"]!!.jsonArray.single().jsonObject
        assertEquals(root["proxies"]!!.jsonArray.single().jsonObject["name"], entry["proxy"])
        val least = root["proxy-groups"]!!.jsonArray.single().jsonObject["least-load"]!!.jsonObject
        assertEquals(observer.key, least["observatory"]!!.jsonPrimitive.content)
        assertEquals(2, least["baselines"]!!.jsonArray.size)
        assertEquals(1, least["costs"]!!.jsonArray.size)
        assertTrue(entry["tag"]!!.jsonPrimitive.content.startsWith(least["selector"]!!.jsonArray.single().jsonPrimitive.content))
    }
    @Test fun `native YAML refusals carry safe typed localized contract warnings`() {
        val prefix = "proxies: [{name: PRIVATE_NODE, type: direct}]\nrules: ['MATCH,DIRECT']\n"
        for (invalid in listOf(
            "required-capabilities: [{id: PRIVATE_CAPABILITY, revision: 1}]",
            "xray-observatories: {PRIVATE_OBSERVER: {mode: PRIVATE_MODE}}",
            "xray-observatories: null",
            "xray-observatories: {PRIVATE_OBSERVER: [",
            "required-capabilities: []\nother: !!int PRIVATE_VALUE",
            "proxy-groups: [{name: PRIVATE_GROUP, type: load-balance, strategy: least-load, least-load: {costs: PRIVATE_COST}}]")) {
            val result = org.mihomet.app.core.config.UniversalConfigConverter.convertToMihomoYamlWithOutcome(prefix + invalid)
            assertTrue(result.yaml.isEmpty())
            val issue = requireNotNull(result.report).issues.single()
            assertEquals(org.mihomet.app.core.config.ConversionIssueCode.NATIVE_CONTRACT_REJECTED, issue.code)
            assertFalse(result.report.toJson().contains("PRIVATE"))
            assertFalse(result.warnings.any { it is org.mihomet.app.core.config.ConversionWarning.YamlError })
            val warning = result.warnings.single()
            assertEquals(warning, org.mihomet.app.core.config.ConversionWarning.fromStableKey(warning.toStableKey()))
            assertEquals(org.mihomet.app.R.string.conv_native_contract_rejected, org.mihomet.app.core.config.WarningLocalizer.resolve(warning).first)
        }
    }

}
