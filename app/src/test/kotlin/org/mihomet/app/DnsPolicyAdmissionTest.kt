package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.*
import org.mihomet.app.core.config.*
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.subs.ProfileValidation
import java.io.File
import java.nio.file.Files

class DnsPolicyAdmissionTest {
    private val id = "mihomet.dns.xray-non-ip-query"
    private val key = "xray-non-ip-query"
    private val capture = "xray-dns-capture"
    private val captureId = "mihomet.dns.xray-capture"
    private val both = mapOf(id to 1L, captureId to 1L)
    private val plain = "rules: ['MATCH,DIRECT']"
    private fun native(mode: String) = "proxies: [{name: service, type: dns, $key: $mode}]\nrules: ['DST-PORT,53,service', 'MATCH,REJECT']"
    private val rule = """{"port":"53","outboundTag":"service"}"""
    private fun xray(settings: String, rules: String = rule) = UniversalConfigConverter.convertToMihomoYamlWithOutcome("""{
        "outbounds":[{"protocol":"socks","tag":"edge","settings":{"servers":[{"address":"127.0.0.1","port":1}]}},
            {"protocol":"dns","tag":"service","settings":{$settings}}],
        "routing":{"rules":[$rules]}}""")

    @Test fun `Xray blocking survives conversion and probe while skip and no policy remain portable`() {
        for ((settings, expected) in listOf(
            """"nonIPQuery":"drop"""" to "drop", """"nonIPQuery":"reject"""" to "reject",
            """"nonIPQuery":""""" to "reject", """"blockTypes":[]""" to "reject",
            """"blockTypes":[],"nonIPQuery":"drop"""" to "drop", """"nonIPQuery":"skip"""" to null,
            """"rules":[]""" to null, "" to null
        )) {
            val result = xray(settings)
            val report = requireNotNull(result.report)
            assertTrue(report.toJson(), ProfileValidation.isValidRuntime(result.yaml, AppSettings()))
            assertEquals(1, report.importedRules)
            assertEquals(1, report.importedNodes)
            val warning = result.warnings.single() as ConversionWarning.XrayLoss
            assertEquals(warning, ConversionWarning.fromStableKey(warning.toStableKey()))
            assertEquals(if (expected == null) "DNS_RESOLVER_SUBSTITUTED" else "DNS_POLICY_REQUIRED", warning.issue.code.name)
            for (yaml in listOf(result.yaml, ConfigGenerator.generateProbeConfig(result.yaml, AppSettings()),
                ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(userDirectDomains = setOf("site.invalid")), tunFd = 17),
                ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(), overridePatch = "required-capabilities: []"))) {
                val (config, required) = CoreRequirements.parseValidated(yaml)
                val proxy = (config["proxies"] as List<*>).filterIsInstance<Map<*, *>>().single { it["type"] == "dns" }
                assertEquals(expected, proxy[key])
                assertEquals(if (expected == null) null else proxy["name"], config[capture])
                assertEquals(if (expected == null) emptyMap() else both, required)
                assertEquals(required, CoreRequirements.read(yaml))
                assertTrue("DST-PORT,53,${proxy["name"]}" in config["rules"] as List<*>)
            }
        }
    }

    @Test fun `never widen conditional or shadowed DNS rules to Android capture`() {
        for (rules in listOf(rule.replace("53", "5353"), rule.replace("\"port\"", "\"network\":\"udp\",\"port\""),
            """{"domain":["full:private.invalid"],"outboundTag":"edge"},$rule""",
            """{"user":["private"],"outboundTag":"unknown"},$rule""", "$rule,$rule")) {
            val result = xray(""""nonIPQuery":"drop"""", rules)
            assertEquals(rules, "", result.yaml)
            assertTrue(result.report!!.issues.any { it.code == ConversionIssueCode.NATIVE_CONTRACT_REJECTED })
            assertFalse(result.report.toJson().contains("private"))
        }
    }

    @Test fun `capture must stay bound to the same static policy through overrides and restart`() {
        val settings = AppSettings()
        val valid = "$capture: service\n${native("reject")}"
        val root = ConfigGenerator.generateRuntimeConfig(valid, settings)
        assertEquals(both, CoreRequirements.forYaml(ConfigGenerator.generateRuntimeConfig(root, settings)))
        assertTrue(ConfigGenerator.profileKeyWarnings(valid).isEmpty())
        assertFalse(ProfileValidation.isValidRuntime(valid, settings.copy(proxyMode = ProxyMode.GLOBAL)))
        for (patch in listOf("rules: ['MATCH,DIRECT']", "rules: ['MATCH,DIRECT','DST-PORT,53,service']",
            "$capture: other", "$capture: null", "proxies: []", native("drop"))) {
            assertFalse(patch, ProfileValidation.isValidRuntime(valid, settings, patch))
        }
        for (bad in listOf(valid.replace(capture, "xray_dns_capture"), valid.replace(capture, capture.uppercase()),
            valid.replace("service\n", "null\n"), valid.replace("service\n", "PRIVATE\n"), valid.replace("53,", "5353,"),
            valid.replace(", $key: reject", ""), valid.replace("$key: reject", "$key: reject, udp: false"),
            "$capture: service\n$valid", "dns: {$capture: service}\n${native("drop")}")) {
            assertFalse(bad, ProfileValidation.isValid(bad))
        }
        val outboundOnly = CoreCapabilities.Report("same", mapOf(id to 1L))
        outboundOnly.require(CoreRequirements.forYaml(native("reject")))
        val ex = assertThrows(AppException::class.java) { outboundOnly.require(CoreRequirements.forYaml(root)) }
        assertEquals(AppErrorCode.CORE_CAPABILITY_MISSING, ex.code)
    }

    @Test fun `do not collapse a duplicate JSON key even without an observatory`() {
        for (settings in listOf(""""nonIPQuery":"drop","nonIPQuery":"skip"""", """"blockTypes":[1],"blockTypes":[]""")) {
            val converted = xray(settings)
            assertEquals("", converted.yaml)
            assertEquals(ConversionIssueCode.NATIVE_CONTRACT_REJECTED, converted.report?.issues?.single()?.code)
        }
    }

    @Test fun `native policy must be explicit static and unambiguous including overrides`() {
        for (mode in listOf("empty", "reject", "drop")) {
            val config = native(mode)
            assertEquals(mapOf(id to 1L), CoreRequirements.forYaml(config))
            assertTrue(ProfileValidation.isValidRuntime(config, AppSettings()))
            assertEquals(mapOf(id to 1L), CoreRequirements.read(ConfigGenerator.generateRuntimeConfig(plain, AppSettings(), overridePatch = config)))
        }
        val valid = native("drop")
        for (bad in listOf("null", "''", "PRIVATE", "skip", "Reject", "true", "1", "{}", "[empty]", "drop, $key: reject",
            "drop, type: direct", "drop, server: PRIVATE", "drop, dialer-proxy: DIRECT").map(::native) + listOf(
            valid.replace("type: dns", "type: direct"), valid.replace(key, "xray_non_ip_query"), valid.replace(key, key.uppercase()),
            "$key: reject\n$plain", "dns: {$key: drop}\n$plain", "proxy-groups: [{name: g, type: select, proxies: [DIRECT], $key: drop}]\n$plain",
            "proxy-providers: {p: {type: inline, payload: [{name: n, type: dns, $key: drop}]}}\n$plain",
            "required-capabilities: [{id: $id, revision: 2}]\n$valid"
        )) {
            assertTrue(bad, CoreRequirements.containsFeatureFields(bad))
            assertFalse(bad, ProfileValidation.isValid(bad))
            assertFalse(bad, ProfileValidation.isValidRuntime(plain, AppSettings(), bad))
            val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(bad)
            assertEquals(bad, "", result.yaml)
            assertFalse(result.report.toString().contains("PRIVATE"))
        }
    }

    @Test fun `executable must announce exact revision even when YAML does not declare it`() = runBlocking {
        val required = CoreRequirements.forYaml(native("drop"))
        val dir = Files.createTempDirectory("dns-policy").toFile()
        try {
            fun expectMissing(report: CoreCapabilities.Report) {
                try { report.require(required); fail("missing revision accepted") }
                catch (e: AppException) { assertEquals(AppErrorCode.CORE_CAPABILITY_MISSING, e.code) }
            }
            expectMissing(CoreCapabilities.Report("same", emptyMap()))
            expectMissing(CoreCapabilities.Report("same", mapOf(id to 2L)))
            CoreCapabilities.Report("same", mapOf(id to 1L)).require(required)
            System.getenv("MIHOMET_TEST_CORE")?.let { core ->
                val current = CapabilityDiscovery.discover(listOf(core, "-capabilities"))
                if (id !in current.revisions) expectMissing(current) else current.require(required)
            }
            System.getenv("MIHOMET_TEST_DNS_POLICY_CORE")?.let { core ->
                val report = CapabilityDiscovery.discover(listOf(core, "-capabilities"))
                for ((name, yaml) in listOf("empty" to native("empty"), "reject" to xray(""""nonIPQuery":"reject"""").yaml,
                    "drop" to xray(""""nonIPQuery":"drop"""").yaml, "skip" to xray(""""nonIPQuery":"skip"""").yaml)) {
                    val file = dir.resolve("dns-$name.yaml")
                    val probe = ConfigGenerator.generateProbeConfig(yaml, AppSettings())
                    report.require(CoreRequirements.forYaml(probe))
                    file.writeText(probe)
                    CapabilityDiscovery.checkConfig(listOf(core, "-t", "-d", dir.path, "-f", file.path))
                    System.getenv("MIHOMET_TEST_EVIDENCE")?.let { file.copyTo(File(it, file.name), overwrite = true) }
                }
            }
        } finally { dir.deleteRecursively() }
        Unit
    }
}
