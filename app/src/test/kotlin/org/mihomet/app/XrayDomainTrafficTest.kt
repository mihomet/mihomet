package org.mihomet.app

import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The endpoints terminate CONNECT here. No forwarding, external lookup, or host DNS. */
class XrayDomainTrafficTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private fun listener() = ServerSocket(0, 4, local).apply { soTimeout = 4000 }

    @Test fun `destination IP match only looks up the host for the resolving control`() {
        val binary = System.getenv("MIHOMET_TEST_CORE")
        assumeNotNull(binary)
        val results = mutableListOf<String>()
        for ((name, predicate) in mapOf(
            "single" to """"ip":["192.0.2.1"]""",
            "nested" to """"network":"tcp","ip":["192.0.2.1","2001:db8::/32"]""",
            "inverse" to """"ip":["geoip:!lan"]"""
        )) {
            for (strategy in listOf(null, "AsIs", "IPOnDemand", "IPIfNonMatch")) {
                val label = "$name-${strategy ?: "default"}"
                val resolve = strategy == "IPOnDemand"
                val queries = CopyOnWriteArrayList<String>()
                DatagramSocket(0, local).use { dns ->
                    val worker = thread(isDaemon = true) { answer(dns, queries) }
                    try {
                        listener().use { ip -> listener().use { domain ->
                            val profile = convert(strategy, predicate, ip.localPort, domain.localPort)
                            runCore(binary!!, profile, dns.localPort) { mixed ->
                                route(mixed, "route.invalid", if (resolve) ip else domain)
                                assertEquals(label, if (resolve) listOf("route.invalid") else emptyList<String>(), queries.toList())
                                route(mixed, "192.0.2.1", ip)
                                assertEquals(label, if (resolve) 1 else 0, queries.size)
                                if (strategy == "IPIfNonMatch") {
                                    route(mixed, "retry.invalid", ip)
                                    assertEquals(label, listOf("retry.invalid"), queries.toList())
                                }
                                results += "$label domain=${if (resolve) "ip" else "domain"} literal=ip DNS=${queries.size}"
                            }
                        } }
                    } finally {
                        dns.close()
                        worker.join(2000)
                        assertFalse(worker.isAlive)
                    }
                }
            }
        }
        System.getenv("MIHOMET_TEST_EVIDENCE")?.let { File(it, "domain-traffic.txt").writeText(results.joinToString("\n")) }
    }

    private fun convert(strategy: String?, predicate: String, ip: Int, domain: Int): Map<String, Any> {
        val raw = """{"outbounds":[
            {"tag":"by-ip","protocol":"http","settings":{"servers":[{"address":"127.0.0.1","port":$ip}]}},
            {"tag":"by-domain","protocol":"http","settings":{"servers":[{"address":"127.0.0.1","port":$domain}]}}],
            "routing":{${strategy?.let { "\"domainStrategy\":\"$it\"," }.orEmpty()}"rules":[
                {$predicate,"outboundTag":"by-ip"},{"domain":["full:route.invalid"],"outboundTag":"by-domain"}]}}"""
        val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(raw)
        assertEquals(2, result.report!!.importedRules)
        val settings = AppSettings(autoBalancerEnabled = false, overrideSnifferEnabled = false)
        return ConverterSupport.newYaml().load(ConfigGenerator.generateRuntimeConfig(result.yaml, settings))
    }

    private fun runCore(binary: String, profile: Map<String, Any>, dns: Int, checkRoute: (Int) -> Unit) {
        val (mixed, controller) = listener().use { s -> s.localPort to listener().use { it.localPort } }
        // Keep the generated routes, groups and proxy definitions. Replace device I/O with host loopback.
        val config = profile.filterKeys { it in setOf("rules", "proxy-groups", "proxies", "mode") } + mapOf(
            "mixed-port" to mixed, "external-controller" to "127.0.0.1:$controller", "allow-lan" to false,
            "secret" to java.util.UUID.randomUUID().toString(), "ipv6" to false,
            "dns" to mapOf("enable" to true, "ipv6" to false, "use-hosts" to false, "use-system-hosts" to false,
                "nameserver" to listOf("127.0.0.1:$dns"), "default-nameserver" to listOf("127.0.0.1"))
        )
        val dir = Files.createTempDirectory("xray-domain").toFile()
        val log = dir.resolve("core.log")
        val file = dir.resolve("config.yaml").apply { writeText(Yaml().dump(config)) }
        val core = ProcessBuilder(binary, "-d", dir.path, "-f", file.path).redirectErrorStream(true).redirectOutput(log).start()
        try {
            // The mixed port may already be listening while the tunnel isn't ready yet.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (true) {
                check(core.isAlive && System.nanoTime() < deadline)
                try { Socket(local, controller).close(); break } catch (_: ConnectException) { Thread.sleep(25) }
            }
            checkRoute(mixed)
        } catch (e: Exception) {
            throw AssertionError(log.readText(), e)
        } finally {
            core.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
            dir.deleteRecursively()
        }
    }

    private fun route(mixed: Int, target: String, expected: ServerSocket) {
        Socket(local, mixed).use { client ->
            client.soTimeout = 4000
            client.getOutputStream().write("CONNECT $target:443 HTTP/1.1\r\nHost: $target:443\r\n\r\n".toByteArray())
            val reply = client.getInputStream().bufferedReader()
            expected.accept().use { endpoint ->
                endpoint.soTimeout = 4000
                val request = endpoint.getInputStream().bufferedReader()
                assertTrue(request.readLine().startsWith("CONNECT $target:443 "))
                while (request.readLine().isNotEmpty()) { /* headers */ }
                endpoint.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\nlocal-proof\n".toByteArray())
                assertTrue(reply.readLine().contains(" 200"))
                while (reply.readLine().isNotEmpty()) { /* headers */ }
                assertEquals("local-proof", reply.readLine())
            }
        }
    }

    private fun answer(socket: DatagramSocket, queries: MutableList<String>) {
        val questions = listOf("route", "retry").associateWith { name -> "\u0005$name\u0007invalid\u0000\u0000\u0001\u0000\u0001".toByteArray() }
        val record = byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4, 192.toByte(), 0, 2, 1)
        // Only the second address matches the target CIDR and inverse LAN rule.
        val records = if (BuildConfig.XRAY_ROUTING_IPS) {
            record.copyOf(record.size - 4) + byteArrayOf(10, 1, 2, 3) + record
        } else record
        val count = (records.size / record.size).toByte()
        while (!socket.isClosed) {
            val packet = DatagramPacket(ByteArray(2048), 2048)
            try { socket.receive(packet) } catch (e: SocketException) { if (socket.isClosed) return else throw e }
            val entry = questions.entries.firstOrNull { (_, data) ->
                packet.length >= 12 + data.size && packet.data.copyOfRange(12, 12 + data.size).contentEquals(data)
            }
            if (entry == null) {
                queries += "unexpected question"
                continue
            }
            queries += "${entry.key}.invalid"
            val response = packet.data.copyOf(2) + byteArrayOf(0x81.toByte(), 0x80.toByte(), 0, 1, 0, count, 0, 0, 0, 0) + entry.value + records
            socket.send(DatagramPacket(response, response.size, packet.socketAddress))
        }
    }
}
