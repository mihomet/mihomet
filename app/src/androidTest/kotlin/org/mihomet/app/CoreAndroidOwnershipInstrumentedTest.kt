package org.mihomet.app

import android.os.Process
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.capabilities.OwnedRootExecutable
import org.mihomet.app.core.root.RootShellManager
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Android shell compatibility only. No su, daemon, firewall or execution of a staged file. */
@RunWith(AndroidJUnit4::class)
class CoreAndroidOwnershipInstrumentedTest {
    @Test fun androidShellPreservesProbedInodeAndRejectsStaleProcessReceipt(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "ownership").toFile()
        fun local(path: String) = path.replace(CoreConstants.ROOT_BASE_DIR, dir.path)
        fun shell(command: String): List<String>? {
            // The optional privileged relabel is unavailable for this unprivileged fixture.
            val child = ProcessBuilder("/system/bin/sh", "-c", "chcon() { return 1; }; " + local(command)).start()
            try {
                assertTrue(child.waitFor(5, TimeUnit.SECONDS))
                return if (child.exitValue() == 0) child.inputStream.bufferedReader().readLines() else null
            } finally {
                if (child.isAlive) child.destroyForcibly()
                child.waitFor()
            }
        }
        try {
            val staged = File(local(CoreConstants.ROOT_RUN_NEW_BIN))
            val installed = File(local(CoreConstants.ROOT_BIN_PATH))
            staged.parentFile!!.mkdirs()
            installed.parentFile!!.mkdirs()
            staged.writeText("candidate")
            installed.writeText("previous")
            val digest = MessageDigest.getInstance("SHA-256").digest(staged.readBytes()).joinToString("") { "%02x".format(it) }
            val image = OwnedRootExecutable.open(CoreConstants.ROOT_RUN_NEW_BIN, ::shell)
            val inode = Os.stat(local(image.path)).st_ino
            image.use {
                val refused = runCatching { it.installUpdate("0".repeat(64)) { fail("Unexpected probe") } }.exceptionOrNull()
                assertEquals(AppErrorCode.CORE_EXECUTABLE_CHANGED, (refused as? AppException)?.code)
                assertEquals("previous", installed.readText())
                it.installUpdate(digest) { staged.writeText("replacement") }
            }
            assertEquals(inode, Os.stat(installed.path).st_ino)
            assertEquals("candidate", installed.readText())
            assertEquals("previous", File(local(CoreConstants.ROOT_BIN_BACKUP_PATH)).readText())
            assertFalse(File(local(image.path)).exists())

            // The child waits on our pipe. Compare the production shell marker to Android's stat and procfs.
            val target = ProcessBuilder("/system/bin/sh", "-c", "echo \$\$; read -r done").start()
            try {
                val pid = target.inputStream.bufferedReader().readLine().toInt()
                val info = Os.stat("/proc/$pid/exe")
                val ticks = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19].toLong()
                assertTrue(ticks > 0)
                val id = "${info.st_dev}:${info.st_ino}"
                File(local(CoreConstants.ROOT_PID_FILE)).writeText(pid.toString())
                val receipt = File(local(CoreConstants.ROOT_EXECUTABLE_ID_FILE))
                val marker = RootShellManager.buildDaemonOwnershipMarkerCommand()
                receipt.writeText("$id:$ticks")
                assertEquals(listOf("$pid:$id:$ticks"), shell(marker))
                receipt.writeText("$id:${ticks + 1}")
                assertEquals(emptyList<String>(), shell(marker))
                assertTrue(target.isAlive)
                val evidence = JSONObject().put("uid", Process.myUid()).put("api", android.os.Build.VERSION.SDK_INT)
                    .put("pid", pid).put("identity", id).put("ticks", ticks).put("installedInode", inode)
                    .put("staleRefused", true).put("digestRefusedBeforeProbe", true).put("result", "PASS")
                File(context.getExternalFilesDir(null), "core-android-integration/shell-ownership.json").apply {
                    parentFile?.mkdirs()
                    writeText(evidence.toString(2))
                }
            } finally {
                target.outputStream.close()
                if (!target.waitFor(3, TimeUnit.SECONDS)) target.destroyForcibly()
                target.waitFor()
            }
        } finally { dir.deleteRecursively() }
    }
}
