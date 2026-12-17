package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.root.RootShellManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class RootDaemonOwnershipTest {
    @Test fun `adoption marker command emits numeric pid inode and start time`() {
        val directory = Files.createTempDirectory("daemon-adoption").toFile()
        val binary = File(directory, "owned ) image")
        File("/bin/sleep").copyTo(binary)
        assertTrue("fixture executable must be runnable", binary.setExecutable(true))
        val childLog = File(directory, "child.log")
        val expectedIdentity = shell("stat -Lc %d:%i ${quote(binary.absolutePath)}").trim()
        val launch = OwnershipShellFixture.startSleep(binary, "30", childLog, expectedIdentity)
        val process = launch.process
        try {
            val pid = OwnershipShellFixture.pid(process)
            val inode = OwnershipShellFixture.awaitExecutable(
                process, expectedIdentity, childLog, launch.expectedComms
            )
            val start = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19]
            assertTrue(start.toLong() > 0)
            val pidFile = File(directory, File(CoreConstants.ROOT_PID_FILE).name).apply { writeText(pid.toString()) }
            val receipt = File(directory, File(CoreConstants.ROOT_EXECUTABLE_ID_FILE).name).apply { writeText("$inode:$start") }
            val command = RootShellManager.buildDaemonOwnershipMarkerCommand()
                .replace(CoreConstants.ROOT_PID_FILE, pidFile.path)
                .replace(CoreConstants.ROOT_EXECUTABLE_ID_FILE, receipt.path)
                .replace(CoreConstants.ROOT_BIN_PATH, binary.path)

            assertEquals("$pid:$inode:$start", shell(command).trim())
        } finally {
            assertTrue("fixture child must be reaped; ${OwnershipShellFixture.diagnostics(childLog)}", OwnershipShellFixture.reap(process))
            directory.deleteRecursively()
        }
    }

    @Test fun `stale receipt cannot kill reused PID and owned unlinked image still stops`() {
        val directory = Files.createTempDirectory("daemon-ownership").toFile()
        val binary = File(directory, "owned-image")
        File("/bin/sleep").copyTo(binary)
        assertTrue("fixture executable must be runnable", binary.setExecutable(true))
        val childLog = File(directory, "child.log")
        val expectedIdentity = shell("stat -Lc %d:%i ${quote(binary.absolutePath)}").trim()
        val launch = OwnershipShellFixture.startSleep(binary, "30", childLog, expectedIdentity)
        val process = launch.process
        try {
            val pid = OwnershipShellFixture.pid(process)
            val inode = OwnershipShellFixture.awaitExecutable(
                process, expectedIdentity, childLog, launch.expectedComms
            )
            val start = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19]
            val pidFile = File(directory, "mihomo.pid")
            val receipt = File(directory, "daemon.identity")
            // Match the production constants by filename, while executing only the pure PID block.
            val pidPath = File(directory, File(CoreConstants.ROOT_PID_FILE).name)
            assertEquals(pidFile, pidPath)
            val command = RootShellManager.buildStopDaemonCommands().first()
                .replace(CoreConstants.ROOT_PID_FILE, pidFile.path)
                .replace(CoreConstants.ROOT_EXECUTABLE_ID_FILE, receipt.path)
                .replace(CoreConstants.ROOT_BIN_PATH, binary.path)
            pidFile.writeText(pid.toString())
            receipt.writeText("$inode:0")
            shell(command)
            assertTrue("stale start-time receipt must not fall back to a matching path", process.isAlive)
            pidFile.writeText(pid.toString())
            receipt.writeText("$inode:$start")
            assertTrue(binary.delete())
            shell(command)
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertFalse(pidFile.exists())
            assertFalse(receipt.exists())
        } finally {
            assertTrue("fixture child must be reaped; ${OwnershipShellFixture.diagnostics(childLog)}", OwnershipShellFixture.reap(process))
            directory.deleteRecursively()
        }
    }

    @Test fun `copied sleep dispatch handles multicall and standalone binaries and rejects an unknown applet`() {
        val directory = Files.createTempDirectory("multicall-ownership").toFile()
        val binary = File(directory, "owned ) image")
        File("/bin/sleep").copyTo(binary)
        assertTrue("fixture executable must be runnable", binary.setExecutable(true))
        try {
            val unknownApplet = OwnershipShellFixture.runExecutable(
                binary, "mihomet-no-such-applet", listOf("0"), 1_000
            )
            val multicall = unknownApplet.exitCode != 0
            val positive = OwnershipShellFixture.runExecutable(binary, "sleep", listOf("0"), 1_000)
            assertEquals("copied sleep invocation failed: ${positive.output}", 0, positive.exitCode)
            val negative = if (multicall) unknownApplet else OwnershipShellFixture.runExecutable(
                binary, "sleep", listOf("--mihomet-invalid-duration"), 1_000
            )
            assertTrue("invalid applet invocation unexpectedly succeeded", negative.exitCode != 0)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun shell(command: String): String {
        val result = OwnershipShellFixture.runShell(command, 3_000)
        assertEquals("shell command failed: ${result.output}", 0, result.exitCode)
        return result.output
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"


}


/** Shared process/file-backed shell fixture for the two ownership tests. */
internal object OwnershipShellFixture {
    // Android compile stubs omit JDK Process.pid; these fixtures run on the JDK 21 host.
    fun pid(process: Process): Long = Process::class.java.getMethod("pid").invoke(process) as Long

    data class ShellResult(val exitCode: Int, val output: String)
    data class SleepLaunch(val process: Process, val expectedComms: Set<String>)

    fun startSleep(binary: File, seconds: String, childLog: File, expectedIdentity: String): SleepLaunch {
        val alias = launchAlias(binary, "sleep")
        var process: Process? = null
        try {
            process = ProcessBuilder(alias.absolutePath, seconds)
                .redirectErrorStream(true)
                .redirectOutput(childLog)
                .start()
            val expectedComms = setOf(processComm(alias.name))
            awaitExecutable(process, expectedIdentity, childLog, expectedComms)
            return SleepLaunch(process, expectedComms)
        } catch (error: Throwable) {
            process?.let { reap(it) }
            throw error
        } finally {
            Files.deleteIfExists(alias.toPath())
            alias.parentFile?.delete()
        }
    }

    fun runTrue(binary: File): ShellResult = runExecutable(binary, "true", emptyList(), 1_000)

    fun runExecutable(binary: File, argv0: String, arguments: List<String>, timeoutMillis: Long): ShellResult {
        val output = Files.createTempFile("ownership-executable-", ".log").toFile()
        val alias = launchAlias(binary, argv0)
        val process = try {
            ProcessBuilder(listOf(alias.absolutePath) + arguments)
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start()
        } catch (error: Throwable) {
            Files.deleteIfExists(alias.toPath())
            alias.parentFile?.delete()
            output.delete()
            throw error
        }
        try {
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                check(reap(process)) { "timed out executable could not be reaped: ${diagnostics(output)}" }
                throw AssertionError("executable timed out after ${timeoutMillis}ms: ${diagnostics(output)}")
            }
            return ShellResult(process.exitValue(), diagnostics(output))
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(reap(process)) { "executable child could not be reaped" }
            }
            output.delete()
            Files.deleteIfExists(alias.toPath())
            alias.parentFile?.delete()
        }
    }

    private fun launchAlias(binary: File, name: String): File {
        require(name.isNotBlank() && File(name).name == name && name !in setOf(".", ".."))
        val directory = Files.createTempDirectory(binary.parentFile.toPath(), "launch-").toFile()
        return File(directory, name).also { Files.createSymbolicLink(it.toPath(), binary.toPath()) }
    }

    private fun processComm(name: String): String =
        String(name.toByteArray(StandardCharsets.UTF_8).take(15).toByteArray(), StandardCharsets.UTF_8)

    fun runShell(command: String, timeoutMillis: Long): ShellResult {
        val output = Files.createTempFile("ownership-shell-", ".log").toFile()
        val process = ProcessBuilder("/bin/sh", "-c", command)
            .redirectErrorStream(true)
            .redirectOutput(output)
            .start()
        try {
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                check(reap(process)) { "timed out shell helper could not be reaped: ${diagnostics(output)}" }
                throw AssertionError("shell helper timed out after ${timeoutMillis}ms: ${diagnostics(output)}")
            }
            return ShellResult(process.exitValue(), diagnostics(output))
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(reap(process)) { "shell helper child could not be reaped" }
            }
            output.delete()
        }
    }

    fun awaitExecutable(process: Process, expectedIdentity: String, childLog: File, expectedComms: Set<String>): String {
        val pid = OwnershipShellFixture.pid(process)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var last = "not checked"
        while (process.isAlive && System.nanoTime() < deadline) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
            val result = runShell("stat -Lc %d:%i /proc/$pid/exe 2>&1", remaining)
            last = "exit=${result.exitCode} output=${result.output.trim()}"
            val comm = runCatching { File("/proc/$pid/comm").readText().trimEnd() }.getOrDefault("")
            if (result.exitCode == 0 && result.output.trim() == expectedIdentity && comm in expectedComms) {
                return expectedIdentity
            }
            last = "$last comm=$comm expectedComms=$expectedComms"
            Thread.sleep(10)
        }
        throw AssertionError("fixture PID $pid did not expose expected executable identity $expectedIdentity and comm in $expectedComms " +
            "within 3s; alive=${process.isAlive}, last=$last, child=${diagnostics(childLog)}")
    }

    fun reap(process: Process): Boolean {
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }
        return process.waitFor(2, TimeUnit.SECONDS)
    }

    fun diagnostics(file: File): String = runCatching {
        file.inputStream().use { String(it.readNBytes(4_096), StandardCharsets.UTF_8) }
    }.getOrDefault("")
}
