package org.mihomet.app.core.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.api.MihomoApiClient
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** Exercises the real client against an isolated candidate, without a subscription or external traffic. */
internal object CoreCompatibilityProbe {
    val profileYaml = """
        proxy-groups:
        - name: ${CoreConstants.COMPATIBILITY_PROBE_GROUP}
          type: select
          proxies: [REJECT, DIRECT]
        rules: ['MATCH,${CoreConstants.COMPATIBILITY_PROBE_GROUP}']
    """.trimIndent()

    suspend fun verify(client: MihomoApiClient, expectedVersion: String) {
        val completed = withTimeoutOrNull(CoreConstants.COMPATIBILITY_PROBE_TIMEOUT_MS) {
            val ready = withTimeoutOrNull(CoreConstants.COMPATIBILITY_READY_TIMEOUT_MS) {
                var response = client.getVersion().getOrNull()
                while (response == null) {
                    delay(100)
                    response = client.getVersion().getOrNull()
                }
                check(response.version.removePrefix("v") == expectedVersion.removePrefix("core-").removePrefix("v")) {
                    "Candidate controller version differs from the signed manifest"
                }
                while (!client.hasLoadedProxyMap()) delay(100)
                true
            }
            check(ready == true) { "Candidate controller did not become ready" }
            check(!client.getConfigs().getOrThrow().tunEnabled) { "Probe unexpectedly enabled TUN" }
            val group = CoreConstants.COMPATIBILITY_PROBE_GROUP
            check(client.getProxies().getOrThrow().proxies[group]?.all == listOf("REJECT", "DIRECT")) {
                "Candidate did not load the client-generated selector"
            }
            client.selectProxyNode(group, "DIRECT").getOrThrow()
            check(client.getProxies().getOrThrow().proxies[group]?.now == "DIRECT") {
                "Candidate did not apply the proxy selection"
            }
            client.updateMode("rule").getOrThrow()
            client.getConnections().getOrThrow()
            client.closeAllConnections().getOrThrow()
            val memory = client.getMemory().getOrThrow()
            check(memory.inuse >= 0 && memory.oslimit >= 0) { "Candidate memory response is incompatible" }
            verifyLoopback(client, group)
            client.streamTraffic().first()
            true
        }
        check(completed == true) { "Core compatibility check timed out" }
    }

    private suspend fun verifyLoopback(client: MihomoApiClient, group: String) = supervisorScope {
        val server = ServerSocket(0, 1, InetAddress.getByName(CoreConstants.DEFAULT_CONTROLLER_HOST))
        val path = "/${CoreConstants.generateRandomHexSecret()}"
        val url = "http://${CoreConstants.DEFAULT_CONTROLLER_HOST}:${server.localPort}$path"
        val acceptedSocket = AtomicReference<Socket?>()
        val response = async(Dispatchers.IO) {
            server.soTimeout = CoreConstants.COMPATIBILITY_LOOPBACK_TIMEOUT_MS
            server.accept().use { socket ->
                acceptedSocket.set(socket)
                currentCoroutineContext().ensureActive()
                socket.soTimeout = CoreConstants.COMPATIBILITY_LOOPBACK_TIMEOUT_MS
                val input = socket.getInputStream()
                val request = StringBuilder()
                // Bound input even if an unrelated local process wins the connection race.
                while (request.length < 8192 && !request.endsWith("\r\n\r\n")) {
                    val byte = input.read()
                    check(byte >= 0) { "Incomplete loopback request" }
                    request.append(byte.toChar())
                }
                check(request.endsWith("\r\n\r\n") && request.startsWith("HEAD $path HTTP/1.1\r\n")) {
                    "Unexpected loopback request"
                }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
        }
        try {
            check(client.testNodeDelay(group, url, CoreConstants.COMPATIBILITY_LOOPBACK_TIMEOUT_MS).getOrThrow() >= 0) {
                "Candidate failed the loopback data-path check"
            }
            response.await()
        } finally {
            // Cancel before closing so a socket accepted concurrently is closed by use.
            response.cancel()
            try {
                server.close()
            } finally {
                acceptedSocket.getAndSet(null)?.close()
            }
        }
    }
}
