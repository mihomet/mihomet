package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.*
import org.mihomet.app.core.capabilities.*
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.update.CoreCompatibilityProbe
import org.mihomet.app.core.update.CoreUpdateVerifier
import org.mihomet.app.core.update.CoreVersion
import org.mihomet.app.core.update.CoreVersions
import org.mihomet.app.data.api.MihomoApiClient
import org.mihomet.app.data.preferences.AppSettings
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class CoreUpgradeArtifactTest {
    @Test fun `published signature remains valid but cannot authorize the unsigned candidate`() {
        val loader = javaClass.classLoader!!
        val original = loader.getResourceAsStream("core-update/manifest.json")!!.use { it.readBytes() }
        val signature = loader.getResourceAsStream("core-update/manifest.json.sig")!!.use { it.readBytes() }
        CoreUpdateVerifier.verifySignature(original, signature, CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64).getOrThrow()
        val dist = System.getenv("MIHOMET_TEST_DIST")?.let(::File) ?: return
        val bytes = File(dist, "manifest.json").readBytes()
        assertFalse(File(dist, "manifest.json.sig").exists())
        assertTrue(CoreUpdateVerifier.verifySignature(bytes, signature, CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64).isFailure)
        val manifest = CoreUpdateVerifier.parseManifest(bytes).getOrThrow()
        assertEquals("core-v1.19.35-mihomet.2", manifest.version)
        CoreUpdateVerifier.checkAppCompatibility(manifest, BuildConfig.VERSION_NAME).getOrThrow()
        for (abi in CoreUpdateVerifier.SUPPORTED_ABIS) {
            val artifact = CoreUpdateVerifier.selectArtifact(manifest, abi).getOrThrow()
            CoreUpdateVerifier.verifyBinary(manifest, abi, File(dist, artifact.file).readBytes()).getOrThrow()
        }
    }

    @Test fun `updater refuses a release without a signature before reading device state or changing files`() = runBlocking {
        val context = object : android.content.ContextWrapper(null) {}
        val manager = CoreManager(context)
        try {
            val result = manager.downloadAndUpdateCore(GitHubRelease("core-v1.19.35-mihomet.2", assets = listOf(
                GitHubAsset(CoreConstants.CORE_MANIFEST_ASSET, "https://invalid.test/not-fetched")
            )))
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains(CoreConstants.CORE_MANIFEST_SIGNATURE_ASSET))
        } finally {
            (CoreManager::class.java.getDeclaredField("httpClient").apply { isAccessible = true }.get(manager) as io.ktor.client.HttpClient).close()
        }
    }

    @Test fun `unstamped CLI fixture is refused independently of the optional host image`() = runBlocking {
        val failure = runCatching {
            CapabilityDiscovery.version(listOf("/bin/sh", "-c", "echo 'Mihomo Meta 1.10.0 linux amd64'"))
        }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_DISCOVERY_INVALID, (failure as? AppException)?.code)
        val versions = CoreVersions(requireNotNull(CoreVersion.parse("v1.19.35-mihomet.2")), null)
        val install = runCatching { versions.requireInstallable("1.10.0") }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_UPDATE_INCOMPATIBLE, (install as? AppException)?.code)
    }

    @Test fun `actual release host matches manifest capability report and isolated controller`() = runBlocking {
        val binary = System.getenv("MIHOMET_TEST_CORE") ?: return@runBlocking
        val output = System.getenv("MIHOMET_TEST_EVIDENCE")?.let(::File)
        val version = CapabilityDiscovery.version(listOf(binary, "-v"))
        System.getenv("MIHOMET_TEST_DIST")?.let { dist ->
            val manifest = CoreUpdateVerifier.parseManifest(File(dist, "manifest.json").readBytes()).getOrThrow()
            assertEquals(CoreVersion.parse(manifest.version), version)
        }
        val report = CapabilityDiscovery.discover(listOf(binary, "-capabilities"))
        assertEquals(version, CoreVersion.parse(report.version))
        val directory = Files.createTempDirectory("core-upgrade-host").toFile()
        val port = CoreConstants.findFreePort()
        val settings = AppSettings(controllerPort = port, controllerSecret = CoreConstants.generateRandomHexSecret())
        val profile = "required-capabilities: [{id: ${CoreCapabilities.SCOPED}, revision: 1}]\n" + CoreCompatibilityProbe.profileYaml
        val yaml = ConfigGenerator.generateProbeConfig(profile, settings)
        report.require(CoreRequirements.forYaml(yaml))
        val file = File(directory, "config.yaml").apply { writeText(yaml) }
        val log = File(directory, "core.log")
        CapabilityDiscovery.checkConfig(listOf(binary, "-t", "-d", directory.path, "-f", file.path))
        val child = ProcessBuilder(binary, "-d", directory.path, "-f", file.path).redirectErrorStream(true).redirectOutput(log).start()
        val client = MihomoApiClient(CoreConstants.DEFAULT_CONTROLLER_HOST, port, settings.controllerSecret)
        try {
            CoreCompatibilityProbe.verify(client, version.toString())
            val mismatch = runCatching { CoreCompatibilityProbe.verify(client, "core-v0.0.0-mihomet.0") }.exceptionOrNull()
            assertEquals("Candidate controller version differs from the signed manifest", mismatch?.message)
            assertEquals(report, client.getCapabilityReport().getOrThrow())
            output?.resolve("host-upgrade.json")?.writeText("{\"version\":\"$version\",\"apiProbe\":true,\"required\":\"${CoreCapabilities.SCOPED}\",\"wrongVersionRefused\":true,\"scope\":\"Release-stamped Linux CLI and API loopback only; unsigned candidate not installed; not Android\"}\n")
        } finally {
            client.close(); child.destroy()
            if (!child.waitFor(3, TimeUnit.SECONDS)) child.destroyForcibly()
            assertTrue(child.waitFor(3, TimeUnit.SECONDS))
            output?.resolve("host-upgrade.log")?.writeText(log.readText())
            directory.deleteRecursively()
        }
    }
}
