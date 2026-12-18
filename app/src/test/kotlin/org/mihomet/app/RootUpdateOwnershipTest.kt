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

    private fun execute(command: String, timeoutMillis: Long = 5_000): List<String>? {
        val result = OwnershipShellFixture.runShell(
            command.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path), timeoutMillis
        )
        if (result.exitCode != 0) return null
        return result.output.reader().use { it.readLines() }
    }

    private fun stage(): OwnedRootExecutable {
        File("/bin/false").copyTo(installed)
        File("/bin/true").copyTo(selected)
        // Run the production transaction as an ordinary user in a private directory.
        return OwnedRootExecutable.open(CoreConstants.ROOT_RUN_NEW_BIN) { command ->
            execute(command)
        }
    }

    @Test fun `replacement of the public staging path cannot change the installed probed inode`() = runBlocking {
        stage().use { image ->
            val inode = local(image.path).toPath().let { java.nio.file.Files.getAttribute(it, "unix:ino") }
            image.installUpdate(hash.uppercase()) {
                val result = OwnershipShellFixture.runTrue(local(image.path))
                assertEquals("candidate executable failed: ${result.output}", 0, result.exitCode)
                File("/bin/false").copyTo(selected, overwrite = true)
            }
            assertEquals(inode, java.nio.file.Files.getAttribute(installed.toPath(), "unix:ino"))
            val installedResult = OwnershipShellFixture.runTrue(installed)
            assertEquals("installed executable failed: ${installedResult.output}", 0, installedResult.exitCode)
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
        OwnershipShellFixture.sleeperSource.copyTo(selected, overwrite = true)
        OwnedRootExecutable.open(CoreConstants.ROOT_RUN_NEW_BIN) { command -> execute(command) }.use { image ->
            val digest = MessageDigest.getInstance("SHA-256").digest(selected.readBytes()).joinToString("") { "%02x".format(it) }
            val leasedBinary = local(image.path)
            assertTrue("private lease must be executable", leasedBinary.canExecute())
            val childLog = File(folder.root, "promotion-child.log")
            val expectedIdentity = image.identity.substringBeforeLast(':')
            val launch = OwnershipShellFixture.startSleep(leasedBinary, "30", childLog, expectedIdentity)
            val process = launch.process
            try {
                val pid = OwnershipShellFixture.pid(process)
                OwnershipShellFixture.awaitExecutable(
                    process, expectedIdentity, childLog, launch.expectedComms
                )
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
                assertTrue("fixture child must be reaped; ${OwnershipShellFixture.diagnostics(childLog)}",
                    OwnershipShellFixture.reap(process))
            }
        }
    }
}
