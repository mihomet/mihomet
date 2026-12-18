package org.mihomet.app.core.update

import com.topjohnwu.superuser.Shell
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.api.MihomoApiClient
import java.io.File
import java.util.UUID

/** Starts only the staged candidate; it never invokes the live daemon or firewall manager. */
internal object RootCoreProbe {
    suspend fun verify(localDir: File, port: Int, secret: String, expectedVersion: String, binaryPath: String = CoreConstants.ROOT_RUN_NEW_BIN, report: org.mihomet.app.core.capabilities.CoreCapabilities.Report? = null) {
        val directory = CoreConstants.ROOT_COMPATIBILITY_PROBE_PREFIX + UUID.randomUUID()
        val client = MihomoApiClient(CoreConstants.DEFAULT_CONTROLLER_HOST, port, secret)
        try {
            check(Shell.cmd(prepareCommand(localDir, directory)).exec().isSuccess) {
                "Could not prepare the isolated core compatibility probe"
            }
            check(Shell.cmd(startCommand(directory, binaryPath)).exec().isSuccess) {
                "Could not start the isolated candidate core"
            }
            CoreCompatibilityProbe.verify(client, expectedVersion)
            if (report != null && client.getCapabilityReport().getOrNull() != report) {
                org.mihomet.app.core.capabilities.CoreCapabilities.refuse(org.mihomet.app.core.AppErrorCode.CORE_IDENTITY_MISMATCH)
            }
        } finally {
            client.close()
            // Never install a candidate whose probe could not be stopped safely.
            check(Shell.cmd(cleanupCommand(directory, binaryPath)).exec().isSuccess) {
                "Could not stop the candidate core compatibility probe"
            }
        }
    }

    internal fun prepareCommand(localDir: File, directory: String): String = listOf(
        "mkdir -m 700 ${quote(directory)}",
        "cp ${quote(File(localDir, "config.yaml").absolutePath)} ${quote("$directory/config.yaml")}",
        "ln -s ${quote(File(localDir, "geoip.metadb").absolutePath)} ${quote("$directory/geoip.metadb")}",
        "ln -s ${quote(File(localDir, "geosite.dat").absolutePath)} ${quote("$directory/geosite.dat")}"
    ).joinToString(" && ")

    internal fun startCommand(
        directory: String,
        binaryPath: String = CoreConstants.ROOT_RUN_NEW_BIN,
        timeoutSeconds: Int = CoreConstants.COMPATIBILITY_PROCESS_TIMEOUT_SECONDS
    ): String {
        require(timeoutSeconds > 0)
        val child = "echo \$\$ > ${quote("$directory/probe.pid")} && " +
            "exec ${quote(binaryPath)} -d ${quote(directory)} -f ${quote("$directory/config.yaml")}"
        // The OS deadline also kills the probe if the app dies before its finally block.
        return "nohup timeout -s KILL $timeoutSeconds sh -c ${quote(child)} " +
            "< /dev/null > ${quote("$directory/probe.log")} 2>&1 &"
    }

    internal fun cleanupCommand(directory: String, binaryPath: String = CoreConstants.ROOT_RUN_NEW_BIN): String {
        val pidFile = quote("$directory/probe.pid")
        val isCandidate = "[ \"\$(readlink -f /proc/\$PROBE_PID/exe 2>/dev/null)\" = ${quote(binaryPath)} ]"
        return "if [ -f $pidFile ]; then PROBE_PID=\$(cat $pidFile); " +
            "case \"\$PROBE_PID\" in ''|*[!0-9]*) exit 1;; esac; " +
            "if $isCandidate; then kill -15 \"\$PROBE_PID\" 2>/dev/null; sleep 0.2; " +
            "if $isCandidate; then kill -9 \"\$PROBE_PID\" 2>/dev/null; sleep 0.1; fi; " +
            "if $isCandidate; then exit 1; fi; fi; fi; rm -rf ${quote(directory)}"
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
