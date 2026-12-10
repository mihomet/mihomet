package org.mihomet.app

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.service.MihometWidgetProvider

@RunWith(AndroidJUnit4::class)
class WidgetAppearanceInstrumentedTest {
    @Test
    fun remoteViewsFitBothSizesAndRetainActiveMode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = ServiceState.runningService.value
        try {
            instrumentation.runOnMainSync {
                for (night in listOf(false, true)) {
                    for (fontScale in listOf(1f, 2f)) {
                        val base = instrumentation.targetContext
                        val configuration = Configuration(base.resources.configuration).apply {
                            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                            setLocale(Locale.forLanguageTag("ru"))
                            this.fontScale = fontScale
                        }
                        val context = base.createConfigurationContext(configuration)
                        for (mode in listOf(RunningService.NONE, RunningService.VPN, RunningService.ROOT)) {
                            ServiceState.setRunning(mode)
                            for (compact in listOf(false, true)) {
                                val description = "$night-$fontScale-$mode-$compact"
                                val remote = MihometWidgetProvider.buildRemoteViews(context, false, compact)
                                // apply() enforces Android's RemoteViews class/method allowlist.
                                val view = remote.apply(context, FrameLayout(context))
                                val width = if (compact) 110 else 180
                                val height = if (compact) 56 else 132
                                val density = context.resources.displayMetrics.density
                                val w = (width * density).toInt()
                                val h = (height * density).toInt()
                                view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                                view.layout(0, 0, w, h)
                                val status = view.findViewById<TextView>(R.id.widget_status)
                                val label = context.getString(if (mode == RunningService.NONE)
                                    R.string.widget_status_off else R.string.widget_status_on)
                                assertEquals(description, label, status.text.toString())
                                val modeLabel = view.findViewById<TextView>(R.id.widget_mode)
                                assertEquals(description, context.getString(if (mode == RunningService.ROOT)
                                    R.string.widget_mode_root else R.string.widget_mode_vpn), modeLabel.text.toString())
                                for (text in listOf(status, modeLabel)) {
                                    val layout = text.layout
                                    assertEquals(description, 1, layout.lineCount)
                                    assertEquals(description, 0, layout.getEllipsisCount(0))
                                    assertTrue("Text overflows horizontally: $description",
                                        layout.getLineWidth(0) <= text.width - text.paddingLeft - text.paddingRight + 1)
                                    assertTrue("Text overflows vertically: $description",
                                        layout.height <= text.height - text.paddingTop - text.paddingBottom + 1)
                                }
                                assertTrue(description, view.hasOnClickListeners())
                                assertTrue(description, view.contentDescription.contains(modeLabel.text))
                                val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                view.draw(Canvas(image))
                                File(context.getExternalFilesDir(null), "widget-$description.png").outputStream().use {
                                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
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
