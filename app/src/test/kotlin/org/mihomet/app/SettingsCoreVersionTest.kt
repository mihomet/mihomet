package org.mihomet.app

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.*
import org.mihomet.app.data.analytics.AnalyticsTracker
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.*
import org.mihomet.app.ui.screens.settings.SettingsViewModel
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsCoreVersionTest {
    @Test fun `settings shows actual APK then live controller and ignores replaced controller response`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ServiceState.stopService(RunningService.NONE)
        val directory = Files.createTempDirectory("core-version-viewmodel").toFile()
        val script = File(directory, "libmihomo.so").apply {
            writeText("#!/bin/sh\necho 'Mihomo Meta v1.19.35-mihomet.2 linux amd64'\n")
            assertTrue(setExecutable(true))
        }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = directory.path }
        }
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, _ ->
            if (method.name == "getAllProfilesOnce") emptyList<Any>() else error(method.name)
        } as ProfileDao
        val repository = SettingsRepository(context, dao)
        val original = context.dataStore.data.first()
        repository.updateRootMode(false)
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        val body = AtomicReference("1.19.35-mihomet.3")
        val delayed = AtomicReference(false)
        val first = MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    assertEquals("GET", request.method); assertEquals("/version", request.path)
                    val version = body.get()
                    if (delayed.get()) { started.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody("{\"version\":\"$version\",\"meta\":true}")
                }
            }
            start()
        }
        val next = MockWebServer().apply {
            enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"version\":\"1.19.35-mihomet.4\",\"meta\":true}"))
            start()
        }
        val preferences = MutableStateFlow(AppSettings(controllerPort = first.port, controllerSecret = "synthetic-controller-secret"))
        val provider = MihomoApiClientProvider(preferences)
        provider.awaitCurrent()
        val manager = CoreManager(context)
        assertEquals(script.path, manager.getBundledLibraryPath())
        assertEquals(script.path, manager.getCoreBinaryPath(isRootMode = false))
        assertEquals(CoreConstants.ROOT_BIN_PATH, manager.getCoreBinaryPath(isRootMode = true))
        assertEquals("v1.19.35-mihomet.2", manager.coreVersions(false).bundled.toString())
        val analytics = AnalyticsTracker(context)
        val vm = SettingsViewModel(repository, manager, provider, analytics)
        val store = ViewModelStore().apply { put("settings", vm) }
        fun awaitState(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            do { runCurrent(); if (predicate()) return; Thread.sleep(10) } while (System.nanoTime() < deadline)
            fail("State did not settle: ${vm.uiState.value}")
        }
        try {
            awaitState { vm.uiState.value.coreVersionVerified && vm.uiState.value.coreVersion == "v1.19.35-mihomet.2" }
            assertFalse(vm.uiState.value.isCoreRunning)
            assertEquals(0, first.requestCount)
            ServiceState.setRunning(RunningService.VPN)
            awaitState { vm.uiState.value.isCoreRunning && vm.uiState.value.coreVersion == "v1.19.35-mihomet.3" }
            delayed.set(true); body.set("1.19.35-mihomet.9")
            ServiceState.setReconnecting(RunningService.VPN)
            runCurrent()
            ServiceState.setReady(RunningService.VPN)
            awaitState { started.count == 0L }
            preferences.value = preferences.value.copy(controllerPort = next.port)
            awaitState { vm.uiState.value.coreVersion == "v1.19.35-mihomet.4" }
            release.countDown()
            repeat(8) { runCurrent(); Thread.sleep(10) }
            assertEquals("v1.19.35-mihomet.4", vm.uiState.value.coreVersion)
            ServiceState.stopService(RunningService.NONE)
            awaitState { !vm.uiState.value.isCoreRunning && vm.uiState.value.coreVersion == "v1.19.35-mihomet.2" }
            script.writeText("#!/bin/sh\nexit 1\n")
            repository.updateRootMode(!vm.uiState.value.settings.isRootMode)
            awaitState { !vm.uiState.value.coreVersionVerified }
        } finally {
            release.countDown()
            val job = vm.viewModelScope.coroutineContext.job
            store.clear(); withTimeout(5000) { job.join() }
            provider.dispose(); analytics.close()
            (CoreManager::class.java.getDeclaredField("httpClient").apply { isAccessible = true }.get(manager) as HttpClient).close()
            first.shutdown(); next.shutdown()
            ServiceState.stopService(RunningService.NONE)
            context.dataStore.updateData { original }
            directory.deleteRecursively(); Dispatchers.resetMain()
        }
    }
}
