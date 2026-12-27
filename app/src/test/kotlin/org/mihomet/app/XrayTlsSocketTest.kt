package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.UniversalConfigConverter
import org.yaml.snakeyaml.Yaml

@Suppress("UNCHECKED_CAST")
class XrayTlsSocketTest {
    private val pin = "ab".repeat(32)
    private fun convert(tls: String = "", sockopt: String = "", protocol: String = "vless", network: String = "tcp", extra: String = "") =
        UniversalConfigConverter.convertToMihomoYamlWithOutcome("""{"outbounds":[{"tag":"fixture","protocol":"$protocol",
          "settings":{"address":"fixture.invalid","port":443,"id":"11111111-2222-4333-8444-555555555555","password":"fixture-password"},
          "streamSettings":{"network":"$network","security":"tls","tlsSettings":{$tls},"sockopt":{$sockopt}$extra}}]}""")
    private fun proxies(yaml: String) = (Yaml().load<Map<String, Any>>(yaml)["proxies"] as List<Map<String, Any>>)

    @Test fun `single certificate pin and verification name preserve distinct TLS identities`() {
        for (protocol in listOf("vless", "vmess", "trojan", "http", "socks")) {
            val result = convert(""""serverName":"fixture.invalid","fingerprint":"chrome","pinnedPeerCertSha256":"${pin.chunked(2).joinToString(":")}","verifyPeerCertByName":"certificate.fixture.invalid"""", protocol = protocol)
            val proxy = proxies(result.yaml).single()
            assertEquals(protocol, pin, proxy["fingerprint"])
            assertEquals(protocol, "certificate.fixture.invalid", proxy["name-cert-verify"])
            if (protocol in listOf("vless", "vmess", "trojan")) assertEquals("chrome", proxy["client-fingerprint"])
            assertFalse(result.report!!.issues.any { it.path.endsWith(".pinnedPeerCertSha256") || it.path.endsWith(".verifyPeerCertByName") })
        }
    }

    @Test fun `multiple or malformed certificate requirements never weaken verification`() {
        for (tls in listOf(""""pinnedPeerCertSha256":"$pin,${"cd".repeat(32)}"""", """"pinnedPeerCertSha256":"invalid"""",
            """"verifyPeerCertByName":"one.invalid,two.invalid"""", """"pinnedPeerCertSha256":true""")) {
            assertEquals(tls, 0, convert(tls).report!!.importedNodes)
        }
    }

    @Test fun `socket booleans and positive fast open queue map without hiding other losses`() {
        for (tfo in listOf("true", "256", "1")) {
            val result = convert(sockopt = """"tcpFastOpen":$tfo,"tcpMptcp":true,"tcpKeepAliveIdle":45""")
            val proxy = proxies(result.yaml).single()
            assertEquals(true, proxy["tfo"])
            assertEquals(true, proxy["mptcp"])
            assertEquals(!BuildConfig.XRAY_KEEP_ALIVE, result.report!!.issues.any { it.path.endsWith(".tcpKeepAliveIdle") })
            assertFalse(result.report!!.issues.any { it.path.endsWith(".tcpFastOpen") || it.path.endsWith(".tcpMptcp") })
        }
        for (tfo in listOf("false", "-1")) assertEquals(false, proxies(convert(sockopt = """"tcpFastOpen":$tfo,"tcpMptcp":false""").yaml).single()["tfo"])
        assertNull(proxies(convert(sockopt = """"tcpFastOpen":0""").yaml).single()["tfo"])
    }

    @Test fun `malformed socket values are reported instead of coerced from strings`() {
        val result = convert(sockopt = """"tcpFastOpen":"true","tcpMptcp":"true"""")
        val proxy = proxies(result.yaml).single()
        assertNull(proxy["tfo"])
        assertNull(proxy["mptcp"])
        assertEquals(2, result.report!!.issues.count { it.path.contains(".sockopt.") })
    }

    @Test fun `independent XHTTP download verification resets inherited upload requirements`() {
        val extra = """, "xhttpSettings":{"path":"/upload","extra":{"downloadSettings":{"address":"download.fixture.invalid","port":443,
            "network":"xhttp","security":"tls","tlsSettings":{"serverName":"download.fixture.invalid"},"xhttpSettings":{"path":"/download"}}}}"""
        val result = convert(""""pinnedPeerCertSha256":"$pin","verifyPeerCertByName":"upload.fixture.invalid"""", network = "xhttp", extra = extra)
        val download = ((proxies(result.yaml).single()["xhttp-opts"] as Map<*, *>)["download-settings"] as Map<*, *>)
        assertEquals("", download["fingerprint"])
        assertEquals("", download["name-cert-verify"])
        val pinned = extra.replace("\"serverName\":\"download.fixture.invalid\"", "\"pinnedPeerCertSha256\":\"$pin\",\"verifyPeerCertByName\":\"certificate.fixture.invalid\"")
        val mapped = ((proxies(convert(network = "xhttp", extra = pinned).yaml).single()["xhttp-opts"] as Map<*, *>)["download-settings"] as Map<*, *>)
        assertEquals(pin, mapped["fingerprint"])
        assertEquals("certificate.fixture.invalid", mapped["name-cert-verify"])
    }

    @Test fun `TCP timers are scoped and invalid settings stay visible`() {
        for (protocol in listOf("vless", "trojan")) {
            for ((fields, timers) in listOf(
                """"tcpKeepAliveIdle":30,"tcpKeepAliveInterval":10""" to "30:10",
                """"tcpKeepAliveInterval":10""" to "0:10", """"tcpKeepAliveIdle":-1""" to "-1:0"
            )) {
                val result = convert(sockopt = fields, protocol = protocol, network = "grpc")
                assertEquals(if (BuildConfig.XRAY_KEEP_ALIVE) timers else null, proxies(result.yaml).single()["xray-keep-alive"])
                assertEquals(BuildConfig.XRAY_KEEP_ALIVE, result.yaml.contains("mihomet.tcp.xray-keep-alive"))
            }
        }
        for (fields in listOf(""""tcpKeepAliveIdle":1,"tcpKeepAliveInterval":-1""",
            """"tcpKeepAliveIdle":32768""", """"tcpKeepAliveIdle":"5" """, """"tcpKeepAliveIdle":true""")) {
            val result = convert(sockopt = fields)
            assertFalse(result.yaml.contains("xray-keep-alive"))
            assertTrue(result.report!!.issues.any { it.path.endsWith(".tcpKeepAliveIdle") })
        }
    }

    @Test fun `real Remnawave matrix preserves eleven nodes and rejects unsupported multiple pins`() {
        val input = javaClass.getResource("/xray-public/remnawave-matrix.jsonc")!!.readText()
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        assertEquals(12, result.report!!.sourceNodes)
        assertEquals(11, result.report!!.importedNodes)
        assertEquals(1, result.report!!.skippedNodes)
        val proxies = proxies(result.yaml).associateBy { it["name"] }
        assertEquals(pin, proxies.getValue("vless-pin")["fingerprint"])
        assertEquals("certificate.fixture.invalid", proxies.getValue("vless-name")["name-cert-verify"])
        for (name in listOf("vless-tcp", "trojan-tls")) {
            assertEquals(true, proxies.getValue(name)["tfo"])
            assertEquals(true, proxies.getValue(name)["mptcp"])
        }
        assertFalse(proxies.containsKey("vless-multipin"))
        assertEquals(!BuildConfig.XRAY_KEEP_ALIVE, result.report!!.issues.any { it.path.endsWith(".tcpKeepAliveIdle") })
    }
}
