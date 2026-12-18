package org.mihomet.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.PerAppMode
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.ui.MainActivity
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** Actual production UID exclusion, guest-to-host native outbound and per-app capture. */
@RunWith(AndroidJUnit4::class)
class VpnDirectRoutingInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val output get() = File(context.getExternalFilesDir(null), "vpn-direct-routing").apply { mkdirs() }
    private val evidence = JSONObject().put("api", Build.VERSION.SDK_INT).put("appUid", Process.myUid())
    private val requests = JSONArray()
    private val observations = CopyOnWriteArrayList<JSONObject>()
    private val host = "10.0.2.2"
    private val helperPackage = "org.mihomet.coreintegration.probe"
    private fun port(key: String) = requireNotNull(args.getString("proof_$key")).toInt().also { check(it in 1024..65535) }
    private fun save() = File(output, "routing.json").writeText(evidence.put("requests", requests)
        .put("networkEvents", JSONArray(observations.toList())).toString(2))
    private fun await(timeout: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) { if (predicate()) return; SystemClock.sleep(100) }
        assertTrue("Timed out after ${timeout}ms", predicate())
    }
    private fun tunFds() = File("/proc/self/fd").listFiles().orEmpty().mapNotNull {
        runCatching { android.system.Os.readlink(it.path) }.getOrNull()
    }.filter { it == "/dev/tun" || it == "/dev/net/tun" }
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).let { fd ->
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText().take(160_000) }
    }
    private fun snapshot(label: String) {
        for ((name, command) in listOf("connectivity" to "dumpsys connectivity", "routes" to "ip route show table all",
            "rules" to "ip rule show", "ipv6" to "ip -6 route show table all", "uids" to "pm list packages -U org.mihomet")) {
            File(output, "$label-$name.txt").writeText(shell(command))
        }
        val runtime = File(context.filesDir, "vpn_run/config.yaml")
        if (runtime.isFile()) File(output, "$label-runtime.yaml").writeText(runtime.readText().replace(Regex("(?m)^secret:.*$"), "secret: REDACTED"))
        val log = File(context.filesDir, "vpn_run/mihomo.log")
        if (log.isFile()) { check(log.length() < 1024 * 1024); log.copyTo(File(output, "$label-core.log"), overwrite = true) }
    }
    private fun appRequest(id: String, protocol: String, targetPort: Int): JSONObject {
        val response = JSONObject().put("nonce", id).put("actor", "app").put("uid", Process.myUid())
            .put("protocol", protocol).put("destination", "$host:$targetPort").put("atMs", SystemClock.elapsedRealtime())
        try {
            val payload = "$id\n".toByteArray(Charsets.US_ASCII)
            val body = if (protocol == "tcp") Socket().use { socket ->
                socket.connect(InetSocketAddress(host, targetPort), 2500); socket.soTimeout = 2500
                socket.getOutputStream().write(payload)
                socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine().orEmpty()
            } else DatagramSocket().use { socket ->
                socket.soTimeout = 2500; socket.connect(InetAddress.getByName(host), targetPort)
                socket.send(DatagramPacket(payload, payload.size))
                val packet = DatagramPacket(ByteArray(128), 128); socket.receive(packet)
                String(packet.data, packet.offset, packet.length, Charsets.US_ASCII).trim()
            }
            response.put("body", body).put("success", body == "vpn-proof:$id")
        } catch (error: Exception) { response.put("success", false).put("error", error.javaClass.simpleName) }
        requests.put(response); save(); return response
    }
    private fun helperRequest(id: String, protocol: String, target: String, targetPort: Int = port("port"),
        repeats: Int = 1, during: (() -> Unit)? = null): JSONObject {
        val response = AtomicReference<JSONObject?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("requestId") == id) response.set(JSONObject()
                    .put("nonce", id).put("actor", "helper").put("protocol", protocol)
                    .put("uid", intent.getIntExtra("uid", -1)).put("status", intent.getIntExtra("status", -1))
                    .put("body", intent.getStringExtra("body")).put("error", intent.getStringExtra("error"))
                    .put("socketCreated", intent.getBooleanExtra("socketCreated", false))
                    .put("attempted", intent.getBooleanExtra("attempted", false))
                    .put("failureKind", intent.getStringExtra("failureKind"))
                    .put("proofReplies", intent.getIntExtra("proofReplies", 0))
                    .put("destination", if (target == "host") "$host:$targetPort" else "203.0.113.42:19808")
                    .put("atMs", SystemClock.elapsedRealtime()))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter("org.mihomet.coreintegration.RESULT"), ContextCompat.RECEIVER_EXPORTED)
        try {
            context.sendBroadcast(Intent().setComponent(ComponentName(helperPackage, "$helperPackage.ProofReceiver"))
                .putExtra("requestId", id).putExtra("protocol", protocol).putExtra("proofTarget", target)
                .putExtra("proofPort", targetPort).putExtra("proofRepeat", repeats))
            during?.invoke()
            await(20_000) { response.get() != null }
            return requireNotNull(response.get()).also {
                assertEquals(context.packageManager.getApplicationInfo(helperPackage, 0).uid, it.getInt("uid"))
                assertNotEquals(Process.myUid(), it.getInt("uid"))
                assertTrue("Helper did not create its socket: $it", it.getBoolean("socketCreated"))
                assertTrue("Helper did not attempt network I/O: $it", it.getBoolean("attempted"))
                assertTrue("Malformed proof/internal helper failure cannot qualify a network rejection: $it",
                    it.getString("failureKind") in setOf("", "network_eof", "network_io"))
                if (it.getInt("status") == 200) {
                    assertEquals("", it.getString("failureKind"))
                    assertEquals("vpn-proof:$id", it.getString("body"))
                } else {
                    assertEquals(-1, it.getInt("status"))
                    assertTrue(it.getString("error").isNotEmpty())
                    assertTrue(it.getString("failureKind").startsWith("network_"))
                }
                requests.put(it); save()
            }
        } finally { context.unregisterReceiver(receiver) }
    }
    private fun consent() {
        val intent = VpnService.prepare(context) ?: return
        compose.activityRule.scenario.onActivity { it.startActivityForResult(intent, 614) }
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
        await(5000) { VpnService.prepare(context) == null }
    }

    @Test fun hostOutboundPerAppMatrixAndStableUpstream() {
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        assertEquals(host, args.getString("proof_host"))
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsRepository>()
        val dao = koin.get<ProfileDao>()
        val provider = koin.get<MihomoApiClientProvider>()
        val original = runBlocking { settings.settingsFlow.first() }
        val priorProfile = runBlocking { dao.getSelectedProfile() }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val helperUid = context.packageManager.getApplicationInfo(helperPackage, 0).uid
        val staleUid = (19999 downTo 10000).first { context.packageManager.getPackagesForUid(it).isNullOrEmpty() }
        val accessibility = instrumentation.uiAutomation.serviceInfo
        val flags = accessibility.flags
        instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { observations.add(JSONObject().put("event", "available").put("network", network.toString()).put("atMs", SystemClock.elapsedRealtime())) }
            override fun onLost(network: Network) { observations.add(JSONObject().put("event", "lost").put("network", network.toString()).put("atMs", SystemClock.elapsedRealtime())) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { observations.add(JSONObject().put("event", "capabilities").put("network", network.toString()).put("caps", caps.toString()).put("atMs", SystemClock.elapsedRealtime())) }
        }
        cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback)
        var stage = "before"
        var profileId: Long? = null
        val image = CoreManager(context).getBundledLibraryPath()
        fun children() = File("/proc").listFiles().orEmpty().mapNotNull { p -> p.name.toIntOrNull()?.takeIf {
            runCatching { android.system.Os.readlink("${p.path}/exe") == image }.getOrDefault(false)
        } }
        try {
            assertFalse(ServiceState.isRunning.value); assertEquals(0, tunFds().size); assertTrue(children().isEmpty())
            val digest = File(image).inputStream().use { input ->
                val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
                while (true) { val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
                hash.digest().joinToString("") { "%02x".format(it) }
            }
            assertEquals(args.getString("expectedCoreSha256"), digest)
            evidence.put("installedCoreSha256", digest).put("installedCoreBytes", File(image).length())
                .put("helperUid", helperUid).put("staleUid", staleUid).put("appImage", context.applicationInfo.sourceDir)
            snapshot("before")
            for (protocol in listOf("tcp", "udp")) {
                assertTrue(appRequest("before-app-$protocol", protocol, port("port")).getBoolean("success"))
                assertEquals(200, helperRequest("before-helper-$protocol", protocol, "host").getInt("status"))
                assertFalse(appRequest("dead-app-$protocol", protocol, port("deadPort")).getBoolean("success"))
                assertEquals(-1, helperRequest("dead-helper-$protocol", protocol, "host", port("deadPort")).getInt("status"))
                assertEquals(-1, helperRequest("before-testnet-$protocol", protocol, "testnet").getInt("status"))
            }
            val file = File(context.filesDir, "host-outbound-proof.yaml").apply { writeText("""
                proxies:
                - {name: host-native, type: socks5, server: $host, port: ${port("socksPort")}, udp: true}
                proxy-groups:
                - {name: PROXY, type: select, proxies: [host-native]}
                rules:
                - IP-CIDR,$host/32,REJECT,no-resolve
                - IP-CIDR,203.0.113.42/32,PROXY,no-resolve
                - MATCH,REJECT
            """.trimIndent()) }
            runBlocking {
                settings.updateRootMode(false); settings.updateProxyMode(ProxyMode.RULE)
                settings.updateBypassLan(false); settings.updateVpnAllowBypass(false); settings.updateVpnHttpProxy(false)
                settings.updateAutoBalancerEnabled(false); settings.updateSelectedNodeName("")
                settings.updateOverrideSnifferEnabled(false); settings.updateOverrideLogLevel("debug")
                profileId = dao.insertProfile(ProfileEntity(name = "Owned host outbound proof", type = ProfileType.LOCAL, filePath = file.path))
                dao.selectProfile(requireNotNull(profileId))
            }
            consent()
            val matrix = listOf(
                Triple("all", PerAppMode.ALL, emptySet<Int>()),
                Triple("blacklist-empty", PerAppMode.BLACKLIST, emptySet()),
                Triple("whitelist-helper-self", PerAppMode.WHITELIST, setOf(helperUid, Process.myUid())),
                Triple("whitelist-self", PerAppMode.WHITELIST, setOf(Process.myUid())),
                Triple("whitelist-stale", PerAppMode.WHITELIST, setOf(staleUid)),
                Triple("whitelist-empty", PerAppMode.WHITELIST, emptySet()),
                Triple("blacklist-helper", PerAppMode.BLACKLIST, setOf(helperUid)))
            val branches = JSONArray()
            for ((label, mode, uids) in matrix) {
                stage = label
                runBlocking { settings.updatePerAppMode(mode); settings.updateSelectedAppUids(uids) }
                val selectedPackages = uids.flatMap { context.packageManager.getPackagesForUid(it).orEmpty().toList() }.toSet()
                val allowed = selectedPackages - context.packageName
                val captured = when (mode) {
                    PerAppMode.ALL -> true
                    PerAppMode.BLACKLIST -> helperPackage !in selectedPackages
                    PerAppMode.WHITELIST -> allowed.isEmpty() || helperPackage in allowed
                }
                val branch = JSONObject().put("label", label).put("mode", mode.name).put("selectedUids", JSONArray(uids.toList()))
                    .put("selectedPackages", JSONArray(selectedPackages.toList())).put("expectedHelperCaptured", captured)
                branches.put(branch); evidence.put("branches", branches); save()
                assertTrue(MihometVpnService.start(context))
                await(30_000) { ServiceState.isRunning.value }
                assertTrue(tunFds().isNotEmpty())
                assertTrue(runBlocking { provider.current().getConfigs().getOrThrow().tunEnabled })
                val pid = File(context.filesDir, "vpn_run/core.pid").readText().trim().toInt()
                val status = File("/proc/$pid/status").readText()
                assertEquals(Process.myUid(), Regex("(?m)^Uid:\\s+(\\d+)").find(status)!!.groupValues[1].toInt())
                branch.put("pid", pid).put("childUid", Process.myUid()).put("childStatus", status)
                    .put("controllerProxies", runBlocking { provider.current().getProxies().getOrThrow() }.toString())
                for (protocol in listOf("tcp", "udp")) {
                    assertTrue(appRequest("$label-app-$protocol", protocol, port("port")).getBoolean("success"))
                    val direct = helperRequest("$label-host-$protocol", protocol, "host")
                    assertEquals(if (captured) -1 else 200, direct.getInt("status"))
                    val native = helperRequest("$label-native-$protocol", protocol, "testnet")
                    assertEquals(if (captured) 200 else -1, native.getInt("status"))
                    if (captured) assertEquals("vpn-proof:$label-native-$protocol", native.getString("body"))
                }
                if (label == "all") {
                    val stable = JSONArray()
                    var stableConnectionId: String? = null
                    val response = helperRequest("stable-stream", "tcp", "testnet", repeats = 24) {
                        repeat(16) {
                            SystemClock.sleep(500)
                            val networks = cm.allNetworks.mapNotNull { n -> cm.getNetworkCapabilities(n)?.takeIf {
                                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            }?.let { caps -> JSONObject().put("network", n.toString()).put("capabilities", caps.toString()).put("links", cm.getLinkProperties(n).toString()) } }
                            val connections = runBlocking { provider.current().getConnections().getOrThrow() }
                            val flow = connections.connections.single { it.metadata.destinationIP == "203.0.113.42" && it.metadata.network == "tcp" }
                            if (stableConnectionId == null) stableConnectionId = flow.id
                            assertEquals("Stable upstream must not continually flush the captured TCP flow", stableConnectionId, flow.id)
                            stable.put(JSONObject().put("atMs", SystemClock.elapsedRealtime()).put("upstream", JSONArray(networks))
                                .put("connections", connections.toString()))
                            assertTrue("Actual non-VPN upstream missing", networks.isNotEmpty())
                        }
                    }
                    assertEquals(200, response.getInt("status")); assertEquals(24, response.getInt("proofReplies"))
                    branch.put("stableFlowObservations", stable).put("stableConnectionId", stableConnectionId)
                    val wifi = cm.allNetworks.filter { n -> cm.getNetworkCapabilities(n)?.let { caps ->
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    } == true }
                    if (wifi.isNotEmpty() && args.getString("proof_wifiToggleSupported") == "true") {
                        val firstEvent = observations.size
                        val interruption = JSONArray()
                        snapshot("interruption-before")
                        assertTrue(appRequest("interrupt-ready", "tcp", port("port")).getBoolean("success"))
                        File(output, "interrupt-armed").writeText("ready\n")
                        repeat(8) { tick ->
                            SystemClock.sleep(1000)
                            interruption.put(appRequest("interrupt-app-$tick", "udp", port("port")))
                            interruption.put(helperRequest("interrupt-native-$tick", "udp", "testnet"))
                        }
                        await(30_000) { cm.allNetworks.any { n -> cm.getNetworkCapabilities(n)?.let { caps ->
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        } == true } }
                        for (protocol in listOf("tcp", "udp")) {
                            assertTrue(appRequest("recovered-app-$protocol", protocol, port("port")).getBoolean("success"))
                            assertEquals(200, helperRequest("recovered-native-$protocol", protocol, "testnet").getInt("status"))
                        }
                        branch.put("interruptionTraffic", interruption).put("interruptionEvents", JSONArray(observations.drop(firstEvent)))
                        snapshot("interruption-after")
                    } else branch.put("interruptionGap", "Guest command does not support the owned Wi-Fi toggle (or Wi-Fi absent); see command help and actual network snapshots; no interruption/handoff qualification")
                }
                snapshot(label)
                MihometVpnService.stop(context)
                await(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
                await(5000) { !File("/proc/$pid").exists() }
                assertEquals(0, tunFds().size); assertTrue(children().isEmpty())
                assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
                branch.put("afterStopTunFds", tunFds().size).put("childReaped", true)
                for (protocol in listOf("tcp", "udp")) {
                    assertTrue(appRequest("$label-after-app-$protocol", protocol, port("port")).getBoolean("success"))
                    assertEquals(200, helperRequest("$label-after-host-$protocol", protocol, "host").getInt("status"))
                    assertEquals(-1, helperRequest("$label-after-native-$protocol", protocol, "testnet").getInt("status"))
                }
                save()
            }
            evidence.put("routingMatrixResult", "PASS"); save()
            if (args.getString("proof_cancelAdmission") == "true") {
            stage = "cancel-admission"
            val manager = CoreManager(context)
            fun imageFds() = File("/proc/self/fd").listFiles().orEmpty().count {
                runCatching { android.system.Os.readlink(it.path) == image }.getOrDefault(false)
            }
            assertEquals(0, imageFds())
            assertTrue(children().isEmpty())
            runBlocking {
                manager.withBundledExecutable {
                    assertEquals(1, imageFds())
                    assertTrue(MihometVpnService.start(context))
                    await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING }
                    SystemClock.sleep(500)
                    assertFalse(ServiceState.isRunning.value)
                    assertEquals(0, tunFds().size)
                    assertTrue(children().isEmpty())
                    MihometVpnService.stop(context)
                    await(5000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
                }
            }
            SystemClock.sleep(3000)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertEquals(0, imageFds()); assertEquals(0, tunFds().size); assertTrue(children().isEmpty())
            assertFalse(runBlocking { provider.current().getConfigs().isSuccess })
            evidence.put("cancelAdmission", JSONObject().put("imageFdsAfter", imageFds())
                .put("tunFdsAfter", tunFds().size).put("childrenAfter", JSONArray(children())).put("noResurrection", true))
            }
            evidence.put("result", "PASS")
        } catch (failure: Throwable) {
            evidence.put("result", "FAIL").put("stage", stage).put("failure", failure.toString()); throw failure
        } finally {
            MihometVpnService.stop(context)
            await(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            cm.unregisterNetworkCallback(callback)
            snapshot("after")
            runBlocking {
                settings.updateRootMode(original.isRootMode); settings.updateProxyMode(original.proxyMode)
                settings.updateBypassLan(original.bypassLan); settings.updateVpnAllowBypass(original.vpnAllowBypass)
                settings.updateVpnHttpProxy(original.vpnHttpProxy); settings.updateAutoBalancerEnabled(original.autoBalancerEnabled)
                settings.updateSelectedNodeName(original.selectedNodeName); settings.updatePerAppMode(original.perAppMode)
                settings.updateSelectedAppUids(original.selectedAppUids); settings.updateOverrideSnifferEnabled(original.overrideSnifferEnabled)
                settings.updateOverrideLogLevel(original.overrideLogLevel)
                priorProfile?.let { dao.selectProfile(it.id) } ?: dao.clearSelection()
                profileId?.let { id -> dao.getProfileById(id)?.let { dao.deleteProfile(it) } }
            }
            instrumentation.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags }
            save()
        }
    }
}
