package org.mihomet.app.ui.screens.settings

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.mihomet.app.BuildConfig
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.globalTarget
import org.mihomet.app.core.inferRootProxyGroup
import org.mihomet.app.core.restorableSelection
import org.mihomet.app.core.update.CoreVersion
import org.mihomet.app.R
import org.mihomet.app.core.appExceptionOrNull
import org.mihomet.app.core.stringRes
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.GitHubRelease
import org.mihomet.app.core.HappCrypto
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.analytics.AnalyticsTracker
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.FirewallEngineType
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import java.util.concurrent.atomic.AtomicLong

/**
 * Outcome of a Happ crypto keyring add attempt (one-shot UI event): [id] makes
 * every event unique so repeated identical outcomes still re-trigger the
 * snackbar; [success] tells the UI whether the input fields may be cleared.
 */
data class KeyringEvent(
    val id: Long,
    val success: Boolean,
    @StringRes val messageRes: Int
)

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val coreVersion: String = BuildConfig.MIHOMO_CORE_VERSION,
    val coreVersionVerified: Boolean = false,
    val isCoreRunning: Boolean = false,
    val installedRootVersion: String? = null,
    val isCoreReinstall: Boolean = false,
    val isCheckingUpdate: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val latestRelease: GitHubRelease? = null,
    val updateMessageRes: Int? = null,
    val updateMessageArgs: List<String> = emptyList(),
    // Happ crypto keyring (key id → AES key), see core/HappCrypto.kt
    val cryptoKeys: Map<String, String> = emptyMap(),
    // Last keyring add attempt (null = nothing to show); consumed by the
    // Settings snackbar and the input-field reset (success only).
    val keyringEvent: KeyringEvent? = null
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val coreManager: CoreManager,
    private val apiClientProvider: MihomoApiClientProvider,
    private val analyticsTracker: AnalyticsTracker
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                _uiState.update { it.copy(settings = settings) }
            }
        }

        viewModelScope.launch {
            settingsRepository.cryptoKeysFlow.collect { keys ->
                _uiState.update { it.copy(cryptoKeys = keys) }
            }
        }

        viewModelScope.launch {
            combine(ServiceState.connectionPhase, apiClientProvider.clientFlow, settingsRepository.rootModeFlow) { phase, client, root ->
                if (phase.isTransitioning) null else Triple(ServiceState.readySession(), client, root)
            }.distinctUntilChanged().collectLatest { target ->
                val (session, client, root) = target ?: return@collectLatest
                val versions = runCatching {
                    coreManager.coreVersions(includeRoot = root && Shell.isAppGrantedRoot() == true)
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                val running = if (session != null) client.getVersion().getOrNull()?.version?.let(CoreVersion::parse) else null
                if (ServiceState.readySession() == session && apiClientProvider.current() === client) {
                    _uiState.update {
                        it.copy(
                            coreVersion = running?.toString() ?: versions?.bundled?.toString().orEmpty(),
                            coreVersionVerified = if (session != null) running != null else versions != null,
                            isCoreRunning = session != null,
                            installedRootVersion = versions?.installed?.toString()
                        )
                    }
                }
            }
        }
    }

    fun updateRootMode(isRoot: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateRootMode(isRoot)
        }
    }

    fun updateProxyMode(mode: ProxyMode) {
        viewModelScope.launch {
            settingsRepository.updateProxyMode(mode)
            val api = apiClientProvider.current()
            api.updateMode(mode.apiValue).onSuccess {
                if (mode == ProxyMode.GLOBAL && ServiceState.isRunning.value) {
                    syncGlobalSelection(api)
                }
            }
        }
    }

    private suspend fun syncGlobalSelection(api: org.mihomet.app.data.api.MihomoApiClient) {
        val proxies = api.getProxies().getOrNull()?.proxies ?: return
        val global = proxies["GLOBAL"] ?: return
        val settings = settingsRepository.settingsFlow.first()
        val primary = inferRootProxyGroup(proxies) ?: return
        val preferred = primary.restorableSelection(settings.selectedNodeName)
        val active = if (preferred != null && primary.now != preferred &&
            api.selectProxyNode(primary.name, preferred).isSuccess
        ) primary.copy(now = preferred) else primary
        val target = active.globalTarget(global) ?: return
        if (global.now != target) {
            api.selectProxyNode("GLOBAL", target)
        }
    }

    fun updateShowSpeedInNotification(show: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateShowSpeedInNotification(show)
        }
    }

    fun updateFirewallEngine(engine: FirewallEngineType) {
        viewModelScope.launch {
            settingsRepository.updateFirewallEngine(engine)
        }
    }

    fun updateIpv6Enabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateIpv6Enabled(enabled)
        }
    }

    fun checkForCoreUpdate() {
        if (_uiState.value.isCheckingUpdate || _uiState.value.isDownloadingUpdate) return
        _uiState.update { it.copy(isCheckingUpdate = true, updateMessageRes = null, updateMessageArgs = emptyList()) }
        viewModelScope.launch {
            runCatching {
                val versions = coreManager.coreVersions(includeRoot = Shell.isAppGrantedRoot() == true)
                val release = coreManager.checkLatestRelease().getOrThrow()
                val latest = CoreVersion.parse(release.tag_name) ?: error("Invalid core release")
                _uiState.update {
                    it.copy(
                        isCheckingUpdate = false,
                        latestRelease = release.takeIf { latest >= versions.root },
                        installedRootVersion = versions.installed?.toString(),
                        isCoreReinstall = latest == versions.root,
                        updateMessageRes = if (latest > versions.root) R.string.settings_update_available else R.string.settings_update_up_to_date,
                        updateMessageArgs = listOf(if (latest > versions.root) latest.toString() else versions.root.toString())
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _uiState.update {
                    it.copy(isCheckingUpdate = false, latestRelease = null,
                        updateMessageRes = R.string.settings_core_check_failed, updateMessageArgs = emptyList())
                }
            }
        }
    }

    fun installCoreUpdate() {
        val state = _uiState.value
        if (state.isCheckingUpdate || state.isDownloadingUpdate) return
        val release = state.latestRelease ?: return
        _uiState.update {
            it.copy(isDownloadingUpdate = true, updateMessageRes = R.string.settings_downloading, updateMessageArgs = emptyList())
        }
        viewModelScope.launch {
            coreManager.downloadAndUpdateCore(release)
                .onSuccess {
                    // Installation does not imply that the old live daemon accepted a restart.
                    _uiState.update {
                        it.copy(isDownloadingUpdate = false,
                            installedRootVersion = CoreVersion.parse(release.tag_name)?.toString(),
                            isCoreReinstall = true, updateMessageRes = R.string.settings_update_success,
                            updateMessageArgs = listOf(release.tag_name))
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    _uiState.update {
                        it.copy(isDownloadingUpdate = false,
                            updateMessageRes = error.appExceptionOrNull()?.code?.stringRes() ?: R.string.settings_core_install_failed,
                            updateMessageArgs = error.appExceptionOrNull()?.args?.toList() ?: emptyList())
                    }
                }
        }
    }

    fun updatePorts(mixed: Int, tproxy: Int, dns: Int, controller: Int, http: Int? = null) {
        viewModelScope.launch {
            settingsRepository.updatePorts(mixed, tproxy, dns, controller, http)
        }
    }

    fun updateTheme(dynamic: Boolean, dark: Boolean, amoled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateTheme(dynamic, dark, amoled)
        }
    }

    fun updateTestUrl(url: String) {
        viewModelScope.launch {
            settingsRepository.updateTestUrl(url)
        }
    }

    fun updateTestTimeout(timeoutMs: Int) {
        viewModelScope.launch {
            settingsRepository.updateTestTimeout(timeoutMs)
        }
    }

    fun updateXraySystemDns(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateXraySystemDns(enabled) }
    }

    fun updateLocalDns(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateLocalDns(enabled) }
    }

    fun updateCustomDns(dns: String) {
        viewModelScope.launch {
            settingsRepository.updateCustomDns(dns)
        }
    }

    fun updateOverrideUnifiedDelay(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateOverrideUnifiedDelay(enabled)
        }
    }

    fun updateOverrideTcpConcurrent(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateOverrideTcpConcurrent(enabled)
        }
    }

    fun updateAccentColor(colorId: String) {
        viewModelScope.launch {
            settingsRepository.updateAccentColor(colorId)
        }
    }

    fun updateAutoBalancerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateAutoBalancerEnabled(enabled)
        }
    }

    fun updateAutoBalancerExcludes(patterns: String) {
        viewModelScope.launch {
            settingsRepository.updateAutoBalancerExcludes(patterns)
        }
    }

    fun updateAutoBalancerPreferDefault(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateAutoBalancerPreferDefault(enabled)
        }
    }

    fun updateOverrideLogLevel(level: String) {
        viewModelScope.launch {
            settingsRepository.updateOverrideLogLevel(level)
        }
    }

    fun updatePersistentLogging(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updatePersistentLogging(enabled)
        }
    }

    fun updateAnalyticsEnabled(enabled: Boolean) {
        analyticsTracker.updateConsentFromUser(enabled)
        viewModelScope.launch {
            settingsRepository.updateAnalyticsEnabled(enabled)
        }
    }

    fun updateLocalProxySniff(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateLocalProxySniff(enabled) }
    }

    fun updateOverrideSnifferEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateOverrideSnifferEnabled(enabled)
        }
    }

    fun updateAutoStartOnBoot(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateAutoStartOnBoot(enabled)
        }
    }

    fun updateRootPersistentMode(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateRootPersistentMode(enabled)
            if (enabled) settingsRepository.updateAutoStartOnBoot(true)
        }
    }

    fun updateTunStack(stack: String) {
        viewModelScope.launch {
            settingsRepository.updateTunStack(stack)
        }
    }

    fun updateTunMtu(mtu: Int) {
        viewModelScope.launch {
            settingsRepository.updateTunMtu(mtu)
        }
    }

    fun updateBypassLan(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateBypassLan(enabled)
        }
    }

    fun updateVpnAllowBypass(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateVpnAllowBypass(enabled)
        }
    }

    fun updateLocalProxy(enabled: Boolean, failed: () -> Unit) {
        viewModelScope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    settingsRepository.updateLocalProxy(enabled)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                failed()
            }
        }
    }

    fun updateVpnHttpProxy(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateVpnHttpProxy(enabled)
        }
    }

    /** Persists the global subscription User-Agent (blank = built-in default). */
    fun updateSubscriptionUserAgent(ua: String) {
        viewModelScope.launch {
            settingsRepository.updateSubscriptionUserAgent(ua)
        }
    }

    /** Toggles sending the `x-hwid` device header with subscription downloads. */
    fun updateSendHwid(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateSendHwid(enabled)
        }
    }

    /** Persists the custom `x-hwid` override (blank = device-derived id). */
    fun updateCustomHwid(hwid: String) {
        viewModelScope.launch {
            settingsRepository.updateCustomHwid(hwid)
        }
    }

    /** Monotonic id source for [KeyringEvent]s (every event must be distinct). */
    private val keyringEventIds = AtomicLong(0L)

    /**
     * Adds (or replaces) a Happ crypto key after validating the AES-128 length:
     * the key must be exactly [HappCrypto.KEY_BYTES] bytes (UTF-8) and the id
     * must not be blank. Invalid input is silently ignored — the keyring is only
     * touched with a valid entry.
     *
     * The repository Result is surfaced to the UI via [SettingsUiState.keyringEvent]:
     * a failure (the crypto gate refused to encrypt — enc1: data exists while the
     * Keystore key is unavailable) shows an error snackbar and leaves the user's
     * input intact; success confirms with a snackbar and lets the UI clear the
     * fields. The key is never silently dropped.
     */
    fun addCryptoKey(id: String, key: String) {
        val keyId = id.trim()
        val keyValue = key.trim()
        if (keyId.isEmpty()) return
        if (keyValue.toByteArray(Charsets.UTF_8).size != HappCrypto.KEY_BYTES) return
        viewModelScope.launch {
            settingsRepository.setCryptoKey(keyId, keyValue)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            keyringEvent = KeyringEvent(
                                id = keyringEventIds.incrementAndGet(),
                                success = true,
                                messageRes = R.string.keyring_added
                            )
                        )
                    }
                }
                .onFailure { error ->
                    android.util.Log.w(TAG, "Happ key '$keyId' was not saved: ${error.message}", error)
                    _uiState.update {
                        it.copy(
                            keyringEvent = KeyringEvent(
                                id = keyringEventIds.incrementAndGet(),
                                success = false,
                                messageRes = R.string.keyring_add_failed
                            )
                        )
                    }
                }
        }
    }

    /** Consumes the current [SettingsUiState.keyringEvent] after the UI has shown it. */
    fun clearKeyringEvent() {
        _uiState.update { it.copy(keyringEvent = null) }
    }

    /** Removes the Happ crypto key stored under [id] (no-op when absent). */
    fun removeCryptoKey(id: String) {
        viewModelScope.launch {
            settingsRepository.removeCryptoKey(id)
        }
    }

    private companion object {
        const val TAG = "SettingsViewModel"
    }
}
