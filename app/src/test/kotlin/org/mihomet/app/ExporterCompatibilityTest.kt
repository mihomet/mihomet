package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml
import java.io.File

/** Anonymized inputs derived from pinned public panel exporters; provenance in resources/exporters. */
@Suppress("UNCHECKED_CAST")
class ExporterCompatibilityTest {
    private fun fixture(name: String) = File("src/test/resources/exporters/$name.txt").readText()
    private fun nodes(result: ConversionOutcome) = (Yaml().load<Map<String, Any>>(result.yaml)["proxies"] as List<Map<String, Any>>)
    private fun convert(source: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
    private val snell = "snell://203.0.113.10:19708?psk=fixture-shared-secret&version=6"

    @Test fun `Remnawave VLESS encryption is preserved and not deduplicated with plain VLESS`() {
        val result = convert(fixture("remnawave-vless"))
        assertEquals(3, requireNotNull(result.report).sourceNodes)
        assertEquals(2, requireNotNull(result.report).importedNodes)
        assertEquals(0, requireNotNull(result.report).duplicateNodes)
        assertEquals(1, requireNotNull(result.report).skippedNodes)
        val nodes = nodes(result)
        assertEquals("mlkem768x25519plus.native.0rtt.KTd40o5nFAcGPcSzKzKND-ddoY1hatxJbEwXFFSowVM", nodes[0]["encryption"])
        assertFalse(nodes[1].containsKey("encryption"))
        assertTrue(ProfileValidation.isValid(result.yaml))
    }

    @Test fun `active Reality PQV cannot be discarded and diagnostics contain no source secrets`() {
        val source = fixture("remnawave-vless").lineSequence().first { "pqv=" in it }
        val result = convert(source)
        assertTrue(result.yaml.isBlank())
        assertEquals(1, requireNotNull(result.report).skippedNodes)
        assertEquals(listOf(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "lines[0].security")), requireNotNull(result.report).issues)
        val report = requireNotNull(result.report).toJson()
        listOf("fixture-mldsa", "203.0.113.10", "11111111", "KTd40").forEach { assertFalse(report.contains(it)) }
    }

    @Test fun `empty and inactive PQV do not enable Reality or discard compatible nodes`() {
        val source = fixture("remnawave-vless").lineSequence().first { "pqv=" in it }
        assertEquals(1, convert(source.replace("pqv=fixture-mldsa65-verification-key", "pqv=")).report!!.importedNodes)
        val inactive = nodes(convert(source.replace("security=reality", "security=none"))).single()
        assertFalse(inactive.containsKey("tls"))
        assertFalse(inactive.containsKey("reality-opts"))
    }

    @Test fun `VLESS encryption parameters stay exact after single percent decoding`() {
        val plain = fixture("remnawave-vless").lineSequence().first { "#Plain" in it }
        for (appearance in listOf("native", "xorpub", "random")) {
            for (rtt in listOf("0rtt", "1rtt")) {
                val encryption = "mlkem768x25519plus.$appearance.$rtt.100-111-1111.75-0-111.50-0-3333.KTd40o5nFAcGPcSzKzKND-ddoY1hatxJbEwXFFSowVM"
                val result = convert(plain.replace("encryption=none", "encryption=" + encryption.replace(".", "%2E")))
                assertEquals(encryption, nodes(result).single()["encryption"])
                assertTrue(result.warnings.isEmpty())
            }
        }
    }

    @Test fun `3x-ui Gecko sizes are mapped exactly without changing salamander`() {
        val result = convert(fixture("3x-ui-gecko"))
        val nodes = nodes(result)
        assertEquals(2, requireNotNull(result.report).importedNodes)
        assertEquals("gecko", nodes[0]["obfs"])
        assertEquals("fixture-mask", nodes[0]["obfs-password"])
        assertEquals(512, nodes[0]["obfs-min-packet-size"])
        assertEquals(1200, nodes[0]["obfs-max-packet-size"])
        assertEquals("salamander", nodes[1]["obfs"])
        assertFalse(nodes[1].containsKey("obfs-min-packet-size"))
        assertTrue(result.warnings.isEmpty())
    }

    @Test fun `malformed Gecko ranges reject only the affected node`() {
        val source = fixture("3x-ui-gecko")
        for (range in listOf("minPacketSize=512", "maxPacketSize=1200", "minPacketSize=bad&maxPacketSize=1200", "minPacketSize=1200&maxPacketSize=512", "minPacketSize=0&maxPacketSize=1200", "minPacketSize=512&maxPacketSize=2049")) {
            val result = convert(source.replace("minPacketSize=512&maxPacketSize=1200", range))
            assertEquals(range, 1, requireNotNull(result.report).importedNodes)
            assertEquals(range, 1, requireNotNull(result.report).skippedNodes)
            assertEquals("Salamander", nodes(result).single()["name"])
        }
    }

