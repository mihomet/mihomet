package org.mihomet.app

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.root.RootShellManager
import org.mihomet.app.core.capabilities.OwnedRootExecutable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class RootUpdateOwnershipTest {
    @get:Rule val folder = TemporaryFolder()
    private fun local(path: String) = File(path.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path))
    private val selected get() = local(CoreConstants.ROOT_RUN_NEW_BIN)
    private val installed get() = local(CoreConstants.ROOT_BIN_PATH)
    private val hash get() = MessageDigest.getInstance("SHA-256").digest(File("/bin/true").readBytes())
        .joinToString("") { "%02x".format(it) }

    private fun stage(): OwnedRootExecutable {
        File("/bin/false").copyTo(installed)
        File("/bin/true").copyTo(selected)
        // Run the production transaction as an ordinary user in a private directory.
        return OwnedRootExecutable.open(CoreConstants.ROOT_RUN_NEW_BIN) { command ->
            val shell = ProcessBuilder("/bin/sh", "-c", command.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path)).start()
            assertTrue(shell.waitFor(5, TimeUnit.SECONDS))
            if (shell.exitValue() == 0) shell.inputStream.bufferedReader().readLines() else null
        }
    }

    @Test fun `replacement of the public staging path cannot change the installed probed inode`() = runBlocking {
        stage().use { image ->
            val inode = local(image.path).toPath().let { java.nio.file.Files.getAttribute(it, "unix:ino") }
            image.installUpdate(hash.uppercase()) {
                assertEquals(0, ProcessBuilder(local(image.path).path).start().waitFor())
                File("/bin/false").copyTo(selected, overwrite = true)
            }
            assertEquals(inode, java.nio.file.Files.getAttribute(installed.toPath(), "unix:ino"))
            assertEquals(0, ProcessBuilder(installed.path).start().waitFor())
            assertArrayEquals(File("/bin/false").readBytes(), local(CoreConstants.ROOT_BIN_BACKUP_PATH).readBytes())
        }
    }

    @Test fun `signed digest mismatch refuses before executing the candidate`() = runBlocking {
        var probed = false
        val error = runCatching { stage().use { it.installUpdate("0".repeat(64)) { probed = true } } }.exceptionOrNull()
        assertFalse(probed)
        assertEquals(AppErrorCode.CORE_EXECUTABLE_CHANGED, (error as? AppException)?.code)
        assertArrayEquals(File("/bin/false").readBytes(), installed.readBytes())
    }

    @Test fun `replacing the private snapshot even with identical bytes refuses installation`() = runBlocking {
        val error = runCatching {
            stage().use { image ->
                image.installUpdate(hash) {
                    val lease = local(image.path)
                    assertTrue(lease.renameTo(File(folder.root, "moved")))
                    selected.copyTo(lease)
                }
            }
        }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_EXECUTABLE_CHANGED, (error as? AppException)?.code)
        assertArrayEquals(File("/bin/false").readBytes(), installed.readBytes())
    }

    @Test fun `cancellation after probe keeps old binary and releases lease`() = runBlocking {
        val image = stage()
        val job = launch { image.use { it.installUpdate(hash) { cancel() } } }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(local(image.path).exists())
        assertArrayEquals(File("/bin/false").readBytes(), installed.readBytes())
    }
    @Test fun `promotion of a running candidate preserves receipt ownership for adoption and STOP`() = runBlocking {
        stage().close()
        File("/bin/sleep").copyTo(selected, overwrite = true)
        fun execute(command: String): List<String>? {
            val shell = ProcessBuilder("/bin/sh", "-c", command.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path)).start()
            assertTrue(shell.waitFor(5, TimeUnit.SECONDS))
            return if (shell.exitValue() == 0) shell.inputStream.bufferedReader().readLines() else null
        }
        OwnedRootExecutable.open(CoreConstants.ROOT_RUN_NEW_BIN, ::execute).use { image ->
            val digest = MessageDigest.getInstance("SHA-256").digest(selected.readBytes()).joinToString("") { "%02x".format(it) }
            val child = "echo \$\$; exec ${OwnedRootExecutable.quote(local(image.path).path)} 30"
            val process = ProcessBuilder("/bin/sh", "-c", child).start()
            try {
                val pid = process.inputStream.bufferedReader().readLine().trim().toLong()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (execute("stat -Lc %d:%i /proc/$pid/exe") != listOf(image.identity.substringBeforeLast(':'))) {
                    check(process.isAlive && System.nanoTime() < deadline)
                    Thread.sleep(10)
                }
                val start = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19]
                val inode = image.identity.substringBeforeLast(':')
                local(CoreConstants.ROOT_PID_FILE).writeText(pid.toString())
                local(CoreConstants.ROOT_EXECUTABLE_ID_FILE).writeText("$inode:$start")
                assertEquals(listOf("$pid:$inode:$start"), execute(RootShellManager.buildDaemonOwnershipMarkerCommand()))
                image.installUpdate(digest) { image.verify() }
                assertTrue(process.isAlive)
                assertEquals(listOf("$pid:$inode:$start"), execute(RootShellManager.buildDaemonOwnershipMarkerCommand()))
                assertNotNull(execute(RootShellManager.buildStopDaemonCommands().first()))
                assertTrue(process.waitFor(2, TimeUnit.SECONDS))
                assertFalse(local(CoreConstants.ROOT_PID_FILE).exists())
                assertFalse(local(CoreConstants.ROOT_EXECUTABLE_ID_FILE).exists())
            } finally {
                process.destroyForcibly(); process.waitFor()
            }
        }
    }
}
