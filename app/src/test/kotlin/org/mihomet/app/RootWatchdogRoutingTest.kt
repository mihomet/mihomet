package org.mihomet.app

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.firewall.FirewallEngine
import org.mihomet.app.core.firewall.IptablesEngine
import org.mihomet.app.core.firewall.NftablesEngine
import org.mihomet.app.core.root.RootSessionConfig
import org.mihomet.app.core.root.TProxyBinding
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.PerAppMode

class RootWatchdogRoutingTest {
    private val profile = "rules: ['MATCH,DIRECT']"
    private val original = AppSettings(
        tproxyPort = 17893, dnsPort = 11053, controllerPort = 19090,
        ipv6Enabled = true, perAppMode = PerAppMode.WHITELIST, selectedAppUids = setOf(10123),
        customDns = "9.9.9.9", userDirectDomains = setOf("before.example")
    )
    private val edited = original.copy(
        tproxyPort = 27893, dnsPort = 21053, controllerPort = 29090,
        ipv6Enabled = false, perAppMode = PerAppMode.BLACKLIST, selectedAppUids = setOf(10456),
        customDns = "1.1.1.1", userDirectDomains = setOf("after.example")
    )

    @Test fun `watchdog retains active routing after preferences change and rotates only controller secret`() = runBlocking {
        val preferences = MutableStateFlow(original)
        var preferenceReads = 0
        val session = RootSessionConfig.capture(preferences.onEach { preferenceReads++ })
        val saved = ConfigGenerator.generateRuntimeConfig(profile, session.settings)
        val installedIptables = iptables(session.settings)
        val installedNftables = nftables(session.settings)
        val installedRouting = routing(session.settings)
        preferences.value = edited

        // This is the same regeneration seam the live daemon watchdog calls.
        val restart = session.restart(saved)
        val before = parse(saved)
        val after = parse(restart.yaml)
        assertEquals("watchdog must preserve the active TProxy listener and port", before["listeners"], after["listeners"])
        assertEquals("watchdog DNS configuration must retain the active session", before["dns"], after["dns"])
        assertEquals(before["ipv6"], after["ipv6"])
        assertEquals(before["rules"], after["rules"])
        assertEquals(before["external-controller"], after["external-controller"])
        assertNotEquals(before["secret"], after["secret"])
        assertEquals(restart.settings.controllerSecret, after["secret"])
        assertEquals(before - "secret", after - "secret")
        assertEquals(installedIptables, iptables(restart.settings))
        assertEquals(installedNftables, nftables(restart.settings))
        assertEquals(installedRouting, routing(restart.settings))
        assertEquals(original.perAppMode, restart.settings.perAppMode)
        assertEquals(original.selectedAppUids, restart.settings.selectedAppUids)
        val again = session.restart(restart.yaml)
        assertEquals(after - "secret", parse(again.yaml) - "secret")
        assertNotEquals(after["secret"], parse(again.yaml)["secret"])
        assertEquals("watchdog must not reread unapplied preferences", 1, preferenceReads)
    }

    @Test fun `explicit full new connection omits IPv6 listener when IPv6 is disabled`() = runBlocking {
        val preferences = MutableStateFlow(original)
        val previous = RootSessionConfig.capture(preferences)
        val previousYaml = ConfigGenerator.generateRuntimeConfig(profile, previous.settings)
        preferences.value = edited
        // Only an explicit full START captures the edited snapshot.
        val next = RootSessionConfig.capture(preferences)
        val nextYaml = ConfigGenerator.generateRuntimeConfig(profile, next.settings)
        val parsed = parse(nextYaml)
        assertNull(parsed["tproxy-port"])
        val tproxyListeners = parsed["listeners"] as List<Map<String, Any>>
        assertEquals(listOf("mihomet-tproxy-v4"), tproxyListeners.map { it["name"] })
        assertEquals(listOf("127.0.0.1"), tproxyListeners.map { it["listen"] })
        assertTrue(tproxyListeners.all { it["port"] == edited.tproxyPort.toString() })
        assertEquals("127.0.0.1:${edited.dnsPort}", (parsed["dns"] as Map<*, *>)["listen"])
        assertEquals(edited.ipv6Enabled, parsed["ipv6"])
        assertEquals(edited.perAppMode, next.settings.perAppMode)
        assertEquals(edited.selectedAppUids, next.settings.selectedAppUids)
        assertNotEquals(parse(previousYaml)["dns"], parsed["dns"])
        assertNotEquals(parse(previousYaml)["rules"], parsed["rules"])
        assertTrue(iptables(next.settings).contains("--on-ip 127.0.0.1 --on-port ${edited.tproxyPort}"))
        assertFalse(iptables(next.settings).contains("--on-ip ::1 --on-port ${edited.tproxyPort}"))
        assertTrue(nftables(next.settings).contains("tproxy ip to 127.0.0.1:${edited.tproxyPort}"))
        assertFalse(nftables(next.settings).contains("tproxy ip6 to [::1]:${edited.tproxyPort}"))
        assertNotEquals(iptables(previous.settings), iptables(next.settings))
        assertNotEquals(nftables(previous.settings), nftables(next.settings))
        assertNotEquals(routing(previous.settings), routing(next.settings))
    }

