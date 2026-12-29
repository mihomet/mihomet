package org.mihomet.app.data.preferences

import org.mihomet.app.core.CoreConstants

enum class FirewallEngineType {
    AUTO,
    NFTABLES,
    IPTABLES
}

enum class PerAppMode {
    ALL,
    WHITELIST,
    BLACKLIST
}

enum class ProxyMode(val apiValue: String) {
    RULE("rule"),
    GLOBAL("global"),
    DIRECT("direct")
}

/**
 * Typed performance override layer (CMFA-style, minimal subset): these settings are
 * applied by [org.mihomet.app.core.config.ConfigGenerator] to ANY profile and always
 * take priority over the values coming from the profile YAML itself.
 */
object ProfileOverrides {
    /** Valid mihomo log-level values, in UI cycling order (info → warning → error → debug → silent). */
    val LOG_LEVELS = listOf("info", "warning", "error", "debug", "silent")

    /** Fallback when the stored/constructed log-level value is not a valid core value. */
    const val DEFAULT_LOG_LEVEL = "info"

    fun isValidLogLevel(level: String): Boolean = level in LOG_LEVELS
}

/**
 * TUN interface options (Advanced settings): validated `tun.stack` values and the
 * MTU clamp range. Shared by [SettingsRepository] (persist/read-time sanitization),
 * [org.mihomet.app.core.config.ConfigGenerator] (generate-time sanitization) and the
 * VPN Builder in MihometVpnService (interface MTU).
 */
object TunOptions {
    /** Valid mihomo `tun.stack` values, in UI cycling order (gvisor → system → mixed). */
    val STACKS = listOf("gvisor", "system", "mixed")

    /** Fallback when the stored/constructed stack value is not a valid core value. */
    const val DEFAULT_STACK = "gvisor"

    /** CMFA/FlClash standard TUN MTU (gVisor-friendly large packets). */
    const val DEFAULT_MTU = 9000

    /**
     * MTU clamp bounds. 1280 is the IPv6 minimum link MTU (anything below cannot
     * even carry IPv6); 65535 is the largest MTU a Linux TUN device accepts.
     */
    const val MIN_MTU = 1280
    const val MAX_MTU = 65535

    fun isValidStack(stack: String): Boolean = stack in STACKS

    /** Unknown/garbage stacks fall back to [DEFAULT_STACK]. */
    fun sanitizeStack(stack: String?): String = stack?.takeIf { isValidStack(it) } ?: DEFAULT_STACK

    /**
     * Out-of-range MTUs are CLAMPED (not replaced by the default): any value inside
     * [MIN_MTU]..[MAX_MTU] is legal for both Android TUN and mihomo, so clamping
     * preserves user intent while guaranteeing a valid device MTU.
     */
    fun sanitizeMtu(mtu: Int?): Int = (mtu ?: DEFAULT_MTU).coerceIn(MIN_MTU, MAX_MTU)
}

/** Persisted marker of the last successfully started service mode (autostart signal). */
object LastRunMode {
    const val VPN = "vpn"
    const val ROOT = "root"
}

