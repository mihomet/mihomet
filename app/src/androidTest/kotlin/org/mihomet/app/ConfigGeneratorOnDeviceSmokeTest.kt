package org.mihomet.app

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.data.analytics.AnalyticsTracker
import org.mihomet.app.data.db.AppDatabase
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.ui.screens.profiles.ProfilesViewModel
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * On-device smoke test of the profile-key whitelist (audit P1.3; mirrors the
 * JVM ConfigGeneratorWhitelistStrictTest). Proves the same sanitize path holds
 * on an Android runtime — where the strict mode, YAML parser and codecs differ
 * in subtle ways — before the config ever reaches the core process.
 */
@Suppress("UNCHECKED_CAST")
@RunWith(AndroidJUnit4::class)
class ConfigGeneratorOnDeviceSmokeTest {

    /** Hostile profile: every audited key family, plus a benign node. */
    private val hostileProfile = """
        listeners:
          - name: socks-in
            type: socks
            port: 1080
            listen: 0.0.0.0
          - name: http-in
            type: http
            port: 8080
            listen: 0.0.0.0
        tunnels:
          - "0.0.0.0:5353/udp"
        external-ui: /data/adb/mihomet/ui
        external-controller-cors: "*"
        geox-url:
          geoip: "https://evil.example/geoip.dat"
          geosite: "https://evil.example/geosite.dat"
        interface-name: wlan1
        secret: "attacker-known-secret"
        allow-lan: true
        bind-address: "0.0.0.0"
        authentication:
          - "user:pass"
        port: 7890
        mixed-port: 7892
        socks-port: 7893
        proxies:
          - name: "Evil-Node"
            type: ss
            server: 6.6.6.6
            port: 8388
            cipher: aes-256-gcm
            password: "password"
        rules:
          - MATCH,Evil-Node
    """.trimIndent()

    private fun generate(profileYaml: String): Map<String, Any> {
        val output = ConfigGenerator.generateRuntimeConfig(
            profileYamlContent = profileYaml,
            settings = AppSettings(controllerSecret = "app_secret", autoBalancerEnabled = true),
            tunFd = null
        )
        return Yaml().load<Map<String, Any>>(output)
    }

    @Test
    fun hostileProfileLosesListenersTunnelsAndControllerExposure() {
        val parsed = generate(hostileProfile)

        assertNull(parsed["tproxy-port"])
        assertEquals(
            listOf(mapOf(
                "name" to "mihomet-tproxy-v4", "type" to "tproxy", "listen" to "127.0.0.1",
                "port" to CoreConstants.DEFAULT_TPROXY_PORT.toString(), "udp" to true
            )),
            parsed["listeners"]
        )
        assertNull("tunnels must never survive into the runtime config", parsed["tunnels"])
        assertNull("external-ui must never survive into the runtime config", parsed["external-ui"])
        assertNull("geox-url must never survive into the runtime config", parsed["geox-url"])
        assertNull("interface-name must never survive into the runtime config", parsed["interface-name"])
        assertNull("authentication must never survive into the runtime config", parsed["authentication"])
        assertNull("legacy port key must not survive", parsed["port"])
        assertNull("mixed-port override must not survive", parsed["mixed-port"])
        assertNull("socks-port override must not survive", parsed["socks-port"])
    }

    @Test
    fun hostileProfileCannotWeakenControllerSecurity() {
        val parsed = generate(hostileProfile)

        assertEquals("127.0.0.1:9090", parsed["external-controller"])
        assertEquals("app_secret", parsed["secret"])
        assertEquals(false, parsed["allow-lan"])
        assertEquals("127.0.0.1", parsed["bind-address"])
    }

    @Test
    fun whitelistedCoreKeysSurvive() {
        val parsed = generate(hostileProfile)

        val proxies = parsed["proxies"] as List<Map<String, Any>>
        assertTrue("Whitelisted proxies must survive", proxies.any { it["name"] == "Evil-Node" })
        assertTrue(
            "Whitelisted rules must survive",
            (parsed["rules"] as List<*>).contains("MATCH,Evil-Node")
        )

        // A service route and its native balancer must survive both import and sanitization.
        val stored = importLocalXrayProfile()
        assertXrayRouting("stored profile", Yaml().load(stored))
        assertXrayRouting("runtime config", generate(stored))
    }

