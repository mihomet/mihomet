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
    private val uri = "vless://11111111-2222-4333-8444-555555555555@127.0.0.1:443?security=reality&pbk=$xkey&sid=ab12&pqv=$key&type=tcp#synthetic"
    private val json = """{"outbounds":[{"tag":"node","protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"11111111-2222-4333-8444-555555555555","encryption":"none"}]}]},"streamSettings":{"network":"tcp","security":"reality","realitySettings":{"publicKey":"$xkey","shortId":"ab12","mldsa65Verify":"$key"}}}]}"""

    private val download = json.replace(
        "\"network\":\"tcp\"",
        """"network":"xhttp","xhttpSettings":{"mode":"stream-up","extra":{"downloadSettings":{"network":"xhttp","address":"127.0.0.1","port":8443,"security":"reality","realitySettings":{"publicKey":"$xkey","shortId":"ab12","mldsa65Verify":"$key"}}}}"""
    ).replace(",\"mldsa65Verify\":\"$key\"}}}]", "}}}]")

    @Test fun `Xray password takes precedence independently on upload and XHTTP download`() {
        val other = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
        val preferred = """"password":"$other","publicKey":"$xkey""""
        val original = """"publicKey":"$xkey""""
        fun proxy(source: String): Map<*, *> {
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            assertTrue(ProfileValidation.isValid(outcome.yaml))
            val root = org.mihomet.app.core.config.ConverterSupport.newYaml().load<Map<*, *>>(outcome.yaml)
            return (root["proxies"] as List<*>).single() as Map<*, *>
        }
        fun publicKey(stream: Map<*, *>) = (stream["reality-opts"] as Map<*, *>)["public-key"]
        val split = proxy(download.replaceFirst(original, preferred))
        assertEquals(xkey, publicKey(split))
        assertEquals(other, publicKey((split["xhttp-opts"] as Map<*, *>)["download-settings"] as Map<*, *>))
        assertEquals(other, publicKey(proxy(json.replace(original, preferred))))
        assertEquals(other, publicKey(proxy(json.replace(original, preferred.replace(xkey, "stale")))))
        for (empty in listOf("\"\"", "null")) {
            assertEquals(xkey, publicKey(proxy(json.replace(original, """"password":$empty,$original"""))))
        }
    }

    @Test fun `invalid active Xray password never falls back to a valid legacy key`() {
        for (value in listOf("\"PRIVATE\"", "\" \"", "true", "[]", "{}")) {
            assertRefused(listOf(json, download).map {
                it.replaceFirst("\"publicKey\":", """"password":$value,"publicKey":""")
            })
        }
    }

    @Test fun `VLESS XHTTP preserves the independent verified download stream only in its active position`() {
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(download)
        assertTrue(outcome.warnings.toString(), ProfileValidation.isValid(outcome.yaml))
        val root = org.mihomet.app.core.config.ConverterSupport.newYaml().load<Map<*, *>>(outcome.yaml)
        val proxy = (root["proxies"] as List<*>).single() as Map<*, *>
        val stream = (proxy["xhttp-opts"] as Map<*, *>)["download-settings"] as Map<*, *>
        assertEquals(key, (stream["reality-opts"] as Map<*, *>)["mldsa65-verify"])
        assertFalse("mldsa65-verify" in proxy["reality-opts"] as Map<*, *>)
        assertEquals(mapOf(CoreCapabilities.REALITY to 1L), CoreRequirements.forYaml(outcome.yaml))
        assertRefused(listOf(
            download.replace("stream-up", "stream-one"), download.replace(key, " "), download.replace(key, "PRIVATE")
        ))
        for (bad in listOf(outcome.yaml.replace("network: xhttp", "network: tcp"),
            outcome.yaml.replace("tls: true", "tls: false"), outcome.yaml.replace("type: vless", "type: vmess"))) {
            assertFalse(ProfileValidation.isValid(bad))
        }
    }

    @Test fun `an active URI proof cannot be discarded or replaced by another query parameter`() {
        val invalid = listOf(
            uri.replace("pqv=$key", "pqv=$key&pqv="),
            uri.replace("pqv=$key", "pqv=%20"),
            uri.replace("pqv=$key", "pqv=PRIVATE&%70qv=$key"),
            uri.replace("security=reality", "security=reality&security=none"),
            uri.replace("sid=ab12", "sid=ab12&sid=cd34")
        )
        assertRefused(invalid)
    }

    @Test fun `Xray verification is strict without an observatory and cannot fall through to ordinary TLS`() {
        val invalid = listOf(
            json.replace("\"$key\"", "{}"),
            json.replace("\"mldsa65Verify\"", "\"mldsa65Verify\":\"$key\",\"mldsa65Verify\"").replace("\"$key\"}", "\"\"}"),
            json.replace(key, " "),
            json.replace("\"$key\"", "3"),
            json.replace("\"mldsa65Verify\"", "\"mldsa65Verify\":\"PRIVATE\",\"mldsa65Verif\\u0079\""),
            json.replace("\"streamSettings\":", "\"streamSettings\":{\"security\":\"tls\"},\"streamSettings\":")
        )
        assertRefused(invalid)
    }

    @Test fun `empty verification stays optional and inactive verification is reported without its value`() {
        val unset = UniversalConfigConverter.convertToMihomoYamlWithOutcome(json.replace("\"$key\"", "null"))
        assertTrue(ProfileValidation.isValid(unset.yaml))
        assertTrue(CoreRequirements.forYaml(unset.yaml).isEmpty())
        for (source in listOf(uri, json)) {
            val legacy = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source.replace(key, ""))
            assertTrue(ProfileValidation.isValid(legacy.yaml))
            assertTrue(CoreRequirements.forYaml(legacy.yaml).isEmpty())
            val inactive = UniversalConfigConverter.convertToMihomoYamlWithOutcome(
                source.replace("security=reality", "security=none").replace("\"reality\"", "\"none\"")
            )
            assertTrue(ProfileValidation.isValid(inactive.yaml))
            assertTrue(CoreRequirements.forYaml(inactive.yaml).isEmpty())
            assertTrue(requireNotNull(inactive.report).issues.any { it.code == org.mihomet.app.core.config.ConversionIssueCode.UNSUPPORTED_FIELD })
            assertFalse(inactive.warnings.toString().contains(key))
        }
    }

    private fun assertRefused(inputs: List<String>) {
        val admitted = inputs.mapIndexedNotNull { index, source ->
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            assertFalse(outcome.warnings.toString().contains("PRIVATE"))
            assertFalse(outcome.warnings.toString().contains(key))
            index.takeIf { outcome.yaml.isNotEmpty() || outcome.warnings.isEmpty() }
        }
        assertEquals("admitted input indexes", emptyList<Int>(), admitted)
    }

    @Test fun `URI JSON native retain verification and reject unsupported websocket`() {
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
        val work = java.nio.file.Files.createTempDirectory("reality-capability").toFile()
        try {
            for ((kind, source) in mapOf("uri" to uri, "json" to json, "download" to download)) {
                val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
                val requirements = CoreRequirements.forYaml(outcome.yaml)
                assertEquals(mapOf(CoreCapabilities.REALITY to 1L), requirements)
                for (name in listOf("stage7-linux-amd64", "stock-control-linux-amd64")) {
                    val command = listOf(java.io.File(dir, name).path, "-capabilities")
                    val admission = runCatching { CapabilityDiscovery.discover(command).require(requirements) }
                    assertEquals(name == "stage7-linux-amd64", admission.isSuccess)
                }
                val config = java.io.File(work, "$kind.yaml").apply {
                    writeText(outcome.yaml + "\ndns: {enable: false}\nprofile: {store-selected: false}\n")
                }
                CapabilityDiscovery.checkConfig(listOf(java.io.File(dir, "stage7-linux-amd64").path, "-t", "-d", work.path, "-f", config.path))
                System.getenv("MIHOMET_TEST_EVIDENCE")?.let { output ->
                    config.copyTo(java.io.File(output, "reality-$kind.yaml"), overwrite = true)
                }
            }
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
