package org.mihomet.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.core.config.ProfileRoute
import org.mihomet.app.core.config.RouteMatch
import org.mihomet.app.core.config.RouteTarget
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.data.preferences.ProfileRoutes
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.PerAppMode
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.subs.ProfileValidation
import org.mihomet.app.ui.MainActivity
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Opt-in, rootless VPN test. Two test packages share the same VPN, host, destination port and rules. */
@RunWith(AndroidJUnit4::class)
class ProfileRoutingInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val output by lazy { File(context.getExternalFilesDir(null), "profile-routing").apply { check(isDirectory || mkdirs()) } }
    private val workDir get() = File(context.filesDir, "vpn_run")
    private val host = "10.0.2.2"
    private val port by lazy { requireNotNull(args.getString("proof_port")).toInt().also { check(it in 1024..65535) } }
    private val helperNames = listOf("org.mihomet.coreintegration.probe", "org.mihomet.coreintegration.peer")
    private val protocols = listOf("tcp", "udp")
    private val failures = JSONArray()
    private val requests = JSONArray()
    private val sessions = JSONArray()
    private val proof = JSONObject().put("api", Build.VERSION.SDK_INT).put("vpnUid", Process.myUid())
        .put("failures", failures).put("requests", requests).put("sessions", sessions)

    private fun save() = File(output, "uid.json").writeText(proof.toString(2))
    private fun waitFor(limit: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + limit
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(75)
        }
        check(condition()) { "Condition timed out at $limit ms" }
    }
    private fun tunCount() = File("/proc/self/fd").listFiles().orEmpty().count {
        runCatching { Os.readlink(it.path) }.getOrNull() in setOf("/dev/tun", "/dev/net/tun")
    }
    private fun approveVpn() {
        val intent = VpnService.prepare(context) ?: return
        compose.activityRule.scenario.onActivity { it.startActivityForResult(intent, 617) }
        fun button(node: AccessibilityNodeInfo?, id: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isEnabled && node.viewIdResourceName == id) return node
            for (i in 0 until node.childCount) button(node.getChild(i), id)?.let { return it }
            return null
        }
        val automation = instrument.uiAutomation
        waitFor(10_000) { automation.rootInActiveWindow?.packageName?.toString() == "com.android.vpndialogs" }
        button(automation.rootInActiveWindow, "android:id/checkbox")?.takeUnless { it.isChecked }
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        waitFor(5000) { button(automation.rootInActiveWindow, "android:id/button1")?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
        waitFor(5000) { VpnService.prepare(context) == null }
    }

    private fun request(id: String, pkg: String, protocol: String): JSONObject {
        val uid = context.packageManager.getApplicationInfo(pkg, 0).uid
        val queue = LinkedBlockingQueue<Intent>(4)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("requestId") == id) queue.offer(intent)
            }
        }
        val base = "org.mihomet.coreintegration"
        val filter = IntentFilter("$base.RESULT")
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        val row = JSONObject().put("id", id).put("uid", uid).put("package", pkg).put("protocol", protocol)
        requests.put(row)
        save()
        try {
            context.sendBroadcast(Intent().setComponent(ComponentName(pkg, "$pkg.ProofReceiver"))
                .putExtra("proofTarget", "host").putExtra("proofPort", port)
                .putExtra("protocol", protocol).putExtra("requestId", id))
            val reply = checkNotNull(queue.poll(12, TimeUnit.SECONDS)) { "No helper response for $id" }
            check(reply.getIntExtra("uid", -1) == uid && reply.getStringExtra("protocol") == protocol)
            val code = reply.getIntExtra("status", 0)
            val body = requireNotNull(reply.getStringExtra("body"))
            val kind = requireNotNull(reply.getStringExtra("failureKind"))
            val error = requireNotNull(reply.getStringExtra("error"))
            row.put("status", code).put("body", body).put("kind", kind).put("error", error)
                .put("attempted", reply.getBooleanExtra("attempted", false)).put("created", reply.getBooleanExtra("socketCreated", false))
            save()
            check(row.getBoolean("attempted") && row.getBoolean("created"))
            if (code == 200) check(body == "vpn-proof:$id" && kind.isEmpty() && error.isEmpty() && reply.getIntExtra("proofReplies", 0) == 1)
            else check(code == -1 && body.isEmpty() && error.isNotEmpty() && kind in setOf("network_io", "network_eof"))
            return row
        } finally { context.unregisterReceiver(receiver) }
    }

    private fun session(label: String, rules: List<ProfileRoute>, expected: List<String>, disconnectLookup: Boolean = false) {
        val dao = GlobalContext.get().get<ProfileDao>()
        val provider = GlobalContext.get().get<MihomoApiClientProvider>()
        val store = ProfileRoutes(context)
        val file = File(context.filesDir, "profile-route-$label.yaml")
        val entryPort = requireNotNull(args.getString("proof_entryPort")).toInt()
        val exitPort = requireNotNull(args.getString("proof_socksPort")).toInt()
        val yaml = """
            proxies:
              - {name: first, type: socks5, server: $host, port: $entryPort, udp: true}
              - {name: second, type: socks5, server: $host, port: $exitPort, udp: true}
              - {name: restricted, type: socks5, server: $host, port: $exitPort, udp: false}
            proxy-groups:
              - {name: pick, type: select, proxies: [second, first, restricted]}
            rules: ['MATCH,DIRECT']
        """.trimIndent()
        check(ProfileValidation.isValid(yaml))
        file.writeText(yaml)
        val id = runBlocking {
            dao.insertProfile(ProfileEntity(name = label, filePath = file.path, type = ProfileType.LOCAL)).also {
                dao.selectProfile(it)
                store.save(it, emptyList(), rules)
                check(store.observe(it).first() == rules)
            }
        }
        val entry = JSONObject().put("label", label).put("id", id)
        sessions.put(entry)
        save()
        try {
            check(MihometVpnService.start(context))
            waitFor(30_000) { ServiceState.isRunning.value }
            check(ServiceState.runningService.value == RunningService.VPN && tunCount() > 0)
            val activeOwners = rules.filter { it.enabled && it.match == RouteMatch.APPLICATION }
                .associate { it.value to context.packageManager.getPackageUid(it.value, 0) }
            waitFor(1000) { ServiceState.routeOwners.value?.second == activeOwners }
            check(runBlocking { provider.current().getConfigs().getOrThrow().tunEnabled })
            val pid = File(workDir, "core.pid").readText().trim().toInt()
            check(Os.readlink("/proc/$pid/exe") == CoreManager(context).getBundledLibraryPath())
            val runtime = File(workDir, "config.yaml").readText()
            val config = Yaml().load<Map<*, *>>(runtime)
            check(config["mode"] == "rule" && config["find-process-mode"] == "strict" && "mixed-port" !in config)
            check(CoreRequirements.forYaml(runtime)[CoreCapabilities.ANDROID_OWNER] == 1L)
            entry.put("rules", JSONArray(config["rules"] as List<*>)).put("pid", pid).put("tunFds", tunCount())
            // Fault injection uses only this instrumentation's own VPN instance on a disposable AVD.
            val service = MihometVpnService::class.java
            val instance = service.getDeclaredField("currentInstance").apply { isAccessible = true }.get(null) as java.lang.ref.WeakReference<*>
            val lookup = service.getDeclaredField("connectionOwner").apply { isAccessible = true }.get(instance.get()) as java.io.Closeable?
            check((lookup != null) == (Build.VERSION.SDK_INT >= 29))
            if (disconnectLookup) checkNotNull(lookup).close()
            entry.put("ownerSocket", lookup != null).put("fault", disconnectLookup)
            save()
            for ((index, pkg) in helperNames.withIndex()) for (protocol in protocols) {
                val nonce = "$label-$index-$protocol"
                val row = request(nonce, pkg, protocol)
                val route = expected[index].let { if (it == "tcp-only") { if (protocol == "tcp") "socks" else "blocked" } else it }
                val ok = row.getInt("status") == if (route == "blocked") -1 else 200
                row.put("expected", route).put("ok", ok)
                if (!ok) failures.put(nonce)
                save()
            }
            if (label == "remove") {
                // Last case on this owned emulator. Only the disposable second helper is removed.
                val peer = helperNames.last()
                check(peer in activeOwners && ServiceState.isRunning.value)
                val result = instrument.uiAutomation.executeShellCommand("pm uninstall --user 0 $peer")
                val text = ParcelFileDescriptor.AutoCloseInputStream(result).bufferedReader().use { it.readText() }
                check(text.trim() == "Success") { "Cannot remove peer: $text" }
                waitFor(15_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
                check(store.packageUid(peer) == null && ServiceState.routeOwners.value == null)
                entry.put("removedOwner", peer).put("automaticStop", true)
            }
        } finally {
            if (ServiceState.connectionPhase.value != ConnectionPhase.DISCONNECTED) MihometVpnService.stop(context)
            waitFor(20_000) { ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED }
            if (entry.has("pid")) waitFor(5000) { !File("/proc/" + entry.getInt("pid")).exists() }
            check(tunCount() == 0 && runBlocking { provider.current().getConfigs().isFailure })
            check(ServiceState.routeOwners.value == null)
            entry.put("stopped", true).put("tunAfter", tunCount())
            runBlocking { store.clear(id); dao.getProfileById(id)?.let { dao.deleteProfile(it) } }
            file.delete()
            save()
        }
    }

    @Test fun twoApplicationsInOneTunnel() {
        assumeTrue(args.getString("proof_profileRoutes") == "true")
        check(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        check(args.getString("proof_host") == host && args.getString("coreLane") == "new")
        val uids = helperNames.map { context.packageManager.getApplicationInfo(it, 0).uid }
        check(uids.distinct().size == 2 && uids.all { it >= 10000 && it != Process.myUid() })
        val image = File(CoreManager(context).getBundledLibraryPath())
        val hash = MessageDigest.getInstance("SHA-256")
        image.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        val digest = hash.digest().joinToString("") { "%02x".format(it) }
        check(digest == args.getString("expectedCoreSha256"))
        proof.put("imageSha256", digest).put("uids", JSONArray(uids)).put("host", host).put("port", port)
        val settings = GlobalContext.get().get<SettingsRepository>()
        val dao = GlobalContext.get().get<ProfileDao>()
        val original = runBlocking { settings.settingsFlow.first() }
        val selection = runBlocking { dao.getSelectedProfile() }
        val accessibility = instrument.uiAutomation.serviceInfo
        val flags = accessibility.flags
        instrument.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        try {
            check(tunCount() == 0 && !ServiceState.isRunning.value)
            for ((i, pkg) in helperNames.withIndex()) for (protocol in protocols) {
                check(request("before-$i-$protocol", pkg, protocol).getInt("status") == 200)
            }
            runBlocking {
                settings.updateRootMode(false)
                settings.updateProxyMode(ProxyMode.RULE)
                settings.updateBypassLan(false)
                settings.updateVpnAllowBypass(false)
                settings.updateVpnHttpProxy(true)
                settings.updateAutoBalancerEnabled(false)
                settings.updateOverrideSnifferEnabled(false)
                settings.updateOverrideLogLevel("debug")
                settings.updatePerAppMode(PerAppMode.WHITELIST)
                settings.updateSelectedAppUids(uids.toSet())
            }
            approveVpn()
            val single = ProfileRoute(RouteMatch.APPLICATION, helperNames[0], RouteTarget.SERVER, listOf("second"))
            val chain = single.copy(value = helperNames[1], target = RouteTarget.CHAIN, hops = listOf("first", "second"))
            session("forward", listOf(single, chain), listOf("socks", "chain"))
            session("reverse", listOf(chain.copy(value = helperNames[0]), single.copy(value = helperNames[1])), listOf("chain", "socks"))
            session("excluded", listOf(single.copy(enabled = false), chain.copy(hops = listOf("first", "gone"))), listOf("direct", "blocked"))
            session("group", listOf(single.copy(target = RouteTarget.GROUP, hops = listOf("pick"))), listOf("socks", "direct"))
            session("udp", listOf(single.copy(hops = listOf("restricted"))), listOf("tcp-only", "direct"))
            if (Build.VERSION.SDK_INT >= 29) session("unknown", listOf(single), listOf("blocked", "blocked"), disconnectLookup = true)
            for ((i, pkg) in helperNames.withIndex()) for (protocol in protocols) {
                check(request("after-$i-$protocol", pkg, protocol).getInt("status") == 200)
            }
            session("remove", listOf(chain), listOf("direct", "chain"))
            proof.put("complete", true).put("responsesOk", failures.length() == 0)
            save()
            // Report all mismatches together so a missed TCP rule cannot hide the UDP result.
            assertTrue("Route mismatches: $failures", failures.length() == 0)
        } finally {
            runBlocking {
                settings.updateRootMode(original.isRootMode)
                settings.updateProxyMode(original.proxyMode)
                settings.updateBypassLan(original.bypassLan)
                settings.updateVpnAllowBypass(original.vpnAllowBypass)
                settings.updateVpnHttpProxy(original.vpnHttpProxy)
                settings.updateAutoBalancerEnabled(original.autoBalancerEnabled)
                settings.updateOverrideSnifferEnabled(original.overrideSnifferEnabled)
                settings.updateOverrideLogLevel(original.overrideLogLevel)
                settings.updatePerAppMode(original.perAppMode)
                settings.updateSelectedAppUids(original.selectedAppUids)
                selection?.let { dao.selectProfile(it.id) } ?: dao.clearSelection()
            }
            instrument.uiAutomation.serviceInfo = accessibility.apply { this.flags = flags }
            proof.put("restored", true)
            save()
        }
    }
}
