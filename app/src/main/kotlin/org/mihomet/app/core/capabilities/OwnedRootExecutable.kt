package org.mihomet.app.core.capabilities

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.update.CoreVersion
import org.mihomet.app.data.api.MihomoApiClient
import java.io.Closeable
import java.util.UUID

/** Private per-launch copy, created while install/start share CoreManager's update mutex. */
internal class OwnedRootExecutable private constructor(
    val path: String,
    val identity: String,
    private val execute: (String) -> List<String>?
) : Closeable {
    var report: CoreCapabilities.Report? = null
        private set

    suspend fun admit(yaml: String) {
        val required = CoreRequirements.forYaml(yaml)
        if (required.isNotEmpty()) {
            // timeout is in the child OS as well, so app cancellation cannot orphan discovery.
            val command = probeCommand(path, 3, "-capabilities")
            report = CapabilityDiscovery.discover(listOf("su", "-c", command), 4000)
            requireNotNull(report).require(required)
            verify()
        }
    }

    suspend fun checkConfig(yaml: String, directory: java.io.File) {
        if (report == null) return
        val config = java.io.File.createTempFile("root-admission-", ".yaml", directory)
        try {
            config.writeText(yaml)
            val command = probeCommand(path, 9, "-t", "-d", CoreConstants.ROOT_RUN_DIR, "-f", config.absolutePath)
            CapabilityDiscovery.checkConfig(listOf("su", "-c", command))
        } finally { config.delete() }
    }

    fun verify(expectedSha256: String? = null) {
        if (expectedSha256 != null && !identity.substringAfterLast(':').equals(expectedSha256, ignoreCase = true) ||
            readIdentity(path, execute) != identity) {
            CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
        }
    }

    suspend fun verifyController(client: MihomoApiClient) {
        val expected = report ?: return
        if (client.getCapabilityReport().getOrNull() != expected) CoreCapabilities.refuse(AppErrorCode.CORE_IDENTITY_MISMATCH)
    }

    /** Install the very inode that passed the probe, never the shared upload path. */
    suspend fun installUpdate(sha256: String, version: CoreVersion? = null, probe: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        verify(sha256)
        probe()
        currentCoroutineContext().ensureActive()
        val installed = CoreConstants.ROOT_BIN_PATH
        val backup = CoreConstants.ROOT_BIN_BACKUP_PATH
        val prepare = "if [ -s $installed ]; then cp -f $installed $backup; else rm -f $backup; fi && " +
            "chmod 755 ${quote(path)}"
        check(execute(prepare) != null) { "Core update backup failed" }
        verify()
        currentCoroutineContext().ensureActive()
        // Both paths live in bin/. A failed rename leaves the old selection intact.
        check(execute("mv -f ${quote(path)} $installed") != null) { "Core update rename failed" }
        val marker = CoreConstants.ROOT_CORE_VERSION_FILE
        // Older clients read this marker. Never leave them a new tag for an old image or vice versa.
        val correctImage = runCatching { readIdentity(installed, execute) }.getOrNull() == identity
        if (!correctImage || version != null && execute(
                "echo 'core-$version' > $marker.next && mv -f $marker.next $marker"
            ) == null) {
            execute("rm -f $marker.next")
            check(execute("if [ -s $backup ]; then mv -f $backup $installed; else rm -f $installed; fi") != null) {
                "Core update rollback failed"
            }
            CoreCapabilities.refuse(if (correctImage) AppErrorCode.CORE_ROOT_INSTALL_FAILED else AppErrorCode.CORE_EXECUTABLE_CHANGED)
        }
    }

    override fun close() {
        // A running daemon owns the inode after exec; its identity receipt supports STOP after unlink/update.
        execute("rm -f ${quote(path)}")
    }

    companion object {
        // Discovery clears the environment before su. Some su implementations preserve the empty
        // PATH, so both the shell and env must be able to exec their next program by absolute path.
        internal fun probeCommand(binary: String, seconds: Int, vararg args: String): String =
            "exec ${CoreConstants.SYSTEM_ENV} -i ${CoreConstants.SYSTEM_TIMEOUT} -s KILL $seconds " +
                (listOf(binary) + args).joinToString(" ", transform = ::quote)

        internal fun rootCommand(command: String): List<String>? =
            Shell.cmd(command).exec().let { if (it.isSuccess) it.out else null }

        fun open(selected: String, execute: (String) -> List<String>? = ::rootCommand): OwnedRootExecutable {
            val path = CoreConstants.ROOT_EXECUTABLE_LEASE_PREFIX + UUID.randomUUID()
            val command = "umask 077 && cp ${quote(selected)} ${quote(path)} && chmod 500 ${quote(path)} && " +
                "(chcon u:object_r:system_file:s0 ${quote(path)} 2>/dev/null || true)"
            if (execute(command) == null) {
                execute("rm -f ${quote(path)}")
                CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
            }
            return runCatching { OwnedRootExecutable(path, readIdentity(path, execute), execute) }
                .onFailure { execute("rm -f ${quote(path)}") }.getOrThrow()
        }

        private fun readIdentity(path: String, execute: (String) -> List<String>?): String {
            val result = execute("stat -Lc '%d:%i' ${quote(path)} && sha256sum ${quote(path)}")
                ?: CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
            val inode = result.getOrNull(0)?.trim().orEmpty()
            val hash = result.getOrNull(1)?.substringBefore(' ').orEmpty()
            if (!inode.matches(Regex("[0-9]+:[0-9]+")) || !hash.matches(Regex("[a-f0-9]{64}"))) {
                CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
            }
            return "$inode:$hash"
        }
        fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
    }
}
