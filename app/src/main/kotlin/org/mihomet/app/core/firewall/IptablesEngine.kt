package org.mihomet.app.core.firewall

import android.util.Log
import com.topjohnwu.superuser.Shell
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.preferences.PerAppMode

/**
 * One shell command of a firewall setup batch, tagged with its criticality
 * (audit N03).
 *
 * In libsu 5.2.2 the result code of a multi-command batch is the code of its
 * LAST command, so a batch that ends with a self-guarded (`|| true`) command
 * reported success even when earlier critical commands (chain creation, TPROXY
 * rules, policy routing) had failed — e.g. on a kernel without the TPROXY
 * target the whole setup "succeeded" while not a single rule was applied. The
 * engines therefore split their batches: [mandatory] commands run ONE PER
 * SHELL CALL with an individual exit-code check (any failure aborts the setup
 * and triggers the caller's rollback), while the remaining self-guarded
 * commands (IPv6 block when IPv6 is off, rp_filter relaxations, legacy flushes)
 * keep their batched best-effort execution.
 */
data class FirewallSetupCommand(
    val cmd: String,
    val mandatory: Boolean
)

/**
 * Executes the accumulated self-guarded optional commands as one batch
 * (audit N03 — optional commands keep their batched best-effort execution)
 * and clears [batch]. Returns the batch result, or null when nothing was
 * accumulated.
 */
internal fun flushOptionalBatch(batch: MutableList<String>): Shell.Result? {
    if (batch.isEmpty()) return null
    val result = Shell.cmd(*batch.toTypedArray()).exec()
    batch.clear()
    return result
}

/** Tail of a failed shell command's output for log/diagnostic messages. */
internal fun Shell.Result.errorTail(): String =
    (err + out).filter { it.isNotBlank() }.takeLast(3).joinToString("; ").take(300)

class IptablesEngine : FirewallEngine {
    override val name: String = "iptables"

    override fun setup(
        tproxyPort: Int,
        perAppMode: PerAppMode,
        appUids: Set<Int>,
        ipv6Enabled: Boolean,
        preferredInterface: String?,
        dnsPort: Int
    ): Result<Unit> = runCatching {
        // Resolve routing before changing firewall state. Never install rules that
        // pin core traffic to a guessed interface when the device has no route.
        val defaultTable = DefaultTableProbe.detect(preferredInterface)
            ?: error("No usable physical-network routing table is available")
        teardown(ipv6Enabled).getOrThrow()

        // 2..7. Apply the rule set with per-command verification (audit N03):
        // every mandatory command runs individually and aborts the setup on a
        // non-zero exit; the self-guarded optionals run as one best-effort
        // batch, preserving the command order.
        val specs = buildSetupSpecs(tproxyPort, perAppMode, appUids, ipv6Enabled, defaultTable, dnsPort)
        val optionalBatch = mutableListOf<String>()
        for (spec in specs) {
            if (spec.mandatory) {
                flushOptionalBatch(optionalBatch)
                val result = Shell.cmd(spec.cmd).exec()
                if (!result.isSuccess) {
                    throw RuntimeException("Failed: ${spec.cmd} (${result.errorTail()})")
                }
            } else {
                optionalBatch += spec.cmd
            }
        }
        val batchResult = flushOptionalBatch(optionalBatch)
        if (batchResult != null && !batchResult.isSuccess) {
            throw RuntimeException("Failed to apply iptables: ${batchResult.err.joinToString("\n")}")
        }

        // 8. Post-verification (audit N03): a batch result alone proved nothing
        //    (libsu reports only the LAST command's code) — the TPROXY rule must
        //    actually be present in the kernel. A missing rule throws and lets
        //    the caller's rollback path clean the half-applied state.
        verifyTproxyRulesApplied(ipv6Enabled)
    }

