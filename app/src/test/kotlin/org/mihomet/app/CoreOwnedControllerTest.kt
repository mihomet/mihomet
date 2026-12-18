package org.mihomet.app

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.capabilities.*
import org.mihomet.app.data.api.MihomoApiClient
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

class CoreOwnedControllerTest {
    @Test fun `actual authenticated controller belongs to discovered image and closes on reap`() = runBlocking {
        val binaries = System.getenv("MIHOMET_TEST_BINARIES") ?: return@runBlocking
        val binary = File(binaries, "stage7-linux-amd64")
        val expected = CapabilityDiscovery.discover(listOf(binary.path, "-capabilities"))
        val directory = java.nio.file.Files.createTempDirectory("owned-controller").toFile()
        val port = ServerSocket(0).use { it.localPort }
        val secret = java.util.UUID.randomUUID().toString()
        val config = File(directory, "config.yaml").apply {
            writeText("external-controller: '127.0.0.1:$port'\nsecret: '$secret'\nprofile: {store-selected: false}\ndns: {enable: false}\nrules: ['MATCH,DIRECT']\n")
        }
        val log = File(directory, "core.log")
        val process = ProcessBuilder(binary.path, "-d", directory.path, "-f", config.path).redirectErrorStream(true).redirectOutput(log).start()
        val client = MihomoApiClient("127.0.0.1", port, secret)
        try {
            withTimeout(5000) { while (!client.hasLoadedProxyMap()) { assertTrue(process.isAlive); delay(50) } }
            assertEquals(expected, client.getCapabilityReport().getOrThrow())
            for (token in listOf(null, "wrong")) {
                val connection = URL("http://127.0.0.1:$port/version").openConnection() as HttpURLConnection
                connection.connectTimeout = 1000; connection.readTimeout = 1000
                if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
                try { assertEquals(401, connection.responseCode) } finally { connection.disconnect() }
            }
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let { output -> File(output, "controller.txt").writeText("CLI equals authenticated REST; missing/wrong credentials 401; launched process reaped after test\n") }
        } finally {
            client.close(); process.destroyForcibly(); process.waitFor(); directory.deleteRecursively()
        }
        assertFalse(process.isAlive)
        assertTrue(runCatching { java.net.Socket("127.0.0.1", port).close() }.isFailure)
    }
}
