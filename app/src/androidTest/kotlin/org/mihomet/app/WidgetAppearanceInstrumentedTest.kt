package org.mihomet.app

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RemoteViews
import androidx.core.graphics.drawable.toBitmap
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.service.MihometWidgetProvider
import org.mihomet.app.service.WidgetSize

@RunWith(AndroidJUnit4::class)
class WidgetAppearanceInstrumentedTest {
    @Test
    fun widgetFitsEveryBreakpointAndShowsLifecycleProgress() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = ServiceState.runningService.value
        try {
            instrumentation.runOnMainSync {
                for (night in listOf(false, true)) {
                    for (fontScale in listOf(1f, 2f)) {
                        for (language in listOf("ru", "en")) {
                            val context = configuredContext(night, fontScale, language)
                            val icon = MihometWidgetProvider.loadLauncherIcon(context)
                            assertNotNull("Launcher icon must resolve", icon)
                            for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
                                for (phase in ConnectionPhase.entries) {
                                    ServiceState.setRunning(RunningService.NONE)
                                    when (phase) {
                                        ConnectionPhase.CONNECTING -> ServiceState.setStarting(mode)
                                        ConnectionPhase.CONNECTED -> ServiceState.setRunning(mode)
                                        ConnectionPhase.DISCONNECTING -> {
                                            ServiceState.setRunning(mode)
                                            ServiceState.setStopping(mode)
                                        }
                                        else -> Unit
                                    }
                                    for ((width, height) in bounds) {
                                        val size = WidgetSize.forBounds(width.toFloat(), height.toFloat())
                                        val description = "$night-$fontScale-$language-$mode-$phase-${width}x$height"
                                        val remote = MihometWidgetProvider.buildRemoteViews(context, mode == RunningService.ROOT, size, icon)
                                        // apply() enforces Android's RemoteViews class and setter allowlist.
                                        val view = remote.apply(context, FrameLayout(context))
                                        measure(view, width, height)
                                        val progress = view.findViewById<ProgressBar>(R.id.widget_progress)
                                        assertEquals(description, if (phase.isTransitioning) View.VISIBLE else View.GONE, progress.visibility)
                                        assertTrue(description, progress.isIndeterminate)
                                        val logo = view.findViewById<ImageView>(R.id.widget_logo)
                                        assertTrue(description, logo.drawable.toBitmap(192, 192).sameAs(
                                            requireNotNull(icon?.loadDrawable(context)).toBitmap(192, 192)))
                                        assertNull(description, logo.colorFilter)
                                        if (size != WidgetSize.TILE) {
                                            for (id in listOf(R.id.widget_status, R.id.widget_mode)) {
                                                val text = view.findViewById<TextView>(id)
                                                if (text.visibility != View.VISIBLE) continue
                                                val layout = text.layout
                                                assertEquals(description, 1, layout.lineCount)
                                                assertEquals(description, 0, layout.getEllipsisCount(0))
                                                assertTrue("Text overflows horizontally: $description (${text.text})",
                                                    layout.getLineWidth(0) <= text.width - text.paddingLeft - text.paddingRight + 1)
                                                assertTrue("Text overflows vertically: $description (${text.text})",
                                                    layout.height <= text.height - text.paddingTop - text.paddingBottom + 1)
                                            }
                                            val status = view.findViewById<TextView>(R.id.widget_status)
                                            assertEquals(description, context.getColor(if (phase == ConnectionPhase.CONNECTED)
                                                R.color.widget_status_on else R.color.widget_status_off), status.currentTextColor)
                                        }
                                        assertTrue(description, view.hasOnClickListeners())
                                        assertTrue(description, view.contentDescription.contains(context.getString(
                                            if (mode == RunningService.ROOT) R.string.widget_mode_root else R.string.widget_mode_vpn)))
                                        if (fontScale == 1f && language == "ru" && mode == RunningService.ROOT) {
                                            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                                            view.draw(Canvas(image))
                                            File(context.getExternalFilesDir(null), "widget-$description.png").outputStream().use {
                                                image.compress(Bitmap.CompressFormat.PNG, 100, it)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            ServiceState.setRunning(original)
        }
    }

    @Test
    fun connectingProgressActuallyAnimatesInAnAttachedHost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        assumeTrue(android.provider.Settings.Global.getFloat(base.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f)
        val original = ServiceState.runningService.value
        try {
            ServiceState.setStarting(RunningService.VPN)
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                var progress: ProgressBar? = null
                scenario.onActivity { activity ->
                    val views = MihometWidgetProvider.buildRemoteViews(activity, false, WidgetSize.CARD)
                    val view = views.apply(activity, FrameLayout(activity))
                    activity.setContentView(view)
                    progress = view.findViewById(R.id.widget_progress)
                }
                instrumentation.waitForIdleSync()
                fun frame(): Bitmap {
                    val bounds = Rect()
                    scenario.onActivity {
                        val indicator = requireNotNull(progress)
                        assertTrue(indicator.isShown)
                        assertTrue(indicator.getGlobalVisibleRect(bounds))
                    }
                    // Animated vectors advance on RenderThread; software draw() sees their first frame.
                    val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                    return Bitmap.createBitmap(screen, bounds.left, bounds.top, bounds.width(), bounds.height())
                }
                val first = frame()
                var changed = false
                for (attempt in 1..4) {
                    android.os.SystemClock.sleep(180)
                    if (!first.sameAs(frame())) { changed = true; break }
                }
                assertTrue("Connecting indicator must advance between frames", changed)
            }
        } finally { ServiceState.setRunning(original) }
    }

    @Test
    fun shrinkingExpandedWidgetResetsReusedLayoutDimensions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = configuredContext(false, 1f, "en")
            val expanded = MihometWidgetProvider.buildRemoteViews(context, false, WidgetSize.EXPANDED)
            val view = expanded.apply(context, FrameLayout(context))
            measure(view, 280, 220)
            val card = MihometWidgetProvider.buildRemoteViews(context, false, WidgetSize.CARD)
            card.reapply(context, view)
            measure(view, 180, 132)
            assertEquals((48 * context.resources.displayMetrics.density).toInt(),
                view.findViewById<View>(R.id.widget_control).width)
            assertEquals((24 * context.resources.displayMetrics.density).toInt(),
                view.findViewById<View>(R.id.widget_logo).height)
        }
    }

    @Test
    fun android12WidgetColorsUseSystemWallpaperTones() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        for (night in listOf(false, true)) {
            val context = configuredContext(night, 1f, "en")
            assertEquals(context.getColor(if (night) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50),
                context.getColor(R.color.widget_background))
            assertEquals(context.getColor(if (night) android.R.color.system_accent1_200 else android.R.color.system_accent1_600),
                context.getColor(R.color.widget_power_on))
        }
    }

    @Test
    fun splashAndLauncherUseSameAdaptiveIcon() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val theme = context.resources.newTheme().apply { applyStyle(R.style.Theme_Mihomet_Splash, true) }
        val attrs = theme.obtainStyledAttributes(intArrayOf(androidx.core.splashscreen.R.attr.windowSplashScreenAnimatedIcon))
        try {
            assertEquals(R.mipmap.ic_launcher, attrs.getResourceId(0, 0))
        } finally { attrs.recycle() }
    }

    @Test
    fun responsiveRemoteViewsCanBeInflatedByTheWidgetHost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = configuredContext(false, 1f, "en")
            val provider = ComponentName(context, MihometWidgetProvider::class.java)
            val info = AppWidgetManager.getInstance(context).installedProviders.first { it.provider == provider }
            val options = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 96)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 280)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 48)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 220)
            }
            val remote = MihometWidgetProvider.responsiveViews(context, false, options)
            // Round-trip the same serialized payload passed across the launcher binder boundary.
            val parcel = Parcel.obtain()
            try {
                remote.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                val decoded = RemoteViews.CREATOR.createFromParcel(parcel)
                for ((width, height) in bounds) {
                    val host = AppWidgetHostView(context)
                    host.setAppWidget(0, info)
                    host.setPadding(0, 0, 0, 0)
                    measure(host, width, height)
                    host.updateAppWidget(decoded)
                    measure(host, width, height)
                    assertNotNull("Host failed at ${width}x$height", host.findViewById<View>(R.id.widget_root))
                }
            } finally { parcel.recycle() }
        }
    }

    private fun configuredContext(night: Boolean, fontScale: Float, language: String): android.content.Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            setLocale(Locale.forLanguageTag(language))
            this.fontScale = fontScale
        }
        return base.createConfigurationContext(configuration)
    }

    private fun measure(view: View, width: Int, height: Int) {
        val density = view.resources.displayMetrics.density
        val w = (width * density).toInt()
        val h = (height * density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
    }

    private val bounds = listOf(48 to 48, 72 to 72, 120 to 48, 140 to 48, 240 to 56, 96 to 110, 96 to 132,
        132 to 180, 180 to 132, 250 to 180, 280 to 220, 420 to 380, 600 to 480)

    @Test
    fun launcherArtworkFitsCircularAdaptiveSafeArea() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val size = 1080
        for (resource in listOf(R.drawable.ic_launcher_foreground, R.drawable.ic_launcher_monochrome)) {
            val drawable = requireNotNull(context.getDrawable(resource))
            val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(image))
            var pixels = 0
            for (y in 0 until size) {
                for (x in 0 until size) {
                    if (image.getPixel(x, y) ushr 24 < 24) continue
                    pixels++
                    val dx = x + 0.5 - size / 2.0
                    val dy = y + 0.5 - size / 2.0
                    assertTrue("Artwork escapes the adaptive icon safe circle at ($x, $y)",
                        dx * dx + dy * dy < 330.0 * 330.0)
                }
            }
            assertTrue("Icon must contain visible artwork", pixels > 1000)
            File(context.getExternalFilesDir(null), "icon-${context.resources.getResourceEntryName(resource)}.png")
                .outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