data class AppSettings(
    val isRootMode: Boolean = false,
    val firewallEngine: FirewallEngineType = FirewallEngineType.AUTO,
    val perAppMode: PerAppMode = PerAppMode.ALL,
    val selectedAppUids: Set<Int> = emptySet(),
    // User-defined always-direct domains (Routing screen). Bare TLDs allowed
    // ("ru" directs the whole zone); applied as prepended DOMAIN-SUFFIX rules.
    val userDirectDomains: Set<String> = emptySet(),
    val proxyMode: ProxyMode = ProxyMode.RULE,
    val selectedNodeName: String = "",
    val mixedPort: Int = CoreConstants.DEFAULT_MIXED_PORT,
    val tproxyPort: Int = CoreConstants.DEFAULT_TPROXY_PORT,
    val dnsPort: Int = CoreConstants.DEFAULT_DNS_PORT,
    val controllerPort: Int = CoreConstants.DEFAULT_CONTROLLER_PORT,
    val ipv6Enabled: Boolean = false,
    // Material You is the fresh-install default; DataStore preserves saved choices.
    val dynamicColor: Boolean = true,
    val darkTheme: Boolean = true,
    val amoledBlack: Boolean = false,
    // Theme accent color preset ID ("" = brand violet, "blue"/"teal"/etc)
    val accentColor: String = "",

    val showSpeedInNotification: Boolean = true,
    val allowXraySystemDns: Boolean = false,
    val allowLocalDns: Boolean = false,
    val customDns: String = "",
    val controllerSecret: String = "",
    val testUrl: String = "https://www.gstatic.com/generate_204",
    val testTimeoutMs: Int = 5000,
    // Typed profile override layer (applied by ConfigGenerator to any profile):
    val overrideUnifiedDelay: Boolean = false,
    val overrideTcpConcurrent: Boolean = true,
    val overrideLogLevel: String = ProfileOverrides.DEFAULT_LOG_LEVEL,
    val persistentLogging: Boolean = false,
    // Privacy-first product analytics. Disabled until the user explicitly opts in.
    val analyticsEnabled: Boolean = false,
    val overrideSnifferEnabled: Boolean = true,
    val localHttpPort: Int? = null,
    val localProxySniff: Boolean = false,
    // Built-in auto-balancer: synthesize an AUTO url-test group when the profile
    // has no balancer of its own. Excludes = newline-separated name substrings
    // (bridges, gaming nodes, …) removed from the balance pool.
    val autoBalancerEnabled: Boolean = true,
    val autoBalancerExcludes: String = "",
    val autoBalancerPreferDefault: Boolean = false,
    // Autostart on boot: the BootReceiver starts the last successfully started
    // service ([lastMode]) when this is enabled. Default off — starting a VPN
    // tunnel without the user watching is opt-in.
    val autoStartOnBoot: Boolean = false,
    // Root-only persistence helper: pairs boot restart with the battery exemption prompt.
    val rootPersistentMode: Boolean = false,
    // "vpn" | "root" | "" — persisted by the services after a successful start
    // (proxy signal for the boot receiver, see [LastRunMode]).
    val lastMode: String = "",
    // TUN interface options (non-root VPN mode), see [TunOptions].
    val tunStack: String = TunOptions.DEFAULT_STACK,
    val tunMtu: Int = TunOptions.DEFAULT_MTU,
    // CMFA bypassPrivateNetwork pattern: route everything EXCEPT private networks
    // into the tunnel (see CoreConstants.TUN_BYPASS_LAN_ROUTES_*).
    val bypassLan: Boolean = false,
    // CMFA/FlClash allowBypass pattern: let apps that explicitly opt in route AROUND
    // the VPN (VpnService.Builder.allowBypass, API 29+). Default off.
    val vpnAllowBypass: Boolean = false,
    // CMFA/FlClash setHttpProxy pattern: publish the local mihomo HTTP proxy to apps
    // inside the VPN profile (VpnService.Builder.setHttpProxy, API 29+). Requires
    // ConfigGenerator to re-enable the mixed-port listener for the VPN session —
    // a conscious user opt-in (the listener is otherwise removed for security).
    val vpnHttpProxy: Boolean = false,
    // Battery-optimization prompt (FlClash BatteryPlugin pattern): shown at most
    // ONCE per install. Set the moment the one-time dialog is displayed, so an
    // interrupted prompt never nags again.
    val battPromptShown: Boolean = false,
    // Global subscription identity (Settings → Subscriptions; merge precedence
    // profile custom headers > these > built-in defaults — see
    // SubscriptionRequestPlan):
    // Custom User-Agent for subscription downloads; blank = the built-in
    // honest default chain (SubscriptionRepository.UA_FALLBACK_CHAIN).
    val subscriptionUserAgent: String = "",
    // Whether the `x-hwid` device header is sent with subscription downloads
    // (Happ/Incy panel device binding). Default on — legacy behavior.
    val sendHwid: Boolean = true,
    // User override of the `x-hwid` value; blank = the device-derived id
    // (HwidProvider). Only consulted while [sendHwid] is on.
    val customHwid: String = "",
    val localProxy: LocalProxyLogin? = null
) {
    fun isLocalPortInvalid() = mixedPort !in 1024..65535 ||
        mixedPort in listOf(controllerPort, dnsPort, tproxyPort, CoreConstants.DEFAULT_REDIR_PORT) ||
        localHttpPort != null && (localHttpPort !in 1024..65535 ||
            localHttpPort in listOf(mixedPort, controllerPort, dnsPort, tproxyPort, CoreConstants.DEFAULT_REDIR_PORT))
}

data class LocalProxyLogin(val password: String) {
    init { require(password.matches(Regex("[a-f0-9]{32}"))) }
    val username: String get() = "mihomet"
    override fun toString() = "LocalProxyLogin(<hidden>)"
}
