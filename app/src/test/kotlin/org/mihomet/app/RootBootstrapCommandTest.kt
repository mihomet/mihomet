package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.rootBootstrapCommand
import java.io.File
import java.util.concurrent.TimeUnit

class RootBootstrapCommandTest {
    @get:Rule val folder = TemporaryFolder()
    private val source get() = File(folder.root, "client's bundled image")
    private val installed get() = File(local(CoreConstants.ROOT_BIN_PATH))
    private fun local(path: String) = path.replace(CoreConstants.ROOT_BASE_DIR, folder.root.path)

    private fun install(): Int {
        // Run the real command in a private directory. No host labels are changed.
        val command = local(rootBootstrapCommand(source.path))
        val process = ProcessBuilder("/bin/sh", "-c", "chcon() { return 1; }\n$command").start()
        assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        return process.exitValue()
    }

    @Test fun `failure creating the root directory is not masked by optional labeling`() {
        folder.newFile(File(CoreConstants.ROOT_BIN_DIR).name)
        source.writeText("new")
        assertNotEquals(0, install())
        assertFalse(installed.exists())
    }

    @Test fun `failed copy reports failure and keeps the installed image`() {
        installed.parentFile!!.mkdirs()
        installed.writeText("previous")
        assertNotEquals(0, install())
        assertEquals("previous", installed.readText())
    }

    @Test fun `unavailable labeling alone does not reject a successful installation`() {
        source.writeText("new")
        assertEquals(0, install())
        assertTrue(installed.canExecute())
        assertEquals("new", installed.readText())
    }
}
