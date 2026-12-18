package org.mihomet.app.core.capabilities

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.update.CoreVersion
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** No profile, home, controller secret, HWID or inherited proxy/loader environment. */
internal object CapabilityDiscovery {
    suspend fun discover(command: List<String>, timeoutMillis: Long = 3000): CoreCapabilities.Report =
        CoreCapabilities.decode(run(command, timeoutMillis))

    suspend fun version(command: List<String>): CoreVersion {
        val banner = run(command, 4000).decodeToString().substringBefore('\n')
        if (!banner.startsWith("Mihomo Meta ")) CoreCapabilities.refuse(AppErrorCode.CORE_DISCOVERY_INVALID)
        return CoreVersion.parse(banner.removePrefix("Mihomo Meta ").substringBefore(' '))
            ?: CoreCapabilities.refuse(AppErrorCode.CORE_DISCOVERY_INVALID)
    }

    suspend fun checkConfig(command: List<String>) {
        try { run(command, 10_000, allowStderr = true) }
        catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (_: Exception) { CoreCapabilities.refuse(AppErrorCode.CORE_PROFILE_REJECTED) }
    }

    private suspend fun run(command: List<String>, timeoutMillis: Long, allowStderr: Boolean = false): ByteArray = withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(command).apply { environment().clear() }.start()
        } catch (_: Exception) { CoreCapabilities.refuse(AppErrorCode.CORE_DISCOVERY_FAILED) }
        val overflow = AtomicBoolean(false)
        val failed = AtomicBoolean(false)
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        fun reader(input: java.io.InputStream, output: ByteArrayOutputStream, limit: Int) = thread(isDaemon = true) {
            try {
                input.use {
                    val buffer = ByteArray(1024)
                    while (true) {
                        val n = it.read(buffer)
                        if (n < 0) break
                        if (output.size() + n > limit) { overflow.set(true); process.destroyForcibly(); break }
                        output.write(buffer, 0, n)
                    }
                }
            } catch (_: Exception) { failed.set(true) }
        }
        val outReader = reader(process.inputStream, stdout, CoreCapabilities.MAX_REPORT_BYTES)
        val errReader = reader(process.errorStream, stderr, 4096)
        try {
            process.outputStream.close()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (!process.waitFor(20, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                if (overflow.get() || System.nanoTime() >= deadline) CoreCapabilities.refuse(AppErrorCode.CORE_DISCOVERY_FAILED)
            }
            currentCoroutineContext().ensureActive()
            outReader.join(300); errReader.join(300)
            if (process.exitValue() != 0 || overflow.get() || failed.get() ||
                outReader.isAlive || errReader.isAlive || !allowStderr && stderr.size() != 0) {
                CoreCapabilities.refuse(AppErrorCode.CORE_DISCOVERY_FAILED)
            }
            stdout.toByteArray()
        } finally {
            process.destroyForcibly()
            process.waitFor()
            process.inputStream.close(); process.errorStream.close(); process.outputStream.close()
            outReader.join(300); errReader.join(300)
        }
    }
}
