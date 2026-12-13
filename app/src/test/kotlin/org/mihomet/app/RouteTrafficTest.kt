package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeNotNull
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import org.mihomet.app.core.config.*
import org.mihomet.app.data.preferences.AppSettings
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A real core and three local HTTP CONNECT endpoints. No external name lookup or traffic. */
class RouteTrafficTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val visits = CopyOnWriteArrayList<String>()
    private val failures = CopyOnWriteArrayList<Throwable>()
    private fun listener() = ServerSocket(0, 8, loopback).apply { soTimeout = 10000 }

    private fun Socket.request(): String {
        soTimeout = 5000
        val input = getInputStream()
        val bytes = StringBuilder()
        while (bytes.length < 4096 && !bytes.endsWith("\r\n\r\n")) {
            val value = input.read()
            check(value >= 0) { "Truncated headers" }
            bytes.append(value.toChar())
        }
        return bytes.toString().substringBefore("\r\n")
    }

    private fun Socket.send(value: String) = getOutputStream().apply { write(value.toByteArray()); flush() }

    private fun endpoint(label: String, listener: ServerSocket, allowed: Set<Int>, count: Int) = thread(isDaemon = true) {
        try {
            repeat(count) {
                listener.accept().use { client ->
                    val request = client.request()
                    val target = request.split(' ')[1]
                    visits.add("$label $target")
                    if (target.endsWith(".test:443")) {
                        client.send("HTTP/1.1 200 Connection Established\r\n\r\n")
                        val message = client.getInputStream().bufferedReader().readLine()
                        client.send("$label $message\n")
                    } else {
                        val port = target.substringAfter(':').toInt()
                        check(target == "127.0.0.1:$port" && port in allowed)
                        Socket(loopback, port).use { downstream ->
                            downstream.soTimeout = 5000
                            client.send("HTTP/1.1 200 Connection Established\r\n\r\n")
                            val forward = thread(isDaemon = true) { runCatching { client.getInputStream().copyTo(downstream.getOutputStream()) } }
                            downstream.getInputStream().copyTo(client.getOutputStream())
                            client.shutdownOutput()
                            forward.join(1500)
                        }
                    }
                }
            }
        } catch (error: Throwable) { failures.add(error) }
    }

    @Test fun realCoreAppliesExactSuffixDefaultAndThreeHopRoutes() {
        val binary = System.getenv("MIHOMET_TEST_CORE")
        assumeNotNull(binary)
        val dir = Files.createTempDirectory("mihomet-route-traffic").toFile()
        val servers = listOf(listener(), listener(), listener())
        val names = listOf("Entry plus", "Mid, special", "Last")
        val (mixed, controller) = listener().use { socket -> socket.localPort to listener().use { it.localPort } }
        val profile = Yaml().dump(mapOf(
            "proxies" to names.mapIndexed { index, name -> mapOf("name" to name, "type" to "http", "server" to "127.0.0.1", "port" to servers[index].localPort) },
            "proxy-groups" to listOf(mapOf("name" to "pool", "type" to "select", "proxies" to listOf("Last"), "include-all" to true, "exclude-filter" to "^unused")),
            "rules" to listOf("MATCH,pool")
        ))
        val settings = AppSettings(autoBalancerEnabled = false, overrideSnifferEnabled = false)
        val routes = RuntimeRoutes.resolve(listOf(
            ProfileRoute(RouteMatch.EXACT, "first.unit.test", RouteTarget.SERVER, listOf(names[1])),
            ProfileRoute(RouteMatch.SUFFIX, "unit.test", RouteTarget.CHAIN, names),
            ProfileRoute(RouteMatch.EXACT, "other.test", RouteTarget.SERVER, listOf(names.first()))
        ), settings, false) { null }
        val emitted = ConfigGenerator.generateRuntimeConfig(profile, settings, routes = routes)
        val cfg = ConverterSupport.newYaml().load<MutableMap<String, Any>>(emitted)
        // Replace only Android I/O with a loopback mixed port for this host fixture.
        listOf("listeners", "redir-port", "routing-mark", "external-controller", "secret").forEach { cfg.remove(it) }
        cfg["external-controller"] = "127.0.0.1:$controller"
        cfg["secret"] = java.util.UUID.randomUUID().toString()
        cfg["dns"] = mapOf("enable" to false)
        cfg["mixed-port"] = mixed
        cfg["log-level"] = "debug"
        val file = File(dir, "config.yaml").apply { writeText(Yaml().dump(cfg)) }
        val log = File(dir, "test.log")
        val workers = servers.mapIndexed { i, s -> endpoint(names[i], s, servers.map { it.localPort }.toSet(), 2) }
        val core = ProcessBuilder(binary, "-d", dir.path, "-f", file.path).redirectErrorStream(true).redirectOutput(log).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            // This fork starts the controller only after loading providers and enabling the tunnel.
            // The mixed port alone can already accept and then discard the first request.
            while (true) {
                check(core.isAlive && System.nanoTime() < deadline) { log.readText() }
                val http = URI("http://127.0.0.1:$controller/proxies/pool").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
                try {
                    http.connectTimeout = 300
                    http.readTimeout = 1000
                    http.setRequestProperty("Authorization", "Bearer ${cfg["secret"]}")
                    if (http.responseCode == 200) {
                        val group = Json.parseToJsonElement(http.inputStream.bufferedReader().use { it.readText() }).jsonObject
                        assertEquals(names.toSet(), group.getValue("all").jsonArray.map { it.jsonPrimitive.content }.toSet())
                        break
                    }
                } catch (_: java.net.ConnectException) {
                    Thread.sleep(25)
                } finally { http.disconnect() }
            }
            val paths = listOf("first.unit.test" to names[1], "sub.unit.test" to names[2], "other.test" to names[0], "default.test" to names[2])
            paths.forEach { (site, expected) ->
                Socket(loopback, mixed).use { client ->
                    client.send("CONNECT $site:443 HTTP/1.1\r\nHost: $site:443\r\n\r\n")
                    assertTrue(client.request().contains(" 200"))
                    client.send("proof-$site\n")
                    val actual = client.getInputStream().bufferedReader().readLine()
                    assertEquals("$visits $failures ${log.readText()}", "$expected proof-$site", actual)
                }
            }
            workers.forEach { it.join(3000); assertFalse(it.isAlive) }
            assertTrue(failures.toString(), failures.isEmpty())
            assertEquals(listOf("Mid, special first.unit.test:443", "Entry plus 127.0.0.1:${servers[1].localPort}",
                "Mid, special 127.0.0.1:${servers[2].localPort}", "Last sub.unit.test:443", "Entry plus other.test:443",
                "Last default.test:443"), visits.toList())
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let { File(it, "route-traffic.txt").writeText(visits.joinToString("\n")) }
        } finally {
            core.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let {
                File(it, "route-traffic.yaml").writeText(file.readText().replace(cfg["secret"].toString(), "REDACTED"))
                log.copyTo(File(it, "route-traffic.log"))
            }
            servers.forEach { it.close() }
            dir.deleteRecursively()
        }
    }
}
