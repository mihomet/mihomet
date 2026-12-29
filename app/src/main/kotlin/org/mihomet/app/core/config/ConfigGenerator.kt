package org.mihomet.app.core.config

import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.capabilities.DnsNonIpPolicy
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.root.TProxyBinding
import org.mihomet.app.core.dns.DnsCategory
import org.mihomet.app.core.dns.DnsPresets
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProfileOverrides
import org.mihomet.app.data.preferences.TunOptions
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.StringWriter

object ConfigGenerator {
    /** Both the editor and runtime must reject malformed feature patches without parser excerpts. */
    internal fun parseOverride(patch: String): Any? {
        val hasFeature = CoreRequirements.containsFeatureFields(patch)
        if (hasFeature) CoreRequirements.read(patch)
        return try {
            ConverterSupport.newYaml().load<Any>(patch).also {
                if (hasFeature && it is Map<*, *>) DnsNonIpPolicy.policies(it)
            }
        } catch (e: Exception) {
            if (hasFeature) throw AppException(AppErrorCode.CORE_REQUIREMENTS_INVALID)
            throw e
        }
    }

    /**
     * Whitelist of top-level profile keys that may pass from the user's (panel-supplied,
     * untrusted) profile YAML into the runtime config (audit P1 §2.1).
     *
     * Everything else — most notably `listeners`, `tunnels`, `external-ui`,
     * `external-controller`, `geox-url`, `geodata-*`, `interface-name`, `secret`,
     * `port`/`ports`, `allow-lan`, `bind-address`, `authentication`,
     * `skip-auth-prefixes`, `lan-allowed-ips` — is DROPPED before the override-patch
     * merge, and every dropped key produces a user-visible typed warning
     * ([ConversionWarning.ProfileKeyDropped], localized at display time by
     * [WarningLocalizer]).
     *
     * Rationale (audit §2.1): a malicious or careless subscription could otherwise
     * return `listeners: [{type: socks, port: 1080, listen: 0.0.0.0}]` or
     * `tunnels:` port-forwards — silently reopening an unauthenticated local proxy
     * or exposing the device's ports to the LAN. Geo-database sources (`geox-url`)
     * could point the core at attacker-controlled download URLs.
     */
    val ALLOWED_PROFILE_KEYS: Set<String> = setOf(
        "proxies", "proxy-groups", "proxy-providers",
        "rules", "rule-providers", "sub-rules",
        "dns", "sniffer", XrayLocalSniff.KEY, "tun", "hosts", "required-capabilities", "xray-observatories", DnsNonIpPolicy.CAPTURE
    )

    /**
     * Top-level keys the app ALWAYS enforces itself right after the profile merge
     * (security defaults, ports, controller, routing mode, log level, …). A profile
     * carrying them loses nothing — the app overwrites them with its own settings —
     * so dropping them is expected and SILENT. Only drops outside this set produce
     * a user-visible warning (listeners, tunnels, external-ui, …).
     */
    val APP_MANAGED_DROPPED_KEYS: Set<String> = setOf(
        "allow-lan", "bind-address",
        "mixed-port", "port", "socks-port", "tproxy-port", "redir-port", "routing-mark",
        "external-controller", "secret",
        "mode", "log-level", "ipv6", "unified-delay", "tcp-concurrent",
        "profile"
    )

    private val DEFAULT_FAKE_IP_FILTER = listOf(
        "+.lan",
        "+.local",
        "time.*.com",
        "ntp.*.com",
        "stun.*.*",
        "stun.*.*.*",
        "+.msftconnecttest.com",
        "connectivitycheck.gstatic.com",
        "captive.apple.com"
    )

