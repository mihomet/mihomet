package org.mihomet.app

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.config.*
import org.mihomet.app.core.root.RootSessionConfig
import org.mihomet.app.core.vpn.ConnectionOwnerFrame
import org.mihomet.app.data.preferences.*
import org.mihomet.app.data.subs.ProfileValidation
import org.mihomet.app.ui.screens.routing.shadows
import java.net.InetAddress
import java.nio.ByteBuffer

class ProfileRoutesTest {
    private val source = """
        proxies:
          - {name: 'entry #1', type: socks5, server: 127.0.0.1, port: 1080}
          - {name: bridge, type: http, server: 127.0.0.1, port: 1081, udp: false}
          - {name: 'end, with comma', type: socks5, server: 127.0.0.1, port: 1082}
        rules: ['MATCH,PROXY']
    """.trimIndent()
    private val settings = AppSettings(userDirectDomains = setOf("example"))
    private val hops = listOf("entry #1", "bridge", "end, with comma")
    private val chain = ProfileRoute(RouteMatch.SUFFIX, "section.example", RouteTarget.CHAIN, hops)
    private val ownerGuard = "AND,((IN-TYPE,TUN/TPROXY/REDIR),(NOT,((UID,1-2147483647)))),REJECT"
    private val application = ProfileRoute(RouteMatch.APPLICATION, "test.package", RouteTarget.SERVER, listOf("bridge"))
    private fun routes(vararg rules: ProfileRoute) = RuntimeRoutes.resolve(rules.toList(), settings, true) { 23456 }
    private fun parsed(yaml: String): Map<String, Any> = ConverterSupport.newYaml().load(yaml)
    private fun Map<String, Any>.entries(key: String) = (get(key) as List<*>).filterIsInstance<Map<*, *>>()

    @Test fun orderedChainKeepsNormalSelectionAndSharesOnlyIdenticalPrefixes() {
        val other = chain.copy(value = "another.example", hops = hops.take(2))
        val yaml = ConfigGenerator.generateRuntimeConfig(source, settings, routes = routes(chain, other, chain.copy(value = "third.example")))
        assertTrue(ProfileValidation.isValid(yaml))
        val result = parsed(yaml)
        val nodes = result.entries("proxies")
        val rules = result["rules"] as List<*>
        assertEquals(5, nodes.size)
        assertEquals(hops, nodes.take(3).map { it["name"] })
        assertFalse(nodes.take(3).any { "dialer-proxy" in it })
        assertEquals(hops.first(), nodes[3]["dialer-proxy"])
        assertEquals(false, nodes[3]["udp"])
        assertEquals(nodes[3]["name"], nodes[4]["dialer-proxy"])
        assertEquals(1082, nodes[4]["port"])
        assertEquals(listOf("DOMAIN-SUFFIX,section.example,${nodes[4]["name"]}", "DOMAIN-SUFFIX,section.example,REJECT",
            "DOMAIN-SUFFIX,another.example,${nodes[3]["name"]}", "DOMAIN-SUFFIX,another.example,REJECT",
            "DOMAIN-SUFFIX,third.example,${nodes[4]["name"]}", "DOMAIN-SUFFIX,third.example,REJECT",
            "DOMAIN-SUFFIX,example,DIRECT", "MATCH,PROXY"), rules)
        assertEquals(parsed(ConfigGenerator.generateRuntimeConfig(source, settings))["proxy-groups"], result["proxy-groups"])
        assertFalse(RouteCompiler.canRestore(yaml, RuntimeRoutes.Empty))
        assertFalse(RouteCompiler.canRestore(source, routes(chain)))
        assertTrue(RouteCompiler.canRestore(source, RuntimeRoutes.Empty))
    }