    override fun teardown(ipv6Enabled: Boolean): Result<Unit> = runCatching {
        // Audit N03: teardown failures are never silent — every command runs
        // individually and failed ones are collected and logged (the commands
        // themselves stay `|| true`-guarded, so the log fires only on real
        // shell-level breakage).
        val failed = mutableListOf<String>()
        for (cmd in buildTeardownCommands()) {
            val result = Shell.cmd(cmd).exec()
            if (!result.isSuccess) failed += "$cmd (${result.errorTail()})"
        }
        if (failed.isNotEmpty()) {
            Log.e(TAG, "iptables teardown: ${failed.size} command(s) failed:\n${failed.joinToString("\n")}")
        }
        // Belt-and-braces post-check: our mangle chains must be gone. A chain
        // that still exists means the kernel refused the cleanup — log it
        // instead of swallowing (audit N03: show the actual teardown errors).
        val leftovers = mutableListOf<String>()
        for (tool in listOf("iptables", "ip6tables")) {
            val leftover = Shell.cmd("$tool -t mangle -nL MIHOMET_PREROUTING 2>/dev/null").exec()
            if (leftover.isSuccess) {
                Log.e(TAG, "iptables teardown incomplete: $tool mangle chain MIHOMET_PREROUTING still present")
                leftovers += "$tool: MIHOMET_PREROUTING"
            }
        }
        if (failed.isNotEmpty() || leftovers.isNotEmpty()) {
            throw IllegalStateException(
                "iptables teardown incomplete: " + (failed + leftovers).joinToString("; ")
            )
        }
    }

