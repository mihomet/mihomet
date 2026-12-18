package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.root.TProxyBinding
import org.mihomet.app.data.preferences.AppSettings
import org.yaml.snakeyaml.Yaml
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ProtocolFamily
import java.net.StandardProtocolFamily.INET
import java.net.StandardProtocolFamily.INET6
import java.nio.channels.DatagramChannel
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.TimeUnit

class TProxyBindingTest {
    @Test fun `required root ports cannot collide even with stale settings or a saved fallback`() {
        val saved = ConfigGenerator.generateRuntimeConfig("rules: ['MATCH,DIRECT']", AppSettings())
        val custom = AppSettings(tproxyPort = 18765, controllerPort = 19090, dnsPort = 11053)
        val invalid = listOf(
            custom.copy(dnsPort = custom.tproxyPort), custom.copy(controllerPort = custom.tproxyPort),
            custom.copy(dnsPort = custom.controllerPort)
        )
        for (settings in invalid) {
            val error = assertThrows(AppException::class.java) { ConfigGenerator.generateRuntimeConfig(saved, settings) }
            assertEquals(AppErrorCode.CORE_ROOT_PORT_CONFLICT, error.code)
            val vpn = ConfigGenerator.generateRuntimeConfig(saved, settings, tunFd = 42)
            assertNull(Yaml().load<Map<String, Any>>(vpn)["listeners"])
        }
        val mixed = custom.copy(mixedPort = custom.tproxyPort, vpnHttpProxy = true)
        val root = ConfigGenerator.generateRuntimeConfig(saved, mixed, overridePatch = "mixed-port: 18765")
        assertNull(Yaml().load<Map<String, Any>>(root)["mixed-port"])
        val vpn = ConfigGenerator.generateRuntimeConfig(saved, mixed, tunFd = 42)
        assertEquals(18765, Yaml().load<Map<String, Any>>(vpn)["mixed-port"])
    }

    @Test fun `re-adoption requires the complete saved listener set and port`() {
        val yaml = ConfigGenerator.generateRuntimeConfig(
            "rules: ['MATCH,DIRECT']", AppSettings(ipv6Enabled = true, tproxyPort = 18765)
        )
        val root = Yaml().load<Map<String, Any>>(yaml)
        assertEquals(TProxyBinding(18765, true), TProxyBinding.fromRuntime(root))
        val entries = (root["listeners"] as List<*>).map { it as Map<*, *> }
        for (invalid in listOf(
            entries.take(1), entries + entries, entries.reversed().take(1),
            listOf(entries.first(), entries.last() + ("udp" to false)),
            listOf(entries.first(), entries.last() + ("port" to "1234")),
            listOf(entries.first() + ("listen" to "0.0.0.0"), entries.last())
        )) assertNull(TProxyBinding.fromRuntime(root + ("listeners" to invalid)))
        assertNull(TProxyBinding.fromRuntime(root + ("tproxy-port" to 18765)))
        assertNull(TProxyBinding.fromRuntime(root + ("allow-lan" to true)))
        assertNull(TProxyBinding.fromRuntime(root + ("dns" to mapOf("listen" to "127.0.0.1:18765"))))
        assertNull(TProxyBinding.fromRuntime(root + ("external-controller" to "127.0.0.1:18765")))
        assertNull(TProxyBinding.fromRuntime(root + ("redir-port" to 18765)))
        val legacy = root - "listeners" + ("tproxy-port" to 17893)
        assertNull("legacy allow-lan=false has no IPv6 listener", TProxyBinding.fromRuntime(legacy))
        assertEquals(TProxyBinding(17893, false), TProxyBinding.fromRuntime(legacy + ("ipv6" to false)))
    }

    @Test fun `ready requires listening TCP and unconnected UDP owned by this PID in each enabled family`() {
        tcpSocket(INET).bind(InetSocketAddress("127.0.0.1", 0)).use { tcp ->
            val endpoint = tcp.localAddress as InetSocketAddress
            val v4 = TProxyBinding(endpoint.port, false)
            val dual = v4.copy(ipv6 = true)
            assertFalse(ready(v4))
            DatagramChannel.open(INET).bind(endpoint).use { udp ->
                assertTrue(ready(v4))
                assertFalse(ready(dual))
                val other = ProcessBuilder("/bin/sh", "-c", "echo \$\$; exec sleep 15").start()
                try {
                    assertFalse("same namespace but different owner", ready(v4, other.inputStream.bufferedReader().readLine().toLong()))
                } finally {
                    other.destroyForcibly().waitFor()
                }
                val v6 = InetSocketAddress("::1", endpoint.port)
                // Some hosts disable IPv6 on lo. The missing-family refusal above is unconditional.
                if (NetworkInterface.getByInetAddress(v6.address) != null) {
                    tcpSocket(INET6).bind(v6).use {
                        assertFalse(ready(dual))
                        DatagramChannel.open(INET6).bind(v6).use { assertTrue(ready(dual)) }
                        assertFalse(ready(dual))
                    }
                }
                udp.connect(endpoint)
                assertFalse("connected UDP is not a listener", ready(v4))
            }
        }
    }

    @Test fun `wildcard socket does not prove a loopback bind`() {
        tcpSocket(INET).bind(InetSocketAddress("0.0.0.0", 0)).use { tcp ->
            val port = (tcp.localAddress as InetSocketAddress).port
            DatagramChannel.open(INET).bind(InetSocketAddress("127.0.0.1", port)).use {
                assertFalse(ready(TProxyBinding(port, false)))
            }
        }
    }

    // The Android compile stubs lack the JDK 21 overload. Pin AF_INET so Java does not
    // silently create an IPv4-mapped IPv6 socket, which belongs in a different proc table.
    private fun tcpSocket(family: ProtocolFamily): ServerSocketChannel =
        ServerSocketChannel::class.java.getMethod("open", ProtocolFamily::class.java).invoke(null, family) as ServerSocketChannel

    private fun ready(binding: TProxyBinding, pid: Long = ProcessHandle.current().pid()): Boolean {
        val process = ProcessBuilder("/bin/sh", "-c", binding.socketCheck(pid.toInt())).start()
        try {
            assertTrue(process.waitFor(4, TimeUnit.SECONDS))
            assertEquals("", process.errorStream.bufferedReader().readText())
            val output = process.inputStream.bufferedReader().readLines()
            assertEquals(if (process.exitValue() == 0) listOf("READY") else emptyList<String>(), output)
            return process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
            assertTrue(process.waitFor(3, TimeUnit.SECONDS))
        }
    }
}