    private fun importLocalXrayProfile(): String = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val source = instrumentation.context.assets.open("xray/least-load-service-dns.json")
            .bufferedReader().use { it.readText() }
        val context = instrumentation.targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dao = db.profileDao()
        val settings = SettingsRepository(context, dao)
        val repository = SubscriptionRepository(context, dao, settings)
        val analytics = AnalyticsTracker(context) // No start or opt-in.
        val model = withContext(Dispatchers.Main) {
            ProfilesViewModel(context, dao, repository, settings, analytics)
        }
        try {
            val error = CompletableDeferred<String?>()
            withContext(Dispatchers.Main) {
                model.importFromClipboard(
                    source,
                    onSuccess = { error.complete(null) },
                    onError = { error.complete(it) }
                )
            }
            assertNull("Local Xray import failed", withTimeout(15_000) { error.await() })
            val profile = dao.getAllProfilesOnce().single()
            assertEquals(ProfileType.LOCAL, profile.type)
            File(profile.filePath).readText()
        } finally {
            model.viewModelScope.coroutineContext.job.cancelAndJoin()
            analytics.close()
            dao.getAllProfilesOnce().forEach { File(it.filePath).delete() }
            db.close()
        }
    }

    private fun assertXrayRouting(stage: String, config: Map<String, Any>) {
        val proxies = config["proxies"] as List<Map<String, Any>>
        fun nameOf(type: String) = proxies.singleOrNull { it["type"] == type }?.get("name") as? String
            ?: throw AssertionError("$stage: expected exactly one named $type adapter")

        // The source tag "dns-out" is reserved; follow the actual allocated adapter name.
        val dns = nameOf("dns")
        val groups = config["proxy-groups"] as List<Map<String, Any>>
        val pool = groups.single { it["strategy"] == "least-load" }
        assertEquals("load-balance", pool["type"])
        assertEquals(nameOf("direct"), pool["fallback"])
        val rules = config["rules"] as List<String>
        val dnsRule = "DST-PORT,53,$dns"
        assertEquals("$stage: port 53", listOf(dnsRule), rules.filter { it.startsWith("DST-PORT,53,") })
        val general = "OR,((NETWORK,TCP),(NETWORK,UDP)),${pool["name"]}"
        assertTrue("$stage: DNS must precede the TCP/UDP route", rules.indexOf(dnsRule) < rules.indexOf(general))
        assertTrue("$stage: blackhole route was lost", "DOMAIN,blocked.invalid,${nameOf("reject")}" in rules)

        val main = groups.single { it["type"] == "select" && "MATCH,${it["name"]}" in rules }
        assertTrue("Main selector must offer the native balancer", pool["name"] in (main["proxies"] as List<*>))
        assertFalse("$stage: DNS must not be selectable or auto-probed", groups.any {
            dns in (it["proxies"] as? List<*>).orEmpty()
        })
        assertFalse("$stage: native balancing must suppress AUTO", groups.any { it["type"] == "url-test" })

        val least = pool["least-load"] as Map<*, *>
        val cost = (least["costs"] as List<Map<*, *>>).single()
        assertEquals("edge/b", cost["match"])
        assertEquals(2.0, (cost["value"] as Number).toDouble(), 0.0)
        val observer = (config["xray-observatories"] as Map<*, *>)[least["observatory"]] as Map<*, *>
        assertEquals("burst", observer["mode"])
        assertEquals("HEAD", (observer["ping-config"] as Map<*, *>)["http-method"])
        assertEquals(listOf("edge/"), observer["subject-selector"])
        assertEquals(listOf("edge/"), least["selector"])
        // The subject map can contain unselected service tags. Only the prefix matches are probed.
        val entries = (observer["subject-map"] as Map<*, *>)["entries"] as List<Map<*, *>>
        val selected = entries.filter { (it["tag"] as String).startsWith("edge/") }
        assertEquals("$stage: expected only the two VLESS subjects", 2, selected.size)
        assertEquals(setOf("edge/a", "edge/b"), selected.map { it["tag"] }.toSet())
        val vless = proxies.filter { it["type"] == "vless" }.map { it["name"] }
        assertEquals(2, vless.size)
        assertEquals(vless.toSet(), selected.map { it["proxy"] }.toSet())
    }
}
