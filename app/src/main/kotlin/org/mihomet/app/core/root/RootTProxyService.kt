package org.mihomet.app.core.root

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.mihomet.app.R
import org.mihomet.app.core.stringRes
import org.mihomet.app.core.AppException
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.network.NetworkEligibility
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.ModeHandoff
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.RouteCompiler
import org.mihomet.app.data.preferences.ProfileRoutes
import org.mihomet.app.core.firewall.FirewallManager
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.subs.ProfileValidation
import org.mihomet.app.ui.MainActivity
import java.io.File
import java.lang.ref.WeakReference

internal fun shouldRestartRootAfterCoreUpdate(
    isStopping: Boolean,
    runningService: RunningService,
    connectionStartTime: Long?,
    expectedConnectionStartTime: Long
): Boolean = !isStopping && runningService == RunningService.ROOT &&
    connectionStartTime == expectedConnectionStartTime

class RootTProxyService : Service(), KoinComponent {

    companion object {
        const val ACTION_START = "org.mihomet.app.action.ROOT_START"
        const val ACTION_STOP = "org.mihomet.app.action.ROOT_STOP"
        private const val EXTRA_BOOT_START = "org.mihomet.app.extra.BOOT_START"
        @Volatile
        private var currentInstance: WeakReference<RootTProxyService>? = null
        private const val CHANNEL_ID = "mihomet_root_tproxy_channel"
        private const val NOTIFICATION_ID = 1001

        /** Max automatic daemon restarts after a crash before giving up (VPN watchdog parity). */
        private const val MAX_DAEMON_RESTARTS = 3

        /** Total budget for the core REST API readiness gate after the daemon spawns. */
        private const val CORE_READINESS_TIMEOUT_MS = 15_000L

        /** Per-probe cap so a hanging /proxies call cannot stretch the readiness budget. */
        private const val CORE_READINESS_PROBE_TIMEOUT_MS = 2_000L

        /** Interval between core REST API readiness probes. */
        private const val CORE_READINESS_INTERVAL_MS = 500L

        /** Grace period for a detached daemon whose PID exists before its API responds. */
        private const val CORE_UNREADY_GRACE_MS = 15_000L

        /** Uptime (with reachable API) the daemon must reach before the restart counter resets. */
        private const val CORE_STABILITY_DELAY_MS = 30_000L

        /**
         * Completion signal for the most recent [stop] request (audit P1 §5a).
         * [stop] arms a fresh deferred before delivering ACTION_STOP; [stopProxy]
         * completes it once the teardown (firewall rules + root daemon) has fully
         * finished, so callers that must not race the teardown (mode switching in
         * DashboardViewModel) can await it. Null when no stop was requested yet.
         */
        @Volatile
        var teardownCompleted: CompletableDeferred<Unit>? = null
            private set

        fun start(context: Context, isBootStart: Boolean = false, allowModeHandoff: Boolean = false) {
            val intent = Intent(context, RootTProxyService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BOOT_START, isBootStart)
                putExtra(ModeHandoff.EXTRA_ALLOW_HANDOFF, allowModeHandoff)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) = dispatchStop(context, null)

        internal fun stopForHandoff(context: Context, id: String) = dispatchStop(context, id)

        private fun dispatchStop(context: Context, handoffId: String?) {
            // Arm the teardown signal before delivering the stop intent so that
            // awaiters always observe a non-null deferred after stop() returns.
            teardownCompleted = CompletableDeferred()
            val intent = Intent(context, RootTProxyService::class.java).apply {
                action = ACTION_STOP
                if (handoffId != null) putExtra(ModeHandoff.EXTRA_HANDOFF_STOP, handoffId)
            }
            // A daemon can outlive this process; the cached widget STOP may arrive in background.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && currentInstance?.get() == null) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        internal fun restartAfterCoreUpdate(expectedConnectionStartTime: Long, expectedSha256: String? = null): Job? {
            val service = currentInstance?.get() ?: return null
            return service.serviceScope.launch {
                service.rootMutex.withLock {
                    if (currentInstance?.get() !== service) return@withLock
                    if (!shouldRestartRootAfterCoreUpdate(
                            isStopping = service.isStopping,
                            runningService = ServiceState.runningService.value,
                            connectionStartTime = ServiceState.connectionStartTime.value,
                            expectedConnectionStartTime = expectedConnectionStartTime
                        )
                    ) return@withLock
                    val session = service.activeSession ?: return@withLock
                    // Reuse the applied profile and ports. No teardown or settings reread during admission.
                    service.restartDaemonLocked(session, expectedSha256, updating = true)
                }
            }
        }
    }

    private val profileDao: ProfileDao by inject()
    private val settingsRepository: SettingsRepository by inject()
    private val coreManager: CoreManager by inject()
    private val firewallManager: FirewallManager by inject()
    private val apiClientProvider: org.mihomet.app.data.api.MihomoApiClientProvider by inject()

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var daemonMonitorJob: kotlinx.coroutines.Job? = null

    /**
     * Serializes root START and STOP (audit N06): without a shared mutex a STOP
     * could finish its whole teardown while a START is still reading settings,
     * and the START would then spawn the daemon and apply firewall rules AFTER
     * the teardown — a zombie root session. Under the mutex a STOP always waits
     * for an in-flight START to finish (or abort), and vice versa. The
     * [isStopping] flag is set synchronously in onStartCommand (outside the
     * mutex), so a readiness probe in flight aborts at once instead of making
     * the queued STOP wait out the whole 15s budget (VPN service parity).
     */
    private val rootMutex = Mutex()
    private var startJob: Job? = null
    private var activeSession: RootSessionConfig? = null
    @Volatile
    private var needsTeardown = false

