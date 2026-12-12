package org.mihomet.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Bounded local SOCKS relay: it never opens a connection to the requested destination. */
internal class ControlledCoreRelay(private val label: String) : AutoCloseable {
    @Volatile var online = true
    private val events = ConcurrentLinkedQueue<JSONObject>()
    private val open = ConcurrentLinkedQueue<Closeable>()
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val workers = ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16))
    val port: Int get() = server.localPort
    fun snapshot(): JSONArray = JSONArray(events.toList())
    private val acceptor = Thread({
        while (!server.isClosed) {
            try {
                val socket = server.accept()
                open.add(socket)
                try { workers.execute { socket.use { handle(it) }; open.remove(socket) } }
                catch (_: java.util.concurrent.RejectedExecutionException) { socket.close(); open.remove(socket) }
            } catch (_: java.io.IOException) { if (!server.isClosed) throw IllegalStateException("Owned relay accept failed") }
        }
    }, "core-relay-$label").apply { isDaemon = true; start() }

    private fun address(input: DataInputStream): String = when (input.readUnsignedByte()) {
        1 -> (1..4).joinToString(".") { input.readUnsignedByte().toString() }
        3 -> ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.UTF_8)
        4 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress.orEmpty()
        else -> error("Invalid SOCKS address")
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            check(input.readUnsignedByte() == 5)
            val methods = (1..input.readUnsignedByte()).map { input.readUnsignedByte() }
            check(0 in methods)
            output.write(byteArrayOf(5, 0)); output.flush()
            check(input.readUnsignedByte() == 5)
            val command = input.readUnsignedByte()
            input.readUnsignedByte()
            val destination = address(input)
            val destinationPort = input.readUnsignedShort()
            if (!online || command !in listOf(1, 3) || command == 1 && (destination != "203.0.113.42" || destinationPort != 19808)) {
                output.write(byteArrayOf(5, 4, 0, 1, 127, 0, 0, 1, 0, 0)); output.flush()
                return
            }
            if (command == 3) {
                DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
                    open.add(udp)
                    try {
                        udp.soTimeout = 1000
                        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (udp.localPort shr 8).toByte(), udp.localPort.toByte())); output.flush()
                        while (!server.isClosed && !socket.isClosed && online) {
                            val packet = DatagramPacket(ByteArray(2048), 2048)
                            try { udp.receive(packet) } catch (_: SocketTimeoutException) { continue }
                            val payload = DataInputStream(packet.data.inputStream(0, packet.length))
                            check(payload.readUnsignedShort() == 0 && payload.readUnsignedByte() == 0)
                            val target = address(payload)
                            val targetPort = payload.readUnsignedShort()
                            val body = payload.readBytes().toString(Charsets.UTF_8)
                            if (target != "203.0.113.42" || targetPort != 19808 || !body.startsWith("core-udp-")) continue
                            events.add(JSONObject().put("protocol", "udp").put("relay", label).put("destination", target).put("port", targetPort).put("request", body))
                            val response = byteArrayOf(0, 0, 0, 1, 203.toByte(), 0, 113, 42, (19808 shr 8).toByte(), 19808.toByte()) + "core-udp-$label".toByteArray()
                            udp.send(DatagramPacket(response, response.size, packet.socketAddress))
                        }
                    } finally { open.remove(udp) }
                }
            } else {
                output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0)); output.flush()
                val request = StringBuilder()
                while (!request.endsWith("\r\n\r\n") && request.length < 8192) request.append(input.readUnsignedByte().toChar())
                events.add(JSONObject().put("protocol", "tcp").put("relay", label).put("destination", destination).put("port", destinationPort).put("request", request.lineSequence().first().take(256)))
                val body = "core-tcp-$label".toByteArray()
                output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                if (!request.startsWith("HEAD ")) output.write(body)
                output.flush()
            }
        } catch (_: java.io.IOException) { /* Owned STOP or finite request timeout closes pending exchanges. */ }
    }

    override fun close() {
        server.close()
        open.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        acceptor.join(5000)
        check(!acceptor.isAlive && workers.awaitTermination(5, TimeUnit.SECONDS))
    }
}
