package org.mihomet.app.core.firewall

import com.topjohnwu.superuser.Shell
import org.mihomet.app.data.preferences.FirewallEngineType
import org.mihomet.app.data.preferences.PerAppMode

class FirewallManager {
    private val nftablesEngine = NftablesEngine()
    private val iptablesEngine = IptablesEngine()

    private var activeEngine: FirewallEngine? = null

    fun detectEngine(preferred: FirewallEngineType): FirewallEngine {
        return when (preferred) {
            FirewallEngineType.NFTABLES -> nftablesEngine
            FirewallEngineType.IPTABLES -> iptablesEngine
            FirewallEngineType.AUTO -> {
                val hasNft = runCatching {
                    val result = Shell.cmd("nft --version").exec()
                    result.isSuccess && result.out.any { it.contains("nftables", ignoreCase = true) }
                }.getOrDefault(false)

                if (hasNft) nftablesEngine else iptablesEngine
            }
        }
    }

    fun setup(
        engineType: FirewallEngineType,
        tproxyPort: Int,
        dnsPort: Int,
        perAppMode: PerAppMode,
        appUids: Set<Int>,
        ipv6Enabled: Boolean,
        preferredInterface: String? = null
    ): Result<Unit> {
        val engine = detectEngine(engineType)
        val first = engine.setup(tproxyPort, perAppMode, appUids, ipv6Enabled, preferredInterface, dnsPort)
        if (first.isSuccess || engineType != FirewallEngineType.AUTO || engine !== nftablesEngine) {
            activeEngine = if (first.isSuccess) engine else null
            return first
        }
        // Fallback if nft binary exists but kernel lacks nft_tproxy / nft_nat / nft_redir.
        nftablesEngine.teardown(ipv6Enabled)
        return iptablesEngine.setup(tproxyPort, perAppMode, appUids, ipv6Enabled, preferredInterface, dnsPort).also { fallback ->
            activeEngine = if (fallback.isSuccess) iptablesEngine else null
        }
    }

    fun teardown(ipv6Enabled: Boolean): Result<Unit> {
        val r1 = nftablesEngine.teardown(ipv6Enabled)
        val r2 = iptablesEngine.teardown(ipv6Enabled)
        activeEngine = null
        return when {
            r1.isSuccess && r2.isSuccess -> Result.success(Unit)
            r1.isFailure -> r1
            else -> r2
        }
    }

    /** Rebinds fwmark-666 core traffic to the current physical network table. */
    fun refreshCoreRouting(ipv6Enabled: Boolean, preferredInterface: String? = null): Result<Unit> =
        refreshCoreRouting(ipv6Enabled, listOfNotNull(preferredInterface))

    fun refreshCoreRouting(ipv6Enabled: Boolean, preferredInterfaces: List<String>): Result<Unit> {
        if (activeEngine == null) {
            return Result.failure(IllegalStateException("firewall is not active"))
        }
        return runCatching {
            val defaultTable = DefaultTableProbe.detectAny(preferredInterfaces)
                ?: error("No usable physical-network routing table is available")
            for (command in FirewallEngine.buildCoreRoutingRefreshCommands(ipv6Enabled, defaultTable)) {
                val result = Shell.cmd(command).exec()
                if (!result.isSuccess) {
                    throw IllegalStateException("Failed to refresh core routing: $command")
                }
            }
        }
    }

    /** Removes stale core routing when no physical upstream is available. */
    fun clearCoreRouting(): Result<Unit> = runCatching {
        for (command in FirewallEngine.buildCoreRoutingClearCommands()) {
            val result = Shell.cmd(command).exec()
            if (!result.isSuccess) {
                throw IllegalStateException("Failed to clear core routing: $command")
            }
        }
    }
}