    /**
     * Applies the profile-key whitelist in place: removes every top-level key not in
     * [ALLOWED_PROFILE_KEYS] from [configMap] and returns one typed
     * [ConversionWarning.ProfileKeyDropped] per dropped key (sorted for deterministic
     * UI ordering).
     */
    @Suppress("UNCHECKED_CAST")
    internal fun sanitizeProfileKeys(configMap: MutableMap<String, Any>): List<ConversionWarning> {
        val dropped = configMap.keys
            .map { it.toString() }
            .filter { it !in ALLOWED_PROFILE_KEYS }
            .distinct()
            .sorted()
        for (key in dropped) configMap.remove(key)
        return dropped
            .filter { it !in APP_MANAGED_DROPPED_KEYS }
            .map { ConversionWarning.ProfileKeyDropped(it) }
    }

    /**
     * Pure import-time helper: computes which top-level keys of a profile YAML would
     * be dropped by [sanitizeProfileKeys] WITHOUT mutating anything. Used by the
     * Profiles ViewModel to surface the warnings when a subscription is imported or
     * refreshed (the runtime generation drops the keys regardless — defense in depth).
     */
    fun profileKeyWarnings(yaml: String): List<ConversionWarning> {
        if (yaml.isBlank()) return emptyList()
        return try {
            val parsed = ConverterSupport.newYaml().load<Any>(yaml) ?: return emptyList()
            val map = (parsed as? Map<*, *>) ?: return emptyList()
            map.keys
                .map { it.toString() }
                .filter { it !in ALLOWED_PROFILE_KEYS }
                .filter { it !in APP_MANAGED_DROPPED_KEYS }
                .distinct()
                .sorted()
                .map { ConversionWarning.ProfileKeyDropped(it) }
        } catch (e: Exception) {
            // A profile that cannot even be parsed is reported by the converter /
            // fail-closed validation — no extra warnings here.
            emptyList()
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun generateRuntimeConfig(
        profileYamlContent: String,
        settings: AppSettings,
        tunFd: Int? = null,
        overridePatch: String = "",
        routes: RuntimeRoutes = RuntimeRoutes.Empty
    ): String = generateRuntimeConfigWithOutcome(
        profileYamlContent, settings, tunFd, overridePatch, routes = routes
    ).yaml

    /** A controller-only core for latency checks: no VPN, root or unauthenticated proxy listeners. */
    internal fun generateProbeConfig(profileYamlContent: String, settings: AppSettings): String =
        generateRuntimeConfigWithOutcome(profileYamlContent, settings, forProbe = true).yaml

    /**
     * Same generation as [generateRuntimeConfig], returning the dropped-profile-key
     * warnings alongside the YAML ([ConversionOutcome] — the same warnings channel the
     * converter uses, localized at display time by [WarningLocalizer]).
     */
    @Suppress("UNCHECKED_CAST")
    fun generateRuntimeConfigWithOutcome(
        profileYamlContent: String,
        settings: AppSettings,
        tunFd: Int? = null,
        overridePatch: String = "",
        forProbe: Boolean = false,
        routes: RuntimeRoutes = RuntimeRoutes.Empty,
        reuseRootRoutes: Boolean = false
    ): ConversionOutcome {
        // Fail-closed (P0): a broken or blank profile must NEVER degrade into an
        // empty config (no proxies/rules) — the core would start and route ALL
        // traffic to DIRECT while the UI shows "connected". Throwing here lets the
        // services refuse the core start (or fall back to the last known-good
        // runtime config) instead of silently losing the user's routing.
        if (profileYamlContent.isBlank()) {
            throw AppException(AppErrorCode.PROFILE_YAML_EMPTY)
        }
        val yaml = ConverterSupport.newYaml()
        val configMap: MutableMap<String, Any> = try {
            val parsed = yaml.load<Any>(profileYamlContent)
                ?: throw AppException(AppErrorCode.PROFILE_YAML_EMPTY)
            (parsed as? Map<String, Any>)?.toMutableMap()
                ?: throw AppException(
                    AppErrorCode.PROFILE_YAML_INVALID,
                    "document is ${parsed::class.simpleName}, expected a map"
                )
        } catch (e: AppException) {
            throw e
        } catch (e: Exception) {
            if (CoreRequirements.containsFeatureFields(profileYamlContent)) {
                org.mihomet.app.core.capabilities.CoreCapabilities.refuse()
            }
            throw AppException(AppErrorCode.PROFILE_YAML_INVALID, e.message ?: "unknown parse error", cause = e)
        }

        // Strip converted static answers before merging user overrides. Native YAML hosts stay intact.
        val importedDns = configMap["dns"] as? MutableMap<*, *>
        if (importedDns?.remove(XrayDnsHosts.MARKER) == true && settings.customDns.isNotBlank()) {
            configMap.remove("hosts")
        }

        val importedIpv4Only = importedDns?.remove(XrayDnsStrategy.IPV4_MARKER) == true && settings.customDns.isBlank()
        val retainedRequirements = CoreRequirements.read(profileYamlContent)
        val retainedDns = DnsNonIpPolicy.policies(configMap)
        val retainedCapture = DnsNonIpPolicy.capture(configMap, retainedDns)
        val retainedRules = configMap["rules"]

        // Profile-key whitelist (audit P1 §2.1): drop every top-level key the app does
        // not explicitly allow BEFORE the override patch is merged. Each dropped key
        // produces a user-visible warning (surfaced at import/refresh time through the
        // Profiles ViewModel, and returned by generateRuntimeConfigWithOutcome).
        val droppedKeyWarnings = sanitizeProfileKeys(configMap)

        // Per-profile override patch (P7): the user-authored YAML fragment is deep-merged
        // into the profile config BEFORE the mandatory app-managed keys are written below.
        // Because allow-lan / bind-address / ports / DNS / external-controller / secret are
        // written AFTER this merge, the patch can never weaken security (e.g. it CANNOT
        // enable allow-lan=true or move the controller to 0.0.0.0) — that is by design:
        // the patch may only add or override core-behaviour keys the app does not manage.
        val patch = overridePatch.trim()
        if (patch.isNotEmpty()) {
            val parsed = try {
                parseOverride(patch)
            } catch (e: AppException) {
                throw e
            } catch (_: Exception) {
                // Keep ignoring malformed legacy overrides saved by older clients.
                null
            }
            if (parsed is Map<*, *>) {
                val patchMap = LinkedHashMap<String, Any>(parsed.size)
                for ((k, v) in parsed) if (v != null) patchMap[k.toString()] = v
                deepMerge(configMap, patchMap)
            }
        }

        // Never silently retarget captured DNS or change the source rule's scope via a patch.
        // App-managed rules (UID checks, IPv6 guard, direct sites) keep their usual priority.
        if (retainedCapture != null && (configMap[DnsNonIpPolicy.CAPTURE] != retainedCapture ||
                configMap["rules"] != retainedRules)) {
            throw AppException(AppErrorCode.CORE_REQUIREMENTS_INVALID)
        }

        // Profile and override-patch listeners are never allowed to reach runtime config.
        // Root mode installs only its own loopback-bound transparent listeners below.
        // Only the session which compiled the rules can supply this private marker.
        configMap.remove(RouteCompiler.ROUTES_MARK)
        configMap.remove("listeners")
        configMap.remove("tproxy-port")
        configMap.remove("redir-port")

        // Standard ports & controllers
        // Security: no unauthenticated local proxy listener. All phone traffic enters
        // via TUN (VPN) or tproxy/redir (root); a mixed-port on 127.0.0.1 would let any
        // local app bypass per-app routing and expose the exit node to VPN detectors.
        configMap.remove("mixed-port")
        configMap.remove("port")
        configMap.remove("socks-port")
        if (forProbe) {
            configMap.remove("routing-mark")
            configMap.remove("tun")
        } else if (tunFd == null || tunFd < 0) {
            // TPROXY receives packets whose original destination is not a local address.
            // The transparent listener must therefore be looked up at loopback explicitly
            // by the firewall's --on-ip / nft `tproxy to` target, while bind-address stays
            // loopback so this unauthenticated listener is never exposed on LAN interfaces.
            val binding = TProxyBinding(settings.tproxyPort, settings.ipv6Enabled)
            if (!binding.validPorts(settings.dnsPort, settings.controllerPort)) {
                throw AppException(AppErrorCode.CORE_ROOT_PORT_CONFLICT)
            }
            configMap["listeners"] = binding.listeners()
            // REDIR is optional. Never let its fixed fallback port compete with a configured service.
            if (CoreConstants.DEFAULT_REDIR_PORT !in listOf(settings.tproxyPort, settings.dnsPort, settings.controllerPort)) {
                configMap["redir-port"] = CoreConstants.DEFAULT_REDIR_PORT
            }
            configMap["routing-mark"] = CoreConstants.CORE_ROUTING_MARK
            configMap.remove("tun")
        } else {
            // Non-root VPN mode: SO_MARK and TProxy/Redir require CAP_NET_ADMIN (not available in non-root)
            configMap.remove("routing-mark")
            // Opt-in HTTP proxy through the VPN profile (CMFA/FlClash setHttpProxy
            // pattern): vpnHttpProxy re-exposes the mixed-port listener that is
            // otherwise removed above for security. Documented compromise:
            //  - the listener binds to 127.0.0.1 only (allow-lan=false + bind-address
            //    below), so it is never reachable from the LAN;
            //  - it stays UNAUTHENTICATED: any on-device app can dial it directly and
            //    thereby escape per-app split-tunneling (core rules still apply);
            //  - VpnService.setHttpProxy publishes it to apps honoring the system
            //    proxy inside the VPN profile — that is the feature's purpose.
            // The user consciously opted in (Settings → Advanced), so this is the
            // single sanctioned case where mixed-port returns to the runtime config.
            // Root mode NEVER re-enables it (there is no setHttpProxy channel there).
            if (routes.vpnSettings(settings).vpnHttpProxy) {
                configMap["mixed-port"] = settings.mixedPort
            }
        }
        if (!forProbe && settings.localProxy != null) {
            val login = settings.localProxy
            val port = settings.mixedPort
            if (settings.vpnHttpProxy || settings.isLocalPortInvalid()) throw AppException(AppErrorCode.CORE_ROOT_PORT_CONFLICT)
            // App-owned credentials only. Never open a shared unauthenticated UDP socket.
            val listener = mutableMapOf<String, Any>(
                "name" to "mihomet-local", "type" to "mixed", "listen" to CoreConstants.LOOPBACK_IPV4,
                "port" to port, "udp" to false, "auth-associate" to true,
                "users" to listOf(mapOf("username" to login.username, "password" to login.password))
            )
            if (org.mihomet.app.BuildConfig.LOCAL_DNS && settings.allowLocalDns) listener["allow-original-dns"] = true
            settings.localHttpPort?.let { listener["auth-http-port"] = it.toString() }
            configMap["listeners"] = (configMap["listeners"] as? List<*>).orEmpty() + listOf(listener)
        }
        configMap["allow-lan"] = false
        configMap["bind-address"] = CoreConstants.LOOPBACK_IPV4
        configMap["mode"] = settings.proxyMode.apiValue
        configMap["log-level"] = settings.overrideLogLevel.takeIf { ProfileOverrides.isValidLogLevel(it) }
            ?: ProfileOverrides.DEFAULT_LOG_LEVEL

        // Persist selector choices across core restarts (Clash for Android parity):
        // without store-selected mihomo resets every selector (incl. GLOBAL and panel
        // groups) to its first entry whenever the service restarts — user picks "lost".
        configMap["profile"] = mapOf("store-selected" to true, "store-fake-ip" to true)

        // User-defined always-direct domains (Routing screen) are PREPENDED so they
        // beat panel rules (mihomo matches top-down). Only meaningful in rule mode —
        // global mode bypasses rules entirely (documented in the UI).
        val userDirectRules = UserRules.directRules(settings.userDirectDomains)
        if (userDirectRules.isNotEmpty()) {
            val existingRules = (configMap["rules"] as? List<*>)
                ?.filterNotNull()?.map { it.toString() } ?: emptyList()
            configMap["rules"] = userDirectRules + existingRules
        }

        // Typed performance override layer: these keys are app-managed and are written
        // unconditionally so they always WIN over the same keys in the user's profile
        // (minimal CMFA-style ConfigurationOverride subset).
        configMap["unified-delay"] = settings.overrideUnifiedDelay
        configMap["tcp-concurrent"] = settings.overrideTcpConcurrent
        configMap["ipv6"] = settings.ipv6Enabled
        configMap["external-controller"] = "${CoreConstants.DEFAULT_CONTROLLER_HOST}:${settings.controllerPort}"
        configMap["secret"] = settings.controllerSecret.ifBlank { CoreConstants.generateRandomHexSecret() }

        // DNS configuration
        // Root (TProxy) mode note: IPv4 port-53 traffic is redirected into `dns.listen`
        // via nat OUTPUT (MIHOMET_DNS / dns_output). Root runtime forces `redir-host`:
        // `libmihomo.so` uses CGO `getaddrinfo` for `"system"` in `proxy-server-nameserver`,
        // and Android `netd` executes as `uid=0` shared by all apps; `fake-ip` under nat
        // OUTPUT port-53 redirect would poison Mihomo's own `"system"` VPS lookups and return
        // unroutable `198.18.0.x` fake IPs to BLACKLIST apps.
        val isRootRuntime = !forProbe && (tunFd == null || tunFd < 0)
        val existingDns = (configMap["dns"] as? Map<String, Any>)?.toMutableMap() ?: mutableMapOf()
        existingDns["enable"] = true
        if (forProbe) existingDns.remove("listen")
        else existingDns["listen"] = "${CoreConstants.DEFAULT_CONTROLLER_HOST}:${settings.dnsPort}"
        existingDns["ipv6"] = settings.ipv6Enabled && !importedIpv4Only
        if (isRootRuntime) {
            existingDns["enhanced-mode"] = "redir-host"
            existingDns.remove("fake-ip-range")
            existingDns.remove("fake-ip-filter")
        } else {
            if (!existingDns.containsKey("enhanced-mode")) {
                existingDns["enhanced-mode"] = "fake-ip"
                existingDns["fake-ip-range"] = "198.18.0.1/16"
            }
            if (existingDns["enhanced-mode"] == "fake-ip" && !existingDns.containsKey("fake-ip-filter")) {
                existingDns["fake-ip-filter"] = DEFAULT_FAKE_IP_FILTER
            }
        }
        // 1. default-nameserver: Bootstrap used by Mihomo to resolve the hostnames of
        //    encrypted (DoH/DoT) upstream endpoints. MUST be plain direct IPs reachable
        //    from Russia — foreign plain DNS (1.1.1.1 / 8.8.8.8) is blocked by TSPU.
        existingDns["default-nameserver"] = DnsPresets.BOOTSTRAP_RU_PLAIN

        // 2. proxy-server-nameserver: Resolves proxy server hostnames (e.g. lv-*.example.com)
        //    directly from Russia. Encryption is pointless here (proxy traffic is already
        //    encrypted) and foreign encrypted resolvers are blocked by TSPU — so only the
        //    plain Russian resolvers are used. Without this, Mihomo falls back to
        //    default-nameserver or nameserver.
        //    Keep "system" explicit for networks that block direct DNS. Standalone
        //    Android cores with platform DNS support use Bionic for A/AAAA here.
        existingDns["proxy-server-nameserver"] =
            DnsPresets.byCategory(DnsCategory.PLAINTEXT_RU).map { it.uri } + "system"

        // 3. direct-nameserver: Used for direct connections (bootstrap + system resolver).
        existingDns["direct-nameserver"] = DnsPresets.BOOTSTRAP_RU_PLAIN + "system"

        // 4. nameserver: Used for routed app traffic — follows the user's choice.
        //    - Empty choice → plain Yandex DNS (reachable from Russia by default).
        //    - GLOBAL category (Cloudflare/Google/Quad9/AdGuard DoH) → user URI first,
        //      plus a plain Russian resolver SECOND: Mihomo queries nameservers
        //      concurrently, so when the global DoH endpoint is unreachable from
        //      Russia, the plain resolver answers instead of DNS breaking entirely,
        //      while the user's choice keeps top priority when it does respond.
        //    - RU plaintext/encrypted presets and fully custom servers → as-is.
        val customDns = settings.customDns.trim()
        val profileServers = XrayResolverRoutes.runtimeServers(existingDns, customDns.isNotBlank())
        if (!forProbe && profileServers != null && settings.allowXraySystemDns) {
            XrayResolverRoutes.enableSystemDns(existingDns)
        }
        existingDns["nameserver"] = profileServers ?: when (DnsPresets.categoryOf(customDns)) {
            null -> if (customDns.isBlank()) DnsPresets.DEFAULT_NAMESERVER else listOf(customDns)
            DnsCategory.GLOBAL -> listOf(customDns) + DnsPresets.DEFAULT_NAMESERVER
            else -> listOf(customDns)
        }
        configMap["dns"] = existingDns

        // Sniffer for domain restoration on TLS/HTTP (enable is an app override)
        val sniffer = mutableMapOf<String, Any>(
            "enable" to settings.overrideSnifferEnabled,
            "override-destination" to false,
            "sniff" to mapOf(
                "TLS" to mapOf("ports" to listOf(443, 8443)),
                "HTTP" to mapOf("ports" to listOf(80, "8080-8880"))
            )
        )

        val localSniff = configMap.remove(XrayLocalSniff.KEY)
        if (!forProbe && org.mihomet.app.BuildConfig.LOCAL_SNIFF && settings.localProxy != null &&
            settings.localProxySniff && settings.overrideSnifferEnabled
        ) {
            XrayLocalSniff.runtime(localSniff, configMap["sub-rules"])?.let { sniffer["xray-local"] = it }
        }
        configMap["sniffer"] = sniffer

        // Extract real proxies (exclude reserved built-in proxy names) and ensure UDP is active
        val rawProxies = configMap["proxies"] as? List<*>
        val proxiesList = rawProxies?.filterIsInstance<Map<String, Any>>()
            ?.filter {
                val name = it["name"]?.toString() ?: ""
                name != "DIRECT" && name != "REJECT" && name != "GLOBAL" && name != "COMPATIBLE" && name != "dns-out"
            }
            ?.map {
                val p = it.toMutableMap()
                p.putIfAbsent("udp", true)
                // Mihomo strictly requires up and down fields for Hysteria v1.
                // If omitted in subscription/profile, set safe defaults to prevent fatal parse crash.
                if (p["type"]?.toString()?.equals("hysteria", ignoreCase = true) == true) {
                    if (p["up"] == null || p["up"].toString().isBlank()) p["up"] = "50 Mbps"
                    if (p["down"] == null || p["down"].toString().isBlank()) p["down"] = "100 Mbps"
                }
                p
            }?.toMutableList() ?: mutableListOf()
        configMap["proxies"] = proxiesList
        // A replacement proxies list must not turn a saved refusal into a normal lookup.
        if (retainedDns.isNotEmpty() && !DnsNonIpPolicy.policies(configMap).entries.containsAll(retainedDns.entries)) {
            throw AppException(AppErrorCode.CORE_REQUIREMENTS_INVALID)
        }

        // Preserve subscription proxy-groups if present, otherwise create defaults
        val proxyNames = proxiesList.mapNotNullTo(mutableSetOf()) { it["name"]?.toString() }
        val realProxyNames = proxiesList
            .filterNot { it["type"] == "dns" || it["xray-use-ip"] == true }
            .mapNotNull { it["name"]?.toString() }
            .filter { it != "dns-out" && it != "DIRECT" && it != "REJECT" && it != "COMPATIBLE" }

        val rawGroups = configMap["proxy-groups"] as? List<*>
        val groupsList = rawGroups?.filterIsInstance<Map<String, Any>>()?.map {
            val g = it.toMutableMap()
            if (g["strategy"] != "least-load") g.putIfAbsent("udp", true)
            g
        }?.toMutableList() ?: mutableListOf()

        val createsFallbackGroup = groupsList.isEmpty() && realProxyNames.isNotEmpty()
        if (createsFallbackGroup) {
            val mainGroup = mutableMapOf<String, Any>(
                "name" to availableGroupName("PROXY", proxyNames),
                "type" to "select",
                "udp" to true,
                "proxies" to realProxyNames
            )
            groupsList.add(mainGroup)
        }

        val primaryGroupName = primaryProxyGroupName(configMap + ("proxy-groups" to groupsList))

        // Built-in auto-balancer (TODO.md spec): when the profile has no balancing
        // group of its own, synthesize an AUTO url-test group — mihomo probes the
        // pool and fails over natively. Panel-provided balancers always win.
        if (settings.autoBalancerEnabled && realProxyNames.size >= 2) {
            val panelHasBalancer = groupsList.any { g ->
                val type = g["type"]?.toString()?.lowercase()
                type == "url-test" || type == "load-balance" || type == "fallback"
            }
            if (!panelHasBalancer) {
                val excludes = settings.autoBalancerExcludes.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val pool = realProxyNames.filter { name -> excludes.none { name.contains(it, ignoreCase = true) } }
                if (pool.size >= 2) {
                    val occupiedNames = proxyNames + groupsList.map { it["name"]?.toString() }
                    val autoName = availableGroupName(CoreConstants.AUTO_GROUP_NAME, occupiedNames.filterNotNull().toSet())
                    val autoGroup = mutableMapOf<String, Any>(
                        "name" to autoName,
                        "type" to "url-test",
                        "udp" to true,
                        "url" to settings.testUrl.ifBlank { CoreConstants.AUTO_PROBE_URL },
                        "interval" to CoreConstants.AUTO_PROBE_INTERVAL_SECONDS,
                        "tolerance" to CoreConstants.AUTO_PROBE_TOLERANCE_MS,
                        "proxies" to pool
                    )
                    val fallbackProxy = groupsList.firstOrNull().takeIf { createsFallbackGroup }
                    if (fallbackProxy != null) {
                        // App-generated fallback group: AUTO leads the list (default pick).
                        val list = (fallbackProxy["proxies"] as? List<*>)?.toMutableList()
                            ?: mutableListOf()
                        list.add(0, autoName)
                        fallbackProxy["proxies"] = list
                    } else {
                        // Panel-provided select groups: offer AUTO without hijacking
                        // the default pick unless the user opted in.
                        groupsList.firstOrNull { it["name"] == primaryGroupName &&
                            it["type"]?.toString()?.lowercase() in setOf("select", "selector") }
                            ?.let { g ->
                                val list = (g["proxies"] as? List<*>)?.toMutableList()
                                    ?: mutableListOf()
                                if (settings.autoBalancerPreferDefault) {
                                    list.add(0, autoName)
                                } else {
                                    list.add(autoName)
                                }
                                g["proxies"] = list
                            }
                    }
                    groupsList.add(autoGroup)
                }
            }
        }
        configMap["proxy-groups"] = groupsList

        val rawRules = configMap["rules"] as? List<*>
        val rulesList = rawRules?.filterIsInstance<String>()?.toMutableList() ?: mutableListOf()
        if (groupsList.isNotEmpty() && rulesList.none { it.startsWith("MATCH,") }) {
            val defaultTarget = primaryGroupName ?: "DIRECT"
            rulesList.add("MATCH,$defaultTarget")
        }
        configMap["rules"] = rulesList

        // TUN configuration for non-root VpnService
        if (!forProbe && tunFd != null && tunFd >= 0) {
            val tunMap = mutableMapOf<String, Any>(
                "enable" to true,
                // Sanitized: only gvisor/system/mixed survive, garbage falls back to gvisor
                "stack" to TunOptions.sanitizeStack(settings.tunStack),
                // Must match the VpnService Builder MTU exactly, otherwise the core's
                // packet reassembly (gVisor/system) disagrees with the kernel device
                "mtu" to TunOptions.sanitizeMtu(settings.tunMtu),
                "file-descriptor" to tunFd,
                "auto-route" to false,
                "auto-detect-interface" to false, // Must be false in non-root: Netlink route monitor blocked by Android SELinux
                "dns-hijack" to listOf("any:53", "tcp://any:53")
            )
            configMap["tun"] = tunMap
        }

        if (!forProbe && tunFd != null && tunFd >= 0 && !settings.ipv6Enabled) {
            // Keep IPv6 trapped inside TUN while failing IPv6 dials fast so Telegram falls back to IPv4 immediately.
            // Placed before RouteCompiler.apply so ownerGuard + UID rules stay at the very front.
            val currentRules = (configMap["rules"] as? List<*>).orEmpty()
            configMap["rules"] = listOf("IP-CIDR6,::/0,REJECT,no-resolve") + currentRules
        }

        if (!forProbe && routes.rules.isNotEmpty()) {
            // A watchdog reads our already compiled runtime. Reuse its ordered rules and dialers.
            if (!reuseRootRoutes) RouteCompiler.apply(configMap, proxiesList, groupsList, routes)
            if (routes.uids.isNotEmpty()) configMap["find-process-mode"] = "strict"
            configMap[RouteCompiler.ROUTES_MARK] = if (routes.uids.isNotEmpty() && "tun" !in configMap) routes.uids else true
        }
        // The same core revision preserves numeric owners when a package name is unavailable in root or on API 26–28.
        val needsOwner = !forProbe && routes.uids.isNotEmpty()
        val requirements = CoreRequirements.apply(configMap, if (needsOwner) {
            retainedRequirements + (org.mihomet.app.core.capabilities.CoreCapabilities.ANDROID_OWNER to 1L)
        } else retainedRequirements)
        val dumperOptions = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = true
            indent = 2
            if (requirements.isNotEmpty()) nonPrintableStyle = DumperOptions.NonPrintableStyle.ESCAPE
        }
        val outputYaml = Yaml(dumperOptions)
        val writer = StringWriter()
        outputYaml.dump(configMap, writer)
        return ConversionOutcome(writer.toString(), droppedKeyWarnings)
    }

    /**
     * Deep-merges [src] into [dst] in place and returns [dst]:
     * - Map + Map → recursive merge by keys (both sides keep their other entries);
     * - any other combination (scalars, lists, type mismatch) → src replaces dst.
     *
     * Used to apply the per-profile override patch: nested blocks (e.g. `hosts`,
     * `tun` sub-keys the app does not manage) merge key-by-key, while sequences
     * (rules, proxies, nameservers) are replaced wholesale.
     */
    @Suppress("UNCHECKED_CAST")
    private fun deepMerge(
        dst: MutableMap<String, Any>,
        src: Map<String, Any>
    ): MutableMap<String, Any> {
        for ((key, srcValue) in src) {
            val dstValue = dst[key]
            if (dstValue is Map<*, *> && srcValue is Map<*, *>) {
                // Re-box the existing map into a mutable String-keyed one before recursing,
                // so snakeyaml's immutable maps can be mutated and non-String keys don't crash.
                val nestedDst = LinkedHashMap<String, Any>(dstValue.size)
                for ((k, v) in dstValue) if (v != null) nestedDst[k.toString()] = v
                dst[key] = deepMerge(nestedDst, srcValue as Map<String, Any>)
            } else {
                dst[key] = srcValue
            }
        }
        return dst
    }

    private fun availableGroupName(base: String, occupied: Set<String>): String =
        generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base ($it)" }.first { it !in occupied }

}
