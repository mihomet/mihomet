package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConversionIssue
import org.mihomet.app.core.config.ConversionIssueCode
import org.mihomet.app.core.config.ConversionReport
import org.mihomet.app.core.config.ConversionWarning
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml
import java.util.Base64

@Suppress("UNCHECKED_CAST")
class WireGuardConfCompatibilityTest {
    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResource("/wireguard/$name.conf")).readText()

    private fun convert(source: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)

    private fun node(yaml: String): Map<String, Any> =
        (Yaml().load<Map<String, Any>>(yaml)["proxies"] as List<Map<String, Any>>).single()

    private fun peers(proxy: Map<String, Any>) = proxy["peers"] as List<Map<String, Any>>

    @Test
    fun `WG and AWG files with disabled keepalive pass both import and runtime validation`() {
        for (name in listOf("wg-quick-off", "amneziawg-multi-peer")) {
            val source = fixture(name)
            val expected = node(convert(source).yaml)
            val inputs = listOf(source, "\uFEFF" + source.replace("\n", "\r\n"),
                Base64.getEncoder().encodeToString(source.toByteArray(Charsets.UTF_8)))
            for (input in inputs) {
                val outcome = convert(input)
                assertEquals(name, "wireguard", outcome.format)
                assertEquals(name, ConversionReport("wireguard", 1, 1), outcome.report)
                assertTrue(name, outcome.warnings.isEmpty())
                assertTrue(name, ProfileValidation.isValid(outcome.yaml))
                assertEquals(name, expected, node(outcome.yaml))
                assertEquals(name, 0, node(outcome.yaml)["persistent-keepalive"])

                val runtime = ConfigGenerator.generateRuntimeConfig(
                    outcome.yaml, AppSettings(controllerSecret = "test", autoBalancerEnabled = false)
                )
                assertTrue(name, ProfileValidation.isValid(runtime))
                assertEquals(name, expected, node(runtime))
            }
        }
    }

    @Test
    fun `wg-quick repeated addresses and allowed IPs retain dual stack and PSK`() {
        val proxy = node(convert(fixture("wg-quick-off")).yaml)
        assertEquals("wireguard", proxy["type"])
        assertEquals("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=", proxy["private-key"])
        assertEquals("10.23.0.2", proxy["ip"])
        assertEquals("fd23::2", proxy["ipv6"])
        assertEquals(1420, proxy["mtu"])
        assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), proxy["dns"])
        val peer = peers(proxy).single()
        assertEquals("192.0.2.10", peer["server"])
        assertEquals(51820, peer["port"])
        assertEquals("ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=", peer["public-key"])
        assertEquals("QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=", peer["pre-shared-key"])
        assertEquals(listOf("0.0.0.0/0", "::/0"), peer["allowed-ips"])
    }

    @Test
    fun `AmneziaWG peers retain distinct endpoints PSKs routes and obfuscation`() {
        val proxy = node(convert(fixture("amneziawg-multi-peer")).yaml)
        val peers = peers(proxy)
        assertEquals(listOf("vpn.example.org", "2001:db8::20", "192.0.2.30"), peers.map { it["server"] })
        assertEquals(listOf(51820, 51821, 51822), peers.map { it["port"] })
        assertEquals(listOf(
            "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=",
            "YGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn8=",
            "oKGio6SlpqeoqaqrrK2ur7CxsrO0tba3uLm6u7y9vr8="
        ), peers.map { it["public-key"] })
        assertEquals(listOf(
            "QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=",
            "gIGCg4SFhoeIiYqLjI2Oj5CRkpOUlZaXmJmam5ydnp8=", null
        ), peers.map { it["pre-shared-key"] })
        assertEquals(listOf(listOf("10.24.0.0/16"), listOf("fd24::/64"), listOf("198.51.100.0/24")),
            peers.map { it["allowed-ips"] })
        assertEquals(mapOf("jc" to 4, "jmin" to 40, "jmax" to 70, "s1" to 15, "s2" to 16,
            "h1" to "1234567", "h2" to "2345678", "h3" to "3456789", "h4" to "4567890"),
            proxy["amnezia-wg-option"])
    }

    @Test
    fun `off is case insensitive and numeric keepalive boundaries remain supported`() {
        for ((value, expected) in listOf("off" to 0, "OFF" to 0, "Off" to 0, "0" to 0, "1" to 1, "65535" to 65535)) {
            val outcome = convert(fixture("wg-quick-off").replace("PersistentKeepalive = off", "PersistentKeepalive = $value"))
            assertTrue(value, ProfileValidation.isValid(outcome.yaml))
            assertEquals(value, expected, node(outcome.yaml)["persistent-keepalive"])
            assertTrue(value, outcome.warnings.isEmpty())
        }
    }

    @Test
    fun `malformed or out of range keepalive still rejects the interface with a loss report`() {
        for (value in listOf("", "offf", "no", "-1", "65536", "999999999999999999999")) {
            assertKeepaliveRejected(fixture("wg-quick-off").replace("PersistentKeepalive = off", "PersistentKeepalive = $value"))
        }
    }

    @Test
    fun `different enabled and disabled peer intervals are not silently merged`() {
        assertKeepaliveRejected(fixture("amneziawg-multi-peer").replace("PersistentKeepalive = off", "PersistentKeepalive = 25"))
    }

    @Test
    fun `invalid peer is reported while siblings with disabled keepalive remain importable`() {
        val outcome = convert(fixture("amneziawg-multi-peer").replace("[2001:db8::20]:51821", "[2001:db8::20]:invalid"))
        assertTrue(ProfileValidation.isValid(outcome.yaml))
        val proxy = node(outcome.yaml)
        assertEquals(listOf("vpn.example.org", "192.0.2.30"), peers(proxy).map { it["server"] })
        val issue = ConversionIssue(ConversionIssueCode.INVALID_NODE, "peers[1]")
        assertEquals(listOf(issue), outcome.report?.issues)
        assertEquals(listOf(ConversionWarning.ConversionLoss(issue)), outcome.warnings)
        val diagnostics = requireNotNull(outcome.report).toJson() + outcome.warnings.joinToString { it.toStableKey() }
        assertFalse(diagnostics.contains(proxy["private-key"].toString()))
        assertFalse(diagnostics.contains(peers(proxy).first()["pre-shared-key"].toString()))
    }

    @Test
    fun `extra addresses and wg-quick hooks remain explicit conversion losses`() {
        val source = fixture("wg-quick-off").replace("MTU = 1420", "MTU = 1420\nAddress = 10.23.0.3/32\nPostUp = echo private-hook-secret")
        val outcome = convert(source)
        assertTrue(ProfileValidation.isValid(outcome.yaml))
        assertEquals("10.23.0.2", node(outcome.yaml)["ip"])
        val issues = listOf(
            ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "interface.address"),
            ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "interface.options")
        )
        assertEquals(issues, outcome.report?.issues)
        assertEquals(issues.map { ConversionWarning.ConversionLoss(it) }, outcome.warnings)
        assertFalse(requireNotNull(outcome.report).toJson().contains("private-hook-secret"))
    }

    private fun assertKeepaliveRejected(source: String) {
        val outcome = convert(source)
        val issue = ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "peers.persistentKeepalive")
        assertEquals("", outcome.yaml)
        assertFalse(ProfileValidation.isValid(outcome.yaml))
        assertEquals(ConversionReport("wireguard", 1, 0, issues = listOf(issue)), outcome.report)
        assertEquals(listOf(ConversionWarning.ConversionLoss(issue)), outcome.warnings)
    }
}