    /**
     * True while a user-initiated stop is in progress; a start in its readiness
     * gate checks this flag and aborts instead of resurrecting the running state
     * after the teardown already happened (VPN service parity).
     */
    @Volatile
    private var isStopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Even a rejected foreground START must fulfill Android's foreground deadline.
        startForegroundWithNotification()
        currentInstance = WeakReference(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, null -> {
                if (isStopping || startJob?.isActive == true ||
                    (startJob != null && ServiceState.runningService.value == RunningService.ROOT)) {
                    return START_STICKY
                }
                val handoff = ModeHandoff.prepare(RunningService.ROOT,
                    intent?.getBooleanExtra(ModeHandoff.EXTRA_ALLOW_HANDOFF, false) == true)
                if (handoff == null) {
                    android.util.Log.d("RootTProxy", "ROOT START rejected before startup: connection owned or stopping")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                // Admission arms teardown immediately before the first system mutation.
                startForegroundWithNotification()
                isStopping = false
                startJob = serviceScope.launch {
                    rootMutex.withLock {
                        if (!isStopping) startProxyLocked(isBootStart = intent?.getBooleanExtra(EXTRA_BOOT_START, false) == true, handoff = handoff)
                    }
                }
            }
            ACTION_STOP -> {
                val handoffStop = if (intent.hasExtra(ModeHandoff.EXTRA_HANDOFF_STOP)) {
                    ModeHandoff.acceptStop(intent.getStringExtra(ModeHandoff.EXTRA_HANDOFF_STOP), RunningService.ROOT)
                        ?: run {
                            if (ServiceState.connectionService == RunningService.ROOT || startJob?.isActive == true) return START_STICKY
                            stopSelf(startId)
                            return START_NOT_STICKY
                        }
                } else null
                // Set synchronously (not inside the coroutine): a readiness probe
                // in flight checks this flag and aborts at once instead of racing
                // the queued stopProxy() below (VPN service parity).
                if (ServiceState.connectionService !in listOf(RunningService.NONE, RunningService.ROOT)) {
                    isStopping = true
                    startJob?.cancel()
                    teardownCompleted?.complete(Unit)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                android.util.Log.d("RootTProxy", "ROOT STOP accepted pid=${android.os.Process.myPid()}")
                needsTeardown = true // A cached STOP may address a daemon surviving this app process.
                isStopping = true
                daemonMonitorJob?.cancel()
                startJob?.cancel()
                ServiceState.setStopping(RunningService.ROOT)
                // Snapshot the deferred armed by stop() so THIS teardown completes
                // exactly the deferred its requester is awaiting (a newer stop()
                // may have re-armed the volatile field in the meantime).
                val completion = teardownCompleted
                serviceScope.launch {
                    try {
                        stopProxy(completion)
                        android.util.Log.d("RootTProxy", "ROOT STOP finished pid=${android.os.Process.myPid()}")
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        handoffStop?.completion?.complete(true)
                    } finally { handoffStop?.completion?.complete(false) }
                }
                return START_NOT_STICKY
            }

        }
        return START_STICKY
    }

    private suspend fun startProxyLocked(isBootStart: Boolean = false, handoff: ModeHandoff? = null) {
        // The start command clears a stale stop flag synchronously in
        // onStartCommand. Never clear it here: a STOP may arrive while this
        // coroutine is queued on rootMutex.
        // Arm rollback after executable/config admission, before the first DNS/firewall change.
        if (handoff == null && !ServiceState.setStarting(RunningService.ROOT)) return
        var rootDaemonStarted = false
        try {
            // 0. Fail-closed profile gate (audit N01-services) BEFORE any system
            //    state is touched: read the active profile and validate it. A
            //    missing file of the ALREADY SELECTED profile must never be
            //    silently replaced with the bundled default config, and a
            //    profile without any routing source must never start the core.
            //    Only the first launch without any profile
            //    (selectedProfile == null) may use the default.
            val initial = RootSessionConfig.capture(settingsRepository.settingsFlow)
            val settings = initial.settings
            val selectedProfile = profileDao.getSelectedProfile()

            val rawYaml = if (selectedProfile != null) {
                val profileFile = File(selectedProfile.filePath)
                if (!profileFile.exists()) {
                    abortRootStart(getString(R.string.profile_file_missing, selectedProfile.name))
                    return
                }
                profileFile.readText()
            } else {
                assets.open("default_config.yaml").bufferedReader().use { it.readText() }
            }

            // Fail-closed (audit N01-services): validate the profile semantics
            // BEFORE the daemon and the firewall rules are set up — earlier and
            // clearer than the generator's own fail-closed check (W2).
            // Rules-only routing profiles (happ://routing) stay valid: the
            // validator accepts a non-empty `rules` list as a routing source.
            if (!ProfileValidation.isValid(rawYaml)) {
                val profileLabel = selectedProfile?.name
                    ?: getString(R.string.dashboard_default_profile_name)
                abortRootStart(getString(R.string.profile_invalid, profileLabel))
                return
            }

            // Boot can precede Wi-Fi/mobile readiness. Wait before spawning the core or
            // changing DNS/firewall state; the notification STOP still interrupts this wait.
            if (isBootStart) {
                updateNotification(getString(R.string.root_notification_waiting_network))
                val hasNetwork = awaitActivePhysicalInterface(isBootStart = true) != null
                if (isStopping) return
                check(hasNetwork) { getString(R.string.root_error_no_network) }
            }

            // Bootstrap touches executable installation only; DNS/firewall wait for admission.
            coreManager.bootstrapRootBinary().getOrThrow()

            // 3. Generate runtime config
            // Fail-closed (P0): a broken profile YAML must never start the core with an
            // empty config (everything routed to DIRECT while UI shows "connected").
            // If a last known-good runtime config exists on the root filesystem from a
            // previous successful start, start the daemon with it and warn; otherwise
            // abort the start (no daemon, no firewall rules).
            val lastGoodConfigPath =
                CoreConstants.ROOT_CONFIG_PATH.replace("config.yaml", "config.lastgood.yaml")
            val routes = ProfileRoutes(this).resolve(selectedProfile?.id ?: 0L, settings, vpn = false)
            val session = initial.withRoutes(routes)
            var profileBroken = false
            val runtimeYaml = try {
                ConfigGenerator.generateRuntimeConfig(
                    profileYamlContent = rawYaml,
                    settings = settings,
                    tunFd = null,
                    overridePatch = selectedProfile?.overridePatch ?: "",
                    routes = routes
                )
            } catch (e: org.mihomet.app.core.AppException) {
                if (e.code.name.startsWith("CORE_")) throw e
                val lastGoodYaml = Shell.cmd("cat $lastGoodConfigPath 2>/dev/null").exec().out
                    .joinToString("\n")
                if (lastGoodYaml.isBlank() || !RouteCompiler.canRestore(lastGoodYaml, routes)) throw e
                android.util.Log.w("RootTProxy", "Profile YAML is broken, starting with last known-good config", e)
                profileBroken = true
                // Consistency (external audit F13): the last-good YAML was generated
                // under the settings of a PREVIOUS session — the TProxy listener and port, dns.listen,
                // controller port/secret may have changed since — while the firewall
                // in step 5 is built from the CURRENT settings. Re-run the last-good
                // content through the ConfigGenerator (tunFd = null → root mode) so
                // every app-managed mandatory key is rebuilt on top of it from the
                // current settings: TProxy listener/redir-port/routing-mark,
                // external-controller + secret, dns.listen + nameservers,
                // allow-lan/bind-address, mode/log-level — the core listeners and the
                // netfilter rules can then never disagree on ports. Root mode also
                // strips mixed-port, matching the normal start path. The override
                // patch is deliberately NOT applied: it belongs to the broken profile
                // and may be the very thing that broke it. If even the last-good
                // content cannot be regenerated (corrupted file), fail closed with
                // the original error — no daemon, no firewall rules.
                try {
                    ConfigGenerator.generateRuntimeConfig(
                        profileYamlContent = lastGoodYaml,
                        settings = settings,
                        tunFd = null
                    )
                } catch (regenError: Exception) {
                    android.util.Log.e(
                        "RootTProxy",
                        "Last known-good config is unusable; failing the start",
                        regenError
                    )
                    throw e
                }
            }

            coreManager.withRootExecutable { executable ->
                executable.admit(runtimeYaml)
                executable.checkConfig(runtimeYaml, cacheDir)
                if (handoff != null && !handoff.claim(this) { isStopping }) {
                    abortRootStart(getString(R.string.core_handoff_cancelled))
                    return@withRootExecutable
                }
                if (isStopping) return@withRootExecutable
                apiClientProvider.bindRuntime(settings.controllerPort, settings.controllerSecret)
                rootDaemonStarted = true
                needsTeardown = true
                RootShellManager.maybeRestorePrivateDns()
                RootShellManager.maybeRestoreOplusChains()
                // Write to /data/adb/mihomet/run/config.yaml via root
                val configTransfer = File(cacheDir, "root-start-${java.util.UUID.randomUUID()}.yaml")
                configTransfer.writeText(runtimeYaml)
                try {
                    val writeCmd = "cp '${configTransfer.absolutePath}' ${CoreConstants.ROOT_CONFIG_PATH} && chmod 600 ${CoreConstants.ROOT_CONFIG_PATH}"
                    coreManager.ensureGeoDatabases(filesDir)
                    val appGeoip = File(filesDir, "geoip.metadb")
                    val appGeosite = File(filesDir, "geosite.dat")
                    Shell.cmd(
                        "mkdir -p ${CoreConstants.ROOT_RUN_DIR}",
                        "if [ ! -f ${CoreConstants.ROOT_RUN_DIR}/geoip.metadb ] || [ ! -s ${CoreConstants.ROOT_RUN_DIR}/geoip.metadb ]; then cp \"${appGeoip.absolutePath}\" ${CoreConstants.ROOT_RUN_DIR}/geoip.metadb; fi",
                        "if [ ! -f ${CoreConstants.ROOT_RUN_DIR}/geosite.dat ] || [ ! -s ${CoreConstants.ROOT_RUN_DIR}/geosite.dat ]; then cp \"${appGeosite.absolutePath}\" ${CoreConstants.ROOT_RUN_DIR}/geosite.dat; fi",
                        "chmod 644 ${CoreConstants.ROOT_RUN_DIR}/geoip.metadb ${CoreConstants.ROOT_RUN_DIR}/geosite.dat 2>/dev/null || true",
                        writeCmd
                    ).exec().also { check(it.isSuccess) }
                } finally { configTransfer.delete() }

                // 4. Start daemon
                RootShellManager.startDaemon(CoreConstants.ROOT_CONFIG_PATH, executable.path, executable.identity).getOrThrow()
                rootDaemonStarted = true

                // 5. A named listener may fail while /proxies already reports GLOBAL. Do not
                // redirect packets until this daemon owns every configured TCP and UDP socket.
                if (!awaitCoreReadiness(session.binding)) {
                    if (!isStopping) abortRootStart(getString(R.string.root_error_timeout))
                    return@withRootExecutable
                }
                if (isStopping) return@withRootExecutable
                executable.verifyController(apiClientProvider.awaitCurrent())
                if (isStopping) return@withRootExecutable

                // 6. Setup netfilter firewall rules. Android can keep policy tables
                // for both Wi-Fi and cellular; bind the initial lookup to the same
                // physical interface selected by ConnectivityManager. Re-read after
                // bootstrap: Wi-Fi/mobile may have changed during the core copy/start.
                val preferredInterface = awaitActivePhysicalInterface(isBootStart)
                if (isStopping) return@withRootExecutable
                if (preferredInterface == null) error(getString(R.string.root_error_no_network))
                session.verifyOwners(ProfileRoutes(this@RootTProxyService)::packageUid)
                firewallManager.setup(
                    engineType = settings.firewallEngine,
                    tproxyPort = settings.tproxyPort,
                    dnsPort = settings.dnsPort,
                    perAppMode = settings.perAppMode,
                    appUids = settings.selectedAppUids,
                    ipv6Enabled = settings.ipv6Enabled,
                    preferredInterface = preferredInterface
                ).getOrThrow()

                // Interface discovery and firewall setup can take time. Recheck before publishing.
                if (isStopping) return@withRootExecutable
                if (!isDaemonReady(session.binding)) {
                    if (!isStopping) abortRootStart(getString(R.string.root_error_timeout))
                    return@withRootExecutable
                }
                if (isStopping) return@withRootExecutable
                if (!ServiceState.setReady(RunningService.ROOT, routes.uids)) return@withRootExecutable
                activeSession = session
                // Persist the mode as the autostart signal: the BootReceiver starts this
                // service on the next boot only when the daemon + firewall have started
                // successfully before (settings.autoStartOnBoot gates the feature).
                runCatching { settingsRepository.updateLastMode(org.mihomet.app.data.preferences.LastRunMode.ROOT) }
                // Refresh the last known-good runtime config on the root filesystem:
                // this exact config has just started successfully (daemon + firewall),
                // so it is safe to fall back to on a broken profile. Best-effort — a
                // failed copy must not fail the start.
                Shell.cmd("cp ${CoreConstants.ROOT_CONFIG_PATH} $lastGoodConfigPath 2>/dev/null || true").exec()
                val profileLabel = selectedProfile?.name ?: getString(R.string.dashboard_default_profile_name)
                activeProfileName = profileLabel
                val statusContent = if (profileBroken) {
                    // F13: name the profile whose start failed, so the user sees
                    // which profile is actually serving traffic (the last-good one).
                    getString(R.string.root_last_good_used, profileLabel)
                } else {
                    getString(R.string.tile_connected)
                }
                activeNotificationContent = statusContent
                updateNotification(content = statusContent, title = profileLabel)
                registerNetworkTracker(settings)
                registerScreenStateReceiver()
                startSpeedUpdates()

            }
            if (isStopping || ServiceState.runningService.value != RunningService.ROOT || !ServiceState.isRunning.value) return
            // Watchdog: the root daemon is a detached nohup process — if it crashes,
            // restart it with backoff (same policy as the VPN core watchdog); after
            // MAX_DAEMON_RESTARTS failed rounds — clean stop. The restart budget is
            // NOT renewed while the daemon merely stays alive: it must survive the
            // CORE_STABILITY_DELAY_MS window first, otherwise a flapping daemon
            // (briefly alive on every check) resets the counter and the budget
            // never exhausts (audit F11).
            daemonMonitorJob?.cancel()
            daemonMonitorJob = serviceScope.launch {
                try {
                    var attempts = 0
                    // Moment of the first ready-detection of the current daemon
                    // generation; null while the daemon is considered unstable.
                    var stableSinceMillis: Long? = null
                    // A detached daemon may keep its PID while its controller is
                    // restarting. Give that transient state a bounded grace period.
                    var unreadySinceMillis: Long? = null
                    while (isActive && !isStopping && ServiceState.runningService.value == RunningService.ROOT) {
                        kotlinx.coroutines.delay(10_000)
                        val ready = rootMutex.withLock {
                            if (!owns(session)) return@launch
                            isDaemonReady(session.binding).also {
                                if (!owns(session)) return@launch
                                if (!it) ServiceState.setReconnecting(RunningService.ROOT)
                                else if (ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING) {
                                    ServiceState.setReady(RunningService.ROOT)
                                }
                            }
                        }
                        if (isStopping) break
                        if (ready) {
                            unreadySinceMillis = null
                            // First readiness detection opens the stability window;
                            // only a daemon with a reachable API for the full delay
                            // renews the restart budget.
                            val stableSince = stableSinceMillis
                                ?: SystemClock.elapsedRealtime().also { stableSinceMillis = it }
                            if (SystemClock.elapsedRealtime() - stableSince >= CORE_STABILITY_DELAY_MS) {
                                attempts = 0
                            }
                            continue
                        }
                        // Any readiness outage closes the stability window, even if
                        // the daemon remains within the short restart grace period.
                        stableSinceMillis = null
                        val now = SystemClock.elapsedRealtime()
                        val unreadySince = unreadySinceMillis ?: now.also { unreadySinceMillis = it }
                        if (RootShellManager.isDaemonRunning() && now - unreadySince < CORE_UNREADY_GRACE_MS) {
                            continue
                        }
                        // Daemon gone or its controller stayed unavailable beyond
                        // the grace period: the stability window closes and a round
                        // is consumed.
                        unreadySinceMillis = null
                        stableSinceMillis = null
                        attempts++
                        if (attempts > MAX_DAEMON_RESTARTS) {
                            // Restart budget exhausted (audit N06): full rollback
                            // before stopping — the daemon is dead, but Private DNS /
                            // OEM chains may still be modified and firewall rules may
                            // still be applied. The rollback mutates the same system
                            // state (daemon, firewall, DNS/OEM restores, ServiceState)
                            // as a user stopProxy — it must run under [rootMutex],
                            // with an isStopping ownership re-check: a user STOP that
                            // acquired the mutex meanwhile owns the teardown.
                            // rollbackRootStart() also flips the ServiceState and
                            // refreshes the widgets.
                            val recovered = rootMutex.withLock {
                                if (!owns(session)) return@launch
                                if (ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING) rollbackRootStart()
                                owns(session)
                            }
                            if (recovered) continue
                            if (!isStopping) {
                                updateNotification(getString(R.string.root_error, "daemon keeps crashing"))
                            }
                            break
                        }
                        updateNotification(getString(R.string.vpn_restarting))
                        kotlinx.coroutines.delay(2000L * attempts)
                        // N06: the restart spawns a new daemon process — under the
                        // mutex, so it can never interleave with a concurrent
                        // stopProxy teardown (a daemon spawned after the teardown
                        // would be a zombie root session). The ownership re-check
                        // abandons the restart when a user stop won the mutex race.
                        rootMutex.withLock {
                            if (!owns(session)) return@launch
                            // An update may have restored readiness during watchdog backoff.
                            if (ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING) {
                                restartDaemonLocked(session)
                            }
                            if (!owns(session)) return@launch
                            stableSinceMillis = SystemClock.elapsedRealtime()
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: org.mihomet.app.core.AppException) {
                    failDaemonRestart(getString(error.code.stringRes(), *error.args))
                } catch (_: java.io.IOException) {
                    failDaemonRestart(getString(R.string.root_error, getString(R.string.root_error_timeout)))
                } catch (_: IllegalStateException) {
                    failDaemonRestart(getString(R.string.root_error, getString(R.string.root_error_timeout)))
                }

            }
        } catch (e: CancellationException) {
            if (rootDaemonStarted) rollbackRootStart()
            throw e
        } catch (e: org.mihomet.app.core.AppException) {
            abortRootStart(getString(e.code.stringRes(), *e.args))
        } catch (e: Exception) {
            abortRootStart(getString(R.string.root_error, e.message ?: "null"))
            e.printStackTrace()
        }
    }

    private fun owns(session: RootSessionConfig): Boolean = !isStopping && activeSession === session &&
        ServiceState.runningService.value == RunningService.ROOT

    /** Called under rootMutex. An update refusal leaves the previous working daemon bound. */
    private suspend fun restartDaemonLocked(
        session: RootSessionConfig,
        expectedSha256: String? = null,
        updating: Boolean = false
    ) {
        var replacing = false
        runCatching {
            val saved = Shell.cmd("cat ${CoreConstants.ROOT_CONFIG_PATH}").exec()
            check(saved.isSuccess)
            coreManager.withRootExecutable { executable ->
                if (!owns(session)) return@withRootExecutable
                session.verifyOwners(ProfileRoutes(this@RootTProxyService)::packageUid)
                session.restartIfAdmitted(saved.out.joinToString("\n"), admit = { yaml ->
                    if (expectedSha256 != null) executable.verify(expectedSha256)
                    executable.admit(yaml)
                    executable.checkConfig(yaml, cacheDir)
                }, stillOwned = { owns(session) }) { restart ->
                    val config = CoreConstants.ROOT_CONFIG_PATH
                    val temp = File.createTempFile("root-restart-", ".yaml", cacheDir)
                    try {
                        temp.writeText(restart.yaml)
                        currentCoroutineContext().ensureActive()
                        if (!owns(session)) return@restartIfAdmitted
                        val write = "cp '${temp.absolutePath}' $config.next && chmod 600 $config.next && mv -f $config.next $config"
                        check(Shell.cmd("(umask 077 && $write) || { rm -f $config.next; false; }").exec().isSuccess)
                    } finally { temp.delete() }
                    replacing = true
                    if (!owns(session)) return@restartIfAdmitted
                    ServiceState.setReconnecting(RunningService.ROOT)
                    apiClientProvider.bindRuntime(restart.settings.controllerPort, restart.settings.controllerSecret)
                    RootShellManager.startDaemon(config, executable.path, executable.identity).getOrThrow()
                    check(awaitCoreReadiness(session.binding))
                    executable.verifyController(apiClientProvider.awaitCurrent())
                    currentCoroutineContext().ensureActive()
                    if (owns(session) && ServiceState.setReady(RunningService.ROOT)) {
                        updateNotification(activeNotificationContent)
                    }
                }
            }
        }.onFailure { error ->
            if (owns(session) && (replacing || !updating)) rollbackRootStart()
            if (error is CancellationException) throw error
            if (!isStopping) {
                val message = if (error is AppException) getString(error.code.stringRes(), *error.args)
                    else getString(R.string.root_error, getString(R.string.root_error_timeout))
                updateNotification(message)
            }
        }
    }

    /** Readiness follows the captured routing session, including after a watchdog restart. */
    private suspend fun awaitCoreReadiness(binding: TProxyBinding): Boolean {
        val deadline = SystemClock.elapsedRealtime() + CORE_READINESS_TIMEOUT_MS
        while (!isStopping) {
            if (isDaemonReady(binding)) return true
            if (!RootShellManager.isDaemonRunning()) return false
            if (SystemClock.elapsedRealtime() >= deadline) break
            kotlinx.coroutines.delay(CORE_READINESS_INTERVAL_MS)
        }
        return false
    }

    private suspend fun isDaemonReady(binding: TProxyBinding): Boolean {
        return try {
            val owner = RootShellManager.daemonOwnershipMarker() ?: return false
            val loaded = withTimeoutOrNull(CORE_READINESS_PROBE_TIMEOUT_MS) {
                apiClientProvider.awaitCurrent().hasLoadedProxyMap()
            } ?: false
            loaded && !isStopping && RootShellManager.ownsTproxyListeners(owner, binding)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun failDaemonRestart(message: String) {
        rootMutex.withLock { if (!isStopping) rollbackRootStart() }
        if (!isStopping) updateNotification(message)
    }

    /**
     * Full rollback of a failed root start (audit F11): kill the daemon — its
     * stop command also restores Private DNS and the OEM DNS reject chains —
     * then a best-effort firewall teardown for rules a partial
     * [FirewallManager.setup] may already have applied, a belt-and-braces
     * restore of the system settings in case the daemon was already dead when
     * we got here, and a clean ServiceState flip with a widget refresh.
     */
    private fun rollbackRootStart() {
        activeSession = null
        apiClientProvider.clearRuntime()
        speedJob?.cancel()
        speedJob = null
        unregisterScreenStateReceiver()
        unregisterNetworkTracker()
        runCatching { RootShellManager.stopDaemon() }
            .onFailure { android.util.Log.w("RootTProxy", "rollback: stopDaemon failed", it) }
        // teardown(false): the session's IPv6 setting does not matter on the
        // rollback path — clean both families, like the VPN start does.
        runCatching { firewallManager.teardown(false) }
            .onFailure { android.util.Log.w("RootTProxy", "rollback: firewall teardown failed", it) }
        runCatching { RootShellManager.maybeRestorePrivateDns() }
        runCatching { RootShellManager.maybeRestoreOplusChains() }
        needsTeardown = false
        ServiceState.stopService(org.mihomet.app.core.RunningService.ROOT)
    }

    /**
     * Fail-closed start abort (audit N01-services): the start was refused
     * before the daemon spawned — report why and stop the service WITHOUT
     * starting the core. [rollbackRootStart] also recovers leftovers of a
     * previously crashed session (Private DNS / OEM chains / stale firewall
     * rules), since the abort happens before the normal recovery steps ran.
     * The notification is posted non-ongoing AFTER stopForeground(REMOVE), so
     * the system cannot tear it down together with the foreground state and
     * the user can dismiss it (VPN abortStart parity).
     */
    private fun abortRootStart(message: String) {
        if (needsTeardown) rollbackRootStart() else ServiceState.stopService(RunningService.ROOT)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        updateNotification(message, ongoing = false)
    }

    private suspend fun stopProxy(completion: CompletableDeferred<Unit>? = teardownCompleted) {
        // Serialized with startProxy (audit N06): the teardown must never
        // interleave with an in-flight start (firewall rules applied after the
        // teardown would leave a zombie session). A start in its readiness gate
        // sees [isStopping] — set synchronously by ACTION_STOP, outside this
        // mutex — and aborts promptly, so the wait here is short.
        rootMutex.withLock { stopProxyLocked(completion) }
    }

    private suspend fun stopProxyLocked(completion: CompletableDeferred<Unit>?) {
        if (!needsTeardown) {
            completion?.complete(Unit)
            return
        }
        // Teardown must never skip ServiceState.stopService: a failing root shell
        // (e.g. firewallManager.teardown throwing) would otherwise leave the UI
        // stuck on "connected" until the app is restarted.
        daemonMonitorJob?.cancel()
        daemonMonitorJob = null
        speedJob?.cancel()
        speedJob = null
        unregisterScreenStateReceiver()
        unregisterNetworkTracker()
        try {
            try {
                firewallManager.teardown(activeSession?.settings?.ipv6Enabled ?: false)
            } finally {
                // Stop the daemon even if the firewall teardown failed
                apiClientProvider.clearRuntime()
                RootShellManager.stopDaemon()
            }
        } catch (e: Exception) {
            android.util.Log.e("RootTProxyService", "Root proxy teardown failed", e)
        } finally {
            activeSession = null
            needsTeardown = false
            ServiceState.stopService(org.mihomet.app.core.RunningService.ROOT)
            // Release awaiters even when the teardown failed: they proceed with a
            // best-effort torn-down state instead of blocking until a timeout.
            completion?.complete(Unit)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isStopping = true
        // Keep admission closed until this instance's asynchronous teardown completes.
        if (needsTeardown) ServiceState.setStopping(RunningService.ROOT)
        if (currentInstance?.get() === this) currentInstance = null
        serviceScope.launch {
            try {
                stopProxy()
            } finally {
                serviceScope.cancel()
            }
        }
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification(getString(R.string.root_notification_starting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.root_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.root_channel_desc)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private var activeProfileName: String = ""
    private var activeNotificationContent: String = ""
    private var screenStateReceiver: BroadcastReceiver? = null
    private var isScreenOn = true

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        isScreenOn = true
                        serviceScope.launch {
                            val settings = runCatching {
                                settingsRepository.settingsFlow.first()
                            }.getOrNull()
                            if (settings?.showSpeedInNotification == true) {
                                startSpeedUpdates()
                            }
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenOn = false
                        speedJob?.cancel()
                        speedJob = null
                        val content = activeNotificationContent.ifBlank { getString(R.string.tile_connected) }
                        updateNotification(content)
                    }
                }
            }
        }
        screenStateReceiver = receiver
        registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
    }

    private fun unregisterScreenStateReceiver() {
        screenStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenStateReceiver = null
    }

    private fun buildNotification(
        content: String,
        ongoing: Boolean = true,
        title: String = activeProfileName.ifBlank { getString(R.string.root_notification_title) },
        subText: String? = null
    ): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RootTProxyService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_proxy_tile)
            .setContentIntent(pendingIntent)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (ongoing) {
            builder.addAction(R.drawable.ic_proxy_tile, getString(R.string.action_disconnect), stopIntent)
        }

        if (!subText.isNullOrBlank()) {
            builder.setSubText(subText)
        }

        return builder.build()
    }

    private fun updateNotification(
        content: String,
        ongoing: Boolean = true,
        title: String = activeProfileName.ifBlank { getString(R.string.root_notification_title) },
        subText: String? = null
    ) {
        if (!content.contains("↓")) {
            activeNotificationContent = content
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(content = content, ongoing = ongoing, title = title, subText = subText))
    }

    private var speedJob: Job? = null
    private data class RootNetworkChange(
        val registration: Long,
        val selection: Long,
        val network: Network?
    )

    private data class RootUpstream(
        val registration: Long,
        val network: Network?,
        val link: LinkProperties?
    )

    private var lastResetUpstream: RootUpstream? = null
    private val networkTrackerLock = Any()
    private val networkUpdateMutex = Mutex()
    private var networkConnectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRegistering = false
    private var networkTrackerGeneration = 0L
    private var networkSelectionGeneration = 0L
    private var hasPublishedNetwork = false
    private var activePhysicalNetwork: Network? = null
    private val knownNetworks = linkedMapOf<Network, NetworkCapabilities>()

    private suspend fun awaitActivePhysicalInterface(isBootStart: Boolean): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return awaitRootNetworkInterface(isBootStart, isStopping = { isStopping }) {
            val active = cm.activeNetwork
            val capabilities = active?.let(cm::getNetworkCapabilities)
            if (NetworkEligibility.isUsable(capabilities)) {
                active?.let { resolvePhysicalInterface(it, cm) }
            } else null
        }
    }

    private fun resolvePhysicalInterface(network: Network?, cm: ConnectivityManager? = networkConnectivityManager): String? {
        if (network == null || cm == null) return null
        return runCatching { cm.getLinkProperties(network)?.interfaceName }.getOrNull()
    }

    private fun registerNetworkTracker(settings: AppSettings) {
        val registration = synchronized(networkTrackerLock) {
            if (networkCallback != null || networkRegistering) return
            networkRegistering = true
            networkTrackerGeneration++
            networkSelectionGeneration = 0L
            hasPublishedNetwork = false
            activePhysicalNetwork = null
            knownNetworks.clear()
            networkTrackerGeneration
        }
        var callbackRegistered = false
        var registeredCallback: ConnectivityManager.NetworkCallback? = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val abortedBeforeCallback = synchronized(networkTrackerLock) {
                if (networkTrackerGeneration != registration || !networkRegistering) {
                    true
                } else {
                    networkConnectivityManager = cm
                    false
                }
            }
            if (abortedBeforeCallback) return

            fun publishSelectedNetwork(refresh: Network? = null) {
                val change = synchronized(networkTrackerLock) {
                    if (networkTrackerGeneration != registration || networkCallback == null) return
                    val selected = NetworkEligibility.choose(cm.activeNetwork, knownNetworks)
                    val retryRouting = refresh != null && refresh == selected
                    if (!retryRouting && hasPublishedNetwork && activePhysicalNetwork == selected) return
                    hasPublishedNetwork = true
                    activePhysicalNetwork = selected
                    networkSelectionGeneration++
                    RootNetworkChange(registration, networkSelectionGeneration, selected)
                }
                serviceScope.launch { applyNetworkChange(change, settings) }
            }

            fun updateKnownNetwork(network: Network, capabilities: NetworkCapabilities?) {
                synchronized(networkTrackerLock) {
                    if (networkTrackerGeneration != registration || networkCallback == null) return
                    if (NetworkEligibility.isUsable(capabilities)) {
                        capabilities?.let { knownNetworks[network] = it }
                    } else {
                        knownNetworks.remove(network)
                    }
                }
                publishSelectedNetwork()
            }

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    updateKnownNetwork(network, cm.getNetworkCapabilities(network))
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    updateKnownNetwork(network, capabilities)
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties
                ) {
                    // Android may publish the active network before its interface
                    // and routes are available. Retry routing once LinkProperties
                    // arrive even though the selected Network object is unchanged.
                    publishSelectedNetwork(refresh = network)
                }

                override fun onLost(network: Network) {
                    synchronized(networkTrackerLock) {
                        if (networkTrackerGeneration != registration || networkCallback == null) return
                        knownNetworks.remove(network)
                    }
                    publishSelectedNetwork()
                }
            }
            registeredCallback = callback

