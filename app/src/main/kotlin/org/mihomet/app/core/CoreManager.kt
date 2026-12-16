package org.mihomet.app.core

import android.content.Context
import android.os.Build
import com.topjohnwu.superuser.NoShellException
import com.topjohnwu.superuser.Shell
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.capabilities.OwnedRootExecutable
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.BuildConfig
import org.mihomet.app.core.update.CoreUpdateVerifier
import org.mihomet.app.core.update.CoreCompatibilityProbe
import org.mihomet.app.core.update.RootCoreProbe
import org.mihomet.app.core.update.CoreVersions
import org.mihomet.app.data.api.MihomoApiClient
import org.mihomet.app.data.preferences.AppSettings
import java.io.File

@Serializable
data class GitHubRelease(
    val tag_name: String = "",
    val name: String = "",
    val assets: List<GitHubAsset> = emptyList()
)

@Serializable
data class GitHubAsset(
    val name: String = "",
    val browser_download_url: String = "",
    val size: Long = 0L
)

class CoreManager(private val context: Context) {

    private companion object {
        // Staging and atomic install share one path, including across CoreManager instances.
        val coreUpdateMutex = Mutex()
    }

    private val httpClient = HttpClient {
        followRedirects = true
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    internal suspend fun <T> withBundledExecutable(block: suspend (org.mihomet.app.core.capabilities.OwnedCoreExecutable) -> T): T =
        coreUpdateMutex.withLock {
            org.mihomet.app.core.capabilities.OwnedCoreExecutable.open(getBundledLibraryPath()).use { block(it) }
        }

    internal suspend fun <T> withRootExecutable(
        selected: String = CoreConstants.ROOT_BIN_PATH,
        block: suspend (OwnedRootExecutable) -> T
    ): T = coreUpdateMutex.withLock {
        OwnedRootExecutable.open(selected).use { block(it) }
    }

    fun getBundledLibraryPath(): String {
        return context.applicationInfo.nativeLibraryDir + "/libmihomo.so"
    }

    fun ensureGeoDatabases(targetDir: File) {
        targetDir.mkdirs()
        listOf("geoip.metadb", "geosite.dat").forEach { filename ->
            val destFile = File(targetDir, filename)
            if (!destFile.exists() || destFile.length() == 0L) {
                runCatching {
                    context.assets.open(filename).use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
        }
    }

    private fun requireRoot() {
        val shell = try {
            Shell.getShell()
        } catch (error: NoShellException) {
            throw AppException(AppErrorCode.CORE_ROOT_UNAVAILABLE, cause = error)
        }
        if (!shell.isRoot) throw AppException(AppErrorCode.CORE_ROOT_UNAVAILABLE)
    }

    /** No root prompt when settings are merely displaying the bundled VPN image. */
    internal suspend fun coreVersions(includeRoot: Boolean = false): CoreVersions = withContext(Dispatchers.IO) {
        coreUpdateMutex.withLock {
            if (includeRoot) requireRoot()
            RootCoreImages(File(getBundledLibraryPath())).versions(includeRoot)
        }
    }

    internal suspend fun <T> withRootStartExecutable(
        block: suspend (OwnedRootExecutable, suspend () -> Unit) -> T
    ): T = withContext(Dispatchers.IO) {
        coreUpdateMutex.withLock {
            requireRoot()
            RootCoreImages(File(getBundledLibraryPath())).withBootstrap { executable, install ->
                ensureGeoDatabases(context.filesDir)
                if (!Shell.cmd(rootGeoDatabasesCommand(context.filesDir)).exec().isSuccess) {
                    throw AppException(AppErrorCode.CORE_ROOT_INSTALL_FAILED)
                }
                block(executable, install)
            }
        }
    }

    fun getCoreBinaryPath(isRootMode: Boolean): String {
        return if (isRootMode) {
            CoreConstants.ROOT_BIN_PATH
        } else {
            getBundledLibraryPath()
        }
    }

    /**
     * Latest core release. ONLY our own patched-core repository is queried
     * (audit P0 §1.2): the bundled core is mihomo v1.19.33 patched for non-root
     * TUN and built by mihomet/core — stock MetaCubeX builds lack the patch and
     * are not validated against this app, so they are never offered or installed.
     */
    suspend fun checkLatestRelease(): Result<GitHubRelease> = withContext(Dispatchers.IO) {
        runCatching {
            httpClient.get(CoreConstants.CORE_RELEASES_API_LATEST) {
                header("User-Agent", "Mihomet-Android/1.0")
                header("Accept", "application/vnd.github.v3+json")
            }.body<GitHubRelease>()
        }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun downloadBytes(url: String): ByteArray {
        check(CoreUpdateVerifier.isTrustedCoreUrl(url)) {
            "Core update refused: untrusted download URL $url"
        }
        return httpClient.get(url) {
            header("User-Agent", "Mihomet-Android/1.0")
        }.body()
    }

    /**
     * Downloads, verifies and atomically installs the latest core release.
     *
     * Fail-closed verification chain (audit P0 §1.2), ALL steps must pass:
     *  1. manifest.json + manifest.json.sig must exist in the release;
     *  2. the manifest signature must verify against the embedded RSA-4096 public key;
     *  3. the manifest version must match the release tag; the device ABI must be listed;
     *  4. the downloaded .so must match the manifest sha256 AND exact byte size;
     *  5. the signed minimum client version and an isolated on-device API/data-path
     *     compatibility probe must pass BEFORE the installed binary is touched;
     *  6. install is an atomic rename with the previous binary kept as
     *     bin/mihomo.bak and restored on any failure.
     */
    suspend fun downloadAndUpdateCore(release: GitHubRelease, onProgress: (Float) -> Unit = {}): Result<Unit> = withContext(Dispatchers.IO) {
        coreUpdateMutex.withLock {
            runCatching {
                val tag = release.tag_name.trim()

                // --- 1. manifest + signature assets must exist ---
                val manifestAsset = release.assets.find { it.name == CoreConstants.CORE_MANIFEST_ASSET }
                    ?: throw IllegalStateException(
                        "Core update refused: ${CoreConstants.CORE_MANIFEST_ASSET} is missing from release $tag"
                    )
                val signatureAsset = release.assets.find { it.name == CoreConstants.CORE_MANIFEST_SIGNATURE_ASSET }
                    ?: throw IllegalStateException(
                        "Core update refused: ${CoreConstants.CORE_MANIFEST_SIGNATURE_ASSET} is missing from release $tag"
                    )

                val abi = CoreUpdateVerifier.deviceArtifactKey(Build.SUPPORTED_ABIS.firstOrNull())
                    ?: throw IllegalStateException("Unsupported device ABI: ${Build.SUPPORTED_ABIS.firstOrNull()}")

                onProgress(0.1f)
                val manifestBytes = downloadBytes(manifestAsset.browser_download_url)
                val signatureBytes = downloadBytes(signatureAsset.browser_download_url)

                // --- 2. signature over the exact manifest bytes (embedded public key) ---
                CoreUpdateVerifier.verifySignature(
                    manifestBytes, signatureBytes, CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64
                ).getOrElse {
                    android.util.Log.w("CoreManager", "Core update refused: signature verification failed for $tag")
                    throw IllegalStateException("Core update refused: manifest signature verification failed")
                }

                // --- 3. manifest sanity: schema, tag match, ABI artifact ---
                val manifest = CoreUpdateVerifier.parseManifest(manifestBytes).getOrElse {
                    throw IllegalStateException("Core update refused: invalid ${CoreConstants.CORE_MANIFEST_ASSET} (${it.message})")
                }
                CoreUpdateVerifier.checkManifestVersion(manifest, tag).getOrElse {
                    throw IllegalStateException("Core update refused: ${it.message}")
                }
                CoreUpdateVerifier.checkAppCompatibility(manifest, BuildConfig.VERSION_NAME).getOrElse {
                    throw AppException(AppErrorCode.CORE_UPDATE_INCOMPATIBLE, cause = it)
                }
                requireRoot()
                val version = RootCoreImages(File(getBundledLibraryPath())).versions(includeRoot = true)
                    .requireInstallable(manifest.version)
                val artifact = CoreUpdateVerifier.selectArtifact(manifest, abi).getOrElse {
                    throw IllegalStateException("Core update refused: ${it.message}")
                }

                val binaryAsset = release.assets.find { it.name == artifact.file }
                    ?: throw IllegalStateException(
                        "Core update refused: ${artifact.file} is missing from release $tag"
                    )

                onProgress(0.3f)
                val binaryBytes = downloadBytes(binaryAsset.browser_download_url)
                onProgress(0.6f)

                // --- 4. integrity: exact size + sha256 from the signed manifest ---
                CoreUpdateVerifier.verifyBinary(manifest, abi, binaryBytes).getOrElse {
                    android.util.Log.w("CoreManager", "Core update refused: integrity check failed for $tag")
                    throw IllegalStateException("Core update refused: downloaded core failed integrity verification")
                }

                // Stage the verified binary in the app cache (never executed from here —
                // the root shell probes and installs a single private copy under bin/).
                val tempBinFile = File(context.cacheDir, "mihomo_update.so")
                try {
                    tempBinFile.writeBytes(binaryBytes)

                    val upload = Shell.cmd(listOf(
                        "mkdir -p ${CoreConstants.ROOT_BIN_DIR} ${CoreConstants.ROOT_RUN_DIR}",
                        "rm -f ${CoreConstants.ROOT_RUN_NEW_BIN}",
                        "cp \"${tempBinFile.absolutePath}\" ${CoreConstants.ROOT_RUN_NEW_BIN}",
                        "chmod 755 ${CoreConstants.ROOT_RUN_NEW_BIN}",
                        "(chcon u:object_r:system_file:s0 ${CoreConstants.ROOT_RUN_NEW_BIN} 2>/dev/null || true)"
                    ).joinToString(" && ")).exec()
                    if (!upload.isSuccess) {
                        throw RuntimeException(
                            "Core update failed: could not stage the new binary (${upload.err.joinToString("\n")})"
                        )
                    }

                    // The candidate must parse this client's config and serve its real API,
                    // with a local 204 request proving forwarding, before replacement is allowed.
                    var rootConnectionStartTime: Long? = null
                    OwnedRootExecutable.open(CoreConstants.ROOT_RUN_NEW_BIN).use { executable ->
                        executable.installUpdate(artifact.sha256, version) {
                            if (CapabilityDiscovery.version(listOf("su", "-c", OwnedRootExecutable.probeCommand(executable.path, 3, "-v"))) != version) {
                                throw AppException(AppErrorCode.CORE_IDENTITY_MISMATCH)
                            }
                            runCatching { verifyStagedCore(manifest.version, executable) }.getOrElse { error ->
                                if (error is CancellationException || error is AppException) throw error
                                throw AppException(AppErrorCode.CORE_UPDATE_INCOMPATIBLE, cause = error)
                            }
                            onProgress(0.9f)
                            rootConnectionStartTime = ServiceState.connectionStartTime.value?.takeIf {
                                ServiceState.runningService.value == RunningService.ROOT &&
                                    org.mihomet.app.core.root.RootShellManager.isDaemonRunning()
                            }
                        }
                    }

                    onProgress(1.0f)
                    rootConnectionStartTime?.let {
                        org.mihomet.app.core.root.RootTProxyService.restartAfterCoreUpdate(it, artifact.sha256)
                    }
                    Unit
                } finally {
                    tempBinFile.delete()
                    // Always remove the original upload, including after a refused probe.
                    Shell.cmd("rm -f ${CoreConstants.ROOT_RUN_NEW_BIN}").exec()
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    private suspend fun verifyStagedCore(expectedVersion: String, executable: OwnedRootExecutable) {
        val directory = File(context.cacheDir, "core_compatibility_${java.util.UUID.randomUUID()}")
        check(directory.mkdirs()) { "Could not create compatibility probe directory" }
        try {
            val port = CoreConstants.findFreePort()
            val secret = CoreConstants.generateRandomHexSecret()
            ensureGeoDatabases(directory)
            File(directory, "config.yaml").writeText(
                ConfigGenerator.generateProbeConfig(
                    CoreCompatibilityProbe.profileYaml,
                    AppSettings(controllerPort = port, controllerSecret = secret)
                )
            )
            if (org.mihomet.app.core.root.RootShellManager.isDaemonRunning()) {
                val active = Shell.cmd("cat ${CoreConstants.ROOT_CONFIG_PATH}").exec()
                check(active.isSuccess) { "Cannot read the owned root configuration" }
                val yaml = active.out.joinToString("\n")
                executable.admit(yaml)
                executable.checkConfig(yaml, context.cacheDir)
            }
            executable.admit(File(directory, "config.yaml").readText())
            RootCoreProbe.verify(directory, port, secret, expectedVersion, executable.path, executable.report)
        } finally {
            directory.deleteRecursively()
        }
    }

    suspend fun <T> runTemporaryCoreProbe(
        rawYaml: String,
        block: suspend (apiClient: MihomoApiClient) -> T
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            withBundledExecutable { executable ->
                val probeDir = File(context.cacheDir, "core_probe_${java.util.UUID.randomUUID()}").apply { mkdirs() }
                try {

                    // Audit P1 §2.2: per-run random secret + ephemeral free port. The probe
                    // core is a fully functional mihomo instance — a static secret baked into
                    // the APK (or a fixed port) would let any local app reach its controller
                    // API and would race with other listeners.
                    val probePort = CoreConstants.findFreePort()
                    val probeSecret = CoreConstants.generateRandomHexSecret()
                    val probeConfig = ConfigGenerator.generateProbeConfig(
                        profileYamlContent = rawYaml,
                        settings = AppSettings(
                            controllerPort = probePort,
                            controllerSecret = probeSecret
                        )
                    )

                    executable.admit(probeConfig)
                    ensureGeoDatabases(probeDir)
                    executable.checkConfig(probeConfig, probeDir)

                    val testConfigFile = File(probeDir, "config.yaml").apply { writeText(probeConfig) }
                    val testLogFile = File(probeDir, "probe.log")

                    val pidFile = File(probeDir, "probe.pid")
                    val pb = ProcessBuilder(
                        "/system/bin/sh", "-c",
                        "echo \$\$ > \"${pidFile.absolutePath}\" && exec \"${executable.path}\" -d \"${probeDir.absolutePath}\" -f \"${testConfigFile.absolutePath}\""
                    ).redirectErrorStream(true)
                     .redirectOutput(testLogFile)

                    pb.environment()["HOME"] = probeDir.absolutePath
                    pb.environment()["TMPDIR"] = context.cacheDir.absolutePath

                    val probeApiClient = MihomoApiClient(
                        host = "127.0.0.1",
                        port = probePort,
                        secret = probeSecret
                    )

                    try {
                        val process = pb.start()
                        try {
                            val ready = withTimeoutOrNull(CoreConstants.COMPATIBILITY_READY_TIMEOUT_MS) {
                                while (process.isAlive) {
                                    if (probeApiClient.hasLoadedProxyMap()) return@withTimeoutOrNull true
                                    delay(80)
                                }
                                false
                            } == true
                            if (!ready) {
                                throw IllegalStateException("Core probe failed to initialize in time")
                            }

                            executable.verify()
                            executable.verifyLaunched(pidFile)
                            executable.verifyController(probeApiClient)
                            block(probeApiClient)
                        } finally {
                            process.destroy()
                            if (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) process.destroyForcibly()
                            process.waitFor()
                        }
                    } finally {
                        // Release the probe client's Ktor engine (short-lived client, single probe run).
                        probeApiClient.close()
                    }
                } finally {
                    probeDir.deleteRecursively()
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }
}