    companion object {
        private const val TAG = "IptablesEngine"

        /** Executed individually, failure aborts the setup. */
        private fun m(cmd: String) = FirewallSetupCommand(cmd, mandatory = true)

        /** Batched best-effort (self-guarded with `|| true`). */
        private fun o(cmd: String) = FirewallSetupCommand(cmd, mandatory = false)

        /**
         * Chains flushed and deleted on teardown. MIHOMET_UIDS is no longer created by
         * [buildSetupSpecs] (per-app whitelist is expressed inline), but it stays here
         * so leftovers from older app versions are purged too.
         */
        private val MANGLE_CHAINS =
            listOf("MIHOMET_OUTPUT", "MIHOMET_PREROUTING", "MIHOMET_BYPASS", "MIHOMET_UIDS")

        /**
         * Pure builder for the iptables setup batch. [defaultTable] is the active
         * default network interface (Wi-Fi / mobile data) that fwmark-666 core traffic
         * must be routed to; at runtime it is resolved by [DefaultTableProbe.detect].
         *
         * Note: there is deliberately no dnsPort parameter. DNS interception is
         * destination-port-53 based and protocol-agnostic (both tcp and udp, see
         * [bypassChain]) — the core answers through its `dns.listen` socket no matter
         * which port the client's resolver config advertises, so the configured DNS
         * port plays no role in the firewall rules.
         */
        fun buildSetupCommands(
            tproxyPort: Int,
            perAppMode: PerAppMode,
            appUids: Set<Int>,
            ipv6Enabled: Boolean,
            defaultTable: String = DefaultTableProbe.FALLBACK,
            dnsPort: Int = CoreConstants.DEFAULT_DNS_PORT
        ): List<String> = buildSetupSpecs(tproxyPort, perAppMode, appUids, ipv6Enabled, defaultTable, dnsPort)
            .map { it.cmd }

        /**
         * Ordered [FirewallSetupCommand] specs behind [buildSetupCommands] (audit N03):
         * [FirewallSetupCommand.mandatory] commands are executed one per shell call
         * with an individual exit-code check; the rest run as one best-effort batch.
         *
         * The IPv6 policy rules (`ip -6 rule/route add`) are MANDATORY when
         * [ipv6Enabled] is true — the whole v6 pipeline is requested then, and a
         * silently skipped v6 policy rule would leave IPv6 traffic unproxied (the
         * pre-N03 `|| true` tails). When IPv6 is disabled the only v6 command is the
         * best-effort OUTPUT block rule.
         */
        fun buildSetupSpecs(
            tproxyPort: Int,
            perAppMode: PerAppMode,
            appUids: Set<Int>,
            ipv6Enabled: Boolean,
            defaultTable: String = DefaultTableProbe.FALLBACK,
            dnsPort: Int = CoreConstants.DEFAULT_DNS_PORT
        ) : List<FirewallSetupCommand> {
            require(DefaultTableProbe.isSafeTable(defaultTable)) { "Invalid routing table" }
            return buildList {
            // IP routing rules
            // Critical: Route Mihomo core traffic (fwmark 666) to physical network interface table.
            // First purge stale fwmark rules from previous sessions: a rule pointing at a dead
            // network (e.g. mobile data when the phone is now on Wi-Fi) blackholes every core
            // DNS query ("dns resolve failed: context deadline exceeded"). Deleting by pref AND
            // our fwmark (F10) — never by pref alone: a bare `pref 100` loop also deletes
            // foreign pref-100 rules belonging to other VPN/firewall apps sharing the netns.
            add(m("while ip rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done"))
            add(m("ip rule add fwmark ${CoreConstants.CORE_ROUTING_MARK} lookup $defaultTable pref ${CoreConstants.POLICY_RULE_PREF_MAIN}"))
            // Route marked packets to local loopback table 2025
            add(m("ip rule add fwmark ${CoreConstants.TPROXY_MARK_IPV4} table ${CoreConstants.POLICY_ROUTING_TABLE} pref ${CoreConstants.POLICY_RULE_PREF_LOCAL}"))
            add(m("ip route add local 0.0.0.0/0 dev lo table ${CoreConstants.POLICY_ROUTING_TABLE}"))
            // F10: snapshot the sysctls we are about to change into .sysctl.bak —
            // teardown writes the original values back
            addAll(FirewallEngine.buildSysctlBackupCommands().map(::m))
            add(m("echo 1 > /proc/sys/net/ipv4/ip_forward"))
            add(o("echo 2 > /proc/sys/net/ipv4/conf/all/rp_filter 2>/dev/null || true"))
            add(o("echo 2 > /proc/sys/net/ipv4/conf/default/rp_filter 2>/dev/null || true"))

            if (ipv6Enabled) {
                // Purge stale IPv6 fwmark rules symmetrically to the IPv4 purge above —
                // a leftover rule pointing at a dead network blackholes core DNS over IPv6.
                // Same F10 fwmark filter: foreign pref-100 v6 rules must survive.
                add(m("while ip -6 rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done"))
                // N03: mandatory when IPv6 is enabled — a skipped v6 policy rule
                // would silently leave IPv6 traffic unproxied.
                add(m("ip -6 rule add fwmark ${CoreConstants.CORE_ROUTING_MARK} lookup $defaultTable pref ${CoreConstants.POLICY_RULE_PREF_MAIN}"))
                add(m("ip -6 rule add fwmark ${CoreConstants.TPROXY_MARK_IPV6} table ${CoreConstants.POLICY_ROUTING_TABLE} pref ${CoreConstants.POLICY_RULE_PREF_LOCAL}"))
                add(m("ip -6 route add local ::/0 dev lo table ${CoreConstants.POLICY_ROUTING_TABLE}"))
            }

            // --- IPv4 mangle & DNS nat chains ---
            addAll(bypassChain("iptables").map(::m))
            addAll(outputChain("iptables", CoreConstants.TPROXY_MARK_IPV4, perAppMode, appUids).map(::m))
            addAll(preroutingChain("iptables", tproxyPort, CoreConstants.TPROXY_MARK_IPV4).map(::m))
            addAll(attachJumps("iptables").map(::m))
            addAll(dnsNatChain(dnsPort, perAppMode, appUids).map(::m))

            // --- IPv6 mangle chains ---
            // ip6tables and iptables maintain separate kernel rule sets: chains created
            // via iptables are invisible to ip6tables, so every chain must be mirrored.
            // The ip -6 policy rules above wait for fwmark ${TPROXY_MARK_IPV6} — without
            // the ip6tables marking below, IPv6 traffic would silently stay unproxied.
            if (ipv6Enabled) {
                addAll(bypassChainV6().map(::m))
                addAll(outputChain("ip6tables", CoreConstants.TPROXY_MARK_IPV6, perAppMode, appUids).map(::m))
                addAll(preroutingChain("ip6tables", tproxyPort, CoreConstants.TPROXY_MARK_IPV6).map(::m))
                addAll(attachJumps("ip6tables").map(::m))
            }

            // IPv6 Block when disabled (best-effort: kernel may lack ip6tables; TCP RST gives fast Happy Eyeballs fallback)
            if (!ipv6Enabled) {
                add(o("ip6tables -I OUTPUT 1 -m mark ! --mark ${CoreConstants.CORE_ROUTING_MARK} -j DROP 2>/dev/null || true"))
                add(o("ip6tables -I OUTPUT 1 ! -d ::1 -m mark ! --mark ${CoreConstants.CORE_ROUTING_MARK} -p tcp -j REJECT --reject-with tcp-reset 2>/dev/null || true"))
            }
            }
        }

        /**
         * N03 post-verification: [CoreConstants] chains are meaningless if the kernel
         * never accepted the rules — `iptables -t mangle -S MIHOMET_PREROUTING` must
         * list a TPROXY rule (`--tproxy-mark`); with [ipv6Enabled] the ip6tables
         * counterpart is verified too. Throwing here triggers the caller's rollback.
         */
        private fun verifyTproxyRulesApplied(ipv6Enabled: Boolean) {
            val tools = if (ipv6Enabled) listOf("iptables", "ip6tables") else listOf("iptables")
            for (tool in tools) {
                val result = Shell.cmd("$tool -t mangle -S MIHOMET_PREROUTING 2>/dev/null").exec()
                if (result.out.none { it.contains("--tproxy-mark") }) {
                    throw RuntimeException(
                        "TPROXY rules not applied: $tool -t mangle -S MIHOMET_PREROUTING has no --tproxy-mark rule " +
                                "(the kernel TPROXY target is missing or the chain is empty) ${result.errorTail()}"
                    )
                }
            }
        }

        /**
         * Pure builder for the iptables teardown batch. Detaches every jump, flushes and
         * deletes every chain in both address families, purges both fwmark rule families
         * and the local routes.
         */
        fun buildTeardownCommands(): List<String> = buildList {
            // Purge ALL our fwmark-666 rules, not just the one for the current default table —
            // rules left over from a session on another network would otherwise linger forever.
            // F10: filtered by our fwmark — foreign pref-100 rules survive.
            add(
                "while ip rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done; " +
                "while ip -6 rule del pref ${CoreConstants.POLICY_RULE_PREF_MAIN} fwmark ${CoreConstants.CORE_ROUTING_MARK} 2>/dev/null; do true; done; "
            )
            for (tool in listOf("iptables", "ip6tables")) {
                // every jump attached with -I must be detached with -D
                add("$tool -t mangle -D OUTPUT -p tcp -j MIHOMET_OUTPUT 2>/dev/null || true")
                add("$tool -t mangle -D OUTPUT -p udp -j MIHOMET_OUTPUT 2>/dev/null || true")
                add("$tool -t mangle -D PREROUTING -p tcp -j MIHOMET_PREROUTING 2>/dev/null || true")
                add("$tool -t mangle -D PREROUTING -p udp -j MIHOMET_PREROUTING 2>/dev/null || true")
                for (chain in MANGLE_CHAINS) {
                    add("$tool -t mangle -F $chain 2>/dev/null || true")
                }
                for (chain in MANGLE_CHAINS) {
                    add("$tool -t mangle -X $chain 2>/dev/null || true")
                }
            }
            add("iptables -t nat -D OUTPUT -p udp --dport 53 -j MIHOMET_DNS 2>/dev/null || true")
            add("iptables -t nat -D OUTPUT -p tcp --dport 53 -j MIHOMET_DNS 2>/dev/null || true")
            add("iptables -t nat -F MIHOMET_DNS 2>/dev/null || true")
            add("iptables -t nat -X MIHOMET_DNS 2>/dev/null || true")
            add("ip6tables -D OUTPUT ! -d ::1 -m mark ! --mark ${CoreConstants.CORE_ROUTING_MARK} -p tcp -j REJECT --reject-with tcp-reset 2>/dev/null || true")
            add("ip6tables -D OUTPUT -m mark ! --mark ${CoreConstants.CORE_ROUTING_MARK} -j DROP 2>/dev/null || true")
            add("ip rule del fwmark ${CoreConstants.TPROXY_MARK_IPV4} table ${CoreConstants.POLICY_ROUTING_TABLE} pref ${CoreConstants.POLICY_RULE_PREF_LOCAL} 2>/dev/null || true")
            add("ip route del local default dev lo table ${CoreConstants.POLICY_ROUTING_TABLE} 2>/dev/null || true")
            add("ip -6 rule del fwmark ${CoreConstants.TPROXY_MARK_IPV6} table ${CoreConstants.POLICY_ROUTING_TABLE} pref ${CoreConstants.POLICY_RULE_PREF_LOCAL} 2>/dev/null || true")
            add("ip -6 route del local default dev lo table ${CoreConstants.POLICY_ROUTING_TABLE} 2>/dev/null || true")
            // F10: restore the sysctls snapshotted by [buildSetupSpecs] — a no-op
            // when no backup exists (nothing was changed)
            addAll(FirewallEngine.buildSysctlRestoreCommands())
        }

        // ---------------------------------------------------------------------
        // Chain builders (shared between iptables / ip6tables where possible)
        // ---------------------------------------------------------------------

        /**
         * Bypass chain (IPv4): bypass local/private IPs UNLESS destination is port 53
         * (DNS interception) — for BOTH tcp and udp, so any DNS query to the router or
         * a private resolver is hijacked by the core (which answers from its own
         * `dns.listen` socket regardless of protocol). Multicast and broadcast stay
         * fully bypassed. Only tcp/udp ever reach this chain (the OUTPUT/PREROUTING
         * jumps are protocol-scoped); packets to private ranges with dport 53 fall
         * through into the trailing MARK/TPROXY rules.
         */
        private fun bypassChain(tool: String): List<String> = buildList {
            add("$tool -t mangle -N MIHOMET_BYPASS 2>/dev/null || $tool -t mangle -F MIHOMET_BYPASS")
            for (net in listOf("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")) {
                add("$tool -t mangle -A MIHOMET_BYPASS -d $net -p udp ! --dport 53 -j ACCEPT")
                add("$tool -t mangle -A MIHOMET_BYPASS -d $net -p tcp ! --dport 53 -j ACCEPT")
            }
            add("$tool -t mangle -A MIHOMET_BYPASS -d 224.0.0.0/4 -j ACCEPT")
            add("$tool -t mangle -A MIHOMET_BYPASS -d 255.255.255.255/32 -j ACCEPT")
        }

        /**
         * IPv6 counterpart of [bypassChain]: loopback, ULA and link-local are bypassed
         * (again except destination port 53 for either protocol — DNS interception),
         * IPv6 multicast stays fully bypassed.
         */
        private fun bypassChainV6(): List<String> = buildList {
            add("ip6tables -t mangle -N MIHOMET_BYPASS 2>/dev/null || ip6tables -t mangle -F MIHOMET_BYPASS")
            for (net in listOf("::1/128", "fc00::/7", "fe80::/10")) {
                add("ip6tables -t mangle -A MIHOMET_BYPASS -d $net -p udp ! --dport 53 -j ACCEPT")
                add("ip6tables -t mangle -A MIHOMET_BYPASS -d $net -p tcp ! --dport 53 -j ACCEPT")
            }
            add("ip6tables -t mangle -A MIHOMET_BYPASS -d ff00::/8 -j ACCEPT")
        }

        /**
         * Mangle OUTPUT chain (local application traffic).
         *
         * Packet outcome matrix (a packet leaves the chain with either the tproxy mark
         * -> diverted into the local routing table -> PREROUTING TPROXY, or unmarked ->
         * routed directly):
         *  - core packets (fwmark-666) and the core owner (root:net_admin) -> bypass;
         *  - local/private destinations -> bypass, EXCEPT destination port 53 over tcp
         *    or udp (DNS hijack: the core answers from its own resolver);
         *  - WHITELIST with uids: selected uids are MARKed (non-terminating) and keep
         *    the mark through the catch-all ACCEPT; every other app hits the catch-all
         *    ACCEPT unmarked -> direct;
         *  - WHITELIST with an EMPTY uid set: no uid rules and no catch-all ACCEPT —
         *    the trailing tcp/udp MARK rules capture everything, i.e. the mode behaves
         *    exactly like ALL. This matches the VPN engine, where Android routes every
         *    app when the allow list is absent, and the Routing screen hint
         *    (R.string.perapp_empty_whitelist) which promises "all traffic is proxied".
         *  - BLACKLIST: excluded uids hit their ACCEPT (direct); everyone else is marked;
         *  - ALL: everything tcp/udp is marked.
         *
         * NOTE the ordering is load bearing: the per-uid MARK rules must precede the
         * catch-all ACCEPT, otherwise the whitelist is inverted (marked packets would
         * never exist). Guarded by FirewallCommandsStrictTest.
         */
        private fun outputChain(
            tool: String,
            tproxyMark: Int,
            perAppMode: PerAppMode,
            appUids: Set<Int>
        ): List<String> = buildList {
            add("$tool -t mangle -N MIHOMET_OUTPUT 2>/dev/null || $tool -t mangle -F MIHOMET_OUTPUT")
            // Loop prevention: bypass Mihomo core mark (666) and core owner (root:net_admin 3005)
            add("$tool -t mangle -A MIHOMET_OUTPUT -m mark --mark ${CoreConstants.CORE_ROUTING_MARK} -j ACCEPT")
            add("$tool -t mangle -A MIHOMET_OUTPUT -m owner --uid-owner 0 --gid-owner 3005 -j ACCEPT")
            add("$tool -t mangle -A MIHOMET_OUTPUT -j MIHOMET_BYPASS")
            if (tool == "iptables") {
                // IPv4 port-53 DNS is redirected to Mihomo's dns.listen via nat OUTPUT (MIHOMET_DNS),
                // because Mihomo's tproxy listener does not hijack port 53.
                add("iptables -t mangle -A MIHOMET_OUTPUT -p udp --dport 53 -j ACCEPT")
                add("iptables -t mangle -A MIHOMET_OUTPUT -p tcp --dport 53 -j ACCEPT")
            }

            // An empty whitelist is semantically ALL (see the class doc above): no uid
            // rules are emitted and the trailing catch-all MARK rules stay reachable.
            val whitelistWithUids = perAppMode == PerAppMode.WHITELIST && appUids.isNotEmpty()

            // Per-App filtering in OUTPUT
            when {
                perAppMode == PerAppMode.BLACKLIST -> {
                    for (uid in appUids) {
                        // Excluded apps bypass the proxy entirely
                        add("$tool -t mangle -A MIHOMET_OUTPUT -m owner --uid-owner $uid -j ACCEPT")
                    }
                }
                whitelistWithUids -> {
                    // MARK is non-terminating: a whitelisted packet is marked, falls through
                    // the remaining owner rules and finally through the catch-all ACCEPT
                    // below while KEEPING its mark -> the fwmark policy rule diverts it to
                    // the tproxy path. Non-whitelisted apps hit the catch-all ACCEPT without
                    // a mark -> direct. Restricted to tcp/udp, the only protocols the
                    // TPROXY rules intercept (anything else must stay unmarked -> direct).
                    for (uid in appUids) {
                        for (proto in listOf("tcp", "udp")) {
                            add("$tool -t mangle -A MIHOMET_OUTPUT -p $proto -m owner --uid-owner $uid -j MARK --set-mark $tproxyMark")
                        }
                    }
                    add("$tool -t mangle -A MIHOMET_OUTPUT -j ACCEPT")
                }
                // PerAppMode.ALL and empty WHITELIST: no per-uid rules here —
                // the trailing rules below mark every tcp/udp packet.
            }

            if (!whitelistWithUids) {
                // Mark remaining traffic to divert to the local table -> lo -> PREROUTING.
                // (Only in WHITELIST mode with at least one uid the catch-all ACCEPT above
                // terminates every packet, making these trailing mark rules unreachable.)
                add("$tool -t mangle -A MIHOMET_OUTPUT -p tcp -j MARK --set-mark $tproxyMark")
                add("$tool -t mangle -A MIHOMET_OUTPUT -p udp -j MARK --set-mark $tproxyMark")
            }
        }

        /**
         * Mangle PREROUTING chain (TProxy interception of packets rerouted to lo).
         */
        private fun preroutingChain(tool: String, tproxyPort: Int, tproxyMark: Int): List<String> = buildList {
            add("$tool -t mangle -N MIHOMET_PREROUTING 2>/dev/null || $tool -t mangle -F MIHOMET_PREROUTING")
            // Inbound return traffic on rmnet_data*/wlan0 enters PREROUTING with mark=0; never TProxy it.
            add("$tool -t mangle -A MIHOMET_PREROUTING ! -i lo -j ACCEPT")
            add("$tool -t mangle -A MIHOMET_PREROUTING -m mark --mark ${CoreConstants.CORE_ROUTING_MARK} -j ACCEPT")
            add("$tool -t mangle -A MIHOMET_PREROUTING -j MIHOMET_BYPASS")
            val listenerAddress = if (tool == "ip6tables") CoreConstants.LOOPBACK_IPV6 else CoreConstants.LOOPBACK_IPV4
            add("$tool -t mangle -A MIHOMET_PREROUTING -p tcp -j TPROXY --on-ip $listenerAddress --on-port $tproxyPort --tproxy-mark $tproxyMark")
            add("$tool -t mangle -A MIHOMET_PREROUTING -p udp -j TPROXY --on-ip $listenerAddress --on-port $tproxyPort --tproxy-mark $tproxyMark")
        }

        private fun dnsNatChain(dnsPort: Int, perAppMode: PerAppMode, appUids: Set<Int>): List<String> = buildList {
            add("iptables -t nat -N MIHOMET_DNS 2>/dev/null || iptables -t nat -F MIHOMET_DNS")
            add("iptables -t nat -A MIHOMET_DNS -m mark --mark ${CoreConstants.CORE_ROUTING_MARK} -j ACCEPT")
            add("iptables -t nat -A MIHOMET_DNS -m owner --uid-owner 0 --gid-owner 3005 -j ACCEPT")
            add("iptables -t nat -A MIHOMET_DNS -d 127.0.0.0/8 -j ACCEPT")
            val whitelistWithUids = perAppMode == PerAppMode.WHITELIST && appUids.isNotEmpty()
            when {
                perAppMode == PerAppMode.BLACKLIST -> {
                    for (uid in appUids) {
                        add("iptables -t nat -A MIHOMET_DNS -m owner --uid-owner $uid -j ACCEPT")
                    }
                }
                whitelistWithUids -> {
                    for (uid in appUids) {
                        add("iptables -t nat -A MIHOMET_DNS -p udp --dport 53 -m owner --uid-owner $uid -j REDIRECT --to-ports $dnsPort")
                        add("iptables -t nat -A MIHOMET_DNS -p tcp --dport 53 -m owner --uid-owner $uid -j REDIRECT --to-ports $dnsPort")
                    }
                    add("iptables -t nat -A MIHOMET_DNS -j ACCEPT")
                }
            }
            if (!whitelistWithUids) {
                add("iptables -t nat -A MIHOMET_DNS -p udp --dport 53 -j REDIRECT --to-ports $dnsPort")
                add("iptables -t nat -A MIHOMET_DNS -p tcp --dport 53 -j REDIRECT --to-ports $dnsPort")
            }
            add("iptables -t nat -I OUTPUT 1 -p udp --dport 53 -j MIHOMET_DNS")
            add("iptables -t nat -I OUTPUT 1 -p tcp --dport 53 -j MIHOMET_DNS")
        }

        /** Attach the user chains to the built-in OUTPUT / PREROUTING hooks. */
        private fun attachJumps(tool: String): List<String> = listOf(
            "$tool -t mangle -I OUTPUT 1 -p tcp -j MIHOMET_OUTPUT",
            "$tool -t mangle -I OUTPUT 1 -p udp -j MIHOMET_OUTPUT",
            "$tool -t mangle -I PREROUTING 1 -p tcp -j MIHOMET_PREROUTING",
            "$tool -t mangle -I PREROUTING 1 -p udp -j MIHOMET_PREROUTING"
        )
    }
}
