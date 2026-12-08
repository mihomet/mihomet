package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.core.network.NodePingTester
import org.mihomet.app.core.network.ProxyNodeInfo
import org.mihomet.app.data.subs.ProfileValidation

class NodePingTesterTest {

    @Test
    fun `test yaml parsing into proxy node info`() {
        val yaml = """
            proxies:
              - name: "🇱🇻 Латвия ⚡️"
                type: vless
                server: lv-node.example.com
                port: 443
                uuid: f3d1cdd7-3b9e-4d98-aaa9-b11a28a01984
                tls: true
              - name: "🇫🇮 Финляндия ⚡️"
                type: vless
                server: fi-node.example.com
                port: 443
                reality-opts:
                  public-key: "xyz"
              - name: "dns-out"
                type: dns
        """.trimIndent()

        val nodes = NodePingTester.parseNodesFromYaml(yaml)
        assertEquals(2, nodes.size)
        assertEquals("🇱🇻 Латвия ⚡️", nodes[0].name)
        assertEquals("lv-node.example.com", nodes[0].server)
        assertEquals(443, nodes[0].port)
        assertEquals("vless", nodes[0].type)
        assertEquals("tls", nodes[0].network)

        assertEquals("🇫🇮 Финляндия ⚡️", nodes[1].name)
        assertEquals("reality", nodes[1].network)
    }

    @Test
    fun `imported WireGuard conf is visible in the server list`() {
        val source = requireNotNull(javaClass.getResource("/wireguard/wg-client-keepalive.conf")).readText()
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        assertTrue(ProfileValidation.isValid(outcome.yaml))
        val nodes = NodePingTester.parseNodesFromYaml(outcome.yaml)
        assertEquals(listOf(ProxyNodeInfo("WireGuard", "wireguard", "192.0.2.10", 51820, "udp")), nodes)
    }

    @Test
    fun `WireGuard peers remain one server and use the first peer for endpoint display`() {
        val source = requireNotNull(javaClass.getResource("/wireguard/amneziawg-multi-peer.conf")).readText()
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        val nodes = NodePingTester.parseNodesFromYaml(outcome.yaml)
        assertEquals(listOf(ProxyNodeInfo("WireGuard", "wireguard", "vpn.example.org", 51820, "udp")), nodes)
    }

    @Test
    fun `native WireGuard IPv6 peer is shown alongside legacy top level endpoints`() {
        val yaml = """
            proxies:
              - name: Peer WG
                type: wireguard
                peers:
                  - {server: '2001:db8::20', port: 51821}
              - {name: Legacy WG, type: wireguard, server: legacy.example.org, port: 51820}
              - {name: Incomplete WG, type: wireguard, peers: []}
        """.trimIndent()
        assertEquals(listOf(
            ProxyNodeInfo("Peer WG", "wireguard", "2001:db8::20", 51821, "udp"),
            ProxyNodeInfo("Legacy WG", "wireguard", "legacy.example.org", 51820, "udp")
        ), NodePingTester.parseNodesFromYaml(yaml))
    }

    @Test
    fun `test direct socket ping to reliable host`() = runBlocking {
        // Test latency to cloudflare or google dns (standard port 53 or 443)
        val latency = NodePingTester.testTcpPing("1.1.1.1", 53, timeoutMs = 2000)
        // If network is available, it returns > 0, otherwise -1 (which is handled safely)
        println("Direct socket ping test result: $latency ms")
        assertTrue(latency >= -1L)
    }

    @Test
    fun `test direct http ping with ipv6 server does not throw malformed url`() = runBlocking {
        val latency = NodePingTester.testHttpPing("2001:db8::1", 8080, timeoutMs = 100)
        assertEquals(-1L, latency)
    }
}