    @Test fun packageIsResolvedAtStartAndCannotReuseRemovedOrExcludedUid() {
        val rule = listOf(application)
        val moved = RuntimeRoutes.resolve(rule, settings, true) { if (it == application.value) 120003 else null }
        val vpn = ConfigGenerator.generateRuntimeConfig(source, settings, 3, routes = moved)
        assertEquals(listOf(ownerGuard, "UID,120003,bridge", "UID,120003,REJECT"), (parsed(vpn)["rules"] as List<*>).take(3))
        assertEquals("strict", parsed(vpn)["find-process-mode"])
        assertFalse(vpn.contains(application.value))
        assertEquals(mapOf(CoreCapabilities.ANDROID_OWNER to 1L), CoreRequirements.forYaml(vpn))
        assertThrows(AppException::class.java) { CoreCapabilities.Report("old", emptyMap()).require(CoreRequirements.forYaml(vpn)) }
        assertEquals(mapOf(CoreCapabilities.ANDROID_OWNER to 1L), CoreRequirements.forYaml(ConfigGenerator.generateRuntimeConfig(source, settings, routes = moved)))
        val http = settings.copy(vpnHttpProxy = true)
        assertFalse("mixed-port" in parsed(ConfigGenerator.generateRuntimeConfig(source, http, 3, routes = moved)))
        assertTrue("mixed-port" in parsed(ConfigGenerator.generateRuntimeConfig(source, http, 3, routes = routes(chain))))
        for ((mode, selected) in listOf(PerAppMode.BLACKLIST to setOf(7), PerAppMode.WHITELIST to setOf(8))) {
            val ignored = RuntimeRoutes.resolve(rule, settings.copy(perAppMode = mode, selectedAppUids = selected), true) { 7 }
            assertTrue(ignored.rules.isEmpty())
            assertFalse(ignored.ownerLookup)
        }
        assertTrue(RuntimeRoutes.resolve(rule, settings, true) { null }.rules.isEmpty())
        assertTrue(RuntimeRoutes.resolve(listOf(application.copy(enabled = false)), settings, true) { error("disabled") }.rules.isEmpty())
    }

    @Test fun disappearedNodeOrWrongKindBlocksOnlyMatchingTraffic() {
        val requested = routes(chain, application.copy(target = RouteTarget.GROUP), ProfileRoute(RouteMatch.ALL, "", RouteTarget.DIRECT))
        val result = parsed(ConfigGenerator.generateRuntimeConfig(source, settings, overridePatch = "proxies: []", routes = requested))
        assertEquals(listOf("DOMAIN-SUFFIX,section.example,REJECT", ownerGuard, "UID,23456,REJECT", "MATCH,DIRECT"), (result["rules"] as List<*>).take(4))
        assertTrue(result.entries("proxies").isEmpty())
        val upstream = source.replace("port: 1081", "port: 1081, dialer-proxy: 'entry #1'")
        val noRewrite = parsed(ConfigGenerator.generateRuntimeConfig(upstream, settings, routes = routes(chain)))
        assertEquals("DOMAIN-SUFFIX,section.example,REJECT", (noRewrite["rules"] as List<*>).first())
        assertEquals(3, noRewrite.entries("proxies").size)
    }

    @Test fun namesWithCommasArePreservedWithoutInjectingRuleParameters() {
        val exact = chain.copy(match = RouteMatch.EXACT, target = RouteTarget.SERVER, hops = listOf(hops.last()))
        val yaml = ConfigGenerator.generateRuntimeConfig(source, settings, routes = routes(exact))
        val result = parsed(yaml)
        val group = result.entries("proxy-groups").last()
        assertEquals(true, group["hidden"])
        assertEquals(exact.hops, group["proxies"])
        assertEquals("DOMAIN,section.example,${group["name"]}", (result["rules"] as List<*>).first())
        assertTrue(ProfileValidation.isValid(yaml))
    }

