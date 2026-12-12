package org.mihomet.app.core.capabilities

import com.topjohnwu.superuser.Shell
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.api.MihomoApiClient
import java.io.Closeable
import java.util.UUID

/** Private per-launch copy, created while install/start share CoreManager's update mutex. */
internal class OwnedRootExecutable private constructor(val path: String, val identity: String) : Closeable {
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

    fun verify() {
        if (readIdentity(path) != identity) CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
    }

    suspend fun verifyController(client: MihomoApiClient) {
        val expected = report ?: return
        if (client.getCapabilityReport().getOrNull() != expected) CoreCapabilities.refuse(AppErrorCode.CORE_IDENTITY_MISMATCH)
    }

    override fun close() {
        // A running daemon owns the inode after exec; its identity receipt supports STOP after unlink/update.
        Shell.cmd("rm -f ${quote(path)}").exec()
    }

    companion object {
        fun open(selected: String): OwnedRootExecutable {
            val path = CoreConstants.ROOT_EXECUTABLE_LEASE_PREFIX + UUID.randomUUID()
            val command = "umask 077 && cp ${quote(selected)} ${quote(path)} && chmod 500 ${quote(path)} && " +
                "(chcon u:object_r:system_file:s0 ${quote(path)} 2>/dev/null || true)"
            if (!Shell.cmd(command).exec().isSuccess) {
                Shell.cmd("rm -f ${quote(path)}").exec()
                CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
            }
            return runCatching { OwnedRootExecutable(path, readIdentity(path)) }
                .onFailure { Shell.cmd("rm -f ${quote(path)}").exec() }.getOrThrow()
        }

        private fun readIdentity(path: String): String {
            val result = Shell.cmd("stat -Lc '%d:%i' ${quote(path)} && sha256sum ${quote(path)}").exec()
            val inode = result.out.getOrNull(0)?.trim().orEmpty()
            val hash = result.out.getOrNull(1)?.substringBefore(' ').orEmpty()
            if (!result.isSuccess || !inode.matches(Regex("[0-9]+:[0-9]+")) || !hash.matches(Regex("[a-f0-9]{64}"))) {
                CoreCapabilities.refuse(AppErrorCode.CORE_EXECUTABLE_CHANGED)
            }
            return "$inode:$hash"
        }
        fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
    }
}
