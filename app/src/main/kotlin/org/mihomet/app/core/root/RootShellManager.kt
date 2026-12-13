package org.mihomet.app.core.root

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.withTimeoutOrNull
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.api.MihomoApiClient

object RootShellManager {

    // Field 22 follows the parenthesized comm (which may itself contain spaces or ')').
    // Read it with shell builtins since older Android toybox builds do not include awk.
    private fun startTicks(pid: String) =
        "\$(read -r line < /proc/\$$pid/stat && set -- \${line##*) } && shift 19 && echo \"\$1\")"

    private fun ownedPid(pid: String): String =
        "{ if [ -s ${CoreConstants.ROOT_EXECUTABLE_ID_FILE} ]; then " +
        "[ \"\$(stat -Lc %d:%i /proc/\$$pid/exe 2>/dev/null):${startTicks(pid)}\" = " +
        "\"\$(cat ${CoreConstants.ROOT_EXECUTABLE_ID_FILE} 2>/dev/null)\" ]; else " +
        "[ \"\$(readlink -f /proc/\$$pid/exe 2>/dev/null)\" = \"${CoreConstants.ROOT_BIN_PATH}\" ]; fi; }"

    fun isRootAvailable(): Boolean {
        return runCatching {
            Shell.isAppGrantedRoot() == true ||
                    Shell.cmd("id").exec().out.any { it.contains("uid=0") }
        }.getOrDefault(false)
    }

    fun isDaemonRunning(): Boolean {
        return runCatching {
            val res = Shell.cmd(
                "if [ -f ${CoreConstants.ROOT_PID_FILE} ]; then " +
                        "PID=\$(cat ${CoreConstants.ROOT_PID_FILE}); " +
                        "case \"\$PID\" in ''|*[!0-9]*) echo DEAD;; " +
                        "*) if kill -0 \"\$PID\" 2>/dev/null && " +
                        "[ -e /proc/\$PID/exe ] && " +
                        ownedPid("PID") + "; " +
                        "then echo ALIVE; else echo DEAD; fi;; esac; " +
                        "else echo DEAD; fi"
            ).exec()
            res.isSuccess && res.out.any { it.trim() == "ALIVE" }
        }.getOrDefault(false)
    }

