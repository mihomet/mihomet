package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConversionWarning
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.yaml.snakeyaml.Yaml

class ConfigGeneratorTest {
    @Test
    fun localSniffingRequiresConsentAndCompleteProfileModes() {
        val profile = sampleYaml + "\nxray-local-sniff: {default: {socks: route, http: replace}, branches: {}}\n"
        val settings = AppSettings(
            localProxy = org.mihomet.app.data.preferences.LocalProxyLogin("ab".repeat(16)),
            localProxySniff = true, mixedPort = 19080, controllerSecret = "separate"
        )
        fun config(input: String = profile, prefs: AppSettings = settings) =
            ConfigGenerator.generateRuntimeConfig(input, prefs, null)
        assertFalse(config().contains("xray-local-sniff"))
        assertFalse(config(prefs = settings.copy(localProxySniff = false)).contains("xray-local"))
        assertFalse(config(prefs = settings.copy(localProxy = null)).contains("xray-local"))
        assertFalse(config(prefs = settings.copy(overrideSnifferEnabled = false)).contains("xray-local"))
        assertFalse(config(profile.replace("socks: route", "socks: invalid")).contains("xray-local"))
        assertFalse(ConfigGenerator.generateProbeConfig(profile, settings).contains("xray-local"))
        assertEquals(BuildConfig.LOCAL_SNIFF, config().contains("mihomet.local.xray-sniff"))
    }

    @Test
    fun localSniffModesAreStrictAndSeparate() {
        val sniff = """{"enabled":true,"destOverride":["tls","http","quic"]}"""
        val route = sniff.dropLast(1) + ""","routeOnly":true}"""
        val input = """{"inbounds":[
            {"listen":"127.0.0.1","protocol":"socks","settings":{"udp":true},"sniffing":$route},
            {"listen":"127.0.0.1","protocol":"http","settings":{},"sniffing":$sniff}
        ]}"""
        fun parse(source: String) = org.mihomet.app.core.config.XrayLocalSniff.modes(
            kotlinx.serialization.json.Json.parseToJsonElement(source) as kotlinx.serialization.json.JsonObject
        )
        assertEquals(mapOf("socks" to "route", "http" to "replace"), parse(input))
        assertNull(parse(input.replace("quic", "tls")))
        assertNull(parse(input.replace("127.0.0.1", "0.0.0.0")))
        assertNull(parse(input.replace("routeOnly", "metadataOnly")))
        assertNull(parse(input.replace("true", "\"true\"")))
    }


    @Test
    fun authenticatedLoopbackIsExclusiveAndNeverInstalledForProbes() {
        val login = org.mihomet.app.data.preferences.LocalProxyLogin("ab".repeat(16))
        val settings = AppSettings(localProxy = login, mixedPort = 19080, controllerSecret = "separate")
        assertFalse(settings.toString().contains(login.password))
        assertFalse(ConfigGenerator.generateProbeConfig(sampleYaml, settings).contains(login.password))
        for (tun in listOf(null, 42)) {
            val output = ConfigGenerator.generateRuntimeConfig(sampleYaml, settings, tun)
            val root = Yaml().load<Map<String, Any>>(output)
            val mixed = (root["listeners"] as List<*>).filterIsInstance<Map<*, *>>().single { it["type"] == "mixed" }
            assertEquals("127.0.0.1", mixed["listen"])
            assertEquals(false, mixed["udp"])
            assertEquals(true, mixed["auth-associate"])
            assertEquals(19080, mixed["port"])
            assertEquals(listOf(mapOf("username" to login.username, "password" to login.password)), mixed["users"])
            assertFalse("mixed-port" in root)
            assertTrue("mihomet.local.auth-associate" in output)
            assertTrue(runCatching { ConfigGenerator.generateRuntimeConfig(sampleYaml, settings.copy(vpnHttpProxy = true), tun) }.isFailure)
            assertTrue(runCatching { ConfigGenerator.generateRuntimeConfig(sampleYaml, settings.copy(mixedPort = settings.dnsPort), tun) }.isFailure)
        }
    }

