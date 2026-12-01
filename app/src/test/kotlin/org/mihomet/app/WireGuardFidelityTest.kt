package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.yaml.snakeyaml.Yaml

@Suppress("UNCHECKED_CAST")
class WireGuardFidelityTest {
    private val conf = """
        [Interface]
        PrivateKey = fixture-key
        Address = 10.0.0.2/32, fd00::2/128
        Jc = 4
        H1 = 12345
        [Peer]
        PublicKey = first-public
        PresharedKey = first-psk
        Endpoint = 192.0.2.1:51820
        AllowedIPs = 192.0.2.0/24
        PersistentKeepalive = 25
        [Peer]
        PublicKey = second-public
        Endpoint = [2001:db8::1]:51821
        AllowedIPs = ::/0
        PersistentKeepalive = 25
    """.trimIndent()
    private fun node(outcome: ConversionOutcome) = (Yaml().load<Map<String, Any>>(outcome.yaml)["proxies"] as List<Map<String, Any>>).single()

    @Test fun `all peers IPv6 PSK allowed IPs keepalive and AWG settings survive`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(conf)
        val proxy = node(result)
        val peers = proxy["peers"] as List<Map<String, Any>>
        assertEquals(2, peers.size)
        assertEquals("10.0.0.2", proxy["ip"])
        assertEquals("fd00::2", proxy["ipv6"])
        assertEquals("first-psk", peers[0]["pre-shared-key"])
        assertEquals("2001:db8::1", peers[1]["server"])
        assertEquals(listOf("::/0"), peers[1]["allowed-ips"])
        assertEquals(25, proxy["persistent-keepalive"])
        assertEquals(mapOf("jc" to 4, "h1" to "12345"), proxy["amnezia-wg-option"])
        assertTrue(result.warnings.isEmpty())
    }

    @Test fun `invalid peer is isolated with a safe index reason`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(conf.replace("[2001:db8::1]:51821", "[2001:db8::1]:oops"))
        assertEquals(1, (node(result)["peers"] as List<*>).size)
        assertEquals(listOf(ConversionIssue(ConversionIssueCode.INVALID_NODE, "peers[1]")), result.report!!.issues)
        assertFalse(result.report!!.toJson().contains("first-psk"))
    }

    @Test fun `different keepalive intervals cannot silently use the first peers value`() {
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(conf.replace("second-public", "second-public").replace("::/0\nPersistentKeepalive = 25", "::/0\nPersistentKeepalive = 10"))
        assertEquals(0, result.report!!.importedNodes)
        assertTrue(result.warnings.isNotEmpty())
    }
}
