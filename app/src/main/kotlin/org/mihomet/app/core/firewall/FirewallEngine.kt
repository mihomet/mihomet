package org.mihomet.app.core.firewall

import com.topjohnwu.superuser.Shell
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.preferences.PerAppMode

interface FirewallEngine {
    val name: String

    fun setup(
        tproxyPort: Int,
        perAppMode: PerAppMode,
        appUids: Set<Int>,
        ipv6Enabled: Boolean,
        preferredInterface: String? = null,
        dnsPort: Int = CoreConstants.DEFAULT_DNS_PORT
    ): Result<Unit>

    fun teardown(ipv6Enabled: Boolean): Result<Unit>

    companion object {
        /** Preserve the original sysctls once, publishing only a complete snapshot. */
        fun buildSysctlBackupCommands(): List<String> = buildList {
            val bak = CoreConstants.ROOT_SYSCTL_BACKUP_FILE
            val tmp = "$bak.tmp.\$\$"
            add("mkdir -p ${CoreConstants.ROOT_RUN_DIR}")
            val validSnapshot = "awk 'NF != 1 || \$1 !~ /^[0-9]+$/ { exit 1 } END { if (NR != 3) exit 1 }'"
            add(
                "if [ -f \"$bak\" ]; then $validSnapshot \"$bak\"; " +
                    "else umask 077; " +
                    "if { cat /proc/sys/net/ipv4/ip_forward && " +
                    "cat /proc/sys/net/ipv4/conf/all/rp_filter && " +
                    "cat /proc/sys/net/ipv4/conf/default/rp_filter; } > \"$tmp\" 2>/dev/null && " +
                    "$validSnapshot \"$tmp\" && mv -f \"$tmp\" \"$bak\"; then :; " +
                    "else rm -f \"$tmp\"; exit 1; fi; fi"
            )
        }

        /** Keep the snapshot until every restore was written and read back successfully. */
        fun buildSysctlRestoreCommands(): List<String> {
            val bak = CoreConstants.ROOT_SYSCTL_BACKUP_FILE
            return listOf(
                "if [ -f $bak ]; then " +
                    "IPFWD=\$(sed -n '1p' \"$bak\"); " +
                    "RPALL=\$(sed -n '2p' \"$bak\"); " +
                    "RPDEF=\$(sed -n '3p' \"$bak\"); " +
                    "case \"\$IPFWD:\$RPALL:\$RPDEF\" in " +
                    "[0-9]:[0-9]:[0-9]) ;; *) echo 'mihomet: invalid sysctl snapshot; kept at $bak' >&2; exit 1;; esac; " +
                    "if printf '%s\\n' \"\$IPFWD\" > /proc/sys/net/ipv4/ip_forward 2>/dev/null && " +
                    "[ \"\$(cat /proc/sys/net/ipv4/ip_forward 2>/dev/null)\" = \"\$IPFWD\" ] && " +
                    "printf '%s\\n' \"\$RPALL\" > /proc/sys/net/ipv4/conf/all/rp_filter 2>/dev/null && " +
                    "[ \"\$(cat /proc/sys/net/ipv4/conf/all/rp_filter 2>/dev/null)\" = \"\$RPALL\" ] && " +
                    "printf '%s\\n' \"\$RPDEF\" > /proc/sys/net/ipv4/conf/default/rp_filter 2>/dev/null && " +
                    "[ \"\$(cat /proc/sys/net/ipv4/conf/default/rp_filter 2>/dev/null)\" = \"\$RPDEF\" ]; then " +
                    "rm -f \"$bak\"; " +
                    "else echo 'mihomet: sysctl restore failed; snapshot kept at $bak' >&2; exit 1; fi; fi"
            )
        }

        /**
         * Rebinds core-owned traffic to the current physical network table after
         * Wi-Fi/mobile handover. The TPROXY local route is stable; only the
         * fwmark-666 rule must follow Android's newly selected default table.
         */
        fun buildCoreRoutingRefreshCommands(
            ipv6Enabled: Boolean,
            defaultTable: String
        ): List<String> {
            require(DefaultTableProbe.isSafeTable(defaultTable)) { "Invalid routing table" }
            return buildList {
                add(
                    "while ip rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} " +
                        "fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done"
            )
                add(
                    "ip rule add fwmark ${CoreConstants.CORE_ROUTING_MARK} lookup $defaultTable " +
                            "pref ${CoreConstants.POLICY_RULE_PREF_MAIN}"
                )
            // Always purge stale IPv6 core rules. When IPv6 is disabled, a rule
            // left by a previous session would still route marked core packets
            // into a dead interface table.
                add(
                    "while ip -6 rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} " +
                            "fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done"
                )
            if (ipv6Enabled) {
                    add(
                        "ip -6 rule add fwmark ${CoreConstants.CORE_ROUTING_MARK} lookup $defaultTable " +
                                "pref ${CoreConstants.POLICY_RULE_PREF_MAIN}"
                    )
            }
            }
        }

        /**
         * Removes only Mihomet's fwmark rule from both address families. This is
         * used when every physical upstream disappears: keeping the previous
         * lookup table would send marked core traffic into a stale vendor table
         * and leave the controller/DNS sockets stuck until the next handover.
         */
        fun buildCoreRoutingClearCommands(): List<String> = listOf(
            "while ip rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} " +
                    "fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done",
            "while ip -6 rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} " +
                    "fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done"
        )
    }
}

