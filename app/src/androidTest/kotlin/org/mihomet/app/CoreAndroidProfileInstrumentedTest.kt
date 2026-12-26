package org.mihomet.app

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.config.*
import org.mihomet.app.core.root.RootSessionConfig
import org.mihomet.app.core.root.TProxyBinding
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.ui.screens.profiles.ConversionDiagnostic
import org.mihomet.app.ui.screens.profiles.ProfilesViewModel
import org.mihomet.app.ui.screens.profiles.buildConversionDiagnosticText
import java.io.File
import java.net.InetAddress
import java.util.Base64
import java.util.Locale

/** Installed APK and actual profile storage on a fresh, unprivileged emulator. */
@RunWith(AndroidJUnit4::class)
class CoreAndroidProfileInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val lane get() = requireNotNull(InstrumentationRegistry.getArguments().getString("coreLane"))
    private fun save(name: String, data: JSONObject) {
        val dir = File(context.getExternalFilesDir(null), "core-android-integration").apply { mkdirs() }
        File(dir, "$name.json").writeText(data.put("lane", lane).put("uid", android.os.Process.myUid())
            .put("api", android.os.Build.VERSION.SDK_INT).put("result", "PASS").toString(2))
    }

    @Test fun independentRealityStreamsRequireTheInstalledImageBeforeRestart(): Unit = runBlocking {
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(1952) { (it % 251).toByte() })
        val public = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        val id = "11111111-2222-4333-8444-555555555555"
        val uri = "vless://$id@127.0.0.1:443?security=reality&pbk=$public&sid=ab12&pqv=$key&type=tcp#PRIVATE_LABEL"
        val download = """{"outbounds":[{"tag":"PRIVATE_NODE","protocol":"vless",
            "settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"$id","encryption":"none"}]}]},
            "streamSettings":{"network":"xhttp","security":"reality","realitySettings":{"publicKey":"$public","shortId":"ab12"},
            "xhttpSettings":{"mode":"stream-up","extra":{"downloadSettings":{"network":"xhttp","address":"127.0.0.1","port":8443,
            "security":"reality","realitySettings":{"publicKey":"$public","shortId":"ab12","mldsa65Verify":"$key"}}}}}}]}"""
        val manager = CoreManager(context)
        val results = JSONObject()
        for ((kind, input) in mapOf("uri" to uri, "download" to download)) {
            val yaml = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input).yaml
            val dualStack = kind == "download"
            val prefs = MutableStateFlow(AppSettings(tproxyPort = 17893, dnsPort = 11053, ipv6Enabled = dualStack))
            val session = RootSessionConfig.capture(prefs)
            val saved = ConfigGenerator.generateRuntimeConfig(yaml, session.settings, overridePatch = "required-capabilities: []")
            prefs.value = prefs.value.copy(tproxyPort = 27893, dnsPort = 21053, ipv6Enabled = !dualStack)
            val diagnostic = buildConversionDiagnosticText(ConversionDiagnostic(sourcePayload = input), "test", emptyList(), includeSource = true)
            assertTrue(diagnostic.contains("mldsa65Verify"))
            assertFalse(listOf(key, public, id, "PRIVATE_").any(diagnostic::contains))
            var admitted: String? = null
            var replaced = false
            val result = runCatching {
                manager.withBundledExecutable { image ->
                    // Exercise the restart decision with the real installed parser, without starting a root daemon.
                    session.restartIfAdmitted(saved, admit = { candidate ->
                        assertEquals(mapOf(CoreCapabilities.REALITY to 1L), CoreRequirements.forYaml(candidate))
                        val root = ConverterSupport.newYaml().load<Map<*, *>>(candidate)
                        val proxy = (root["proxies"] as List<*>).single() as Map<*, *>
                        val stream = if (kind == "download") {
                            assertFalse("mldsa65-verify" in proxy["reality-opts"] as Map<*, *>)
                            (proxy["xhttp-opts"] as Map<*, *>)["download-settings"] as Map<*, *>
                        } else proxy
                        assertTrue((stream["reality-opts"] as Map<*, *>)["mldsa65-verify"] == key)
                        assertNull(root["tproxy-port"])
                        assertEquals(TProxyBinding(17893, dualStack), session.binding)
                        assertEquals(session.binding, TProxyBinding.fromRuntime(root))
                        assertEquals("127.0.0.1:11053", (root["dns"] as Map<*, *>)["listen"])
                        image.admit(candidate)
                        image.checkConfig(candidate, context.cacheDir)
                        image.verify()
                        admitted = candidate
                    }, stillOwned = { true }) { restart ->
                        assertTrue(admitted == restart.yaml)
                        assertNotEquals(session.settings.controllerSecret, restart.settings.controllerSecret)
                        replaced = true
                    }
                }
            }
            if (lane == "old") {
                assertEquals(AppErrorCode.CORE_DISCOVERY_FAILED, (result.exceptionOrNull() as? AppException)?.code)
                assertFalse(replaced)
                results.put(kind, AppErrorCode.CORE_DISCOVERY_FAILED.name)
            } else {
                result.getOrThrow()
                assertTrue(replaced)
                results.put(kind, "admitted-and-parsed")
            }
        }
        for (bad in listOf(uri.replace("pqv=", "pqv=PRIVATE&%70qv="), download.replace("stream-up", "stream-one"))) {
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(bad)
            assertTrue(outcome.yaml.isBlank() && outcome.warnings.isNotEmpty())
            assertFalse(outcome.warnings.toString().contains(key))
        }
        save("reality-restart", results.put("invalidInputsRefused", 2))
    }

    @Test fun conflictingOutboundAndReservedBalancerNamesReachDistinctControllerEntries(): Unit = runBlocking {
        val fixture = instrumentation.context.assets.open("core-preflight/selector-visibility.json").bufferedReader().use { it.readText() }
        val input = fixture.replace("choose", "PASS-RULE").replace("shared/manual", "PASS")
            .replace("outside/fallback", "balancer:PASS-RULE")
            .replace("\"rules\": [", "\"rules\": [{\"ip\":[\"192.0.2.0/24\"],\"outboundTag\":\"balancer:PASS-RULE\"},")
        val yaml = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input).yaml
        val root = ConverterSupport.newYaml().load<Map<*, *>>(yaml)
        val group = (root["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>().single { it["strategy"] == "least-load" }
        val name = group["name"] as String
        val fallback = "balancer:PASS-RULE"
        assertNotEquals("PASS-RULE", name)
        assertEquals(fallback, group["fallback"])
        val rules = (root["rules"] as List<*>).map { it.toString() }
        assertEquals("IP-CIDR,192.0.2.0/24,$fallback,no-resolve", rules.first())
        assertEquals(listOf(fallback, name), rules.take(2).map(MihomoProfileChecks::ruleTarget))
        val aliases = CoreManager(context).runTemporaryCoreProbe(yaml) { client ->
            val proxies = client.getProxies().getOrThrow().proxies
            assertTrue(fallback in proxies)
            assertEquals(listOf("shared/observed"), proxies.getValue(name).all)
            val main = requireNotNull(proxies.getValue("PROXY").all)
            val manual = main.single { it != name }
            assertTrue(name in main && manual !in MihomoProfileChecks.builtins && manual != "shared/observed")
            client.selectProxyNode("PROXY", manual).getOrThrow()
            assertEquals(manual, client.getProxies().getOrThrow().proxies.getValue("PROXY").now)
            JSONObject().put("group", name).put("manual", manual).put("fallback", fallback)
        }.getOrThrow()
        save("scoped-controller", aliases)
    }

    @Test fun rejectedFeatureEditsAndRefreshPreserveTheRoomRowAndProfile(): Unit = runBlocking {
        val dao = GlobalContext.get().get<ProfileDao>()
        val repository = GlobalContext.get().get<SubscriptionRepository>()
        val editor = GlobalContext.get().get<ProfilesViewModel>()
        val valid = "proxies: [{name: retained, type: socks5, server: 127.0.0.1, port: 12345}]\nrules: ['MATCH,DIRECT']"
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(valid.replace("retained", "different"))
                    .addHeader("Subscription-Userinfo", "upload=100; download=200; total=999")
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            val url = server.url("/refresh").toString()
            val input = org.mihomet.app.data.subs.SubscriptionDownload(UniversalConfigConverter.convertToMihomoYamlWithOutcome(valid))
            val row = repository.addProfile("editor-control", ProfileType.REMOTE, input, url).profile
            val file = File(row.filePath)
            try {
                val edited = valid.replace("12345", "23456")
                editor.saveProfileContent(row.id, edited).getOrThrow()
                assertEquals(edited, file.readText())
                val patch = """xray-observatories: {observer: {mode: basic, subject-selector: [retained], max-nodes: 1}}
                    |proxy-groups: [{name: choose, type: load-balance, strategy: least-load, fallback: DIRECT, least-load: {observatory: observer, selector: [retained]}}]""".trimMargin()
                editor.saveOverridePatch(row.id, patch).getOrThrow()
                val persisted = withTimeout(10_000) { dao.getAllProfiles().first { rows -> rows.any { it.id == row.id && it.overridePatch == patch } } }
                    .single { it.id == row.id }
                val broken = "required-capabilities: []\nother: !!int PRIVATE_VALUE"
                val rejected = editor.saveOverridePatch(row.id, broken).exceptionOrNull() as AppException
                assertEquals(AppErrorCode.CORE_REQUIREMENTS_INVALID, rejected.code)
                assertFalse(rejected.stackTraceToString().contains("PRIVATE"))
                val message = withTimeout(10_000) { editor.uiState.first { it.errorMessage != null } }.errorMessage
                assertEquals(context.getString(R.string.core_requirements_invalid), message)
                val error = editor.saveProfileContent(row.id, valid.replace("retained", "different")).exceptionOrNull()
                assertEquals(AppErrorCode.CORE_REQUIREMENTS_INVALID, (error as? AppException)?.code)
                val failure = repository.refreshProfileWithOutcome(persisted).exceptionOrNull() as AppException
                assertEquals(AppErrorCode.REFRESH_REJECTED_INVALID_CONFIG, failure.code)
                assertTrue(server.requestCount > 0)
                assertTrue(persisted == dao.getProfileById(row.id))
                assertEquals(edited, file.readText())
                val refused = UniversalConfigConverter.convertToMihomoYamlWithOutcome("$valid\nxray-observatories: {PRIVATE_VALUE: [")
                val warning = refused.warnings.single()
                val issue = requireNotNull(refused.report).issues.single()
                assertEquals(ConversionIssueCode.NATIVE_CONTRACT_REJECTED, issue.code)
                val localized = listOf("en", "ru").map { lang ->
                    val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(lang)) }
                    WarningLocalizer.localize(warning, context.createConfigurationContext(config)).also {
                        assertTrue(it.contains(issue.path) && !it.contains("PRIVATE"))
                    }
                }
                assertNotEquals(localized.first(), localized.last())
                save("profile-edit", JSONObject().put("rowPreserved", true).put("filePreserved", true)
                    .put("requests", server.requestCount).put("rejection", rejected.code.name)
                    .put("refresh", failure.code.name).put("en", localized.first()).put("ru", localized.last()))
            } finally {
                dao.deleteProfile(row)
                file.delete()
            }
        } finally { server.shutdown() }
    }
}