    @Test
    fun splitPortsRequireAuthenticationAndSeparateCoreSupport() {
        val login = org.mihomet.app.data.preferences.LocalProxyLogin("ab".repeat(16))
        val settings = AppSettings(localProxy = login, mixedPort = 19080, localHttpPort = 19081)
        for (port in listOf(0, 1023, 65536, 19080, settings.controllerPort, settings.dnsPort, settings.tproxyPort,
            org.mihomet.app.core.CoreConstants.DEFAULT_REDIR_PORT)) {
            assertTrue(settings.copy(localHttpPort = port).isLocalPortInvalid())
        }
        assertFalse("auth-http-port" in ConfigGenerator.generateProbeConfig(sampleYaml, settings))
        for (tun in listOf(null, 42)) {
            assertFalse("auth-http-port" in ConfigGenerator.generateRuntimeConfig(sampleYaml, settings.copy(localProxy = null), tun))
            val output = ConfigGenerator.generateRuntimeConfig(sampleYaml, settings, tun)
            assertTrue("mihomet.local.split-ports" in output)
            val root = Yaml().load<Map<String, Any>>(output)
            val mixed = (root["listeners"] as List<*>).filterIsInstance<Map<*, *>>().single { it["type"] == "mixed" }
            assertEquals(19080, mixed["port"])
            assertEquals("19081", mixed["auth-http-port"])
            assertEquals(true, mixed["auth-associate"])
        }
    }

    private val sampleYaml = """
        port: 7890
        mode: rule
        proxies:
          - name: "TestNode"
            type: ss
            server: 1.2.3.4
            port: 8388
            cipher: aes-256-gcm
            password: "password"
        proxy-groups:
          - name: "PROXY"
            type: select
            proxies:
              - "TestNode"
        rules:
          - MATCH,PROXY
    """.trimIndent()

