package org.mihomet.app.core.capabilities

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.CoreConstants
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
            report = CapabilityDiscovery.discover(listOf("su", "-c", "exec env -i timeout -s KILL 3 ${quote(path)} -capabilities"), 4000)
            requireNotNull(report).require(required)
        }
        verify()
    }

    suspend fun checkConfig(yaml: String, directory: java.io.File) {
        if (report == null) return
        val config = java.io.File.createTempFile("root-admission-", ".yaml", directory)
        try {
            config.writeText(yaml)
            CapabilityDiscovery.checkConfig(listOf("su", "-c", "exec env -i timeout -s KILL 9 ${quote(path)} -t -d ${quote(CoreConstants.ROOT_RUN_DIR)} -f ${quote(config.absolutePath)}"))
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
    suspend fun installUpdate(sha256: String, probe: suspend () -> Unit) {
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
        if (runCatching { readIdentity(installed, execute) }.getOrNull() != identity) {
            check(execute("if [ -s $backup ]; then mv -f $backup $installed; else rm -f $installed; fi") != null) {
                "Core update rollback failed"
            }
            CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
        }
    }

    override fun close() {
        // A running daemon owns the inode after exec; its identity receipt supports STOP after unlink/update.
        execute("rm -f ${quote(path)}")
    }

    companion object {
        private fun rootCommand(command: String): List<String>? =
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
