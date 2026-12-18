package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.data.preferences.AppSettings
import org.yaml.snakeyaml.Yaml

/**
 * P7: per-profile override patch — a small user-authored YAML fragment deep-merged
 * into the runtime config BEFORE the mandatory app-managed keys are written, so
 * security/ports/DNS settings from the app always keep priority.
 *
 * Audit P1 §2.1: the PANEL-supplied profile is filtered through the top-level key
 * whitelist BEFORE the patch merge — untrusted profile keys (tunnels, listeners,
 * keep-alive-interval, …) never reach the runtime config. The patch itself is
 * authored locally by the user in the app UI, so its keys still merge (after the
 * whitelist, before the app-managed keys — the invariant order is unchanged).
 */
@Suppress("UNCHECKED_CAST")
class ConfigGeneratorOverridePatchTest {

    private val settings = AppSettings(mixedPort = 7890, controllerSecret = "test_secret")

    private val sampleProfile = """
        keep-alive-interval: 30
        global-client-fingerprint: chrome
        tunnels:
          - "1.1.1.1:53/tcp"
        hosts:
          "a.example.com": "1.2.3.4"
        proxies:
          - name: "TestNode"
            type: ss
            server: 1.2.3.4
            port: 8388
            cipher: aes-256-gcm
            password: "password"
        rules:
          - MATCH,PROXY
    """.trimIndent()

