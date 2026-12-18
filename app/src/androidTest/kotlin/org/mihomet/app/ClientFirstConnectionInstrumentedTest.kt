package org.mihomet.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.PerAppMode
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.ui.MainActivity
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/** Run only in task-owned AVDs with the bounded separate-UID helper installed. */
@RunWith(AndroidJUnit4::class)
class ClientFirstConnectionInstrumentedTest {
    @get:Rule(order = 0)
    val permissionRule: TestRule = if (Build.VERSION.SDK_INT >= 33) {
        GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)
    } else TestRule { base, _ -> base }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val output get() = File(context.getExternalFilesDir(null), "client-quality").apply { mkdirs() }
    private val evidence = JSONObject().put("api", Build.VERSION.SDK_INT).put("appUid", Process.myUid())
    private val samples = JSONArray()

    @Test fun importConsentCancelAcceptSeparateUidTunnelAndStop() {
        assertTrue("Only Android emulators are supported", Build.HARDWARE.contains("goldfish") || Build.HARDWARE.contains("ranchu"))
        val dao = GlobalContext.get().get<ProfileDao>()
        val settings = GlobalContext.get().get<SettingsRepository>()
        val api = GlobalContext.get().get<MihomoApiClientProvider>()
        val previous = runBlocking { settings.settingsFlow.first() }
        val previousProfile = runBlocking { dao.getSelectedProfile() }
        val priorAccessibility = instrumentation.uiAutomation.serviceInfo
        val priorAccessibilityFlags = priorAccessibility.flags
        instrumentation.uiAutomation.serviceInfo = priorAccessibility.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        val socks = ControlledSocks()
        val source = """
            proxies:
            - {name: ControlledSocks, type: socks5, server: 127.0.0.1, port: ${socks.port}}
            proxy-groups:
            - {name: HelperPolicy, type: select, proxies: [REJECT, DIRECT]}
            - {name: FixtureRoute, type: select, proxies: [ControlledSocks]}
            rules: ['IP-CIDR,203.0.113.42/32,FixtureRoute,no-resolve', 'MATCH,FixtureRoute']
        """.trimIndent()
        val title = "ClientQuality-FirstConnection"
        val subscription = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse()
                    .addHeader("profile-title", title).setChunkedBody(source, 64)
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        var stage = "setup"
        try {
            assertFalse("An unrelated VPN is already running", ServiceState.isRunning.value)
            assertNotNull("Fresh owned AVD must start without VPN consent", VpnService.prepare(context))
            runBlocking {
                settings.updateRootMode(false)
                settings.updateProxyMode(ProxyMode.RULE)
                settings.updateAutoBalancerEnabled(false)
                settings.updateSelectedNodeName("")
                settings.updateBypassLan(false)
                settings.updatePerAppMode(PerAppMode.ALL)
            }
            compose.waitForIdle()
            dismissBatteryPrompt()
            stage = "import-cancel"
            val url = subscription.url("/synthetic-subscription").toString()
            sendImport(url)
            waitForText(url)
            screenshot("import-confirmation")
            assertEquals(0, subscription.requestCount)
            compose.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
            compose.waitForIdle()
            assertEquals(0, subscription.requestCount)
            assertFalse(runBlocking { dao.getAllProfilesOnce().any { it.name == title } })
            evidence.put("importCancel", "no request and no profile")

            stage = "import-accept"
            sendImport(url)
            waitForText(url)
            compose.onNodeWithText(context.getString(R.string.action_add)).performClick()
            compose.waitUntil(20_000) { runBlocking { dao.getAllProfilesOnce().any { it.name == title } } }
            assertEquals(1, subscription.requestCount)
            val profile = runBlocking { dao.getAllProfilesOnce().single { it.name == title } }
            compose.onNode(hasText(title) and hasClickAction()).performClick()
            compose.waitUntil(5000) { runBlocking { dao.getSelectedProfile()?.id == profile.id } }
            assertTrue(profile.url.startsWith("enc1:"))
            File(output, "synthetic-profile.yaml").writeText(File(profile.filePath).readText())
            evidence.put("importAccepted", true)
            tab(R.string.nav_dashboard)
            sample("disconnected-dashboard")

            stage = "consent-cancel"
            compose.onNodeWithContentDescription(context.getString(R.string.cd_dashboard_connect)).performClick()
            clickVpnConsent(accept = false)
            compose.waitForIdle()
            assertFalse(ServiceState.isRunning.value)
            assertNotNull(VpnService.prepare(context))
            evidence.put("consentCancel", "permission still required; service not running")
            val before = requestFromHelper("before-vpn")
            assertNotEquals("Direct request unexpectedly reached the synthetic destination", marker, before.optString("body"))
            assertTrue(socks.handshakes.isEmpty())
            evidence.put("beforeVpn", before)

            stage = "consent-accept"
            compose.onNodeWithContentDescription(context.getString(R.string.cd_dashboard_connect)).performClick()
            clickVpnConsent(accept = true)
            waitUntil(30_000) { ServiceState.isRunning.value }
            assertNull(VpnService.prepare(context))
            assertEquals(RunningService.VPN, ServiceState.runningService.value)
            val controller = runBlocking {
                api.awaitCurrent()
                api.current().getVersion().getOrThrow().version
            }
            assertTrue(runBlocking { api.current().getConfigs().getOrThrow().tunEnabled })
            val proxies = runBlocking { api.current().getProxies().getOrThrow().proxies }
            assertEquals("ControlledSocks", proxies.getValue("FixtureRoute").now)
            evidence.put("controllerVersion", controller).put("tunEnabled", true).put("selectedRoot", "FixtureRoute")
            stage = "visible-connected"
            waitForText(context.getString(R.string.dashboard_status_protected))
            compose.onNodeWithText(context.getString(R.string.dashboard_status_protected)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.action_disconnect)).assertIsOn()
            screenshot("connected-dashboard")
            waitForText("ControlledSocks")
            compose.onNodeWithText("ControlledSocks").performScrollTo().assertIsDisplayed()
            screenshot("connected-active-server")
            evidence.put("visibleConnectedStatus", context.getString(R.string.dashboard_status_protected))
                .put("visibleActiveServer", "ControlledSocks")
            val started = ServiceState.connectionStartTime.value
            compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
            compose.onNodeWithText(context.getString(R.string.dashboard_traffic_activity)).assertIsDisplayed()
            screenshot("connected-graph")
            sample("connected-dashboard-graph")

            stage = "duplicate-starts"
            repeat(3) { MihometVpnService.start(context) }
            repeat(6) {
                SystemClock.sleep(500)
                assertEquals("Repeated START restarted the connected session", started, ServiceState.connectionStartTime.value)
                assertEquals(org.mihomet.app.core.ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
                assertTrue(runBlocking { api.current().getConfigs().getOrThrow().tunEnabled })
            }
            evidence.put("duplicateStarts", "Three actual service commands preserved the ready session and TUN")
            stage = "foreign-root-foreground-start"
            File(output, "service-start-checkpoint.json").writeText(evidence.put("stage", stage).toString(2))
            org.mihomet.app.core.root.RootTProxyService.start(context)
            repeat(40) {
                SystemClock.sleep(250)
                assertEquals("A competing ROOT service replaced VPN", RunningService.VPN, ServiceState.runningService.value)
                assertEquals(started, ServiceState.connectionStartTime.value)
                assertEquals(org.mihomet.app.core.ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
                assertTrue(runBlocking { api.current().getConfigs().getOrThrow().tunEnabled })
            }
            evidence.put("foreignActualStart", "Actual ROOT foreground START rejected; ready VPN and TUN preserved for ten seconds beyond dispatch")
            File(output, "service-start-checkpoint.json").writeText(evidence.put("stage", "foreign-root-rejected").toString(2))

            stage = "separate-uid-tunnel"
            val tunneled = requestFromHelper("via-vpn")
            evidence.put("throughVpn", tunneled)
            assertNotEquals(Process.myUid(), tunneled.getInt("uid"))
            assertEquals(200, tunneled.getInt("status"))
            assertEquals(marker, tunneled.getString("body"))
            assertTrue(socks.handshakes.any { it.optString("destination") == "203.0.113.42" && it.optInt("port") == 19808 })
            evidence.put("tunnelProof", "Separate UID -> non-LAN TEST-NET destination -> selected SOCKS handshake -> exact controlled response; direct baseline failed")

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            sample("connected-background")
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithContentDescription(context.getString(R.string.nav_logs)).performScrollTo().performClick()
            sample("connected-open-journal")
            compose.onNodeWithContentDescription(context.getString(R.string.cd_back)).performClick()
            compose.waitForIdle()

            stage = "node-test-and-refresh"
            sample("node-test") {
                assertTrue(runBlocking { api.current().testNodeDelay("ControlledSocks", "http://203.0.113.42:19808/node-test", 5000).getOrThrow() } >= 0)
            }
            sample("subscription-refresh") {
                runBlocking { GlobalContext.get().get<SubscriptionRepository>().refreshProfile(profile).getOrThrow() }
            }
            assertEquals(2, subscription.requestCount)
            assertEquals(started, ServiceState.connectionStartTime.value)
            assertTrue(ServiceState.isRunning.value)
            evidence.put("refreshDidNotRestartSession", true)

            stage = "ui-stop"
            compose.onNodeWithContentDescription(context.getString(R.string.action_disconnect)).performClick()
            waitUntil(20_000) { !ServiceState.isRunning.value }
            assertEquals(RunningService.NONE, ServiceState.runningService.value)
            waitUntil(10_000) { runBlocking { api.current().getVersion().isFailure } }
            stage = "visible-stopped"
            waitForText(context.getString(R.string.dashboard_status_disconnected))
            compose.onNodeWithText(context.getString(R.string.dashboard_status_disconnected)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.cd_dashboard_connect)).assertIsOff()
            screenshot("stopped-dashboard")
            evidence.put("visibleStoppedStatus", context.getString(R.string.dashboard_status_disconnected))
            evidence.put("normalStop", "service state cleared and controller closed")
            val after = requestFromHelper("after-stop")
            assertNotEquals(marker, after.optString("body"))
            evidence.put("afterStop", after)

            stage = "consented-bind-and-foreign-vpn-commands"
            evidence.put("consentedVpnLifecycle", VpnServiceLifecycleChecks.rejectConsentedForegroundCommandsForSyntheticRoot(context))

            stage = "actual-widget-start-stop"
            widgetHost("widget-bind", tap = false)
            val startTap = widgetHost("widget-connect", tap = true)
            waitUntil(30_000) { ServiceState.isRunning.value }
            assertEquals(RunningService.VPN, ServiceState.runningService.value)
            assertTrue(runBlocking { api.current().getConfigs().getOrThrow().tunEnabled })
            val throughWidget = requestFromHelper("via-widget-vpn")
            assertNotEquals(Process.myUid(), throughWidget.getInt("uid"))
            assertEquals(marker, throughWidget.getString("body"))
            widgetHost("widget-ready", tap = false)
            val stopTap = widgetHost("widget-disconnect", tap = true)
            waitUntil(20_000) { ServiceState.connectionPhase.value == org.mihomet.app.core.ConnectionPhase.DISCONNECTED }
            waitUntil(10_000) { runBlocking { api.current().getVersion().isFailure } }
            val stoppedWidget = widgetHost("widget-stopped", tap = false)
            assertFalse(stoppedWidget.getBoolean("progress"))
            assertTrue(stoppedWidget.getString("description").contains(context.getString(R.string.widget_status_off)))
            val afterWidget = requestFromHelper("after-widget-stop")
            assertNotEquals(marker, afterWidget.optString("body"))
            evidence.put("actualWidget", JSONObject().put("startTap", startTap).put("throughVpn", throughWidget)
                .put("stopTap", stopTap).put("stopped", stoppedWidget).put("afterStop", afterWidget))
            evidence.put("result", "PASS")
        } catch (failure: Throwable) {
            evidence.put("result", "FAIL").put("stage", stage).put("failure", failure.toString().take(1000))
            runCatching { screenshot("failed-$stage") }
            throw failure
        } finally {
            if (ServiceState.isRunning.value) {
                MihometVpnService.stop(context)
                runCatching { waitUntil(20_000) { !ServiceState.isRunning.value } }
            }
            evidence.put("samples", samples).put("subscriptionRequests", subscription.requestCount)
                .put("socksHandshakes", JSONArray(socks.handshakes.toList()))
                .put("resourceScope", "Five-second windows; app-process PSS KiB and process CPU only. Includes instrumentation overhead; no physical battery or thermal inference.")
            File(output, "first-connection-evidence.json").writeText(evidence.toString(2))
            socks.close()
            subscription.shutdown()
            runBlocking {
                dao.getAllProfilesOnce().filter { it.name == title }.forEach { dao.deleteProfile(it); File(it.filePath).delete() }
                if (previousProfile != null) dao.selectProfile(previousProfile.id) else dao.clearSelection()
                settings.updateRootMode(previous.isRootMode)
                settings.updateProxyMode(previous.proxyMode)
                settings.updateAutoBalancerEnabled(previous.autoBalancerEnabled)
                settings.updateSelectedNodeName(previous.selectedNodeName)
                settings.updateBypassLan(previous.bypassLan)
                settings.updatePerAppMode(previous.perAppMode)
            }
            instrumentation.uiAutomation.serviceInfo = priorAccessibility.apply { flags = priorAccessibilityFlags }
        }
    }

    private fun sample(label: String, action: () -> Unit = {}) {
        val cpu = Process.getElapsedCpuTime()
        val wall = SystemClock.elapsedRealtime()
        val before = Debug.getPss()
        action()
        while (SystemClock.elapsedRealtime() - wall < 5000) Thread.sleep(100)
        samples.put(JSONObject().put("condition", label).put("wallMs", SystemClock.elapsedRealtime() - wall)
            .put("processCpuMs", Process.getElapsedCpuTime() - cpu).put("pssBeforeKiB", before).put("pssAfterKiB", Debug.getPss()))
    }

    private fun requestFromHelper(id: String): JSONObject {
        val received = AtomicReference<JSONObject?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("requestId") == id) received.set(JSONObject().put("requestId", id)
                    .put("uid", intent.getIntExtra("uid", -1)).put("status", intent.getIntExtra("status", -1))
                    .put("body", intent.getStringExtra("body")).put("error", intent.getStringExtra("error")))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter("org.mihomet.clientquality.RESULT"), ContextCompat.RECEIVER_EXPORTED)
        try {
            context.startActivity(Intent().setComponent(ComponentName("org.mihomet.clientquality.probe", "org.mihomet.clientquality.probe.ProbeActivity"))
                .putExtra("url", "http://203.0.113.42:19808/$id").putExtra("requestId", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitUntil(15_000) { received.get() != null }
            val result = requireNotNull(received.get())
            assertEquals(context.packageManager.getApplicationInfo("org.mihomet.clientquality.probe", 0).uid, result.getInt("uid"))
            File(output, "$id-helper-result.json").writeText(result.toString(2))
            // A singleTask host can remain behind the helper; explicitly restore the app task.
            context.startActivity(Intent(context, org.mihomet.app.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            compose.waitUntil(10_000) {
                compose.activityRule.scenario.state == Lifecycle.State.RESUMED
            }
            compose.waitForIdle()
            return result
        } finally { context.unregisterReceiver(receiver) }
    }

    private fun widgetHost(id: String, tap: Boolean): JSONObject {
        val received = AtomicReference<JSONObject?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("requestId") == id) received.set(JSONObject().apply {
                    put("requestId", id).put("uid", intent.getIntExtra("uid", -1))
                    put("bound", intent.getBooleanExtra("bound", false)).put("rendered", intent.getBooleanExtra("rendered", false))
                    put("progress", intent.getBooleanExtra("progress", false)).put("description", intent.getStringExtra("description"))
                })
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter("org.mihomet.widgetquality.HOST_RESULT"), ContextCompat.RECEIVER_EXPORTED)
        try {
            context.startActivity(Intent().setComponent(ComponentName("org.mihomet.clientquality.probe",
                "org.mihomet.clientquality.probe.WidgetHostActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("requestId", id).putExtra("tap", tap).putExtra("width", 180).putExtra("height", 132))
            waitUntil(15_000) { received.get() != null }
            return requireNotNull(received.get()).also {
                assertTrue(it.getBoolean("bound"))
                assertTrue(it.getBoolean("rendered"))
                assertNotEquals(Process.myUid(), it.getInt("uid"))
            }
        } finally { context.unregisterReceiver(receiver) }
    }

    private fun clickVpnConsent(accept: Boolean) {
        waitUntil(25_000) { instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == "com.android.vpndialogs" }
        screenshot(if (accept) "consent-accept" else "consent-cancel")
        fun find(node: AccessibilityNodeInfo?, id: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.viewIdResourceName == id && node.isEnabled) return node
            for (index in 0 until node.childCount) find(node.getChild(index), id)?.let { return it }
            return null
        }
        val root = instrumentation.uiAutomation.rootInActiveWindow
        find(root, "android:id/checkbox")?.takeIf { !it.isChecked }?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val button = requireNotNull(find(root, if (accept) "android:id/button1" else "android:id/button2")) { "VPN consent button missing" }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun sendImport(url: String) = compose.activityRule.scenario.onActivity { activity ->
        activity.startActivity(Intent(activity, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse("v2rayng://install-sub?url=${Uri.encode(url)}")
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
    }
    private fun waitForText(text: String) = compose.waitUntil(15_000) {
        runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    }
    private fun tab(id: Int) { compose.onNode(hasText(context.getString(id)) and hasClickAction()).performClick(); compose.waitForIdle() }
    private fun dismissBatteryPrompt() {
        val later = context.getString(R.string.batt_later)
        if (compose.onAllNodesWithText(later).fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithText(later).performClick()
    }
    private fun screenshot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        try { File(output, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) { if (predicate()) return; Thread.sleep(100) }
        assertTrue("Timed out after ${timeoutMs}ms", predicate())
    }

    private class ControlledSocks : AutoCloseable {
        val handshakes = ConcurrentLinkedQueue<JSONObject>()
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        private val worker = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 8000
                        val input = DataInputStream(socket.getInputStream())
                        val output = socket.getOutputStream()
                        check(input.readUnsignedByte() == 5)
                        repeat(input.readUnsignedByte()) { input.readUnsignedByte() }
                        output.write(byteArrayOf(5, 0)); output.flush()
                        check(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 1)
                        input.readUnsignedByte()
                        val destination = when (input.readUnsignedByte()) {
                            1 -> (1..4).joinToString(".") { input.readUnsignedByte().toString() }
                            3 -> ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.UTF_8)
                            4 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress
                            else -> error("Unexpected SOCKS address type")
                        }
                        val destinationPort = input.readUnsignedShort()
                        handshakes.add(JSONObject().put("destination", destination).put("port", destinationPort))
                        // Background TLS must not occupy this synthetic HTTP endpoint until its read timeout.
                        if (destination != "203.0.113.42" || destinationPort != 19808) {
                            output.write(byteArrayOf(5, 4, 0, 1, 127, 0, 0, 1, 0, 0)); output.flush()
                            return@use
                        }
                        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0)); output.flush()
                        val request = StringBuilder()
                        while (!request.endsWith("\r\n\r\n") && request.length < 8192) request.append(input.readUnsignedByte().toChar())
                        val body = marker.toByteArray(Charsets.UTF_8)
                        output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(body); output.flush()
                    }
                } catch (_: Exception) { /* A stopped controller may close an in-flight synthetic probe. */ }
            }
        }, "bounded-controlled-socks").apply { isDaemon = true; start() }
        override fun close() { server.close(); worker.join(10_000); check(!worker.isAlive) }
    }

    private companion object { const val marker = "mihomet-separate-uid-controlled-response" }
}
