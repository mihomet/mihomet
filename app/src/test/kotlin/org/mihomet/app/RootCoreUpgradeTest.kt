package org.mihomet.app

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mihomet.app.core.*
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.update.CoreVersion
import java.io.File
import java.util.concurrent.TimeUnit

/** Real production selection/rename/rollback in an unprivileged private directory. No su or Android runtime. */
class RootCoreUpgradeTest {
    @get:Rule val folder = TemporaryFolder()
    private val bundled get() = File(folder.root, "client's image")
    private val installed get() = local(CoreConstants.ROOT_BIN_PATH)
    private val marker get() = local(CoreConstants.ROOT_CORE_VERSION_FILE)
    private val old = "v1.19.34-mihomet.1"
    private val new = "v1.19.35-mihomet.2"

    private fun local(path: String) = File(path.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path))
    private fun execute(command: String): List<String>? {
        val child = ProcessBuilder("/bin/sh", "-c", command.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path)).start()
        assertTrue(child.waitFor(5, TimeUnit.SECONDS))
        return if (child.exitValue() == 0) child.inputStream.bufferedReader().readLines() else null
    }
    private fun image(file: File, version: String) {
        file.parentFile!!.mkdirs()
        file.writeText("#!/bin/sh\ncase \"\$1\" in -v) echo 'Mihomo Meta $version linux amd64';; *) exit 0;; esac\n")
        assertTrue(file.setExecutable(true))
    }
    private fun images(command: (String) -> List<String>? = ::execute) = RootCoreImages(bundled, command) { path ->
        CapabilityDiscovery.version(listOf(local(path).path, "-v"))
    }
    private fun seed() {
        image(bundled, new); image(installed, old)
        marker.parentFile!!.mkdirs(); marker.writeText("core-v1.19.99-mihomet.9\n")
    }

    @Test fun `same size APK upgrade ignores stale marker and promotes only the ready owned image`() = runBlocking {
        seed()
        val previous = installed.readBytes()
        assertEquals(bundled.length(), installed.length())
        images().withBootstrap { candidate, ready ->
            assertArrayEquals(previous, installed.readBytes())
            assertArrayEquals(bundled.readBytes(), local(candidate.path).readBytes())
            val inode = java.nio.file.Files.getAttribute(local(candidate.path).toPath(), "unix:ino")
            candidate.verify()
            ready()
            assertEquals(inode, java.nio.file.Files.getAttribute(installed.toPath(), "unix:ino"))
        }
        assertArrayEquals(bundled.readBytes(), installed.readBytes())
        assertArrayEquals(previous, local(CoreConstants.ROOT_BIN_BACKUP_PATH).readBytes())
        assertEquals("core-$new\n", marker.readText())
        assertTrue(installed.parentFile!!.listFiles()!!.none { it.name.startsWith("owned-") })
    }

    @Test fun `first bootstrap does not install a candidate before the ready acknowledgement`() = runBlocking {
        image(bundled, new)
        images().withBootstrap { _, _ -> assertFalse(installed.exists()) }
        assertFalse(installed.exists())
        images().withBootstrap { _, ready -> ready() }
        assertArrayEquals(bundled.readBytes(), installed.readBytes())
    }

    @Test fun `newer downloaded core wins root while the VPN APK image is unchanged`() = runBlocking {
        seed(); image(installed, "v1.19.35-mihomet.3")
        val originalBundle = bundled.readBytes(); val originalInstalled = installed.readBytes()
        images().withBootstrap { candidate, ready ->
            assertArrayEquals(originalInstalled, local(candidate.path).readBytes())
            ready()
        }
        assertArrayEquals(originalBundle, bundled.readBytes())
        assertArrayEquals(originalInstalled, installed.readBytes())
        assertFalse(local(CoreConstants.ROOT_BIN_BACKUP_PATH).exists())
        assertEquals(CoreVersion.parse(new), images().versions(false).bundled)
        assertEquals(CoreVersion.parse("v1.19.35-mihomet.3"), images().versions(true).installed)
    }

    @Test fun `capability refusal readiness failure and cancellation all retain selected image and metadata`() = runBlocking {
        seed()
        val previous = installed.readBytes(); val previousMarker = marker.readBytes()
        val yaml = "required-capabilities: [{id: ${CoreCapabilities.REALITY}, revision: 1}]\nrules: ['MATCH,DIRECT']"
        val required = CoreRequirements.forYaml(yaml)
        val refused = runCatching {
            images().withBootstrap { _, _ -> CoreCapabilities.Report(new, emptyMap()).require(required) }
        }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_CAPABILITY_MISSING, (refused as? AppException)?.code)
        assertTrue(runCatching { images().withBootstrap { _, _ -> error("Synthetic readiness failure") } }.isFailure)
        val job = launch { images().withBootstrap { _, ready -> cancel(); ready() } }
        job.join(); assertTrue(job.isCancelled)
        assertArrayEquals(previous, installed.readBytes()); assertArrayEquals(previousMarker, marker.readBytes())
    }

    @Test fun `marker write failure rolls the image back instead of falsely recording an upgrade`() = runBlocking {
        seed()
        val previous = installed.readBytes(); val previousMarker = marker.readBytes()
        val failure = runCatching {
            images { command -> if (command.startsWith("echo 'core-")) null else execute(command) }
                .withBootstrap { _, ready -> ready() }
        }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_ROOT_INSTALL_FAILED, (failure as? AppException)?.code)
        assertArrayEquals(previous, installed.readBytes()); assertArrayEquals(previousMarker, marker.readBytes())
    }

    @Test fun `same version with different bytes is repaired and private candidate replacement is refused`() = runBlocking {
        seed(); image(installed, new)
        installed.appendText("# modified\n")
        images().withBootstrap { _, ready -> ready() }
        assertArrayEquals(bundled.readBytes(), installed.readBytes())
        image(installed, old)
        val previous = installed.readBytes()
        val failure = runCatching {
            images().withBootstrap { candidate, ready ->
                val lease = local(candidate.path)
                assertTrue(lease.renameTo(File(folder.root, "moved")))
                bundled.copyTo(lease)
                ready()
            }
        }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_EXECUTABLE_CHANGED, (failure as? AppException)?.code)
        assertArrayEquals(previous, installed.readBytes())
    }

    @Test fun `unknown actual version refuses without replacing from marker or size`() = runBlocking {
        seed(); image(installed, "v1.19.35-unknown")
        val previous = installed.readBytes()
        assertEquals(AppErrorCode.CORE_DISCOVERY_INVALID, (runCatching {
            images().withBootstrap { _, _ -> fail("Unknown version must refuse") }
        }.exceptionOrNull() as? AppException)?.code)
        assertArrayEquals(previous, installed.readBytes())
    }
}