    @Test fun `pinned Snell 6 modes are preserved for clients without userkey`() {
        for (mode in listOf("default", "unshaped", "unsafe-raw")) {
            val result = convert("$snell&mode=$mode#Snell")
            assertEquals(6, nodes(result).single()["version"])
            assertEquals(mode, nodes(result).single()["mode"])
            assertTrue(result.warnings.isEmpty())
        }
    }

    @Test fun `Hiddify Snell 6 userkey is an explicit unsupported requirement on the pinned core`() {
        val result = convert(fixture("hiddify-snell"))
        assertEquals(1, requireNotNull(result.report).importedNodes)
        assertEquals(1, requireNotNull(result.report).skippedNodes)
        assertEquals(listOf(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "lines[0].security")), requireNotNull(result.report).issues)
    }

    @Test fun `invalid Snell 6 settings and version do not silently become default`() {
        for (source in listOf("$snell&mode=unknown", "$snell&obfs=tls", "$snell&obfs=http", snell.replace("fixture-shared-secret", "short"), snell.replace("version=6", "version=7"), snell.replace("version=6", "version=4") + "&mode=unshaped")) {
            assertTrue(source, convert(source).yaml.isBlank())
        }
    }

    @Test fun `Snell default version follows native default and does not request unsupported UDP`() {
        val result = convert(snell.replace("&version=6", ""))
        assertEquals(false, nodes(result).single()["udp"])
    }

    @Test fun `native Snell 6 is unchanged but unsupported userkey cannot pretend to work`() {
        val source = "proxies: [{name: s, type: snell, server: 203.0.113.10, port: 19708, psk: fixture-shared-secret, version: 6, mode: default, udp: true}]"
        assertEquals(source, convert(source).yaml)
        assertTrue(ProfileValidation.isValid(source))
        assertFalse(ProfileValidation.isValid(source.replace("mode: default", "mode: default, userkey: fixture-user")))
        assertFalse(ProfileValidation.isValid(source.replace("fixture-shared-secret", "short")))
    }
    @Test fun `Hysteria2 explicit non TLS security is not silently rewritten`() {
        val source = fixture("3x-ui-gecko").lineSequence().first()
        val result = convert(source.replace("security=tls", "security=none"))
        assertTrue(result.yaml.isBlank())
        assertEquals(ConversionIssueCode.UNSUPPORTED_TRANSPORT, requireNotNull(result.report).issues.single().code)
    }

    @Test fun `Snell 6 PSK limits count UTF8 bytes rather than characters`() {
        for (key in listOf("a".repeat(12), "a".repeat(255), "ё".repeat(6))) {
            assertEquals(1, requireNotNull(convert(snell.replace("fixture-shared-secret", key)).report).importedNodes)
        }
        for (key in listOf("a".repeat(11), "a".repeat(256), "ё".repeat(128))) {
            assertEquals(1, requireNotNull(convert(snell.replace("fixture-shared-secret", key)).report).skippedNodes)
        }
    }

    @Test fun `malformed VLESS encryption never poisons compatible siblings in URI JSON or native input`() {
        val key = "KTd40o5nFAcGPcSzKzKND-ddoY1hatxJbEwXFFSowVM"
        val prefix = "mlkem768x25519plus.native.0rtt"
        val good = "vless://11111111-2222-4333-8444-555555555555@203.0.113.10:443#Good"
        val invalid = listOf("unknown", "$prefix.bad-key", "$prefix.${"_".repeat(43)}=", "$prefix.100-1-2.$key", "$prefix.100-35-65554.$key", "$prefix.100-35-111.negative.$key", "mlkem768x25519plus.native.2rtt.$key")
        for (encryption in invalid) {
            val uri = "$good\n" + good.replace("#Good", "?encryption=$encryption#Bad")
            val native = "proxies: [{name: Good, type: vless, server: 203.0.113.10, port: 443, uuid: 11111111-2222-4333-8444-555555555555}, {name: Bad, type: vless, server: 203.0.113.10, port: 443, uuid: 11111111-2222-4333-8444-555555555555, encryption: '$encryption'}]"
            val json = """{"outbounds":[{"tag":"Good","protocol":"vless","settings":{"address":"203.0.113.10","port":443,"id":"11111111-2222-4333-8444-555555555555"}}, {"tag":"Bad","protocol":"vless","settings":{"address":"203.0.113.10","port":443,"id":"11111111-2222-4333-8444-555555555555","encryption":"$encryption"}}]}"""
            for (source in listOf(uri, native, json)) {
                val result = convert(source)
                assertEquals(encryption, 1, requireNotNull(result.report).importedNodes)
                assertEquals(encryption, 1, requireNotNull(result.report).skippedNodes)
                assertEquals("Good", nodes(result).single()["name"])
                assertTrue(ProfileValidation.isValid(result.yaml))
            }
        }
    }

}
