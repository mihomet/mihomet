package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.root.RootShellManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class RootDaemonOwnershipTest {
    @Test fun `adoption marker command emits numeric pid inode and start time`() {
        val directory = Files.createTempDirectory("daemon-adoption").toFile()
        val binary = File(directory, "owned ) image")
        File("/bin/sleep").copyTo(binary)
        binary.setExecutable(true)
        val process = ProcessBuilder("/bin/sh", "-c", "echo \$\$; exec '${binary.path}' 30").start()
        try {
            val pid = process.inputStream.bufferedReader().readLine().trim().toLong()
            val inode = shell("stat -Lc %d:%i /proc/$pid/exe").trim()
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
            process.destroyForcibly(); process.waitFor(); directory.deleteRecursively()
        }
    }

    @Test fun `stale receipt cannot kill reused PID and owned unlinked image still stops`() {
        val directory = Files.createTempDirectory("daemon-ownership").toFile()
        val binary = File(directory, "owned-image")
        File("/bin/sleep").copyTo(binary)
        binary.setExecutable(true)
        val process = ProcessBuilder("/bin/sh", "-c", "echo \$\$; exec '${binary.path}' 30").start()
        try {
            val pid = process.inputStream.bufferedReader().readLine().trim().toLong()
            val inode = shell("stat -Lc %d:%i /proc/$pid/exe").trim()
            val start = shell("awk '{print \$22}' /proc/$pid/stat").trim()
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
            process.destroyForcibly(); process.waitFor(); directory.deleteRecursively()
        }
    }

    private fun shell(command: String): String {
        val process = ProcessBuilder("/bin/sh", "-c", command).redirectErrorStream(true).start()
        assertTrue(process.waitFor(3, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        return output
    }
}
