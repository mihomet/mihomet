package org.mihomet.app.ui.screens.routing

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.config.ProfileRoute
import org.mihomet.app.core.config.RouteCatalog
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.preferences.ProfileRoutes
import java.io.File
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.FirewallEngineType
import org.mihomet.app.data.preferences.PerAppMode
import org.mihomet.app.data.preferences.SettingsRepository

data class AppItem(
    val label: String,
    val packageName: String,
    val uid: Int,
    val isSystem: Boolean = false
)

internal data class RoutingProfile(
    val id: Long,
    val name: String?,
    val catalog: RouteCatalog?,
    val rules: List<ProfileRoute>,
    val unreadable: Boolean = false
)

data class RoutingUiState(
    val settings: AppSettings = AppSettings(),
    val installedApps: List<AppItem> = emptyList(),
    val appSearchQuery: String = "",
    val showSystemApps: Boolean = false,
    val isLoadingApps: Boolean = false
)

class RoutingViewModel(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val profileDao: ProfileDao
) : ViewModel() {

    private val _uiState = MutableStateFlow(RoutingUiState())
    val uiState: StateFlow<RoutingUiState> = _uiState.asStateFlow()

    private val routes = ProfileRoutes(context)
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()

    // Only the rules screen needs the profile. Split tunnelling opens without parsing YAML.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val routingProfile = combine(
        profileDao.getSelectedProfileFlow().distinctUntilChanged(),
        settingsRepository.settingsFlow.distinctUntilChangedBy {
            Triple(it.autoBalancerEnabled, it.autoBalancerExcludes, it.autoBalancerPreferDefault)
        }
    ) { profile, settings -> profile to settings }.flatMapLatest { (profile, settings) ->
        val id = profile?.id ?: 0L
        flow {
            val catalog = loadCatalog(profile, settings)
            emitAll(routes.observe(id).map { RoutingProfile(id, profile?.name, catalog, it) }
                .catch { emit(RoutingProfile(id, profile?.name, catalog, emptyList(), unreadable = true)) })
        }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private fun loadCatalog(profile: ProfileEntity?, settings: AppSettings): RouteCatalog? {
        return try {
            val source = if (profile == null) context.assets.open("default_config.yaml").bufferedReader().use { it.readText() }
                else File(profile.filePath).readText()
            val yaml = ConfigGenerator.generateRuntimeConfigWithOutcome(
                source, settings, overridePatch = profile?.overridePatch.orEmpty(), forProbe = true
            ).yaml
            RouteCatalog.from(ConverterSupport.newYaml().load(yaml))
        } catch (_: Exception) { null }
    }

    internal fun save(profile: RoutingProfile, updated: List<ProfileRoute>) {
        _saveFailed.value = false
        viewModelScope.launch(Dispatchers.IO) {
            try {
                check((profileDao.getSelectedProfile()?.id ?: 0L) == profile.id)
                if (profile.unreadable) {
                    check(updated.isEmpty())
                    routes.clear(profile.id)
                } else routes.save(profile.id, profile.rules, updated)
            } catch (error: CancellationException) { throw error } catch (_: Exception) { _saveFailed.value = true }
        }
    }

    init {
        viewModelScope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                _uiState.update { it.copy(settings = settings) }
            }
        }
        loadInstalledApps()
    }

    private fun loadInstalledApps() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingApps = true) }
            val apps = withContext(Dispatchers.IO) {
                try {
                    val pm = context.packageManager
                    val rawApps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    rawApps.map { appInfo ->
                        val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        AppItem(
                            label = pm.getApplicationLabel(appInfo).toString(),
                            packageName = appInfo.packageName,
                            uid = appInfo.uid,
                            isSystem = isSystem
                        )
                    }.sortedWith(compareBy({ it.isSystem }, { it.label.lowercase() }))
                } catch (e: Exception) {
                    emptyList()
                }
            }
            _uiState.update { it.copy(installedApps = apps, isLoadingApps = false) }
        }
    }

    fun updateRootMode(isRoot: Boolean) {
        viewModelScope.launch { settingsRepository.updateRootMode(isRoot) }
    }

    fun updateFirewallEngine(engine: FirewallEngineType) {
        viewModelScope.launch { settingsRepository.updateFirewallEngine(engine) }
    }

    fun updatePerAppMode(mode: PerAppMode) {
        viewModelScope.launch { settingsRepository.updatePerAppMode(mode) }
    }

    fun toggleAppUid(uid: Int) {
        viewModelScope.launch {
            settingsRepository.toggleAppUidAtomic(uid)
        }
    }

    fun updateIpv6Enabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateIpv6Enabled(enabled) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(appSearchQuery = query) }
    }

    fun toggleShowSystemApps() {
        _uiState.update { it.copy(showSystemApps = !it.showSystemApps) }
    }

    fun clearAllSelectedApps() {
        viewModelScope.launch {
            settingsRepository.updateSelectedAppUids(emptySet())
        }
    }

    /** Adds an always-direct domain; `false` → invalid input (UI shows a hint). */
    fun addDirectDomain(raw: String, onInvalid: () -> Unit = {}) {
        viewModelScope.launch {
            if (!settingsRepository.addUserDirectDomain(raw)) onInvalid()
        }
    }

    fun removeDirectDomain(domain: String) {
        viewModelScope.launch {
            settingsRepository.removeUserDirectDomain(domain)
        }
    }

    fun selectAllApps() {
        viewModelScope.launch {
            val visibleApps = _uiState.value.installedApps.filter {
                _uiState.value.showSystemApps || !it.isSystem
            }
            val uids = visibleApps.map { it.uid }.toSet()
            settingsRepository.updateSelectedAppUids(uids)
        }
    }
}