    @Test
    fun `temporary probe opens only the authenticated controller and needs no root`() {
        val parsed = Yaml().load<Map<String, Any>>(ConfigGenerator.generateProbeConfig(sampleYaml,
            AppSettings(controllerPort = 19098, controllerSecret = "fixture-secret", vpnHttpProxy = true)))
        for (key in listOf("tun", "listeners", "tproxy-port", "redir-port", "routing-mark", "mixed-port", "port", "socks-port")) {
            assertFalse("Probe must not inherit $key", parsed.containsKey(key))
        }
        assertFalse((parsed["dns"] as Map<*, *>).containsKey("listen"))
        assertEquals("127.0.0.1:19098", parsed["external-controller"])
        assertEquals("fixture-secret", parsed["secret"])
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `config generator injects routing mark and loopback TProxy listener`() {
        val settings = AppSettings(
            tproxyPort = 7893,
            mixedPort = 7890,
            dnsPort = 1053,
            controllerPort = 9090,
            proxyMode = ProxyMode.RULE,
            controllerSecret = "test_secret"
        )

        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = sampleYaml,
            settings = settings,
            tunFd = null
        )

        val yaml = Yaml()
        val parsed = yaml.load<Map<String, Any>>(output)

        assertEquals(666, parsed["routing-mark"])
        assertNull(parsed["tproxy-port"])
        val tproxy = (parsed["listeners"] as List<Map<String, Any>>).single()
        assertEquals("127.0.0.1", tproxy["listen"])
        assertEquals("7893", tproxy["port"])
        assertNull("mixed-port must not be exposed on 127.0.0.1", parsed["mixed-port"])
        assertEquals("127.0.0.1:9090", parsed["external-controller"])
        assertEquals("test_secret", parsed["secret"])

        val dns = parsed["dns"] as Map<String, Any>
        assertEquals(true, dns["enable"])
        assertEquals("127.0.0.1:1053", dns["listen"])

        val proxies = parsed["proxies"] as List<Map<String, Any>>
        assertEquals(1, proxies.size)
        assertTrue(proxies.any { it["name"] == "TestNode" })
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `test config generator injects tun file-descriptor in vpn mode`() {
        val settings = AppSettings()
        val tunFd = 42

        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = sampleYaml,
            settings = settings,
            tunFd = tunFd
        )

        val yaml = Yaml()
        val parsed = yaml.load<Map<String, Any>>(output)

        assertNotNull(parsed["tun"])
        val tun = parsed["tun"] as Map<String, Any>
        assertEquals(true, tun["enable"])
        assertEquals(42, tun["file-descriptor"])
        assertEquals("gvisor", tun["stack"])
        assertEquals(listOf("any:53", "tcp://any:53"), tun["dns-hijack"])
        assertEquals(false, tun["auto-detect-interface"])

        val dns = parsed["dns"] as Map<String, Any>
        assertEquals(listOf("77.88.8.8", "77.88.8.1", "system"), dns["direct-nameserver"])

        val proxies = parsed["proxies"] as List<Map<String, Any>>
        assertEquals(true, proxies[0]["udp"])

        val groups = parsed["proxy-groups"] as List<Map<String, Any>>
        assertEquals(true, groups[0]["udp"])
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `test config generator preserves subscription proxy groups without injecting phantom groups`() {
        val subscriptionYaml = """
            proxies:
              - name: "Node-1"
                type: vmess
                server: 1.1.1.1
                port: 443
              - name: "Node-2"
                type: vmess
                server: 2.2.2.2
                port: 443
            proxy-groups:
              - name: "AUTO"
                type: url-test
                url: http://www.gstatic.com/generate_204
                interval: 300
                proxies:
                  - "Node-1"
                  - "Node-2"
              - name: "PROXY"
                type: select
                proxies:
                  - "AUTO"
                  - "Node-1"
                  - "Node-2"
            rules:
              - MATCH,PROXY
        """.trimIndent()

        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = subscriptionYaml,
            settings = AppSettings(),
            tunFd = null
        )

        val yaml = Yaml()
        val parsed = yaml.load<Map<String, Any>>(output)
        val groups = parsed["proxy-groups"] as List<Map<String, Any>>
        assertEquals(2, groups.size)
        assertEquals("AUTO", groups[0]["name"])
        assertEquals("PROXY", groups[1]["name"])

        val proxyGroupProxies = groups[1]["proxies"] as List<String>
        assertEquals(listOf("AUTO", "Node-1", "Node-2"), proxyGroupProxies)
        assertFalse(proxyGroupProxies.contains("⚡ Автовыбор"))
    }

    @Test
    fun `test config generator strips tun block in root mode`() {
        val yamlWithTun = """
            tun:
              enable: true
              stack: mixed
            proxies:
              - name: "TestNode"
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-256-gcm
                password: "password"
            rules:
              - MATCH,DIRECT
        """.trimIndent()

        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = yamlWithTun,
            settings = AppSettings(),
            tunFd = null
        )

        val parsed = Yaml().load<Map<String, Any>>(output)
        assertNull("tun block must be removed in root mode", parsed["tun"])
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `test config generator enables store-selected so node picks survive restarts`() {
        val settings = AppSettings(controllerSecret = "test_secret")

        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = sampleYaml,
            settings = settings,
            tunFd = null
        )

        val parsed = Yaml().load<Map<String, Any>>(output)
        val profile = parsed["profile"] as Map<String, Any>
        assertEquals(true, profile["store-selected"])
    }

    @Test
    fun `profile key from subscription is silently dropped as app-managed`() {
        val warnings = ConfigGenerator.profileKeyWarnings(
            """
            profile:
              store-selected: true
            $sampleYaml
            """.trimIndent()
        )
        assertFalse("profile drop must be silent (app-managed)", warnings.any { it is ConversionWarning.ProfileKeyDropped && it.key == "profile" })
    }
}
