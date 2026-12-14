package org.mihomet.app

import android.os.Build
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.capabilities.OwnedRootExecutable
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import java.io.File
import java.security.MessageDigest

/** Installed native executable checks only; rootless emulator, no app-data executable copy. */
@RunWith(AndroidJUnit4::class)
class CoreAndroidAdmissionInstrumentedTest {
    @Test fun selectedInstalledImageHeldFdDiscoveryAndProbe(): Unit = runBlocking {
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val lane = InstrumentationRegistry.getArguments().getString("coreLane") ?: "new"
        val output = File(context.getExternalFilesDir(null), "core-android-integration").apply { mkdirs() }
        val manager = CoreManager(context)
        val path = manager.getBundledLibraryPath()
        val hash = MessageDigest.getInstance("SHA-256").digest(File(path).readBytes()).joinToString("") { "%02x".format(it) }
        val expected = InstrumentationRegistry.getArguments().getString("expectedCoreSha256")
        assertEquals(expected, hash)
        val result = JSONObject().put("api", Build.VERSION.SDK_INT).put("uid", Process.myUid())
            .put("selinux", File("/proc/self/attr/current").readText().trim('\u0000', '\n'))
            .put("nativePath", path).put("nativeSha256", hash).put("lane", lane)
        var phase = "conversion"
        try {
            val source = """{"outbounds":[{"tag":"original/one x0","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":19999}]}},{"tag":"outside/fallback","protocol":"freedom"}],"observatory":{"subjectSelector":["original/"],"probeInterval":"1h"},"routing":{"balancers":[{"tag":"choose","selector":["original/"],"fallbackTag":"outside/fallback","strategy":{"type":"leastLoad","settings":{"costs":[{"match":"x[0-9]+","regexp":true,"value":0}],"expected":1}}}]}}"""
            val converted = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            assertTrue(converted.warnings.toString(), converted.yaml.isNotBlank())
            val config = ConfigGenerator.generateProbeConfig(converted.yaml, AppSettings(controllerSecret = "synthetic-test-only"))
            assertEquals(setOf(CoreCapabilities.FINITE, CoreCapabilities.SCOPED), CoreRequirements.forYaml(config).keys)
            phase = "owned-admission"
            manager.withBundledExecutable { image ->
                if (lane == "old") {
                    try { image.admit(config); fail("old installed image must refuse native scoped requirements") }
                    catch (error: AppException) {
                        assertEquals(AppErrorCode.CORE_DISCOVERY_FAILED, error.code)
                        // Old real CLI has no -capabilities; prove it executes and rejects that flag.
                        val cliLog = File.createTempFile("old-cli-", ".log", context.cacheDir)
                        val cli = ProcessBuilder(path, "-capabilities").redirectErrorStream(true).redirectOutput(cliLog).start()
                        try {
                            assertTrue(cli.waitFor(3, java.util.concurrent.TimeUnit.SECONDS))
                            assertNotEquals(0, cli.exitValue())
                            val text = cliLog.inputStream().use { String(ByteArray(4096).let { bytes -> val count = it.read(bytes); bytes.copyOf(count.coerceAtLeast(0)) }) }
                            assertTrue(text, text.contains("flag provided but not defined: -capabilities"))
                            result.put("featureRefusalCode", error.code.name).put("unsupportedCliFlag", true)
                                .put("unsupportedCliExitCode", cli.exitValue())
                        } finally {
                            if (cli.isAlive) cli.destroyForcibly()
                            cli.waitFor()
                            cliLog.delete()
                        }
                    }
                } else {
                    image.admit(config)
                    result.put("identity", image.identity).put("ownedPath", image.path)
                        .put("capabilities", JSONArray(requireNotNull(image.report).revisions.keys.toList()))
                    image.checkConfig(config, context.cacheDir)
                    // Model a root manager that forwards an empty environment to Android sh.
                    // Run the same wrapped probes against the installed image without requiring su.
                    phase = "root-probes-without-path"
                    fun probe(seconds: Int, vararg args: String) = listOf(
                        "/system/bin/sh", "-c", "PATH=/nonexistent; " + OwnedRootExecutable.probeCommand(path, seconds, *args)
                    )
                    assertEquals(image.report, CapabilityDiscovery.discover(probe(3, "-capabilities"), 4000))
                    val file = File.createTempFile("root probe's ", ".yaml", context.cacheDir)
                    try {
                        file.writeText(config)
                        CapabilityDiscovery.checkConfig(probe(9, "-t", "-d", context.cacheDir.path, "-f", file.path))
                    } finally { file.delete() }
                    result.put("rootProbesWithoutPath", true)
                    image.verify()
                    assertTrue(image.path.startsWith("/proc/${Process.myPid()}/fd/"))
                }
            }
            phase = "temporary-probe"
            manager.runTemporaryCoreProbe(if (lane == "old") "rules: ['MATCH,DIRECT']" else converted.yaml) { client ->
                assertTrue(client.hasLoadedProxyMap())
                if (lane != "old") assertTrue(client.getCapabilityReport().getOrThrow().revisions.containsKey(CoreCapabilities.SCOPED))
            }.getOrThrow()
            result.put("temporaryProbe", "PASS")
            phase = "invalid-requirements"
            val refused = JSONArray()
            for (marker in listOf(
                "[{id: mihomet.least-load.scoped-subjects, revision: 2}]",
                "[{id: mihomet.unknown, revision: 1}]",
                "[{id: mihomet.least-load.scoped-subjects, revision: 1}, {id: mihomet.least-load.scoped-subjects, revision: 1}]",
                "[{id: mihomet.least-load.scoped-subjects, revision: '1'}]"
            )) {
                try { ConfigGenerator.generateRuntimeConfig("rules: ['MATCH,DIRECT']\nrequired-capabilities: $marker", AppSettings()); fail("contract must refuse") }
                catch (error: AppException) { refused.put(error.code.name) }
            }
            result.put("invalidRequirements", refused).put("result", "PASS")
        } catch (failure: Throwable) {
            result.put("result", "FAIL").put("phase", phase).put("failureType", failure.javaClass.name)
                .put("failureMessage", failure.message?.take(2000))
            throw failure
        } finally { File(output, "admission-$lane.json").writeText(result.toString(2)) }
    }
    @Test fun ownedProbeCancellationReapsChildAndClosesImageFd(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = CoreManager(context)
        val path = manager.getBundledLibraryPath()
        val lane = InstrumentationRegistry.getArguments().getString("coreLane") ?: "new"
        val profile = if (lane == "old") "rules: ['MATCH,DIRECT']" else
            "rules: ['MATCH,DIRECT']\nrequired-capabilities: [{id: mihomet.least-load.scoped-subjects, revision: 1}]"
        fun imageFds(): List<String> = File("/proc/self/fd").listFiles().orEmpty().mapNotNull { fd ->
            runCatching { android.system.Os.readlink(fd.path) }.getOrNull()?.takeIf { it == path }
        }
        fun imageChildren(): List<Int> = File("/proc").listFiles().orEmpty().mapNotNull { candidate ->
            val pid = candidate.name.toIntOrNull() ?: return@mapNotNull null
            pid.takeIf { runCatching { android.system.Os.readlink("${candidate.path}/exe") == path }.getOrDefault(false) }
        }
        val beforeFds = imageFds().size
        val beforeChildren = imageChildren()
        assertTrue("Probe lane must start without an active core", beforeChildren.isEmpty())
        val result = JSONObject().put("api", Build.VERSION.SDK_INT).put("uid", Process.myUid()).put("imageFdsBefore", beforeFds)
        repeat(2) {
            manager.runTemporaryCoreProbe(profile) { assertTrue(it.hasLoadedProxyMap()) }.getOrThrow()
            assertEquals(beforeFds, imageFds().size)
            assertTrue(imageChildren().isEmpty())
        }
        val entered = kotlinx.coroutines.CompletableDeferred<List<Int>>()
        val job = launch {
            manager.runTemporaryCoreProbe(profile) {
                entered.complete(imageChildren())
                kotlinx.coroutines.awaitCancellation()
            }.getOrThrow()
        }
        val children = kotlinx.coroutines.withTimeout(15_000) { entered.await() }
        assertEquals(1, children.size)
        result.put("cancelledOwnedChild", children.single()).put("fdsDuring", imageFds().size)
        job.cancelAndJoin()
        assertFalse(File("/proc/${children.single()}").exists())
        assertTrue(imageChildren().isEmpty())
        assertEquals(beforeFds, imageFds().size)
        result.put("imageFdsAfter", imageFds().size).put("childrenAfter", JSONArray(imageChildren())).put("result", "PASS")
        File(context.getExternalFilesDir(null), "core-android-integration/probe-census-$lane.json").apply { parentFile?.mkdirs() }.writeText(result.toString(2))
    }
}