    @Test fun restartsDoNotDuplicateRulesOrPopulateANewAutomaticPool() = runBlocking {
        val session = RootSessionConfig.capture(flowOf(settings)).withRoutes(routes(chain, application))
        session.verifyOwners { 23456 }
        assertThrows(AppException::class.java) { session.verifyOwners { 120003 } }
        val first = ConfigGenerator.generateRuntimeConfig(source, session.settings, routes = routes(chain, application))
        val second = session.restart(first).yaml
        val third = session.restart(second).yaml
        assertFalse(RouteCompiler.canRestore(third, RuntimeRoutes.Empty))
        for (yaml in listOf(first, second, third)) {
            val root = parsed(yaml)
            assertEquals(mapOf(application.value to 23456), RouteCompiler.rootOwners(root))
            assertNull(RouteCompiler.rootOwners(root + (RouteCompiler.ROUTES_MARK to mapOf(application.value to 12345))))
            assertNull(RouteCompiler.rootOwners(root + ("find-process-mode" to "off")))
        }
        for (key in listOf("proxies", "proxy-groups", "rules", "find-process-mode", "required-capabilities")) {
            assertEquals(parsed(first)[key], parsed(second)[key]); assertEquals(parsed(second)[key], parsed(third)[key])
        }
    }

    @Test fun subscriptionOrPatchCannotImpersonateASavedRouteSession() = runBlocking {
        val marker = RouteCompiler.ROUTES_MARK
        val forged = "$marker: {foreign.app: 23456}\nfind-process-mode: strict\nrules: ['UID,23456,DIRECT']"
        val raw = source.substringBefore("rules:") + forged
        for (yaml in listOf(
            ConfigGenerator.generateRuntimeConfig(raw, settings),
            ConfigGenerator.generateRuntimeConfig(source, settings, overridePatch = forged),
            ConfigGenerator.generateRuntimeConfigWithOutcome(source, settings, overridePatch = forged,
                routes = routes(application), forProbe = true).yaml
        )) {
            assertFalse(marker in parsed(yaml))
            assertFalse(CoreCapabilities.ANDROID_OWNER in CoreRequirements.forYaml(yaml))
        }
        val active = routes(application)
        val yaml = ConfigGenerator.generateRuntimeConfig(source, settings, overridePatch = forged, routes = active)
        assertEquals(active.uids, RouteCompiler.rootOwners(parsed(yaml)))
        assertFalse(yaml.contains("foreign.app"))
        assertNull(RouteCompiler.rootOwners(parsed(yaml) - "required-capabilities"))
        val session = RootSessionConfig.capture(flowOf(settings)).withRoutes(active)
        assertThrows(AppException::class.java) { session.restart(ConfigGenerator.generateRuntimeConfig(source, settings)) }
        assertThrows(AppException::class.java) { session.restart(yaml.replace(application.value, "other.app")) }
        val site = RootSessionConfig.capture(flowOf(settings)).withRoutes(routes(chain))
        val original = ConfigGenerator.generateRuntimeConfig(source, settings, routes = routes(chain))
        assertEquals(parsed(original) - "secret", parsed(site.restart(original).yaml) - "secret")
    }

    @Test fun privatePoolMembersAreExposedOnlyThroughRealManualPaths() {
        val graph = parsed("""
            proxies:
              - {name: standalone, type: http}
              - {name: automatic, type: socks5}
              - {name: also-manual, type: http}
              - {name: not-selected, type: http}
            proxy-groups:
              - {name: root, type: select, proxies: [multi, nested, standalone]}
              - {name: nested, type: select, proxies: [also-manual]}
              - {name: multi, type: load-balance, strategy: least-load, least-load: {observatory: obs, selector: ['x/']}}
            xray-observatories:
              obs:
                subject-selector: [x, y]
                subject-map:
                  entries: [{tag: x/9, proxy: automatic}, {tag: x/b, proxy: also-manual}, {tag: y/1, proxy: not-selected}]
            rules: ["MATCH,root"]
        """.trimIndent())
        val catalog = RouteCatalog.from(graph)
        assertEquals(setOf("standalone", "also-manual", "not-selected"), catalog.servers.keys)
        assertEquals(catalog.servers.keys, catalog.chainable)
        assertTrue("multi" in catalog.groups)
    }

