package org.mihomet.app

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.MihometVpnService

/** Actual Android lifecycle/FGS checks; ROOT ownership here is a model, never a daemon fixture. */
internal object VpnServiceLifecycleChecks {
    @Suppress("DEPRECATION")
    private fun service(context: Context): ActivityManager.RunningServiceInfo? =
        context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
            .singleOrNull { it.service.className == MihometVpnService::class.java.name }

    private fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!predicate() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue("Actual VPN lifecycle callback did not complete", predicate())
    }

    private fun logs(): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("logcat -d -v brief -s MihometVpn:D")
    ).bufferedReader().use { it.readText() }

    fun bindOnly(context: Context, consentRequired: Boolean): JSONObject {
        assertEquals(consentRequired, VpnService.prepare(context) != null)
        await { service(context) == null }
        val connected = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, MihometVpnService::class.java)
            .setAction(VpnService.SERVICE_INTERFACE), connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("Platform VPN binder was not delivered", connected.await(10, TimeUnit.SECONDS))
            val info = requireNotNull(service(context))
            assertFalse("Bind-only service entered foreground", info.foreground)
            assertFalse("Bind-only service started VPN work", info.started)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertEquals(RunningService.NONE, ServiceState.connectionService)
            assertEquals(consentRequired, VpnService.prepare(context) != null)
            return JSONObject().put("actualPlatformBind", true).put("binderDelivered", true)
                .put("consentRequired", consentRequired).put("foreground", info.foreground)
                .put("started", info.started).put("phase", ServiceState.connectionPhase.value.name)
                .put("pid", android.os.Process.myPid()).put("passed", true)
        } finally {
            context.unbindService(connection)
            await { service(context) == null }
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
        }
    }

    fun rejectUnconsentedCommands(context: Context): JSONObject {
        assertNotNull(VpnService.prepare(context))
        val cases = JSONArray()
        assertFalse("Unconsented production START must not dispatch an FGS", MihometVpnService.start(context))
        assertNull(service(context))
        ServiceState.setStarting(RunningService.VPN)
        MihometVpnService.stop(context)
        assertNull("Unconsented production STOP created a service", service(context))
        assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
        for (owner in listOf(RunningService.NONE, RunningService.ROOT)) {
            ServiceState.stopService(RunningService.NONE)
            if (owner == RunningService.ROOT) ServiceState.setStarting(owner)
            val phase = ServiceState.connectionPhase.value
            for (action in listOf(MihometVpnService.ACTION_START, MihometVpnService.ACTION_STOP)) {
                for (foreground in listOf(false, true)) {
                    val before = logs()
                    val marker = "VPN command rejected: consent missing action=$action"
                    val count = before.lines().count { marker in it }
                    val dispatchedAt = SystemClock.elapsedRealtime()
                    val command = Intent(context, MihometVpnService::class.java).setAction(action)
                    // Raw intents also cover consent revoked after the production precheck.
                    if (foreground) context.startForegroundService(command) else context.startService(command)
                    await { logs().lines().count { marker in it } > count && service(context) == null }
                    if (foreground) while (SystemClock.elapsedRealtime() - dispatchedAt < 10_000) {
                        assertNull(service(context))
                        assertEquals(owner, ServiceState.connectionService)
                        assertEquals(phase, ServiceState.connectionPhase.value)
                        SystemClock.sleep(250)
                    }
                    assertEquals(owner, ServiceState.connectionService)
                    assertEquals(phase, ServiceState.connectionPhase.value)
                    val delivered = logs().removePrefix(before)
                    assertTrue("Unconsented raw command was not acknowledged", delivered.contains("VPN foreground acknowledged consent=false"))
                    assertFalse("Unconsented command launched core/TUN work", delivered.contains("startVpnInternal() initiated"))
                    assertNotNull(VpnService.prepare(context))
                    cases.put(JSONObject().put("owner", owner.name).put("action", action)
                        .put("actualStartService", true).put("rawForegroundIntent", foreground)
                        .put("observationMs", SystemClock.elapsedRealtime() - dispatchedAt)
                        .put("runtime", delivered).put("passed", true))
                }
            }
        }
        ServiceState.stopService(RunningService.NONE)
        return JSONObject().put("productionStartDispatched", false).put("productionStopCreatedService", false)
            .put("cases", cases).put("passed", true)
    }

    fun rejectConsentedForegroundCommandsForSyntheticRoot(context: Context): JSONObject {
        assertNull("Requires real accepted platform VPN consent", VpnService.prepare(context))
        val bind = bindOnly(context, consentRequired = false)
        val cases = JSONArray()
        try {
            for (phase in listOf(ConnectionPhase.CONNECTED, ConnectionPhase.CONNECTING, ConnectionPhase.DISCONNECTING)) {
                for (action in listOf(MihometVpnService.ACTION_START, MihometVpnService.ACTION_STOP)) {
                    ServiceState.stopService(RunningService.NONE)
                    if (phase == ConnectionPhase.CONNECTING) ServiceState.setStarting(RunningService.ROOT)
                    else ServiceState.setRunning(RunningService.ROOT)
                    if (phase == ConnectionPhase.DISCONNECTING) ServiceState.setStopping(RunningService.ROOT)
                    val sessionStart = ServiceState.connectionStartTime.value
                    val before = logs()
                    val marker = if (action == MihometVpnService.ACTION_START) "VPN START rejected before startup"
                        else "VPN preflight cancelled: connection owned"
                    val count = before.lines().count { marker in it }
                    val dispatchedAt = SystemClock.elapsedRealtime()
                    // Raw FGS intent keeps the OS deadline regression independent of production prechecks.
                    context.startForegroundService(Intent(context, MihometVpnService::class.java).setAction(action))
                    await { logs().lines().count { marker in it } > count && service(context) == null }
                    while (SystemClock.elapsedRealtime() - dispatchedAt < 10_000) {
                        assertEquals(RunningService.ROOT, ServiceState.connectionService)
                        assertEquals(phase, ServiceState.connectionPhase.value)
                        assertEquals(sessionStart, ServiceState.connectionStartTime.value)
                        SystemClock.sleep(250)
                    }
                    val delivered = logs().removePrefix(before)
                    assertTrue("Actual FGS command was never acknowledged", delivered.contains("VPN foreground acknowledged"))
                    assertFalse("Rejected foreign command launched core/TUN work", delivered.contains("startVpnInternal() initiated"))
                    cases.put(JSONObject().put("owner", "ROOT").put("phase", phase.name).put("action", action)
                        .put("rawForegroundIntent", true).put("observationMs", SystemClock.elapsedRealtime() - dispatchedAt)
                        .put("runtime", delivered).put("passed", true))
                }
            }
            return JSONObject().put("consentedBind", bind).put("cases", cases).put("passed", true)
                .put("scope", "Real Android service lifecycle and foreground deadline; ROOT ownership is synthetic, no physical root/firewall certification")
        } finally { ServiceState.stopService(RunningService.NONE) }
    }
}
