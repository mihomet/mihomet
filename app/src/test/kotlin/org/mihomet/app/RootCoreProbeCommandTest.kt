package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.update.RootCoreProbe
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class RootCoreProbeCommandTest {
    @Test
    fun preparationCopiesConfigurationAndLinksGeodataWithQuotedPaths() = withDirectories { source, target ->
        File(source, "config.yaml").writeText("rules: ['MATCH,DIRECT']")
        File(source, "geoip.metadb").writeText("geoip")
        File(source, "geosite.dat").writeText("geosite")
        assertEquals(0, shell(RootCoreProbe.prepareCommand(source, target.absolutePath)))
        assertEquals(File(source, "config.yaml").readText(), File(target, "config.yaml").readText())
        assertTrue(Files.isSymbolicLink(File(target, "geoip.metadb").toPath()))
        assertEquals("geoip", File(target, "geoip.metadb").readText())
        assertEquals("geosite", File(target, "geosite.dat").readText())
    }

    @Test
    fun missingConfigurationStopsPreparationBeforeLinkingOtherFiles() = withDirectories { source, target ->
        assertTrue(shell(RootCoreProbe.prepareCommand(source, target.absolutePath)) != 0)
        assertFalse(File(target, "geoip.metadb").exists())
    }

    @Test
    fun cleanupCannotKillAnUnrelatedProcessFromAStalePidFile() = withDirectories { _, target ->
        target.mkdirs()
        val unrelated = ProcessBuilder("/bin/sh", "-c", "echo \$\$; exec sleep 10").start()
        val unrelatedPid = unrelated.inputStream.bufferedReader().readLine().trim()
        try {
            File(target, "probe.pid").writeText(unrelatedPid)
            assertEquals(0, shell(RootCoreProbe.cleanupCommand(target.absolutePath)))
            assertTrue(unrelated.isAlive)
            assertFalse(target.exists())
        } finally {
            unrelated.destroyForcibly()
            unrelated.waitFor(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun operatingSystemDeadlineStopsTheCandidateEvenWithoutClientCleanup() = withDirectories { _, target ->
        target.mkdirs()
        val executable = File(target, "candidate").apply {
            writeText("#!/bin/sh\nexec sleep 30\n")
            setExecutable(true)
        }
        assertEquals(0, shell(RootCoreProbe.startCommand(target.absolutePath, executable.absolutePath, 1)))
        val pidFile = File(target, "probe.pid")
        val started = System.nanoTime()
        while (!pidFile.exists() && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2)) Thread.sleep(10)
        val pid = pidFile.readText().trim()
        val processExecutable = File("/proc/$pid/exe")
        while (processExecutable.exists() && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(4)) Thread.sleep(20)
        assertFalse("Candidate outlived its OS timeout", processExecutable.exists())
    }

    @Test
    fun corruptPidFailsClosedWithoutTreatingItAsAShellCommand() = withDirectories { _, target ->
        target.mkdirs()
        val sentinel = File(target.parentFile, "must-not-exist")
        File(target, "probe.pid").writeText("0; touch ${sentinel.absolutePath}")
        assertTrue(shell(RootCoreProbe.cleanupCommand(target.absolutePath)) != 0)
        assertFalse(sentinel.exists())
        assertTrue(target.exists())
    }

    private fun shell(command: String): Int {
        val process = ProcessBuilder("/bin/sh", "-c", command).redirectErrorStream(true).start()
        assertTrue("Shell command timed out", process.waitFor(3, TimeUnit.SECONDS))
        return process.exitValue()
    }

    private inline fun withDirectories(block: (File, File) -> Unit) {
        val directory = Files.createTempDirectory("core-probe'").toFile()
        try {
            val source = File(directory, "source's files").apply { mkdirs() }
            block(source, File(directory, "target's files"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