            // Hold the state lock across platform registration so a concurrent
            // stop cannot unregister a callback before it has been registered.
            val abortedDuringCallback = synchronized(networkTrackerLock) {
                if (networkTrackerGeneration != registration || !networkRegistering) {
                    true
                } else {
                    cm.registerNetworkCallback(
                        NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            .build(),
                        callback
                    )
                    callbackRegistered = true
                    networkCallback = callback
                    networkRegistering = false
                    false
                }
            }
            if (abortedDuringCallback) return

            // Seed existing physical networks for OEMs that do not replay every
            // matching callback after a root service starts.
            cm.allNetworks.forEach { network ->
                updateKnownNetwork(network, cm.getNetworkCapabilities(network))
            }
            publishSelectedNetwork()
        } catch (e: Exception) {
            val (cm, callbackToUnregister) = synchronized(networkTrackerLock) {
                val state = networkConnectivityManager to (if (callbackRegistered) registeredCallback else networkCallback)
                if (networkTrackerGeneration == registration) {
                    networkTrackerGeneration++
                    networkSelectionGeneration++
                    networkRegistering = false
                    networkCallback = null
                    networkConnectivityManager = null
                    activePhysicalNetwork = null
                    hasPublishedNetwork = false
                    knownNetworks.clear()
                }
                state
            }
            runCatching { callbackToUnregister?.let { cm?.unregisterNetworkCallback(it) } }
            serviceScope.launch {
                rootMutex.withLock {
                    if (!isStopping && ServiceState.isRunning.value) {
                        firewallManager.clearCoreRouting()
                            .onFailure { error ->
                                android.util.Log.e("RootTProxy", "Failed to clear routing after network callback failure", error)
                            }
                    }
                }
                try {
                    apiClientProvider.awaitCurrent().closeAllConnections()
                } catch (_: Exception) {
                    // Registration already failed; connection cleanup is best-effort.
                }
            }
            android.util.Log.w("RootTProxy", "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkTracker() {
        val (cm, callback) = synchronized(networkTrackerLock) {
            networkTrackerGeneration++
            networkSelectionGeneration++
            val state = networkConnectivityManager to networkCallback
            networkCallback = null
            networkRegistering = false
            networkConnectivityManager = null
            activePhysicalNetwork = null
            hasPublishedNetwork = false
            knownNetworks.clear()
            state
        }
        runCatching { callback?.let { cm?.unregisterNetworkCallback(it) } }
    }

    private fun isCurrentNetworkChange(change: RootNetworkChange): Boolean =
        synchronized(networkTrackerLock) {
            networkTrackerGeneration == change.registration &&
                networkSelectionGeneration == change.selection &&
                networkCallback != null
        }

    private suspend fun applyNetworkChange(change: RootNetworkChange, settings: AppSettings) {
        networkUpdateMutex.withLock networkUpdate@{
            if (!isCurrentNetworkChange(change)) return@networkUpdate
            val link = change.network?.let { network ->
                runCatching { networkConnectivityManager?.getLinkProperties(network) }.getOrNull()
            }
            val interfaceName = link?.interfaceName
            val upstream = RootUpstream(change.registration, change.network, link)
            rootMutex.withLock {
                if (!isCurrentNetworkChange(change) || isStopping || !ServiceState.isRunning.value) {
                    return@networkUpdate
                }
                // Never leave the previous network's policy table in place when
                // the new network is unknown or its LinkProperties are not ready.
                val result = if (change.network == null || interfaceName == null) {
                    firewallManager.clearCoreRouting()
                } else {
                    firewallManager.refreshCoreRouting(
                        ipv6Enabled = settings.ipv6Enabled,
                        preferredInterface = interfaceName
                    )
                }
                result.onFailure { error ->
                    android.util.Log.e("RootTProxy", "Failed to update routing after network change", error)
                }
            }
            // LinkProperties can repeat while the same upstream still carries live connections.
            if (!isCurrentNetworkChange(change) || lastResetUpstream == upstream) return@networkUpdate
            try {
                val client = apiClientProvider.awaitCurrent()
                fun stillActive() = isCurrentNetworkChange(change) && !isStopping &&
                    ServiceState.runningService.value == RunningService.ROOT && apiClientProvider.current() === client
                client.resetForNetworkChange(::stillActive).onSuccess {
                    if (stillActive()) lastResetUpstream = upstream
                }.onFailure {
                    android.util.Log.d("RootTProxy", "Network reset failed: ${it.message}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.d("RootTProxy", "Network reset failed: ${e.message}")
            }
        }
    }

    private fun startSpeedUpdates() {
        speedJob?.cancel()
        if (!isScreenOn) return
        speedJob = serviceScope.launch {
            val settings = settingsRepository.settingsFlow.first()
            if (!settings.showSpeedInNotification) return@launch
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            apiClientProvider.clientFlow.flatMapLatest { client ->
                client.streamTraffic()
            }.collect { sample ->
                val durationStr = ServiceState.connectionStartTime.value?.let { start ->
                    ServiceState.formatDuration(SystemClock.elapsedRealtime() - start)
                } ?: ""
                val speedText = "↓\u00A0${formatSpeed(sample.down)}   ↑\u00A0${formatSpeed(sample.up)}"
                updateNotification(
                    content = speedText,
                    title = activeProfileName.ifBlank { getString(R.string.root_notification_title) },
                    subText = durationStr.ifBlank { null }
                )
            }
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val kb = bytesPerSec / 1024.0
        val mb = kb / 1024.0
        val formatted = when {
            mb >= 1.0 -> getString(R.string.speed_mb_per_s, mb)
            kb >= 1.0 -> getString(R.string.speed_kb_per_s, kb)
            else -> getString(R.string.speed_b_per_s, bytesPerSec)
        }
        return formatted.replace(' ', '\u00A0')
    }
}