    @Test fun `update and watchdog must admit the exact saved runtime before replacement`() = runBlocking {
        val prefs = MutableStateFlow(original)
        val session = RootSessionConfig.capture(prefs)
        val marker = "required-capabilities: [{id: ${CoreCapabilities.SCOPED}, revision: 1}]"
        val saved = ConfigGenerator.generateRuntimeConfig(profile, session.settings, overridePatch = marker)
        prefs.value = edited
        var installed = saved
        val incompatible = CoreCapabilities.Report("same", emptyMap())
        val refusal = runCatching {
            session.restartIfAdmitted(saved, admit = { yaml ->
                incompatible.require(CoreRequirements.forYaml(yaml))
            }, stillOwned = { true }) { installed = it.yaml }
        }.exceptionOrNull()
        assertEquals(AppErrorCode.CORE_CAPABILITY_MISSING, (refusal as? AppException)?.code)
        assertEquals(saved, installed)

        var admitted: String? = null
        session.restartIfAdmitted(saved, admit = { yaml ->
            assertEquals(mapOf(CoreCapabilities.SCOPED to 1L), CoreRequirements.forYaml(yaml))
            admitted = yaml
        }, stillOwned = { true }) { restart ->
            assertEquals(admitted, restart.yaml)
            assertEquals(TProxyBinding(original.tproxyPort, original.ipv6Enabled), session.binding)
            assertEquals(session.binding, TProxyBinding.fromRuntime(parse(restart.yaml)))
            assertEquals(original.controllerPort, restart.settings.controllerPort)
            assertEquals(restart.settings.controllerSecret, parse(restart.yaml)["secret"])
            assertEquals(iptables(original), iptables(restart.settings))
            installed = restart.yaml
        }
        assertNotEquals(saved, installed)
        assertEquals(parse(saved) - "secret", parse(installed) - "secret")
    }

    @Test fun `stop replacement and coroutine cancellation during admission cannot restart a daemon`() = runBlocking {
        val session = RootSessionConfig.capture(MutableStateFlow(original))
        val saved = ConfigGenerator.generateRuntimeConfig(profile, session.settings)
        var owned = true
        session.restartIfAdmitted(saved, { owned = false }, { owned }) { fail("STOP already won") }
        val job = launch {
            session.restartIfAdmitted(saved, { cancel() }, { true }) { fail("cancelled restart") }
        }
        job.join()
        assertTrue(job.isCancelled)
    }

    private fun parse(yaml: String): Map<String, Any> = ConverterSupport.newYaml().load(yaml)
    private fun iptables(settings: AppSettings) = IptablesEngine.buildSetupCommands(
        settings.tproxyPort, settings.perAppMode, settings.selectedAppUids, settings.ipv6Enabled
    ).joinToString("\n")
    private fun nftables(settings: AppSettings) = NftablesEngine.buildNftScript(
        settings.tproxyPort, settings.perAppMode, settings.selectedAppUids, settings.ipv6Enabled
    )
    private fun routing(settings: AppSettings) = FirewallEngine.buildCoreRoutingRefreshCommands(
        settings.ipv6Enabled, "101"
    )
}
