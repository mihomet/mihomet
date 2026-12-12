package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.capabilities.*
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.subs.ProfileValidation
import java.util.Base64

class RealityCapabilityTest {
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(1952) { (it % 251).toByte() })
    private val xkey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
    @Test fun `URI JSON native retain verification and reject unsupported websocket`() {
        val uri = "vless://11111111-2222-4333-8444-555555555555@127.0.0.1:443?security=reality&pbk=$xkey&sid=ab12&pqv=$key&type=tcp#synthetic"
        val json = """{"outbounds":[{"tag":"node","protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"11111111-2222-4333-8444-555555555555","encryption":"none"}]}]},"streamSettings":{"network":"tcp","security":"reality","realitySettings":{"publicKey":"$xkey","shortId":"ab12","mldsa65Verify":"$key"}}}]}"""
        for (source in listOf(uri, json)) {
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            assertTrue("source=${source.take(24)} format=${outcome.format} warnings=${outcome.warnings} yaml=${outcome.yaml}", outcome.yaml.contains("mldsa65-verify"))
            assertTrue(ProfileValidation.isValid(outcome.yaml))
            assertEquals(1L, CoreRequirements.forYaml(outcome.yaml)[CoreCapabilities.REALITY])
            val bad = source.replace("type=tcp", "type=ws").replace("\"network\":\"tcp\"", "\"network\":\"ws\"")
            assertTrue(UniversalConfigConverter.convertToMihomoYamlWithOutcome(bad).yaml.isBlank())
            val invalid = outcome.yaml.replace(key, "PRIVATE")
            assertFalse(ProfileValidation.isValid(invalid))
        }
    }
    @Test fun `actual stage7 admits URI JSON verification and old core is refused by discovery`() = kotlinx.coroutines.runBlocking {
        val dir = System.getenv("MIHOMET_TEST_BINARIES") ?: return@runBlocking
        val source = "vless://11111111-2222-4333-8444-555555555555@127.0.0.1:443?security=reality&pbk=$xkey&sid=ab12&pqv=$key&type=tcp"
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        assertTrue("format=${outcome.format} warnings=${outcome.warnings} yaml=${outcome.yaml}", outcome.yaml.contains("mldsa65-verify"))
        val requirements = CoreRequirements.forYaml(outcome.yaml)
        for (name in listOf("stage7-linux-amd64", "stock-control-linux-amd64")) {
            val admission = runCatching { CapabilityDiscovery.discover(listOf(java.io.File(dir, name).path, "-capabilities")).require(requirements) }
            assertEquals(name == "stage7-linux-amd64", admission.isSuccess)
        }
        val work = java.nio.file.Files.createTempDirectory("reality-capability").toFile()
        try {
            val config = java.io.File(work, "config.yaml").apply { writeText(outcome.yaml + "\ndns: {enable: false}\nprofile: {store-selected: false}\n") }
            val process = ProcessBuilder(java.io.File(dir, "stage7-linux-amd64").path, "-t", "-d", work.path, "-f", config.path).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(log, 0, process.exitValue())
        } finally { work.deleteRecursively() }
    }

    @Test fun `verification marker is allowed only in direct reality options of an outbound`() {
        val public = "public-key: $xkey"
        val feature = "mldsa65-verify: $key"
        val valid = "proxies: [{name: node, type: vless, server: 127.0.0.1, port: 443, uuid: 11111111-2222-4333-8444-555555555555, encryption: none, tls: true, network: tcp, reality-opts: {$public, short-id: '', $feature}}]\nrules: ['MATCH,DIRECT']"
        assertEquals(1L, CoreRequirements.forYaml(valid)[CoreCapabilities.REALITY])
        assertTrue(ProfileValidation.isValid(valid))

        val misplaced = listOf(
            "proxies: [{name: node, type: vless, network: tcp, $feature, reality-opts: {$public, short-id: ''}}]\nrules: ['MATCH,DIRECT']",
            "proxies: [{name: node, type: vless, network: tcp, reality-opts: {$public, short-id: '', metadata: {$feature}}}]\nrules: ['MATCH,DIRECT']",
            "proxies: [{name: node, type: vless, tls: false, network: tcp, reality-opts: {$public, short-id: '', $feature}}]\nrules: ['MATCH,DIRECT']",
            "metadata: {type: vless, network: tcp, reality-opts: {$public, short-id: '', $feature}}\nrules: ['MATCH,DIRECT']",
            "proxy-groups: [{name: fake, type: select, reality-opts: {$public, short-id: '', $feature}, proxies: [DIRECT]}]\nrules: ['MATCH,DIRECT']"
        )
        misplaced.forEach { yaml ->
            assertFalse(ProfileValidation.isValid(yaml))
            try {
                CoreRequirements.forYaml(yaml)
                fail("misplaced verification marker must be refused")
            } catch (_: org.mihomet.app.core.AppException) { }
        }
    }

}