/**
 * Resolves Android's active physical-network routing table, with the main-table
 * default route as a fallback. Runtime setup fails closed when neither is usable;
 * [FALLBACK] exists only for deterministic pure command-builder defaults.
 */
internal object DefaultTableProbe {
    /** The Linux main routing table is a safe deterministic builder default. */
    const val FALLBACK = "main"
    private val safeTable = Regex("^[A-Za-z0-9_.-]{1,64}$")
    private val lookup = Regex("(?:^|\\s)lookup\\s+([^\\s]+)(?:\\s|$)")
    private val rejectedTables = setOf("local", "default", "unreachable", "blackhole", "prohibit", "throw")

    fun isSafeTable(value: String): Boolean =
        safeTable.matches(value) && value !in rejectedTables

    /**
     * Returns only a routing-table lookup that can actually carry a default
     * route. Android emits several policy rules, including local and throw
     * rules; selecting the first `lookup` token without checking its table can
     * blackhole marked core traffic after a vendor handover.
     *
     * [hasDefaultRoute] is injected for tests and for the root probe, where the
     * route table is queried with `ip route show table <name>`.
     */
    fun fromPolicyRules(
        output: String,
        hasDefaultRoute: (String) -> Boolean = { true }
    ): String? = output.lineSequence()
        .mapNotNull { line ->
            val body = line.substringAfter(':', missingDelimiterValue = "").trim()
            if (body.isEmpty()) return@mapNotNull null
            lookup.find(body)?.groupValues?.get(1)?.takeIf(::isSafeTable)
        }
        .firstOrNull(hasDefaultRoute)

    /** Returns the table name when the main table contains a usable default route. */
    fun fromMainRoutes(output: String, preferredInterface: String? = null): String? = output.lineSequence()
        .map { it.trim() }
        .filter(String::isNotEmpty)
        .any { hasUsableDefaultRoute(it, preferredInterface) }
        .let { hasDefault -> "main".takeIf { hasDefault } }

    fun containsUsableDefaultRoute(output: String, preferredInterface: String? = null): Boolean =
        output.lineSequence().any { hasUsableDefaultRoute(it, preferredInterface) }

    fun hasUsableDefaultRoute(line: String, preferredInterface: String? = null): Boolean {
        val tokens = line.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        if (tokens.firstOrNull() != "default") return false
        val devIndex = tokens.indexOf("dev")
        val device = tokens.getOrNull(devIndex + 1)
        return devIndex >= 0 && device != null && device != "lo" &&
            (preferredInterface == null || device == preferredInterface)
    }

    fun select(
        policyRules: String,
        mainRoutes: String,
        tableRoutes: Map<String, String> = emptyMap(),
        preferredInterface: String? = null
    ): String? = fromPolicyRules(policyRules) { table ->
        tableRoutes[table]?.let { containsUsableDefaultRoute(it, preferredInterface) }
            ?: tableRoutes.isEmpty()
    } ?: fromMainRoutes(mainRoutes, preferredInterface)

    /**
     * Finds a table carrying a default route. When Android reports the active
     * interface, prefer a table whose default route points to that interface;
     * this avoids selecting a stale Wi-Fi table while mobile data is active.
     */
    fun detect(preferredInterface: String? = null): String? =
        detectAny(listOfNotNull(preferredInterface))

    fun detectAny(preferredInterfaces: List<String>): String? {
        // A table without a matching active interface may belong to a network
        // that has already gone away. Callers must fail closed instead of
        // picking the first stale policy table.
        val candidates = preferredInterfaces.filter(::isSafeInterface).distinct()
        if (candidates.isEmpty()) return null
        val policyRules = runCatching {
            Shell.cmd("ip rule show").exec().out.joinToString("\n")
        }.getOrDefault("")
        val mainRoutes = runCatching {
            Shell.cmd("ip route show table main").exec().out.joinToString("\n")
        }.getOrDefault("")
        val tableRoutesCache = mutableMapOf<String, String>()
        for (safeInterface in candidates) {
            fromPolicyRules(policyRules) { table ->
                val routes = tableRoutesCache.getOrPut(table) {
                    runCatching {
                        Shell.cmd("ip route show table $table").exec().out.joinToString("\n")
                    }.getOrDefault("")
                }
                containsUsableDefaultRoute(routes, safeInterface)
            }?.let { return it }
            fromMainRoutes(mainRoutes, safeInterface)?.let { return it }
        }
        return null
    }

    internal fun isSafeInterface(value: String): Boolean = safeTable.matches(value)


}
