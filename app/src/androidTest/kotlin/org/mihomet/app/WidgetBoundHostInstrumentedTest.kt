package org.mihomet.app

import android.app.WallpaperManager
import android.app.UiModeManager
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.service.MihometWidgetProvider
import org.mihomet.app.service.WidgetSize

/** Binder-backed host in a separate UID; all inputs are synthetic and AVD-only. */
@RunWith(AndroidJUnit4::class)
class WidgetBoundHostInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings get() = GlobalContext.get().get<SettingsRepository>()
    private val manager get() = AppWidgetManager.getInstance(context)
    private val originalApplicationConfiguration = Configuration(context.applicationContext.resources.configuration)
    private val results = LinkedBlockingQueue<Intent>()
    private val output = File(context.getExternalFilesDir(null), "widget-host").apply { mkdirs() }
    private val evidence = JSONArray()
    private var serial = 0
    private val runId = java.util.UUID.randomUUID().toString()
    private val originalSystemNight = context.getSystemService(UiModeManager::class.java).nightMode
    private var previousRoot = false
    private var widgetId = 0
    private var leaveHostForRecreation = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { results.offer(Intent(intent)) }
    }

    @Before fun setup() = runBlocking {
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        previousRoot = settings.rootModeFlow.first()
        ServiceState.stopService(RunningService.NONE)
        ContextCompat.registerReceiver(context, receiver, IntentFilter("org.mihomet.widgetquality.HOST_RESULT"),
            ContextCompat.RECEIVER_EXPORTED)
        Unit
    }

    @After fun cleanup() = runBlocking {
        File(output, "${this@WidgetBoundHostInstrumentedTest.javaClass.simpleName}-${serial}-${SystemClock.uptimeMillis()}.json")
            .writeText(JSONObject().put("api", Build.VERSION.SDK_INT).put("appUid", Process.myUid())
                .put("cases", evidence).put("rootScope", "state/model only; no physical root/firewall/Xposed certification").toString(2))
        if (widgetId != 0 && !leaveHostForRecreation) context.startActivity(hostIntent().putExtra("delete", true))
        context.unregisterReceiver(receiver)
        @Suppress("DEPRECATION")
        context.applicationContext.resources.updateConfiguration(originalApplicationConfiguration,
            context.applicationContext.resources.displayMetrics)
        if (!leaveHostForRecreation) {
            ServiceState.stopService(RunningService.NONE)
            settings.updateRootMode(previousRoot)
        }
        systemNight(when (originalSystemNight) {
            UiModeManager.MODE_NIGHT_YES -> "yes"
            UiModeManager.MODE_NIGHT_NO -> "no"
            else -> "auto"
        })
        Unit
    }

    @Test fun leaveRenderedBusyActionForActualProcessRecreation() {
        val args = InstrumentationRegistry.getArguments()
        val mode = RunningService.valueOf(requireNotNull(args.getString("recreationMode")))
        val phase = ConnectionPhase.valueOf(requireNotNull(args.getString("recreationPhase")))
        require(mode != RunningService.NONE && phase.isTransitioning)
        if (mode == RunningService.VPN && phase == ConnectionPhase.CONNECTING) {
            assertNotNull("Fresh AVD consent is required for the controlled recreated CONNECT action", android.net.VpnService.prepare(context))
        }
        runBlocking { settings.updateRootMode(mode != RunningService.ROOT) }
        phase(mode, phase)
        val result = host(hostIntent())
        widgetId = result.getIntExtra("widgetId", 0)
        assertTrue(result.getBooleanExtra("bound", false))
        assertTrue(result.getBooleanExtra("progress", false))
        assertTrue(result.getStringExtra("description").orEmpty().contains(context.getString(
            if (mode == RunningService.ROOT) R.string.widget_mode_root else R.string.widget_mode_vpn)))
        val receipt = record(result).put("oldAppPid", Process.myPid()).put("mode", mode.name).put("phase", phase.name)
        File(output, "recreation-$mode-$phase-before.json").writeText(receipt.toString(2))
        evidence.put(receipt)
        leaveHostForRecreation = true
    }

    @Test fun boundHostResizesEnglishPortraitMatrix() = resizeMatrix(language = "en", landscape = false)

    @Test fun boundHostResizesEnglishLandscapeMatrix() = resizeMatrix(language = "en", landscape = true)

    @Test fun boundHostResizesRussianPortraitMatrix() = resizeMatrix(language = "ru", landscape = false)

    @Test fun boundHostResizesRussianLandscapeMatrix() = resizeMatrix(language = "ru", landscape = true)

    private fun resizeMatrix(language: String, landscape: Boolean) {
        val bounds = listOf(280 to 220, 180 to 132, 96 to 132, 140 to 48, 48 to 48)
        for (night in listOf(false, true)) for (font in listOf(1f, 2f)) {
            val configured = configured(night, font, language, landscape)
            for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
                runBlocking { settings.updateRootMode(mode == RunningService.ROOT) }
                for (phase in ConnectionPhase.entries) {
                    phase(mode, phase)
                    for ((width, height) in bounds) {
                        val label = "${mode}-${phase}-${night}-${font}-${language}-${landscape}-${width}x$height"
                        val command = hostIntent(night, font, language, landscape, width, height)
                        val first = host(command)
                        widgetId = first.getIntExtra("widgetId", 0)
                        assertTrue(label, widgetId > 0)
                        // The provider's asynchronous options callback must use the same locale/font fixture.
                        @Suppress("DEPRECATION")
                        context.applicationContext.resources.updateConfiguration(configured.resources.configuration,
                            configured.resources.displayMetrics)
                        manager.updateAppWidget(widgetId, MihometWidgetProvider.responsiveViews(configured,
                            mode == RunningService.ROOT, manager.getAppWidgetOptions(widgetId)))
                        var result = host(command)
                        repeat(2) {
                            if (result.getStringExtra("description") == "null") {
                                manager.updateAppWidget(widgetId, MihometWidgetProvider.responsiveViews(configured,
                                    mode == RunningService.ROOT, manager.getAppWidgetOptions(widgetId)))
                                result = host(command)
                            }
                        }
                        assertTrue("Host did not bind: $label", result.getBooleanExtra("bound", false))
                        assertTrue("RemoteViews inflation failed: $label", result.getBooleanExtra("rendered", false))
                        assertNotEquals(Process.myUid(), result.getIntExtra("uid", Process.myUid()))
                        assertEquals(label, font, result.getFloatExtra("fontScale", 0f), 0.01f)
                        assertEquals(label, if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT,
                            result.getIntExtra("orientation", 0))
                        assertEquals(label, phase.isTransitioning, result.getBooleanExtra("progress", false))
                        val size = WidgetSize.forBounds(width.toFloat(), height.toFloat())
                        assertEquals("Host surface palette: $label", configured.getColor(R.color.widget_background),
                            result.getIntExtra("surfaceColor", 0))
                        val progressColor = if (size == WidgetSize.CARD || size == WidgetSize.EXPANDED)
                            R.color.widget_power_off_content else R.color.widget_status_on
                        assertEquals(label, configured.getColor(progressColor), result.getIntExtra("progressColor", 0))
                        if (size != WidgetSize.TILE) assertEquals(label, configured.getColor(R.color.widget_mode_text),
                            result.getIntExtra("modeColor", 0))
                        if (size == WidgetSize.CARD || size == WidgetSize.EXPANDED) {
                            assertEquals(label, configured.getColor(R.color.widget_mode_background), result.getIntExtra("modeSurfaceColor", 0))
                            assertEquals(label, configured.getColor(if (phase == ConnectionPhase.CONNECTED)
                                R.color.widget_power_on else R.color.widget_power_off), result.getIntExtra("controlColor", 0))
                        }
                        val expectedStatus = configured.getString(when (phase) {
                            ConnectionPhase.CONNECTING -> R.string.widget_status_connecting
                            ConnectionPhase.CONNECTED -> R.string.widget_status_on
                            ConnectionPhase.DISCONNECTING -> R.string.widget_status_disconnecting
                            ConnectionPhase.DISCONNECTED -> R.string.widget_status_off
                        })
                        assertTrue(label + ": " + result.getStringExtra("description"),
                            result.getStringExtra("description").orEmpty().contains(expectedStatus))
                        if (WidgetSize.forBounds(width.toFloat(), height.toFloat()) != WidgetSize.TILE) {
                            assertEquals(label, 0, result.getIntExtra("ellipsis", -1))
                            assertTrue("Horizontal text clipping: $label", result.getFloatExtra("lineWidth", Float.MAX_VALUE) <=
                                result.getIntExtra("textWidth", 0) + 1)
                            assertTrue("Vertical text clipping: $label", result.getIntExtra("lineHeight", Int.MAX_VALUE) <=
                                result.getIntExtra("textHeight", 0) + 1)
                            assertEquals(label, configured.getColor(if (phase == ConnectionPhase.CONNECTED)
                                R.color.widget_status_on else R.color.widget_status_off), result.getIntExtra("statusColor", 0))
                        }
                        if (Build.VERSION.SDK_INT >= 31 && width == 180) {
                            assertEquals("Expanded dimensions leaked after shrink: $label",
                                (48 * configured.resources.displayMetrics.density).toInt(), result.getIntExtra("controlWidth", 0))
                        }
                        evidence.put(record(result).put("case", label))
                    }
                }
            }
        }
        assertEquals(160, evidence.length())
    }

    @Test fun boundHostShowsActualAnimationForVpnAndRootConnectingAndDisconnecting() {
        for (key in listOf(Settings.Global.WINDOW_ANIMATION_SCALE, Settings.Global.TRANSITION_ANIMATION_SCALE,
                Settings.Global.ANIMATOR_DURATION_SCALE)) {
            assertTrue("Animation scale must be enabled: $key", Settings.Global.getFloat(context.contentResolver, key, 1f) > 0f)
        }
        for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
            runBlocking { settings.updateRootMode(mode == RunningService.ROOT) }
            for (phase in listOf(ConnectionPhase.CONNECTING, ConnectionPhase.DISCONNECTING)) {
                phase(mode, phase)
                val command = hostIntent()
                val result = host(command)
                widgetId = result.getIntExtra("widgetId", 0)
                assertTrue(result.getBooleanExtra("progress", false))
                val label = "animation-${Build.VERSION.SDK_INT}-$mode-$phase"
                val firstScreen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val first = cropProgress(firstScreen, result)
                save(firstScreen, "$label-screen-first.png")
                save(first, "$label-first.png")
                var changed = false
                var second: Bitmap? = null
                for (attempt in 1..6) {
                    SystemClock.sleep(180)
                    val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                    val frame = cropProgress(screen, result)
                    if (!first.sameAs(frame)) {
                        second = frame
                        save(screen, "$label-screen-second.png")
                        changed = true
                        break
                    }
                    frame.recycle()
                    screen.recycle()
                }
                assertTrue("RenderThread indicator did not animate: $label", changed)
                save(requireNotNull(second), "$label-second.png")
                evidence.put(record(result).put("case", label).put("distinctCompositorFrames", changed))
                first.recycle()
                firstScreen.recycle()
                second.recycle()
            }
        }
    }

    @Test fun android12HostColorsChangeWithActualSyntheticWallpaperAndNightMode() {
        if (Build.VERSION.SDK_INT < 31) return // API26 has the full fallback matrix above, no Monet claim.
        val wallpaper = WallpaperManager.getInstance(context)
        instrumentation.uiAutomation.adoptShellPermissionIdentity(android.Manifest.permission.SET_WALLPAPER)
        try {
            val palettes = mutableListOf<Int>()
            for ((index, color) in listOf(Color.rgb(185, 25, 50), Color.rgb(15, 100, 230)).withIndex()) {
                val old = context.getColor(android.R.color.system_accent1_600)
                val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
                WallpaperColorsApi27.setAndAwait(wallpaper, bitmap)
                // Android15 defers a second background color event until screen-off.
                shell("input keyevent 223")
                val sleeping = SystemClock.uptimeMillis() + 5000
                val power = context.getSystemService(android.os.PowerManager::class.java)
                while (power.isInteractive && SystemClock.uptimeMillis() < sleeping) SystemClock.sleep(50)
                assertFalse("Wallpaper fixture did not reach actual screen-off", power.isInteractive)
                shell("input keyevent 224")
                shell("input keyevent 82")
                val deadline = SystemClock.uptimeMillis() + 30_000
                while (context.getColor(android.R.color.system_accent1_600) == old && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(250)
                }
                val tone = context.getColor(android.R.color.system_accent1_600)
                assertNotEquals("Actual wallpaper did not update the system palette", old, tone)
                palettes += tone
                for (night in listOf(false, true)) {
                    for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
                        runBlocking { settings.updateRootMode(mode == RunningService.ROOT) }
                        for (phase in ConnectionPhase.entries) {
                            phase(mode, phase)
                            for ((width, height) in listOf(280 to 220, 180 to 132, 96 to 132, 140 to 48, 48 to 48)) {
                                val label = "wallpaper-$index-$night-$mode-$phase-${width}x$height"
                                val command = hostIntent(night = night, width = width, height = height)
                                val first = host(command)
                                widgetId = first.getIntExtra("widgetId", 0)
                                val configured = configured(night, 1f, "en")
                                @Suppress("DEPRECATION")
                                context.applicationContext.resources.updateConfiguration(configured.resources.configuration,
                                    configured.resources.displayMetrics)
                                manager.updateAppWidget(widgetId, MihometWidgetProvider.responsiveViews(configured,
                                    mode == RunningService.ROOT, manager.getAppWidgetOptions(widgetId)))
                                val result = host(command)
                                assertEquals(label, configured.getColor(R.color.widget_background), result.getIntExtra("surfaceColor", 0))
                                val size = WidgetSize.forBounds(width.toFloat(), height.toFloat())
                                val progressColor = if (size == WidgetSize.CARD || size == WidgetSize.EXPANDED)
                                    R.color.widget_power_off_content else R.color.widget_status_on
                                assertEquals(label, configured.getColor(progressColor), result.getIntExtra("progressColor", 0))
                                if (width != 48) assertEquals(label, configured.getColor(if (phase == ConnectionPhase.CONNECTED)
                                    R.color.widget_status_on else R.color.widget_status_off), result.getIntExtra("statusColor", 0))
                                if (width != 48) assertEquals(label, configured.getColor(R.color.widget_mode_text), result.getIntExtra("modeColor", 0))
                                if (width >= 180) {
                                    assertEquals(label, configured.getColor(R.color.widget_mode_background), result.getIntExtra("modeSurfaceColor", 0))
                                    assertEquals(label, configured.getColor(if (phase == ConnectionPhase.CONNECTED)
                                        R.color.widget_power_on else R.color.widget_power_off), result.getIntExtra("controlColor", 0))
                                } else {
                                    assertEquals(label, configured.getColor(if (phase == ConnectionPhase.CONNECTED || phase == ConnectionPhase.DISCONNECTING)
                                        R.color.widget_power_on else R.color.widget_mode_text), result.getIntExtra("indicatorColor", 0))
                                }
                                evidence.put(record(result).put("case", label).put("systemAccent", tone))
                                if (width == 180 && mode == RunningService.VPN && phase == ConnectionPhase.CONNECTED) {
                                    save(requireNotNull(instrumentation.uiAutomation.takeScreenshot()), "wallpaper-$index-night-$night.png")
                                }
                            }
                        }
                    }
                }
            }
            assertNotEquals(palettes[0], palettes[1])
            assertEquals(160, evidence.length())
        } finally { instrumentation.uiAutomation.dropShellPermissionIdentity() }
    }

    /** Keep API27 callback signatures out of the test class reflected by JUnit on API26. */
    @androidx.annotation.RequiresApi(27)
    private object WallpaperColorsApi27 {
        fun setAndAwait(wallpaper: WallpaperManager, bitmap: Bitmap) {
            val colorsReceived = java.util.concurrent.CountDownLatch(1)
            val listener = WallpaperManager.OnColorsChangedListener { _, which ->
                if (which and WallpaperManager.FLAG_SYSTEM != 0) colorsReceived.countDown()
            }
            wallpaper.addOnColorsChangedListener(listener, android.os.Handler(android.os.Looper.getMainLooper()))
            try {
                wallpaper.setBitmap(bitmap)
                assertTrue("No actual wallpaper color callback", colorsReceived.await(10, TimeUnit.SECONDS))
            } finally {
                wallpaper.removeOnColorsChangedListener(listener)
                bitmap.recycle()
            }
        }
    }

    private fun phase(mode: RunningService, phase: ConnectionPhase) {
        ServiceState.stopService(RunningService.NONE)
        when (phase) {
            ConnectionPhase.CONNECTING -> ServiceState.setStarting(mode)
            ConnectionPhase.CONNECTED -> ServiceState.setRunning(mode)
            ConnectionPhase.DISCONNECTING -> { ServiceState.setRunning(mode); ServiceState.setStopping(mode) }
            ConnectionPhase.DISCONNECTED -> Unit
        }
    }

    private fun hostIntent(night: Boolean = false, font: Float = 1f, language: String = "en", landscape: Boolean = false,
        width: Int = 180, height: Int = 132) = Intent().setComponent(ComponentName("org.mihomet.clientquality.probe",
            "org.mihomet.clientquality.probe.WidgetHostActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra("night", night).putExtra("fontScale", font).putExtra("language", language)
        .putExtra("landscape", landscape).putExtra("width", width).putExtra("height", height)

    private fun host(command: Intent): Intent {
        val request = "host-${Build.VERSION.SDK_INT}-$runId-${++serial}"
        context.startActivity(Intent(command).putExtra("requestId", request))
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val result = results.poll(1, TimeUnit.SECONDS) ?: continue
            if (result.getStringExtra("requestId") == request) {
                assertFalse(result.getStringExtra("error"), result.hasExtra("error"))
                return result
            }
        }
        error("No response from the actual widget host: $request")
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        }
    }

    private fun systemNight(value: String) {
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night $value").use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).bufferedReader().use { reader ->
                val result = reader.readText()
                assertTrue("System night mode failed: $result", result.contains("Night mode: $value"))
            }
        }
    }

    private fun configured(night: Boolean, font: Float, language: String, landscape: Boolean? = null): Context {
        val desired = if (night) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
        if (context.getSystemService(UiModeManager::class.java).nightMode != desired) {
            systemNight(if (night) "yes" else "no")
            SystemClock.sleep(500)
        }
        return context.createConfigurationContext(
        Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            fontScale = font
            landscape?.let { orientation = if (it) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT }
            setLocale(Locale.forLanguageTag(language))
        })
    }

    private fun record(result: Intent) = JSONObject().apply {
        result.extras?.keySet()?.sorted()?.forEach { key -> put(key, result.extras?.get(key)) }
    }

    private fun cropProgress(screen: Bitmap, result: Intent): Bitmap = Bitmap.createBitmap(screen,
        result.getIntExtra("progressLeft", 0), result.getIntExtra("progressTop", 0),
        result.getIntExtra("progressWidth", 0), result.getIntExtra("progressHeight", 0))

    private fun save(bitmap: Bitmap, name: String) {
        File(output, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
