package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml
import java.util.Base64

class ConverterFidelityTest {
    private fun convert(input: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
    @Suppress("UNCHECKED_CAST")
    private fun nodes(outcome: ConversionOutcome): List<Map<String, Any>> =
        (Yaml().load<Map<String, Any>>(outcome.yaml)?.get("proxies") as? List<Map<String, Any>>).orEmpty()

    @Test fun `different connections with the same label survive with deterministic names`() {
        val input = "vless://first@one.invalid:443#Same\nvless://second@two.invalid:443#Same"
        val result = convert(input)
        assertEquals(listOf("Same", "Same (2)"), nodes(result).map { it["name"] })
        assertEquals(listOf("first", "second"), nodes(result).map { it["uuid"] })
        assertEquals(2, result.report!!.sourceNodes)
        assertEquals(0, result.report!!.duplicateNodes)
        assertEquals(result, convert(input))
        assertTrue(ProfileValidation.isValid(result.yaml))
    }

    @Test fun `exact duplicates are counted without merging different TLS options`() {
        val input = "vless://first@one.invalid:443?security=tls&sni=one.invalid#AUTO"
        val result = convert("$input\n$input\n${input.replace("sni=one.invalid", "sni=two.invalid")}")
        assertEquals(3, result.report!!.sourceNodes)
        assertEquals(2, result.report!!.importedNodes)
        assertEquals(1, result.report!!.duplicateNodes)
        assertEquals(listOf("AUTO", "AUTO (2)"), nodes(result).map { it["name"] })
    }

    @Test fun `unknown first URI does not hide compatible siblings or leak credentials`() {
        val result = convert("unknown://private-token@secret.invalid\nvless://u@node.invalid:443#OK")
        assertEquals("uri-list", result.format)
        assertEquals(2, result.report!!.sourceNodes)
        assertEquals(1, result.report!!.skippedNodes)
        assertEquals(1, nodes(result).size)
        val diagnostics = result.report!!.toJson() + result.warnings.joinToString { it.toStableKey() }
        assertFalse(diagnostics.contains("private-token"))
        assertFalse(diagnostics.contains("secret.invalid"))
        assertEquals(listOf(ConversionIssue(ConversionIssueCode.INVALID_NODE, "lines[0].scheme")), result.report!!.issues)
    }

    @Test fun `comments and panel display pseudo links are not nodes`() {
        val result = convert("# note\n\ntrojan://info--2026.12.31.time:1\nvless://u@node.invalid:443")
        assertEquals(1, result.report!!.sourceNodes)
        assertTrue(result.warnings.isEmpty())
    }

    @Test fun `Trojan WS preserves security transport and encoded components once`() {
        val result = convert("trojan://p%40ss%3A%2B%252F@node.invalid:443?security=tls&type=ws&path=%2Fsocket%252F+&host=front.invalid&alpn=h2,http%2F1.1&fp=firefox#A+B")
        val node = nodes(result).single()
        assertEquals("p@ss:+%2F", node["password"])
        assertEquals("ws", node["network"])
        assertEquals("node.invalid", node["sni"])
        assertEquals("A+B", node["name"])
        assertEquals(mapOf("path" to "/socket%2F+", "headers" to mapOf("Host" to "front.invalid")), node["ws-opts"])
        assertEquals(listOf("h2", "http/1.1"), node["alpn"])
        assertEquals("firefox", node["client-fingerprint"])
    }

    @Test fun `malformed explicit ports are never replaced with defaults`() {
        for (port in listOf(":abc", ":", ":0", ":65536", ":-1")) {
            val result = convert("trojan://password@node.invalid$port")
            assertEquals(port, 0, result.report!!.importedNodes)
            assertEquals(port, 1, result.report!!.skippedNodes)
            assertFalse(ProfileValidation.isValid(result.yaml))
        }
        assertEquals(443, nodes(convert("trojan://password@[::1]")).single()["port"])
    }

    @Test fun `base64url padding BOM and CRLF preserve the same nodes`() {
        val input = "\uFEFF#comment\r\nunknown://private\r\nvless://u@[2001:db8::1]:8443#Node"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(input.toByteArray())
        val result = convert("\uFEFF$encoded\r\n")
        assertEquals("2001:db8::1", nodes(result).single()["server"])
        assertEquals(2, result.report!!.sourceNodes)
    }

    @Test fun `unsupported transport plugin and plaintext Trojan cannot be silently weakened`() {
        for (input in listOf("trojan://password@n.invalid:443?security=none", "vless://u@n.invalid:443?type=quic", "ss://YWVzLTI1Ni1nY206cA==@n.invalid:443?plugin=unknown-plugin")) {
            val result = convert(input)
            assertEquals(0, result.report!!.importedNodes)
            assertEquals(1, result.report!!.skippedNodes)
            assertTrue(result.warnings.isNotEmpty())
        }
    }

    @Test fun `SS credentials preserve colon plus and percent literals`() {
        val user = Base64.getUrlEncoder().withoutPadding().encodeToString("aes-256-gcm:p:a+%2F".toByteArray())
        assertEquals("p:a+%2F", nodes(convert("ss://$user@ss.invalid:8388")).single()["password"])
        assertEquals("p+a:%2F", nodes(convert("ss://aes-256-gcm:p+a%3A%252F@ss.invalid:8388")).single()["password"])
    }

    @Test fun `SSH query key is decoded exactly once`() {
        val node = nodes(convert("ssh://user:p%252B+@ssh.invalid:22?private_key=key%252F+&hk=host%252B")).single()
        assertEquals("p%2B+", node["password"])
        assertEquals("key%2F+", node["private-key"])
        assertEquals(listOf("host%2B"), node["host-key"])
    }

    @Test fun `generic and legacy warnings round trip and reports remain backwards compatible`() {
        val issue = ConversionIssue(ConversionIssueCode.INVALID_NODE, "lines[1]")
        for (warning in listOf(ConversionWarning.ConversionLoss(issue), ConversionWarning.XrayLoss(issue))) {
            assertEquals(warning, ConversionWarning.fromStableKey(warning.toStableKey()))
            assertTrue(WarningLocalizer.resolve(warning).first != 0)
        }
        assertEquals(ConversionReport(format = "uri-list"), ConversionReport.fromJson("""{"format":"uri-list"}"""))
    }
    @Test fun `unknown options are reported without source keys and unusable SS2022 is isolated`() {
        val result = convert("vless://u@n.invalid:443?private-token-field=secret\nss://2022-blake3-aes-256-gcm:c2hvcnQ=@n.invalid:443")
        assertEquals(1, result.report!!.importedNodes)
        assertEquals(1, result.report!!.skippedNodes)
        assertTrue(result.report!!.issues.any { it.path == "lines[0].options" })
        assertFalse(result.report!!.toJson().contains("private-token-field"))
        assertFalse(result.report!!.toJson().contains("secret"))
    }

    @Test fun `Xray URI certificate pins and verification names retain native semantics`() {
        val pin = "12".repeat(32)
        val result = convert("vless://u@node.invalid:443?security=tls&pcs=$pin&vcn=cert.invalid")
        assertEquals(pin, nodes(result).single()["fingerprint"])
        assertEquals("cert.invalid", nodes(result).single()["name-cert-verify"])
        assertTrue(result.warnings.isEmpty())
        assertEquals(0, convert("vless://u@node.invalid:443?security=tls&pcs=bad-pin").report!!.importedNodes)
    }

    @Test fun `VMess TCP HTTP camouflage sets the actual native HTTP transport`() {
        val json = """{"add":"node.invalid","port":80,"id":"u","net":"tcp","type":"http","host":"front.invalid","path":"/camouflage"}"""
        val source = "vmess://" + Base64.getEncoder().encodeToString(json.toByteArray())
        val proxy = nodes(convert(source)).single()
        assertEquals("http", proxy["network"])
        assertEquals(mapOf("path" to listOf("/camouflage"), "headers" to mapOf("Host" to listOf("front.invalid"))), proxy["http-opts"])
    }
    @Test fun `malformed Reality requirements reject only the affected sibling`() {
        for (requirements in listOf("pbk=short&sid=ab", "pbk=${"A".repeat(43)}&sid=odd")) {
            val result = convert("vless://u@node.invalid:443?security=reality&$requirements\nvless://u@other.invalid:443")
            assertEquals(1, result.report!!.importedNodes)
            assertEquals(1, result.report!!.skippedNodes)
        }
    }

    @Test fun `VMess unsupported TLS requirements cannot disappear during primitive flattening`() {
        for (options in listOf("\"tlsSettings\":{\"ca\":\"private-ca\"}", "\"certificate_public_key_sha256\":[\"private-pin\"]", "\"security\":\"reality\"")) {
            val json = """{"add":"node.invalid","port":443,"id":"u","tls":"tls",$options}"""
            val result = convert("vmess://" + Base64.getEncoder().encodeToString(json.toByteArray()))
            assertEquals(0, result.report!!.importedNodes)
            assertFalse(result.report!!.toJson().contains("private-"))
        }
        val json = """{"add":"node.invalid","port":443,"id":"u","panel-token":"private-token"}"""
        val result = convert("vmess://" + Base64.getEncoder().encodeToString(json.toByteArray()))
        assertEquals(1, result.report!!.importedNodes)
        assertEquals("lines[0].options", result.report!!.issues.single().path)
        assertFalse(result.report!!.toJson().contains("private-token"))
    }

    @Test fun `WG extra addresses are reported and AWG option case is preserved semantically`() {
        val result = convert("awg://node.invalid:51820?PK=private&PEER_PK=public&LOCAL_ADDRESS=10.0.0.2/32,10.0.0.3/32&Jc=4&H1=12345&S3=7")
        assertEquals(mapOf("jc" to 4, "h1" to "12345", "s3" to 7), nodes(result).single()["amnezia-wg-option"])
        assertEquals("10.0.0.2", nodes(result).single()["ip"])
        assertEquals("lines[0].local_address", result.report!!.issues.single().path)
    }

}
