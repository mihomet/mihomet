package org.mihomet.app.core.capabilities

import android.os.Process
import android.system.Os
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.data.api.MihomoApiClient
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

/** Holds the APK inode open: package replacement cannot change the image used by exec. */
internal class OwnedCoreExecutable private constructor(
    private val owner: android.os.ParcelFileDescriptor,
    private val heldPath: String,
    private val selectedPath: String,
    val identity: String,
    val sha256: String
) : Closeable {
    var report: CoreCapabilities.Report? = null
        private set

    val path: String get() = if (report == null) selectedPath else heldPath

    suspend fun admit(yaml: String) {
        val required = CoreRequirements.forYaml(yaml)
        if (required.isNotEmpty()) {
            report = CapabilityDiscovery.discover(listOf(heldPath, "-capabilities"))
            requireNotNull(report).require(required)
        }
        verify()
    }

    suspend fun checkConfig(yaml: String, directory: File) {
        if (report == null) return
        directory.mkdirs()
        val config = File.createTempFile("admission-", ".yaml", directory)
        try {
            config.writeText(yaml)
            CapabilityDiscovery.checkConfig(listOf(heldPath, "-t", "-d", directory.absolutePath, "-f", config.absolutePath))
        } finally { config.delete() }
    }

    fun verify() {
        val stat = Os.fstat(owner.fileDescriptor)
        if ("${stat.st_dev}:${stat.st_ino}" != identity || digest(File(heldPath)) != sha256) {
            CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
        }
    }

    fun verifyLaunched(pidFile: File) {
        if (report == null) return
        val pid = pidFile.readText().trim().toIntOrNull() ?: CoreCapabilities.refuse(AppErrorCode.CORE_IDENTITY_MISMATCH)
        val stat = runCatching { Os.stat("/proc/$pid/exe") }.getOrElse { CoreCapabilities.refuse(AppErrorCode.CORE_IDENTITY_MISMATCH) }
        if ("${stat.st_dev}:${stat.st_ino}" != identity) CoreCapabilities.refuse(AppErrorCode.CORE_IDENTITY_MISMATCH)
    }

    suspend fun verifyController(client: MihomoApiClient) {
        val expected = report ?: return
        if (client.getCapabilityReport().getOrNull() != expected) CoreCapabilities.refuse(AppErrorCode.CORE_IDENTITY_MISMATCH)
    }

    override fun close() = owner.close()

    companion object {
        fun open(libraryPath: String): OwnedCoreExecutable {
            val owner = android.os.ParcelFileDescriptor.open(File(libraryPath), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            return runCatching {
                val path = "/proc/${Process.myPid()}/fd/${owner.fd}"
                val stat = Os.fstat(owner.fileDescriptor)
                OwnedCoreExecutable(owner, path, libraryPath, "${stat.st_dev}:${stat.st_ino}", digest(File(path)))
            }.onFailure { owner.close() }.getOrThrow()
        }

        internal fun digest(file: File): String = file.inputStream().use { input ->
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) { val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
            hash.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
