package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.RootCoreImages
import org.mihomet.app.core.rootGeoDatabasesCommand
import org.mihomet.app.core.update.CoreVersion
import java.io.File
import java.util.concurrent.TimeUnit

class RootBootstrapCommandTest {
    @get:Rule val folder = TemporaryFolder()
    private val source get() = File(folder.root, "client's bundled image")
    private val installed get() = File(local(CoreConstants.ROOT_BIN_PATH))
    private fun local(path: String) = path.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path)
    private suspend fun install() = runCatching {
        RootCoreImages(source, execute = { command ->
            // Run production selection and installation in a private directory without host relabeling.
            val process = ProcessBuilder("/bin/sh", "-c", "chcon() { return 1; }\n${local(command)}").start()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            if (process.exitValue() == 0) process.inputStream.bufferedReader().readLines() else null
        }, rootVersion = { CoreVersion.parse("v1.19.34-mihomet.1")!! }).withBootstrap { _, ready -> ready() }
    }
    private fun bundle() {
        source.writeText("#!/bin/sh\necho 'Mihomo Meta v1.19.35-mihomet.2 linux amd64'\n")
        assertTrue(source.setExecutable(true))
    }

    @Test fun `failure creating root directory is not masked by optional labeling`() = runBlocking {
        folder.newFile(File(CoreConstants.ROOT_BIN_DIR).name)
        bundle()
        assertTrue(install().isFailure)
        assertFalse(installed.exists())
    }
    @Test fun `missing bundle reports failure and keeps the installed image`() = runBlocking {
        installed.parentFile!!.mkdirs(); installed.writeText("previous")
        assertTrue(install().isFailure)
        assertEquals("previous", installed.readText())
    }
    @Test fun `unavailable labeling alone does not reject ready installation`() = runBlocking {
        bundle()
        assertTrue(install().isSuccess)
        assertTrue(installed.canExecute())
        assertArrayEquals(source.readBytes(), installed.readBytes())
    }
    @Test fun `first admission prepares geo assets with quoted paths and never overwrites existing data`() {
        val data = File(folder.root, "app's data").apply { mkdirs() }
        for (name in listOf("geoip.metadb", "geosite.dat")) File(data, name).writeText("synthetic-$name")
        fun prepare(): Int {
            val process = ProcessBuilder("/bin/sh", "-c", local(rootGeoDatabasesCommand(data))).start()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            return process.exitValue()
        }
        assertEquals(0, prepare())
        for (name in listOf("geoip.metadb", "geosite.dat")) {
            val target = File(local("${CoreConstants.ROOT_RUN_DIR}/$name"))
            assertEquals("synthetic-$name", target.readText())
            File(data, name).writeText("different")
        }
        assertEquals(0, prepare())
        assertEquals("synthetic-geosite.dat", File(local("${CoreConstants.ROOT_RUN_DIR}/geosite.dat")).readText())
        File(local("${CoreConstants.ROOT_RUN_DIR}/geosite.dat")).delete()
        File(data, "geosite.dat").delete()
        assertNotEquals(0, prepare())
    }
}