    private fun generate(profileYaml: String, patch: String): Map<String, Any> {
        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = profileYaml,
            settings = settings,
            tunFd = null,
            overridePatch = patch
        )
        return Yaml().load<Map<String, Any>>(output)
    }

    private val listenerPatch = """
        tproxy-port: 17890
        listeners: [{name: unwanted, type: socks, listen: 0.0.0.0, port: '1080'}]
        tun: {enable: true}
    """.trimIndent()

    @Test
    fun `configured TProxy DNS or controller can use the default redirect port without a second bind`() {
        for (custom in listOf(settings.copy(tproxyPort = 7892), settings.copy(dnsPort = 7892), settings.copy(controllerPort = 7892))) {
            val yaml = ConfigGenerator.generateRuntimeConfig(sampleProfile, custom, overridePatch = "redir-port: 1111")
            val parsed = Yaml().load<Map<String, Any>>(yaml)
            assertNull(parsed["redir-port"])
            assertEquals(custom.tproxyPort.toString(), (parsed["listeners"] as List<Map<String, Any>>).single()["port"])
            assertEquals("127.0.0.1:${custom.dnsPort}", (parsed["dns"] as Map<*, *>)["listen"])
            assertEquals("127.0.0.1:${custom.controllerPort}", parsed["external-controller"])
        }
    }

    @Test
    fun `patch cannot resurrect the implicit TProxy port alongside managed root listeners`() {
        val root = settings.copy(tproxyPort = 18765, ipv6Enabled = true)
        val yaml = ConfigGenerator.generateRuntimeConfig(sampleProfile, root, overridePatch = listenerPatch)
        val parsed = Yaml().load<Map<String, Any>>(yaml)
        assertNull(parsed["tproxy-port"])
        assertNull(parsed["tun"])
        val listeners = parsed["listeners"] as List<Map<String, Any>>
        assertEquals(listOf("127.0.0.1", "::1"), listeners.map { it["listen"] })
        assertTrue(listeners.all { it["type"] == "tproxy" && it["port"] == "18765" && it["udp"] == true })
    }

    @Test
    fun `VPN and controller only probes cannot inherit a transparent listener`() {
        for (probe in listOf(false, true)) {
            val yaml = ConfigGenerator.generateRuntimeConfigWithOutcome(
                sampleProfile, settings, tunFd = 42, overridePatch = listenerPatch, forProbe = probe
            ).yaml
            val parsed = Yaml().load<Map<String, Any>>(yaml)
            for (key in listOf("listeners", "tproxy-port", "redir-port", "routing-mark")) assertNull(key, parsed[key])
            if (probe) assertNull(parsed["tun"]) else assertEquals(42, (parsed["tun"] as Map<*, *>)["file-descriptor"])
        }
    }

    @Test
    fun `patch deep merges nested maps, replaces scalars and adds new keys`() {
        val patch = """
            keep-alive-interval: 15
            geodata-loader: memconservative
            hosts:
              "b.example.com": "5.6.7.8"
        """.trimIndent()

        val parsed = generate(sampleProfile, patch)

        // Scalar from the patch replaces the profile value
        assertEquals(15, parsed["keep-alive-interval"])
        // New root key from the patch is added
        assertEquals("memconservative", parsed["geodata-loader"])
        // Nested Map + Map merge: keys from BOTH sides survive (not a replacement);
        // `hosts` is on the profile whitelist, so the profile's own entry survives.
        val hosts = parsed["hosts"] as Map<String, Any>
        assertEquals("1.2.3.4", hosts["a.example.com"])
        assertEquals("5.6.7.8", hosts["b.example.com"])
    }

    @Test
    fun `patch replaces lists wholesale instead of concatenating`() {
        val patch = """
            tunnels:
              - "8.8.8.8:53/udp"
              - "9.9.9.9:53/tcp"
        """.trimIndent()

        val parsed = generate(sampleProfile, patch)

        val tunnels = parsed["tunnels"] as List<String>
        assertEquals(listOf("8.8.8.8:53/udp", "9.9.9.9:53/tcp"), tunnels)
        assertFalse(tunnels.contains("1.1.1.1:53/tcp"))
    }

    @Test
    fun `patch cannot enable allow-lan or override security and port settings`() {
        val patch = """
            allow-lan: true
            bind-address: "0.0.0.0"
            mixed-port: 99999
            external-controller: "0.0.0.0:11111"
            dns:
              nameserver:
                - "1.1.1.1"
        """.trimIndent()

        val parsed = generate(sampleProfile, patch)

        // Mandatory app-managed keys are written AFTER the merge → they always win
        assertEquals(false, parsed["allow-lan"])
        assertEquals("127.0.0.1", parsed["bind-address"])
        // Security: mixed-port is never exposed regardless of patch or settings
        assertNull(parsed["mixed-port"])
        assertEquals("127.0.0.1:${settings.controllerPort}", parsed["external-controller"])
        val dns = parsed["dns"] as Map<String, Any>
        assertFalse((dns["nameserver"] as List<*>).contains("1.1.1.1"))
    }

    @Test
    fun `invalid patch yaml is ignored and config still generates`() {
        val withoutPatch = generate(sampleProfile, "")
        val withBrokenPatch = generate(sampleProfile, "keep-alive-interval: [unclosed")

        assertEquals(withoutPatch, withBrokenPatch)
    }

    @Test
    fun `empty patch leaves whitelisted profile keys untouched`() {
        val parsed = generate(sampleProfile, "")

        // Keys outside the whitelist never survive, even without a patch
        assertNull("global-client-fingerprint is outside the whitelist", parsed["global-client-fingerprint"])
        assertNull("profile tunnels are dropped by the whitelist", parsed["tunnels"])
        assertNull("keep-alive-interval from the profile is dropped", parsed["keep-alive-interval"])
        assertTrue("Whitelisted proxies survive", (parsed["proxies"] as List<*>).isNotEmpty())
    }

    @Test
    fun `profile-level keys outside the whitelist are dropped but patch-provided ones survive`() {
        // Same key (`tunnels`), two different trust levels: the panel profile's entry
        // must vanish; the locally authored patch's entry may survive (audit P1 §2.1).
        val parsed = generate(sampleProfile, "tunnels:\n  - \"10.0.0.1:53/tcp\"\n")

        val tunnels = parsed["tunnels"] as List<String>
        assertEquals(listOf("10.0.0.1:53/tcp"), tunnels)
        assertFalse(tunnels.contains("1.1.1.1:53/tcp"))
    }
}