    internal suspend fun awaitAdoptableController(
        provider: org.mihomet.app.data.api.MihomoApiClientProvider,
        readinessTimeoutMillis: Long,
        onReady: (Map<String, Int>) -> Unit
    ): Boolean {
        val owner = daemonOwnershipMarker() ?: return false
        val saved = Shell.cmd("cat ${CoreConstants.ROOT_CONFIG_PATH}").exec()
        if (!saved.isSuccess) return false
        val yaml = saved.out.joinToString("\n")
        val root = runCatching { org.mihomet.app.core.config.ConverterSupport.newYaml().load<Any>(yaml) as? Map<*, *> }.getOrNull() ?: return false
        val binding = TProxyBinding.fromRuntime(root) ?: return false
        val owners = org.mihomet.app.core.config.RouteCompiler.rootOwners(root) ?: return false
        val controller = root["external-controller"] as? String ?: return false
        val port = controller.removePrefix("${CoreConstants.DEFAULT_CONTROLLER_HOST}:").toIntOrNull() ?: return false
        val secret = root["secret"] as? String ?: return false
        if (port !in 1..65535 || secret.isBlank()) return false
        val requirements = try {
            org.mihomet.app.core.capabilities.CoreRequirements.forYaml(yaml)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        if (requirements.isNotEmpty()) {
            val controller = MihomoApiClient(
                host = CoreConstants.DEFAULT_CONTROLLER_HOST,
                port = port,
                secret = secret
            )
            val report = try {
                withTimeoutOrNull(readinessTimeoutMillis) {
                    controller.getCapabilityReport().getOrNull()
                }
            } finally {
                controller.close()
            }
            try {
                org.mihomet.app.core.capabilities.CoreCapabilities.requireForAdoption(requirements, report)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: org.mihomet.app.core.AppException) {
                return false
            }
        }
        if (!ownsTproxyListeners(owner, binding)) return false
        provider.bindRuntime(port, secret)
        val ready = withTimeoutOrNull(readinessTimeoutMillis) {
            provider.awaitCurrent().hasLoadedProxyMap()
        } ?: false
        if (!ready || daemonOwnershipMarker() != owner) return false
        onReady(owners)
        return true
    }

    internal fun ownsTproxyListeners(owner: String, binding: TProxyBinding): Boolean {
        val pid = owner.substringBefore(':').toIntOrNull()?.takeIf { it > 0 } ?: return false
        val result = Shell.cmd(binding.socketCheck(pid)).exec()
        return result.isSuccess && result.out.singleOrNull() == "READY" && daemonOwnershipMarker() == owner
    }

    internal fun daemonOwnershipMarker(): String? {
        val result = Shell.cmd(buildDaemonOwnershipMarkerCommand()).exec()
        return result.out.singleOrNull()?.trim()?.takeIf { result.isSuccess && it.matches(Regex("[0-9]+:[0-9]+:[0-9]+:[0-9]+")) }
    }

    internal fun buildDaemonOwnershipMarkerCommand(): String =
        "if [ -f ${CoreConstants.ROOT_PID_FILE} ]; then " +
            "PID=\$(cat ${CoreConstants.ROOT_PID_FILE}); " +
            "case \"\$PID\" in ''|*[!0-9]*) ;; " +
            "*) if kill -0 \"\$PID\" 2>/dev/null && [ -e /proc/\$PID/exe ] && " +
            ownedPid("PID") + "; then " +
            "echo \"\$PID:\$(stat -Lc %d:%i /proc/\$PID/exe 2>/dev/null):${startTicks("PID")}\"; fi;; esac; fi"

    fun startDaemon(configPath: String, binaryPath: String = CoreConstants.ROOT_BIN_PATH, identity: String? = null): Result<Int> = runCatching {
        require(binaryPath == CoreConstants.ROOT_BIN_PATH || binaryPath.matches(Regex(Regex.escape(CoreConstants.ROOT_EXECUTABLE_LEASE_PREFIX) + "[a-f0-9-]{36}")))
        // Stop any running instance first
        stopDaemon().getOrThrow()

        // 1. OnePlus / Realme / ColorOS Android 16 fix: snapshot the custom OEM
        //    DNS reject chains in the kernel's own iptables-save format (F09 —
        //    quoted arguments like `--comment "text with spaces"` survive any
        //    re-tokenization), then flush them for the daemon lifetime.
        //    Without the snapshot the OEM rules would be lost forever;
        //    stopDaemon / [maybeRestoreOplusChains] replay them afterwards.
        //    H2: the flush block first replays any snapshot left over from a
        //    crashed session, stages + verifies each fresh snapshot in a temp
        //    file before atomically publishing it, and flushes a chain ONLY
        //    when its own snapshot was verified (audit N04: a partial
        //    iptables-save output must never destroy the OEM rules).
        Shell.cmd(*buildOplusFlushCommands().toTypedArray()).exec()

        // 2. Save and turn off Android Private DNS (prevents DoT port 853 validation failures)
        Shell.cmd(
            "PREV_DNS=\$(settings get global private_dns_mode 2>/dev/null); " +
            "if [ -n \"\$PREV_DNS\" ] && [ \"\$PREV_DNS\" != \"null\" ] && [ \"\$PREV_DNS\" != \"off\" ]; then " +
            "echo \"\$PREV_DNS\" > ${CoreConstants.ROOT_RUN_DIR}/.prev_dns; " +
            "settings put global private_dns_mode off; fi"
        ).exec()

        // 3. Launch the daemon via the command builder
        val res = Shell.cmd(buildStartDaemonCommands(configPath, binaryPath, identity).joinToString(" && ") { "{ $it; }" }).exec()

        if (!res.isSuccess) {
            throw IllegalStateException("Failed to start Mihomo daemon: ${res.err.joinToString("\n")}")
        }

        val pid = res.out.lastOrNull()?.trim()?.toIntOrNull()
            ?: throw IllegalStateException("Could not retrieve daemon PID")

        pid
    }

    /**
     * Restores Android Private DNS left over from a crashed previous root session.
     *
     * [startDaemon] saves the current private_dns_mode into .prev_dns and switches
     * it off; [stopDaemon] restores it and removes the marker. If the app process
     * or the daemon crashed, stopDaemon() never ran and Private DNS stays off.
     * On the next root start, an existing .prev_dns while no daemon is running is
     * therefore a crash signal: restore the saved mode and delete the marker.
     * The subsequent startDaemon() re-saves the restored value and disables
     * Private DNS again for the fresh session.
     *
     * Called from RootTProxyService.startProxy() before the daemon is started.
     */
    fun maybeRestorePrivateDns() {
        if (isDaemonRunning()) return
        runCatching {
            Shell.cmd(
                "if [ -f ${CoreConstants.ROOT_RUN_DIR}/.prev_dns ]; then " +
                        "RESTORE_DNS=\$(cat ${CoreConstants.ROOT_RUN_DIR}/.prev_dns 2>/dev/null); " +
                        "if [ -n \"\$RESTORE_DNS\" ]; then settings put global private_dns_mode \"\$RESTORE_DNS\"; fi; " +
                        "rm -f ${CoreConstants.ROOT_RUN_DIR}/.prev_dns; fi"
            ).exec()
        }
    }

    /**
     * Crash-recovery path for the OEM DNS reject chains saved by
     * [buildSaveOplusCommands]: if the app process died before [stopDaemon] ran,
     * the chains stay flushed while the save files survive, and a later save
     * would overwrite them with the already-emptied chains — the OEM rules
     * would be lost forever. While no daemon is running, existing save files
     * are therefore a crash signal: replay the saved rules (deleting the files
     * only on a successful replay) and keep them on failure. The subsequent
     * startDaemon() re-saves the restored chains and flushes them again for the
     * fresh session (startDaemon also implicitly recovers via its leading
     * stopDaemon(), so this is the explicit safe entry point for callers
     * mirroring [maybeRestorePrivateDns]).
     */
    fun maybeRestoreOplusChains() {
        if (isDaemonRunning()) return
        runCatching { restoreOplusChains() }
    }

    fun stopDaemon(): Result<Unit> = runCatching {
        val failures = buildStopDaemonCommands().mapIndexedNotNull { index, command ->
            val result = Shell.cmd(command).exec()
            if (result.isSuccess) {
                null
            } else {
                val details = (result.err + result.out)
                    .filter { it.isNotBlank() }
                    .takeLast(3)
                    .joinToString("; ")
                    .take(300)
                "command[$index] failed${details.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}"
            }
        }
        if (failures.isNotEmpty()) {
            throw IllegalStateException("Failed to stop root daemon: ${failures.joinToString("; ")}")
        }
        if (isDaemonRunning()) {
            throw IllegalStateException("Root daemon is still running after stop")
        }
    }

    /**
     * Pure builder for the daemon launch commands: prepare the run dir, spawn the
     * mihomo binary with gid 3005 (net_admin) for Android network permissions and
     * capture its PID. The PID is read back by the last command so [startDaemon]
     * can return it.
     */
    fun buildStartDaemonCommands(configPath: String, binaryPath: String = CoreConstants.ROOT_BIN_PATH, identity: String? = null): List<String> = listOf(
        "mkdir -p ${CoreConstants.ROOT_RUN_DIR}",
        // Find busybox to run daemon with gid 3005 (net_admin) for Android network permissions
        "BUSYBOX=\$(which busybox 2>/dev/null || ls /data/adb/*/bin/busybox 2>/dev/null | head -n 1); " +
                "if [ -n \"\$BUSYBOX\" ] && [ -x \"\$BUSYBOX\" ]; then EXEC_PREFIX=\"\$BUSYBOX setuidgid 0:3005\"; else EXEC_PREFIX=\"\"; fi; " +
                "nohup \$EXEC_PREFIX $binaryPath -d ${CoreConstants.ROOT_RUN_DIR} -f \"$configPath\" > ${CoreConstants.ROOT_LOG_FILE} 2>&1 & echo \$! > ${CoreConstants.ROOT_PID_FILE}",
        if (identity == null) "true" else {
            val inode = identity.substringBeforeLast(':')
            require(inode.matches(Regex("[0-9]+:[0-9]+")))
            "PID=\$(cat ${CoreConstants.ROOT_PID_FILE}); N=0; " +
                "echo \"$inode:${startTicks("PID")}\" > ${CoreConstants.ROOT_EXECUTABLE_ID_FILE}; " +
                "while [ \"\$(stat -Lc %d:%i /proc/\$PID/exe 2>/dev/null)\" != '$inode' ]; do " +
                "N=\$((N+1)); [ \$N -le 50 ] || exit 1; sleep 0.02; done; " +
                "echo \"$inode:${startTicks("PID")}\" > ${CoreConstants.ROOT_EXECUTABLE_ID_FILE}"
        },
        "cat ${CoreConstants.ROOT_PID_FILE}"
    ).filter { it != "true" }

    /**
     * Pure builder for the daemon stop commands: SIGTERM then SIGKILL via the
     * pid file with executable/start-time ownership rechecked before each signal,
     * restore of Android Private DNS saved by [startDaemon],
     * and restore of the OEM DNS reject chains snapshotted by
     * [buildSaveOplusCommands] (appended after the Private DNS block so a crash
     * mid-stop still leaves the DNS marker last).
     */
    fun buildStopDaemonCommands(): List<String> = listOf(
        "if [ -f ${CoreConstants.ROOT_PID_FILE} ]; then " +
                "PID=\$(cat ${CoreConstants.ROOT_PID_FILE}); " +
                "case \"\$PID\" in ''|*[!0-9]*) ;; " +
                "*) if kill -0 \"\$PID\" 2>/dev/null && " +
                "[ -e /proc/\$PID/exe ] && " +
                ownedPid("PID") + "; then " +
                "kill -15 \"\$PID\" 2>/dev/null; " +
                "sleep 0.2; " +
                "if " + ownedPid("PID") + "; then kill -9 \"\$PID\" 2>/dev/null; fi; " +
                "sleep 0.1; " +
                "if kill -0 \"\$PID\" 2>/dev/null && " + ownedPid("PID") + "; then exit 1; fi; " +
                "fi;; esac; " +
                "rm -f ${CoreConstants.ROOT_PID_FILE} ${CoreConstants.ROOT_EXECUTABLE_ID_FILE}; " +
                "fi; ",
        "if [ -f ${CoreConstants.ROOT_RUN_DIR}/.prev_dns ]; then " +
                "RESTORE_DNS=\$(cat ${CoreConstants.ROOT_RUN_DIR}/.prev_dns 2>/dev/null); " +
                "if [ -n \"\$RESTORE_DNS\" ]; then settings put global private_dns_mode \"\$RESTORE_DNS\"; fi; " +
                "rm -f ${CoreConstants.ROOT_RUN_DIR}/.prev_dns; fi"
    ) + buildRestoreOplusCommands()

    /**
     * Pure builder for the OEM (OnePlus / Realme / ColorOS) chain handling step
     * of [startDaemon] (audit N04 / H2), in two stages:
     *
     *  1. [buildRestoreOplusCommands] — replay any snapshot left over from a
     *     crashed previous session. This MUST run before the fresh save: a new
     *     snapshot would otherwise overwrite the only surviving copy of the OEM
     *     rules (a save file still present while no daemon runs means the
     *     previous stop-time restore never succeeded).
     *  2. [buildSaveOplusCommands] — take the fresh, content-verified snapshot
     *     of both families and flush a family's chain ONLY inside the verified
     *     branch of its own save command (the shell realization of the
     *     "snapshotOk" flag — see there).
     *
     * Documented trade-off (reverses the pre-H2 "flush anyway" behaviour): when
     * a family's snapshot fails while its chain still has rules (e.g. a partial
     * `iptables-save` output), that chain is NOT flushed — the OEM DNS reject
     * rules stay active, so root mode may be partially broken for this session
     * (the OEM chain keeps rejecting DNS queries), but the user's OEM rules are
     * never destroyed. The remaining start commands (Private DNS switch-off,
     * daemon launch) still run either way. A genuinely empty chain (exists, no
     * rules) is conservatively reported as a failed snapshot too — harmless,
     * since there is nothing to flush or preserve.
     */
    fun buildOplusFlushCommands(): List<String> =
        buildRestoreOplusCommands() + buildSaveOplusCommands()

    /**
     * Pure builder for the OEM chain snapshot + gated flush (F09 + H2 + N04):
     * per address family, gate on the chain's existence via `-nL` (exit code —
     * never "grep with empty output as success"), dump the chain with
     * `iptables-save`/`ip6tables-save` filtered to the chain's own `-A` rule
     * lines into the family's STAGING file
     * ([CoreConstants.ROOT_OPLUS_RULES_V4_TMP_FILE] /
     * [CoreConstants.ROOT_OPLUS_RULES_V6_TMP_FILE]), verify the staging file
     * (non-empty AND containing `-A <chain>` lines), and only then publish it
     * over the family's save file and flush the chain.
     *
     * The publish is `cp` + `rm` (audit N04: resilient to partial mv failures)
     * and the flush is gated on the publish SUCCEEDING: the pre-N04
     * `mv -f; flush` sequence flushed the chain even when the mv failed,
     * destroying the OEM rules without any published backup. Now the chain is
     * emptied if and only if THIS run verified a fresh snapshot AND published
     * it; a failed publish logs "OEM snapshot publish failed; rules preserved"
     * and keeps both the staging file (still the only copy) and the chain.
     *
     * The iptables-save format carries the kernel's own quoting (e.g.
     * `--comment "text with spaces"`), so replaying the lines through
     * `iptables-restore` can never mis-tokenize a rule — unlike the historical
     * `iptables -S` + line-by-line shell replay, which broke on word-splitting.
     * Jump rules from OTHER chains (e.g. `-A OUTPUT -j fw_OUTPUT_oplus_dns`)
     * are deliberately filtered out: the restore appends (`--noflush`) and such
     * a replay would duplicate the jump on every session.
     *
     * The flush is the LAST statement of the VERIFIED+PUBLISHED branch of the
     * save's own `if` — the shell realization of the "snapshotOk" flag. A gate
     * on the published file (`[ -s saveFile ] && flush`) would be weaker: a
     * STALE save file (kept by a failed restore earlier in this batch) would
     * look exactly like a fresh one and still trigger the flush, destroying
     * rules the failed dump never captured. Inside the branch, the flush runs
     * if and only if THIS run verified and published a fresh snapshot.
     *
     * Failure handling (H2/N04): a failed or empty dump removes only the
     * staging file and logs the "snapshot failed; rules preserved" warning —
     * the chain is NOT flushed (the OEM rules stay active; root mode may be
     * partially broken for the session, the documented trade-off), a previous
     * save file is NEVER deleted (it may be the only surviving copy when an
     * earlier stop-time restore failed), and the remaining start commands
     * still run. A missing chain clears the staging file only; the save files
     * themselves are owned by the restore step (consumed on success, kept on
     * failure, deleted when invalid).
     */
    fun buildSaveOplusCommands(): List<String> = listOf(
        "mkdir -p ${CoreConstants.ROOT_RUN_DIR}",
        saveOplusChainCommand(
            "iptables", "iptables-save",
            CoreConstants.ROOT_OPLUS_RULES_V4_FILE, CoreConstants.ROOT_OPLUS_RULES_V4_TMP_FILE
        ),
        saveOplusChainCommand(
            "ip6tables", "ip6tables-save",
            CoreConstants.ROOT_OPLUS_RULES_V6_FILE, CoreConstants.ROOT_OPLUS_RULES_V6_TMP_FILE
        )
    )

    /**
     * Pure builder for the OEM chain restore (F09 + H2): per address family,
     * only when the save file exists, is non-empty AND contains the chain's own
     * `-A` rule lines (an empty or corrupted snapshot is garbage and is removed
     * instead of being fed to `iptables-restore`), recreate the chain if it
     * disappeared, then feed the saved rule lines through
     * `iptables-restore`/`ip6tables-restore --noflush` as an `*filter` stream.
     * The restore binary parses the kernel's own quoting, so rules with spaces
     * or quotes in `--comment` survive; `--noflush` APPENDS to the existing
     * table — our startup flushed the chain, so the replay refills it without
     * touching any other rule. The save file is deleted ONLY after a successful
     * restore; on failure it is KEPT for the next attempt / manual recovery and
     * the failure is logged on stderr (audit N04: never consume the snapshot on
     * a failed restore). Old-format snapshots (plain `-A` rule lines from the
     * previous line-replay implementation) are valid stream content and restore
     * unchanged.
     */
    fun buildRestoreOplusCommands(): List<String> = listOf(
        restoreOplusChainCommand("iptables", CoreConstants.ROOT_OPLUS_RULES_V4_FILE),
        restoreOplusChainCommand("ip6tables", CoreConstants.ROOT_OPLUS_RULES_V6_FILE)
    )

    private fun saveOplusChainCommand(
        tool: String,
        saveTool: String,
        rulesFile: String,
        tmpFile: String
    ): String =
        "if $tool -t filter -nL ${CoreConstants.OPLUS_DNS_CHAIN} >/dev/null 2>&1; then " +
                "$saveTool -t filter 2>/dev/null | grep -E '^-A ${CoreConstants.OPLUS_DNS_CHAIN} ' > $tmpFile 2>/dev/null; " +
                "if [ -s $tmpFile ] && grep -qE '^-A ${CoreConstants.OPLUS_DNS_CHAIN} ' $tmpFile 2>/dev/null; then " +
                // N04: publish via cp + rm (resilient to partial mv failures) and
                // gate the flush on the publish succeeding — the pre-N04
                // `mv -f; flush` sequence flushed the chain even when the mv
                // failed, destroying rules without a published backup.
                "if cp -f $tmpFile $rulesFile 2>/dev/null && rm -f $tmpFile 2>/dev/null; then " +
                // H2: the flush is the last statement of the VERIFIED+PUBLISHED
                // branch — the shell "snapshotOk" flag. A [ -s rulesFile ] gate
                // would also pass for a STALE snapshot kept by a failed restore
                // and still destroy the un-snapshotted chain rules.
                "$tool -t filter -F ${CoreConstants.OPLUS_DNS_CHAIN} 2>/dev/null || true; " +
                "else echo 'mihomet: warning: OEM snapshot publish failed; rules preserved' >&2; fi; " +
                "else rm -f $tmpFile; echo 'mihomet: warning: OEM chain snapshot failed; rules preserved' >&2; fi; " +
                "else rm -f $tmpFile; fi"

    private fun restoreOplusChainCommand(tool: String, rulesFile: String): String =
        "if [ -s $rulesFile ] && grep -qE '^-A ${CoreConstants.OPLUS_DNS_CHAIN} ' $rulesFile 2>/dev/null; then " +
                "$tool -t filter -N ${CoreConstants.OPLUS_DNS_CHAIN} 2>/dev/null || true; " +
                "if { echo '*filter'; grep -E '^-A ${CoreConstants.OPLUS_DNS_CHAIN} ' $rulesFile 2>/dev/null; echo COMMIT; } | $tool-restore --noflush 2>/dev/null; then " +
                "rm -f $rulesFile; " +
                "else echo 'mihomet: OEM chain restore failed; snapshot kept in $rulesFile' >&2; fi; " +
                "else rm -f $rulesFile; fi"

    /** Executes the OEM chain restore on the root shell (crash recovery path). */
    private fun restoreOplusChains() {
        Shell.cmd(*buildRestoreOplusCommands().toTypedArray()).exec()
    }
}
