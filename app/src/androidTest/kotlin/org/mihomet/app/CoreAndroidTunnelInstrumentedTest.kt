package org.mihomet.app

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.stringRes
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.PerAppMode
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.ui.MainActivity
import org.mihomet.app.ui.screens.dashboard.DashboardViewModel
import org.mihomet.app.ui.screens.profiles.ProfilesViewModel
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicReference

/** Real app import, installed-image admission, TUN and separate-UID traffic. No root claims. */
@RunWith(AndroidJUnit4::class)
class CoreAndroidTunnelInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val output get() = File(context.getExternalFilesDir(null), "core-android-integration").apply { mkdirs() }
    private val evidence = JSONObject().put("api", Build.VERSION.SDK_INT).put("appUid", Process.myUid())
    private fun tunFds(): List<String> = File("/proc/self/fd").listFiles().orEmpty().mapNotNull {
        runCatching { android.system.Os.readlink(it.path) }.getOrNull()
    }.filter { it == "/dev/tun" || it == "/dev/net/tun" }
    private var evidenceFileName = "tunnel.json"
    private fun save() = File(output, evidenceFileName).writeText(evidence.toString(2))

    private fun saveCoreLog(label: String): String {
        val buffer = ByteArray(1024 * 1024 + 1)
        val size = File(context.filesDir, "vpn_run/mihomo.log").inputStream().use { input ->
            var count = 0
            while (count < buffer.size) {
                val read = input.read(buffer, count, buffer.size - count)
                if (read < 0) break
                count += read
            }
            count
        }
        check(size < buffer.size) { "Synthetic core log exceeded capture bound" }
        File(output, "$label.log").writeBytes(buffer.copyOf(size))
        return String(buffer, 0, size, Charsets.UTF_8)
    }

    @Test fun nativeSelectionFallbackTcpUdpWatchdogAndModeRefusal() {
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsRepository>()
        val dao = koin.get<ProfileDao>()
        val provider = koin.get<MihomoApiClientProvider>()
        val repository = koin.get<SubscriptionRepository>()
        val accessibility = instrumentation.uiAutomation.serviceInfo
        val flags = accessibility.flags
        instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        val selected = ControlledCoreRelay("selected")
        val manual = ControlledCoreRelay("manual")
        val fallback = ControlledCoreRelay("fallback")
        val source = """[
          {"remarks":"Display pool","outbounds":[
            {"tag":"shared/observed a0","protocol":"socks","settings":{"address":"127.0.0.1","port":${selected.port}}},
            {"tag":"shared/manual","protocol":"socks","settings":{"address":"127.0.0.1","port":${manual.port}}},
            {"tag":"observer-only/n0","protocol":"socks","settings":{"address":"127.0.0.1","port":${manual.port}}},
            {"tag":"outside/fallback","protocol":"socks","settings":{"address":"127.0.0.1","port":${fallback.port}}}
          ],"observatory":{"subjectSelector":["shared/observed","observer-only/"],"probeURL":"http://203.0.113.42:19808/observe","probeInterval":"1s","enableConcurrency":true},
          "routing":{"balancers":[{"tag":"choose","selector":["shared/","shared/observed"],"fallbackTag":"outside/fallback","strategy":{"type":"leastLoad","settings":{"costs":[{"match":"a[0-9]+","regexp":true,"value":0}],"expected":1}}}]}},
          {"remarks":"Renamed leaf","outbounds":[
            {"tag":"shared/observed a0","protocol":"socks","settings":{"address":"127.0.0.1","port":${manual.port}}},
            {"tag":"outside/fallback","protocol":"freedom"}
          ],"observatory":{"subjectSelector":["shared/observed"],"probeURL":"http://203.0.113.42:19808/observe","probeInterval":"1s"},
          "routing":{"balancers":[{"tag":"choose","selector":["shared/"],"fallbackTag":"outside/fallback","strategy":{"type":"leastLoad","settings":{"expected":1}}}]}}
        ]""".trimIndent()
        val subscription = MockWebServer().apply { enqueue(MockResponse().setBody(source)); start(InetAddress.getByName("127.0.0.1"), 0) }
        var stage = "import"
        try {
            assertFalse(ServiceState.isRunning.value)
            val beforeTunFds = tunFds().size
            assertEquals(0, beforeTunFds)
            evidence.put("tunFdsBefore", beforeTunFds)
            runBlocking {
                settings.updateRootMode(false)
                settings.updateProxyMode(ProxyMode.RULE)
                settings.updateAutoBalancerEnabled(false)
                settings.updateSelectedNodeName("")
                settings.updateBypassLan(false)
                settings.updatePerAppMode(PerAppMode.ALL)
            }
            val imported = runBlocking {
                val url = subscription.url("/native-synthetic").toString()
                repository.addProfile("Android native synthetic", ProfileType.REMOTE, repository.downloadAndConvert(url), url)
            }
            val profile = imported.profile
            val yaml = File(profile.filePath).readText()
            assertTrue(imported.outcome.warnings.toString(), yaml.isNotBlank())
            File(output, "source.json").writeText(source)
            File(output, "imported.yaml").writeText(yaml)
            // SOCKS UDP is a Mihomo opt-in. Exercise the actual post-import override path.
            val tree = Yaml().load<Map<String, Any>>(yaml)
            val proxies = (tree.getValue("proxies") as List<*>).map { value ->
                (value as Map<*, *>).entries.associate { it.key.toString() to it.value }.toMutableMap().apply {
                    if (get("type") == "socks5") put("udp", true)
                }
            }
            val override = Yaml().dump(mapOf("proxies" to proxies))
            val patched = profile.copy(overridePatch = override)
            runBlocking { dao.updateProfile(patched); dao.selectProfile(profile.id) }
            val runtime = ConfigGenerator.generateRuntimeConfig(yaml, runBlocking { settings.settingsFlow.first() }, 3, override)
            assertTrue(runtime.contains("required-capabilities"))
            evidence.put("importWarnings", imported.outcome.warnings.toString()).put("postOverride", true)
            stage = "before-tun"
            for (protocol in listOf("tcp", "udp")) {
                val negative = request("before-$protocol", protocol)
                assertEquals(-1, negative.getInt("status"))
                assertEquals("", negative.getString("body"))
                assertTrue(negative.getString("error").isNotBlank())
            }
            stage = "consent"
            val intent = VpnService.prepare(context)
            if (intent != null) {
                compose.activityRule.scenario.onActivity { it.startActivityForResult(intent, 612) }
                clickConsent()
                await(5000) { VpnService.prepare(context) == null }
            }
            stage = "start"
            val observeBeforeStart = selected.snapshot().length()
            assertTrue(MihometVpnService.start(context))
            await(30_000) { ServiceState.isRunning.value }
            assertEquals(RunningService.VPN, ServiceState.runningService.value)
            assertTrue(runBlocking { provider.current().getConfigs().getOrThrow().tunEnabled })
            assertTrue("A real established TUN must be held by the app", tunFds().size > beforeTunFds)
            evidence.put("tunFdsActive", tunFds().size)
            val map = runBlocking { provider.current().getProxies().getOrThrow().proxies }
            assertEquals(listOf("shared/observed a0"), map.getValue("Display pool").all)
            assertTrue(map.getValue("PROXY").all.orEmpty().containsAll(listOf("shared/manual", "observer-only/n0")))
            assertFalse(map.getValue("PROXY").all.orEmpty().contains("shared/observed a0"))
            val second = map.values.single { it.all == listOf("Renamed leaf") }
            assertNotEquals("shared/observed a0", second.all!!.single())
            runBlocking { provider.current().selectProxyNode("PROXY", "Display pool").getOrThrow() }
            evidence.put("members", JSONArray(map.getValue("Display pool").all)).put("main", JSONArray(map.getValue("PROXY").all))
                .put("secondScope", JSONObject().put("group", second.name).put("members", JSONArray(second.all)))
            save()
            stage = "selected-traffic"
            await(15_000) { selected.snapshot().length() > observeBeforeStart }
            for (protocol in listOf("tcp", "udp")) assertEquals("core-$protocol-selected", request("selected-$protocol", protocol).getString("body"))
            stage = "fallback-traffic"
            selected.online = false
            val fallbackDeadline = SystemClock.elapsedRealtime() + 25_000
            var fallbackAttempt = 0
            var fallbackResponse: JSONObject
            do {
                fallbackResponse = request("fallback-ready-${fallbackAttempt++}", "tcp")
                if (fallbackResponse.optString("body") == "core-tcp-fallback") break
                SystemClock.sleep(500)
            } while (SystemClock.elapsedRealtime() < fallbackDeadline)
            assertEquals("core-tcp-fallback", fallbackResponse.optString("body"))
            for (protocol in listOf("tcp", "udp")) assertEquals("core-$protocol-fallback", request("fallback-$protocol", protocol).getString("body"))
            selected.online = true
            evidence.put("selectedAndFallback", "TCP+UDP separate UID")
            save()
            await(3000) {
                val log = saveCoreLog("core-before-watchdog")
                log.contains("using PROXY[shared/observed a0]") && log.contains("using PROXY[outside/fallback]")
            }
            stage = "watchdog"
            val pidFile = File(context.filesDir, "vpn_run/core.pid")
            val firstPid = pidFile.readText().trim().toInt()
            val firstTicks = File("/proc/$firstPid/stat").readText().substringAfterLast(')').trim().split(Regex("\\s+"))[19]
            val observeAfterKill = selected.snapshot().length()
            android.system.Os.kill(firstPid, android.system.OsConstants.SIGKILL)
            await(30_000) { ServiceState.isRunning.value && runCatching { pidFile.readText().trim().toInt() != firstPid }.getOrDefault(false) }
            assertFalse(File("/proc/$firstPid").exists())
            assertTrue(runBlocking { provider.current().getConfigs().getOrThrow().tunEnabled })
            runBlocking { provider.current().selectProxyNode("PROXY", "Display pool").getOrThrow() }
            await(15_000) { selected.snapshot().length() > observeAfterKill }
            assertEquals("core-tcp-selected", request("watchdog-tcp", "tcp").getString("body"))
            evidence.put("watchdog", JSONObject().put("oldPid", firstPid).put("oldTicks", firstTicks).put("newPid", pidFile.readText().trim()).put("oldReaped", true))
            save()
            stage = "mode-refusal-preserves-working-session"
            val start = ServiceState.connectionStartTime.value
            // A real rootless target cannot admit a root executable. Keep the live VPN.
            runBlocking { settings.updateRootMode(true) }
            val dashboard = koin.get<DashboardViewModel>()
            await(5000) { dashboard.uiState.value.isRootMode }
            instrumentation.runOnMainSync { dashboard.startProxy() }
            repeat(80) {
                SystemClock.sleep(100)
                assertEquals("Target ROOT admission must precede stopping the working VPN", RunningService.VPN, ServiceState.runningService.value)
                assertEquals(start, ServiceState.connectionStartTime.value)
            }
            assertEquals("core-tcp-selected", request("after-mode-refusal", "tcp").getString("body"))
            await(5000) { context.getSystemService(ActivityManager::class.java).getRunningServices(100)
                .none { it.service.className == "org.mihomet.app.core.root.RootTProxyService" } }
            assertFalse(dashboard.uiState.value.isConnecting || dashboard.uiState.value.isDisconnecting)
            evidence.put("modeRefusalPreserved", true)
            stage = "profile-switch-preserves-working-session"
            val rejected = patched.copy(id = 0, name = "Rejected synthetic override", isSelected = false,
                overridePatch = "required-capabilities: [{id: mihomet.unknown, revision: 1}]")
            val rejectedId = runBlocking { dao.insertProfile(rejected) }
            val profiles = koin.get<ProfilesViewModel>()
            instrumentation.runOnMainSync { profiles.selectProfile(rejectedId) }
            await(5000) { runBlocking { dao.getSelectedProfile()?.id == rejectedId } }
            assertEquals(start, ServiceState.connectionStartTime.value)
            assertEquals(RunningService.VPN, ServiceState.runningService.value)
            assertEquals("core-tcp-selected", request("after-profile-switch", "tcp").getString("body"))
            evidence.put("profileSwitchPreserved", true)
            stage = "stop"
            saveCoreLog("core-before-stop")
            MihometVpnService.stop(context)
            await(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            assertEquals(beforeTunFds, tunFds().size)
            evidence.put("tunFdsAfterStop", tunFds().size)
            saveCoreLog("core-after-stop")
            val stoppedPid = pidFile.readText().trim()
            await(5000) { !File("/proc/$stoppedPid").exists() }
            for (protocol in listOf("tcp", "udp")) {
                val response = request("stopped-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
                assertTrue(response.getString("error").isNotBlank())
                for (relay in listOf(selected, manual, fallback)) {
                    assertFalse(relay.snapshot().toString().contains("stopped-$protocol"))
                }
            }
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            evidence.put("stop", "Controller closed, owned child reaped, separate UID TCP/UDP negative")
            stage = "post-override-refusal-with-last-good"
            assertTrue(File(context.filesDir, "vpn_run/config.lastgood.yaml").isFile)
            try {
                ConfigGenerator.generateRuntimeConfig(yaml, runBlocking { settings.settingsFlow.first() }, 3, rejected.overridePatch)
                fail("Invalid contract must fail after override")
            } catch (error: AppException) { assertEquals(AppErrorCode.CORE_REQUIREMENTS_INVALID, error.code) }
            assertTrue(MihometVpnService.start(context))
            val notifications = context.getSystemService(NotificationManager::class.java)
            val refusal = context.getString(AppErrorCode.CORE_REQUIREMENTS_INVALID.stringRes())
            await(10_000) { notifications.activeNotifications.any { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == refusal } }
            await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            assertFalse(File("/proc/$stoppedPid").exists())
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            for (protocol in listOf("tcp", "udp")) {
                val response = request("refused-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
                assertTrue(response.getString("error").isNotBlank())
                for (relay in listOf(selected, manual, fallback)) assertFalse(relay.snapshot().toString().contains("refused-$protocol"))
            }
            assertEquals(beforeTunFds, tunFds().size)
            evidence.put("tunFdsAfterRefusal", tunFds().size)
            evidence.put("postOverrideRefusal", JSONObject().put("code", AppErrorCode.CORE_REQUIREMENTS_INVALID.name)
                .put("localizedNotificationMatched", true).put("lastGoodPresent", true).put("connected", false))
            stage = "stop-in-watchdog-backoff"
            runBlocking { settings.updateRootMode(false); dao.selectProfile(profile.id) }
            val observeBeforeRestart = selected.snapshot().length()
            assertTrue(MihometVpnService.start(context))
            await(30_000) { ServiceState.isRunning.value }
            assertTrue(runBlocking { provider.current().getConfigs().getOrThrow().tunEnabled })
            runBlocking { provider.current().selectProxyNode("PROXY", "Display pool").getOrThrow() }
            await(15_000) { selected.snapshot().length() > observeBeforeRestart }
            assertEquals("core-tcp-selected", request("before-backoff-stop", "tcp").getString("body"))
            val cancelledPid = pidFile.readText().trim().toInt()
            saveCoreLog("core-before-backoff-stop")
            android.system.Os.kill(cancelledPid, android.system.OsConstants.SIGKILL)
            await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING }
            MihometVpnService.stop(context)
            await(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            SystemClock.sleep(3000)
            assertEquals(cancelledPid.toString(), pidFile.readText().trim())
            assertFalse(File("/proc/$cancelledPid").exists())
            assertEquals(beforeTunFds, tunFds().size)
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            saveCoreLog("core-after-backoff-stop")
            for (protocol in listOf("tcp", "udp")) {
                val response = request("backoff-stopped-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
                assertTrue(response.getString("error").isNotBlank())
                for (relay in listOf(selected, manual, fallback)) assertFalse(relay.snapshot().toString().contains("backoff-stopped-$protocol"))
            }
            evidence.put("stopInBackoff", JSONObject().put("pid", cancelledPid).put("noReplacement", true).put("tunFdsAfter", tunFds().size))
            evidence.put("result", "PASS")
        } catch (failure: Throwable) {
            evidence.put("stage", stage).put("result", "FAIL").put("failure", failure.toString().take(2000))
            throw failure
        } finally {
            evidence.put("selectedRelay", selected.snapshot()).put("manualRelay", manual.snapshot()).put("fallbackRelay", fallback.snapshot())
            save()
            MihometVpnService.stop(context)
            await(20_000) { !ServiceState.isRunning.value }
            runBlocking { settings.updateRootMode(false) }
            instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags }
            subscription.shutdown()
            selected.close(); manual.close(); fallback.close()
        }
    }

    @Test fun realOldImageLegacyTunnelAndFeatureRefusal(): Unit {
        assertEquals("old", InstrumentationRegistry.getArguments().getString("coreLane"))
        evidenceFileName = "legacy-tunnel.json"
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsRepository>()
        val dao = koin.get<ProfileDao>()
        val provider = koin.get<MihomoApiClientProvider>()
        val repository = koin.get<SubscriptionRepository>()
        val relay = ControlledCoreRelay("legacy")
        val source = """
            proxies:
            - {name: legacy/manual, type: socks5, server: 127.0.0.1, port: ${relay.port}, udp: true}
            proxy-groups:
            - {name: PROXY, type: select, proxies: [legacy/manual]}
            rules: ['MATCH,PROXY']
        """.trimIndent()
        val subscription = MockWebServer().apply { enqueue(MockResponse().setBody(source)); start(InetAddress.getByName("127.0.0.1"), 0) }
        val accessibility = instrumentation.uiAutomation.serviceInfo
        val flags = accessibility.flags
        instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        var stage = "import"
        try {
            assertFalse(ServiceState.isRunning.value)
            assertEquals(0, tunFds().size)
            runBlocking {
                settings.updateRootMode(false)
                settings.updateProxyMode(ProxyMode.RULE)
                settings.updateAutoBalancerEnabled(false)
                settings.updateSelectedNodeName("")
                settings.updateBypassLan(false)
                settings.updatePerAppMode(PerAppMode.ALL)
            }
            val profile = runBlocking {
                val url = subscription.url("/old-legacy").toString()
                repository.addProfile("Old real core legacy control", ProfileType.REMOTE, repository.downloadAndConvert(url), url).profile
            }
            runBlocking { dao.selectProfile(profile.id) }
            assertFalse(File(profile.filePath).readText().contains("required-capabilities"))
            for (protocol in listOf("tcp", "udp")) {
                val response = request("legacy-before-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
            }
            val consent = VpnService.prepare(context)
            if (consent != null) {
                compose.activityRule.scenario.onActivity { it.startActivityForResult(consent, 613) }
                clickConsent()
                await(5000) { VpnService.prepare(context) == null }
            }
            stage = "legacy-tun-traffic"
            assertTrue(MihometVpnService.start(context))
            await(30_000) { ServiceState.isRunning.value }
            assertEquals(RunningService.VPN, ServiceState.runningService.value)
            assertTrue(tunFds().isNotEmpty())
            assertTrue(runBlocking { provider.current().getConfigs().getOrThrow().tunEnabled })
            val pidFile = File(context.filesDir, "vpn_run/core.pid")
            val pid = pidFile.readText().trim()
            for (protocol in listOf("tcp", "udp")) assertEquals("core-$protocol-legacy", request("legacy-selected-$protocol", protocol).getString("body"))
            evidence.put("legacyTraffic", "actual TCP+UDP separate UID").put("legacyPid", pid)
            MihometVpnService.stop(context)
            await(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            assertFalse(File("/proc/$pid").exists())
            assertEquals(0, tunFds().size)
            stage = "feature-refusal-with-last-good"
            assertTrue(File(context.filesDir, "vpn_run/config.lastgood.yaml").isFile)
            val patch = "required-capabilities: [{id: mihomet.least-load.scoped-subjects, revision: 1}]"
            runBlocking { dao.updateProfile(requireNotNull(dao.getProfileById(profile.id)).copy(overridePatch = patch)) }
            assertTrue(MihometVpnService.start(context))
            val notifications = context.getSystemService(NotificationManager::class.java)
            val refusal = context.getString(AppErrorCode.CORE_DISCOVERY_FAILED.stringRes())
            await(10_000) { notifications.activeNotifications.any { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == refusal } }
            await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            assertEquals(0, tunFds().size)
            assertFalse(File("/proc/$pid").exists())
            for (protocol in listOf("tcp", "udp")) {
                val response = request("legacy-refused-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
                assertTrue(response.getString("error").isNotBlank())
                assertFalse(relay.snapshot().toString().contains("legacy-refused-$protocol"))
            }
            evidence.put("featureRefusal", AppErrorCode.CORE_DISCOVERY_FAILED.name).put("lastGoodPresent", true)
            stage = "legacy-reconnect-and-stop-in-backoff"
            runBlocking { dao.updateProfile(requireNotNull(dao.getProfileById(profile.id)).copy(overridePatch = "")) }
            assertTrue(MihometVpnService.start(context))
            await(30_000) { ServiceState.isRunning.value }
            assertEquals("core-tcp-legacy", request("legacy-restored", "tcp").getString("body"))
            val nextPid = pidFile.readText().trim().toInt()
            android.system.Os.kill(nextPid, android.system.OsConstants.SIGKILL)
            await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING }
            MihometVpnService.stop(context)
            await(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            SystemClock.sleep(3000)
            assertEquals(nextPid.toString(), pidFile.readText().trim())
            assertFalse(File("/proc/$nextPid").exists())
            assertEquals(0, tunFds().size)
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            for (protocol in listOf("tcp", "udp")) {
                val response = request("legacy-stopped-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
                assertFalse(relay.snapshot().toString().contains("legacy-stopped-$protocol"))
            }
            evidence.put("stopInBackoff", true).put("tunFdsAfterStop", tunFds().size).put("result", "PASS")
        } catch (failure: Throwable) {
            evidence.put("stage", stage).put("result", "FAIL").put("failure", failure.toString().take(2000))
            throw failure
        } finally {
            evidence.put("legacyRelay", relay.snapshot()); save()
            MihometVpnService.stop(context)
            await(20_000) { !ServiceState.isRunning.value }
            instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags }
            subscription.shutdown(); relay.close()
        }
    }

    @Test fun stopWhileWaitingForExecutableAdmissionDoesNotResurrect(): Unit {
        evidenceFileName = "startup-cancellation.json"
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsRepository>()
        val dao = koin.get<ProfileDao>()
        val provider = koin.get<MihomoApiClientProvider>()
        val manager = CoreManager(context)
        val path = manager.getBundledLibraryPath()
        fun imageFds() = File("/proc/self/fd").listFiles().orEmpty().count {
            runCatching { android.system.Os.readlink(it.path) == path }.getOrDefault(false)
        }
        fun children() = File("/proc").listFiles().orEmpty().mapNotNull { entry ->
            entry.name.toIntOrNull()?.takeIf {
                runCatching { android.system.Os.readlink("${entry.path}/exe") == path }.getOrDefault(false)
            }
        }
        val accessibility = instrumentation.uiAutomation.serviceInfo
        val flags = accessibility.flags
        try {
            instrumentation.uiAutomation.serviceInfo = accessibility.apply {
                this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertTrue(children().isEmpty())
            assertEquals(0, imageFds())
            val file = File(context.filesDir, "cancel-start-profile.yaml").apply { writeText("rules: ['MATCH,DIRECT']") }
            runBlocking {
                settings.updateRootMode(false)
                val id = dao.insertProfile(ProfileEntity(name = "Cancel start control", type = ProfileType.LOCAL, filePath = file.path))
                dao.selectProfile(id)
            }
            // Each CI method starts with cleared consent; never rely on a previous tunnel test.
            val consent = VpnService.prepare(context)
            if (consent != null) {
                compose.activityRule.scenario.onActivity { it.startActivityForResult(consent, 614) }
                clickConsent()
                await(5000) { VpnService.prepare(context) == null }
            }
            assertNull("Ownership cancellation requires actual VPN consent", VpnService.prepare(context))
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertEquals(0, tunFds().size)
            assertEquals(0, imageFds())
            assertTrue(children().isEmpty())
            evidence.put("vpnConsent", JSONObject().put("requestedByThisTest", consent != null).put("granted", true))
            runBlocking {
                // The real start coroutine waits for this process-wide ownership lock before admission.
                manager.withBundledExecutable {
                    assertEquals(1, imageFds())
                    assertTrue(MihometVpnService.start(context))
                    await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING }
                    SystemClock.sleep(500)
                    assertFalse(ServiceState.isRunning.value)
                    assertEquals(0, tunFds().size)
                    assertEquals(1, imageFds())
                    assertTrue(children().isEmpty())
                    MihometVpnService.stop(context)
                    await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
                    assertTrue(children().isEmpty())
                }
            }
            SystemClock.sleep(3000)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertEquals(0, tunFds().size)
            assertEquals(0, imageFds())
            assertTrue(children().isEmpty())
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            await(5000) { context.getSystemService(ActivityManager::class.java).getRunningServices(100)
                .none { it.service.className == "org.mihomet.app.core.vpn.MihometVpnService" } }
            for (protocol in listOf("tcp", "udp")) {
                val response = request("startup-cancelled-$protocol", protocol)
                assertEquals(-1, response.getInt("status"))
                assertEquals("", response.getString("body"))
                assertTrue(response.getString("error").isNotBlank())
            }
            evidence.put("pendingOwnershipCancelled", true).put("connected", false).put("tunFdsAfter", tunFds().size)
                .put("imageFdsAfter", imageFds()).put("childrenAfter", JSONArray(children())).put("foregroundServiceGone", true)
                .put("result", "PASS")
        } catch (failure: Throwable) {
            evidence.put("result", "FAIL").put("failure", failure.toString().take(2000))
            throw failure
        } finally {
            try { save(); MihometVpnService.stop(context) }
            finally { instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags } }
        }
    }

    private fun request(id: String, protocol: String): JSONObject {
        val response = AtomicReference<JSONObject?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("requestId") == id) response.set(JSONObject().put("uid", intent.getIntExtra("uid", -1))
                    .put("status", intent.getIntExtra("status", -1)).put("body", intent.getStringExtra("body")).put("error", intent.getStringExtra("error")))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter("org.mihomet.coreintegration.RESULT"), ContextCompat.RECEIVER_EXPORTED)
        try {
            context.startActivity(Intent().setComponent(ComponentName("org.mihomet.coreintegration.probe", "org.mihomet.coreintegration.probe.ProbeActivity"))
                .putExtra("requestId", id).putExtra("protocol", protocol)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            await(12_000) { response.get() != null }
            return requireNotNull(response.get()).also {
                assertEquals(context.packageManager.getApplicationInfo("org.mihomet.coreintegration.probe", 0).uid, it.getInt("uid"))
                assertNotEquals(Process.myUid(), it.getInt("uid"))
                evidence.put(id, it); save()
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                compose.waitForIdle()
            }
        } finally { context.unregisterReceiver(receiver) }
    }

    private fun clickConsent() {
        await(25_000) { instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == "com.android.vpndialogs" }
        fun find(node: AccessibilityNodeInfo?, id: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.viewIdResourceName == id && node.isEnabled) return node
            for (index in 0 until node.childCount) find(node.getChild(index), id)?.let { return it }
            return null
        }
        val root = instrumentation.uiAutomation.rootInActiveWindow
        find(root, "android:id/checkbox")?.takeIf { !it.isChecked }?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        assertTrue(requireNotNull(find(root, "android:id/button1")).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun await(timeout: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) { if (predicate()) return; SystemClock.sleep(100) }
        assertTrue("Timed out after ${timeout}ms", predicate())
    }
}
