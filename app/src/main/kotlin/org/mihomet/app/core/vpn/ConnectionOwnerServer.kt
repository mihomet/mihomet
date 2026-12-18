package org.mihomet.app.core.vpn

import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.mihomet.app.core.CoreConstants
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Version one of the private core ↔ active VPN connection-owner protocol. No DNS lookups. */
internal object ConnectionOwnerFrame {
    const val SIZE = 40
    fun lookup(frame: ByteArray, owner: (Int, InetSocketAddress, InetSocketAddress) -> Int): Int {
        if (frame.size != SIZE || frame[0].toInt() != 1 || frame[3].toInt() != 0) return -1
        val protocol = frame[1].toInt()
        if (protocol != 6 && protocol != 17) return -1
        val size = when (frame[2].toInt()) {
            4 -> 4
            6 -> 16
            else -> return -1
        }
        val buffer = ByteBuffer.wrap(frame)
        fun endpoint(offset: Int, portOffset: Int): InetSocketAddress? {
            if ((offset + size until offset + 16).any { frame[it].toInt() != 0 }) return null
            val port = buffer.getShort(portOffset).toInt() and 0xffff
            if (port == 0) return null
            return InetSocketAddress(InetAddress.getByAddress(frame.copyOfRange(offset, offset + size)), port)
        }
        val local = endpoint(8, 4) ?: return -1
        val remote = endpoint(24, 6) ?: return -1
        return try {
            owner(protocol, local, remote).takeIf { it > 0 } ?: -1
        } catch (_: SecurityException) { -1 } catch (_: IllegalArgumentException) { -1 }
    }
}

/** One short request per connection. Only the app and its own child share this UID. */
internal class ConnectionOwnerServer private constructor(
    val name: String, private val scope: CoroutineScope,
    private val lookup: (Int, InetSocketAddress, InetSocketAddress) -> Int
) : Closeable {
    private val server = LocalServerSocket(name)
    private val clients = ConcurrentHashMap.newKeySet<LocalSocket>()
    private val acceptJob: Job = scope.launch {
        while (isActive) {
            val client = try { server.accept() } catch (_: IOException) { break }
            if (!isActive || clients.size >= MAX_CONNECTIONS) {
                runCatching { client.close() }
                continue
            }
            clients.add(client)
            launch { respond(client) }.invokeOnCompletion {
                clients.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun respond(client: LocalSocket) {
        try {
            if (client.peerCredentials.uid != Process.myUid()) return
            client.soTimeout = TIMEOUT_MS
            val bytes = ByteArray(ConnectionOwnerFrame.SIZE)
            DataInputStream(client.inputStream).readFully(bytes)
            val result = ConnectionOwnerFrame.lookup(bytes, lookup)
            DataOutputStream(client.outputStream).apply { writeInt(result); flush() }
        } catch (_: IOException) {
            // The client closed or timed out. A malformed request cannot stop the accept loop.
        }
    }

    override fun close() {
        acceptJob.cancel()
        // Wake a blocking accept before closing its descriptor.
        runCatching { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
    }

    companion object {
        private const val MAX_CONNECTIONS = 32
        private const val TIMEOUT_MS = 250
        @RequiresApi(Build.VERSION_CODES.Q)
        fun start(scope: CoroutineScope, connectivity: ConnectivityManager): ConnectionOwnerServer =
            ConnectionOwnerServer("mihomet.uid." + CoreConstants.generateRandomHexSecret(), scope, connectivity::getConnectionOwnerUid)
    }
}
