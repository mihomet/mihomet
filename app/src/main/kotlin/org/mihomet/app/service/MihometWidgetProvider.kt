package org.mihomet.app.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.net.VpnService
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.mihomet.app.R
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.ui.MainActivity

/** Responsive RemoteViews, rendered by the launcher with its own dynamic color resources. */
// Launcher/binder callbacks are best-effort boundaries: a failed update must not crash the VPN process.
@Suppress("TooGenericExceptionCaught")
class MihometWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, id: Int, options: Bundle
    ) = refresh(context)

    override fun onReceive(context: Context, intent: Intent) {
        android.util.Log.d(TAG, "onReceive toggle=${intent.action == ACTION_WIDGET_TOGGLE} elapsed=${android.os.SystemClock.elapsedRealtime()} " +
            "pid=${android.os.Process.myPid()}")
        super.onReceive(context, intent)
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> refresh(context)
            ACTION_WIDGET_TOGGLE -> runAsync {
                val appContext = context.applicationContext
                toggleMutex.withLock { toggle(appContext, intent) }
            }
        }
    }

    private fun refresh(context: Context) = runAsync {
        updateAll(context.applicationContext, settingsRepository.rootModeFlow.first())
    }

    private fun runAsync(block: suspend () -> Unit) {
        val result = goAsync()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope.launch {
            try {
                withTimeout(8_000L) { block() }
            } catch (error: Exception) {
                android.util.Log.w(TAG, "Widget request failed", error)
            } finally {
                result.finish()
                scope.cancel()
            }
        }
    }

    internal suspend fun toggle(context: Context, intent: Intent) {
        if (ServiceState.connectionPhase.value.isTransitioning) return
        // Preserve the rendered mode across process death; stale STOP must not target another session.
        val activeMode = ServiceState.runningService.value
        val mode = intent.getStringExtra(EXTRA_MODE)?.let { name ->
            RunningService.entries.firstOrNull { it.name == name && it != RunningService.NONE }
        } ?: activeMode.takeIf { it != RunningService.NONE }
            ?: if (settingsRepository.rootModeFlow.first()) RunningService.ROOT else RunningService.VPN
        val connect = intent.getBooleanExtra(EXTRA_CONNECT, !ServiceState.isRunning.value)
        android.util.Log.d(TAG, "toggle mode=$mode connect=$connect pid=${android.os.Process.myPid()}")
        if (connect && ServiceState.isRunning.value) return
        if (!connect && activeMode != RunningService.NONE && activeMode != mode) return
        if (connect && mode == RunningService.VPN && VpnService.prepare(context) != null) {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }

        val previousMode = ServiceState.runningService.value
        if (connect) ServiceState.setStarting(mode) else ServiceState.setStopping(mode)
        // Publish feedback before dispatching a service command; no Keystore read on this path.
        updateAll(context, mode == RunningService.ROOT)
        try {
            when {
                connect && mode == RunningService.ROOT -> RootTProxyService.start(context)
                connect -> MihometVpnService.start(context)
                mode == RunningService.ROOT -> RootTProxyService.stop(context)
                else -> MihometVpnService.stop(context)
            }
        } catch (error: Exception) {
            if (!connect && previousMode != RunningService.NONE) ServiceState.setRunning(previousMode)
            else ServiceState.stopService(mode)
            updateAll(context, mode == RunningService.ROOT)
            throw error
        }
    }

    companion object : KoinComponent {
        private const val TAG = "MihometWidget"
        const val ACTION_WIDGET_TOGGLE = "org.mihomet.app.action.WIDGET_TOGGLE"
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_CONNECT = "connect"
        private val settingsRepository: SettingsRepository by inject()
        private val toggleMutex = Mutex()

        internal fun pendingToggleIntent(context: Context, mode: RunningService, connect: Boolean): PendingIntent =
            PendingIntent.getBroadcast(
                context, mode.ordinal * 2 + if (connect) 1 else 0,
                Intent(context, MihometWidgetProvider::class.java).setAction(ACTION_WIDGET_TOGGLE)
                    .putExtra(EXTRA_MODE, mode.name).putExtra(EXTRA_CONNECT, connect),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        /** Call on IO; the application state collector serializes lifecycle-driven updates. */
        @Synchronized
        fun updateAll(context: Context, preferredRootMode: Boolean) {
            try {
                val manager = AppWidgetManager.getInstance(context) ?: return
                val ids = manager.getAppWidgetIds(ComponentName(context, MihometWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val icon = loadLauncherIcon(context)
                ids.forEach { id ->
                    manager.updateAppWidget(id, responsiveViews(context, preferredRootMode,
                        manager.getAppWidgetOptions(id), icon))
                }
            } catch (error: Exception) {
                android.util.Log.w(TAG, "Widget update failed", error)
            }
        }

        internal fun responsiveViews(
            context: Context, preferredRootMode: Boolean, options: Bundle, icon: Icon? = loadLauncherIcon(context)
        ): RemoteViews {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return RemoteViews(WidgetSize.entries.associate { size ->
                    SizeF(size.minWidth, size.minHeight) to buildRemoteViews(context, preferredRootMode, size, icon)
                })
            }
            // Before Android 12 the host selects landscape/portrait separately. Combining both
            // minima would incorrectly choose a tiny layout for a wide, short widget.
            fun layout(widthKey: String, heightKey: String): RemoteViews = buildRemoteViews(
                context, preferredRootMode,
                WidgetSize.forBounds(options.getInt(widthKey, 180).toFloat(), options.getInt(heightKey, 132).toFloat()),
                icon
            )
            return RemoteViews(
                layout(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT),
                layout(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
            )
        }

        /** Let the launcher load the activity icon resource, including its resource/icon hooks. */
        internal fun loadLauncherIcon(context: Context): Icon? = runCatching {
            val activity = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
            Icon.createWithResource(context.packageName, activity.iconResource)
        }.onFailure { android.util.Log.w(TAG, "Launcher icon lookup failed", it) }.getOrNull()

        internal fun buildRemoteViews(
            context: Context,
            preferredRootMode: Boolean?,
            size: WidgetSize = WidgetSize.CARD,
            icon: Icon? = loadLauncherIcon(context)
        ): RemoteViews {
            val phase = ServiceState.connectionPhase.value
            val busy = phase.isTransitioning
            val running = ServiceState.isRunning.value
            val activeMode = ServiceState.connectionService
            val mode = activeMode.takeIf { it != RunningService.NONE }
                ?: if (preferredRootMode == true) RunningService.ROOT else RunningService.VPN
            val card = size == WidgetSize.CARD || size == WidgetSize.EXPANDED
            val views = RemoteViews(context.packageName, when (size) {
                WidgetSize.TILE -> R.layout.widget_mihomet_tile
                WidgetSize.STRIP -> R.layout.widget_mihomet_compact
                WidgetSize.PORTRAIT -> R.layout.widget_mihomet_portrait
                else -> R.layout.widget_mihomet
            })
            val status = context.getString(when (phase) {
                ConnectionPhase.CONNECTING -> R.string.widget_status_connecting
                ConnectionPhase.DISCONNECTING -> R.string.widget_status_disconnecting
                ConnectionPhase.CONNECTED -> R.string.widget_status_on
                ConnectionPhase.DISCONNECTED -> R.string.widget_status_off
            })
            val modeText = context.getString(if (mode == RunningService.ROOT) R.string.widget_mode_root else R.string.widget_mode_vpn)
            if (icon != null) views.setImageViewIcon(R.id.widget_logo, icon)
            else views.setImageViewResource(R.id.widget_logo, R.mipmap.ic_launcher)
            views.setViewVisibility(R.id.widget_progress, if (busy) View.VISIBLE else View.GONE)
            views.setProgressBar(R.id.widget_progress, 0, 0, true)
            if (size != WidgetSize.TILE) {
                val displayStatus = if (busy && !card) context.getString(
                    if (phase == ConnectionPhase.CONNECTING) R.string.widget_status_connecting_short
                    else R.string.widget_status_disconnecting_short
                ) else status
                views.setTextViewText(R.id.widget_status, displayStatus)
                // At 1-row height, large accessibility fonts need the whole row for status.
                views.setViewVisibility(R.id.widget_mode,
                    if (size == WidgetSize.STRIP && context.resources.configuration.fontScale > 1.3f) View.GONE else View.VISIBLE)
                views.setTextViewText(R.id.widget_mode, if (mode == RunningService.ROOT && size != WidgetSize.EXPANDED)
                    context.getString(R.string.widget_mode_root_short) else modeText)
                views.setWidgetColor(context, R.id.widget_status, "setTextColor",
                    if (running && !busy) R.color.widget_status_on else R.color.widget_status_off)
            }
            if (card) {
                views.setInt(R.id.widget_control, "setBackgroundResource",
                    if (running && !busy) R.drawable.widget_power_on else R.drawable.widget_power_off)
                views.setViewVisibility(R.id.widget_power, if (busy) View.INVISIBLE else View.VISIBLE)
                views.setWidgetColor(context, R.id.widget_power, "setColorFilter",
                    if (running && !busy) R.color.widget_power_on_content else R.color.widget_power_off_content)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val expanded = size == WidgetSize.EXPANDED
                    val controlSize = if (expanded) 80f else 48f
                    val logoSize = if (expanded) 32f else 24f
                    views.setViewLayoutWidth(R.id.widget_control, controlSize, TypedValue.COMPLEX_UNIT_DIP)
                    views.setViewLayoutHeight(R.id.widget_control, controlSize, TypedValue.COMPLEX_UNIT_DIP)
                    views.setViewLayoutHeight(R.id.widget_footer, controlSize, TypedValue.COMPLEX_UNIT_DIP)
                    views.setViewLayoutHeight(R.id.widget_header, logoSize, TypedValue.COMPLEX_UNIT_DIP)
                    views.setViewLayoutWidth(R.id.widget_logo, logoSize, TypedValue.COMPLEX_UNIT_DIP)
                    views.setViewLayoutHeight(R.id.widget_logo, logoSize, TypedValue.COMPLEX_UNIT_DIP)
                    val powerPadding = ((if (expanded) 23 else 12) * context.resources.displayMetrics.density).toInt()
                    val progressPadding = ((if (expanded) 18 else 10) * context.resources.displayMetrics.density).toInt()
                    views.setViewPadding(R.id.widget_power, powerPadding, powerPadding, powerPadding, powerPadding)
                    views.setViewPadding(R.id.widget_progress, progressPadding, progressPadding, progressPadding, progressPadding)
                }
            } else {
                views.setViewVisibility(R.id.widget_indicator, if (busy) View.GONE else View.VISIBLE)
                views.setInt(R.id.widget_indicator, "setBackgroundResource",
                    if (running) R.drawable.widget_indicator_on else R.drawable.widget_indicator_off)
            }
            views.setContentDescription(R.id.widget_root, context.getString(R.string.widget_accessibility,
                context.getString(R.string.app_name), status, modeText,
                if (busy) status else context.getString(if (running) R.string.action_disconnect else R.string.widget_connect)))
            // Busy widgets remain clickable so an obsolete spinner can recover after process death.
            views.setOnClickPendingIntent(R.id.widget_root, pendingToggleIntent(context, mode,
                phase == ConnectionPhase.CONNECTING || (!running && phase != ConnectionPhase.DISCONNECTING)))
            return views
        }

        private fun RemoteViews.setWidgetColor(context: Context, id: Int, method: String, color: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setColor(id, method, color)
            else setInt(id, method, context.getColor(color))
        }
    }
}