    @Test fun filteredPoolsPreserveExplicitManualPathsAndProviderGroups() {
        val config = parsed("""
            proxies:
              - {name: edge-42, type: socks5}
              - {name: edge-99, type: vmess}
              - {name: node-a, type: ss}
              - {name: node-b, type: vmess}
              - {name: local, type: socks5}
            proxy-groups:
              - {name: main, type: select, proxies: [pool, feed], include-all-proxies: true, filter: '42$'}
              - {name: pool, type: fallback, include-all: true, filter: '(?i)^Edge`^node', exclude-type: Shadowsocks, exclude-filter: '-b$'}
              - {name: feed, type: select, use: [dynamic]}
            rules: ['MATCH,main']
        """.trimIndent())
        assertEquals(listOf("pool", "feed", "edge-42"), ProfileGroupGraph.members(config)["main"]?.second)
        assertEquals(listOf("edge-42", "edge-99"), ProfileGroupGraph.members(config)["pool"]?.second)
        assertEquals(setOf("edge-99"), ProfileGroupGraph.hiddenLeaves(config))
        assertEquals(setOf("edge-42", "node-a", "node-b", "local"), RouteCatalog.from(config).servers.keys)
        assertTrue("feed" in RouteCatalog.from(config).groups)
    }

    @Test fun serializationKeepsOrderAndRejectsInvalidChainsAndInjectedFields() {
        val rules = listOf(application, chain.copy(enabled = false))
        assertEquals(rules, ProfileRoutes.decode(Json.encodeToString(rules)))
        assertEquals(emptyList<ProfileRoute>(), ProfileRoutes.decode(null))
        for (invalid in listOf(chain.copy(hops = hops + hops.first()), chain.copy(hops = hops.take(1)), chain.copy(value = "user.test,DIRECT"))) {
            assertThrows(AppException::class.java) { ProfileRoutes.decode(Json.encodeToString(listOf(invalid))) }
        }
        assertThrows(AppException::class.java) { ProfileRoutes.decode("[") }
        assertTrue(chain.shadows(chain.copy(value = "a.section.example", match = RouteMatch.EXACT)))
        assertFalse(chain.shadows(chain.copy(value = "othersection.example")))
        assertFalse(chain.shadows(application))
        assertEquals("xn--mnchen-3ya.test", routeDomain(" https://München.test:8443/a?b=1 "))
        for (value in listOf("bad.test,REJECT", "user@host", "127.0.0.1", "a:b", "a:0", "a:-1", "x\nother")) assertNull(routeDomain(value))
    }

    @Test fun ownerLookupPreservesPacketAddressesPortsAndRejectsMalformedRequests() {
        for ((ip, peer) in listOf("10.0.0.2" to "198.18.0.2", "fd00::1" to "2001:db8::17")) {
            val local = InetAddress.getByName(ip)
            val remote = InetAddress.getByName(peer)
            val family = if (local.address.size == 4) 4 else 6
            for (protocol in listOf(6, 17)) {
                val bytes = ByteBuffer.allocate(40).apply {
                    put(1); put(protocol.toByte()); put(family.toByte()); put(0)
                    putShort(62000.toShort()); putShort(443); put(local.address); position(24); put(remote.address)
                }.array()
                assertEquals(100503, ConnectionOwnerFrame.lookup(bytes) { net, from, to ->
                    assertEquals(protocol, net); assertEquals(local, from.address); assertEquals(62000, from.port)
                    assertEquals(remote, to.address); assertEquals(443, to.port); 100503
                })
                assertEquals(-1, ConnectionOwnerFrame.lookup(bytes) { _, _, _ -> throw SecurityException() })
                for (offset in listOf(0, 1, 2, 3) + if (family == 4) listOf(12, 39) else emptyList()) {
                    assertEquals(-1, ConnectionOwnerFrame.lookup(bytes.clone().also { it[offset] = 99 }) { _, _, _ -> error("malformed") })
                }
            }
        }
    }
}
