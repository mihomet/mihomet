package org.mihomet.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import java.io.File
import java.util.concurrent.TimeUnit

/** Both the persisted conversion and the generated runtime must parse in the pinned Android core. */
@RunWith(AndroidJUnit4::class)
class ConverterCoreValidationInstrumentedTest {
    @Test fun panelCorpusAndWireGuardPeersPassThePinnedCore() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val assets = instrumentation.context.assets
        val fixtures = linkedMapOf<String, String>()
        for (panel in listOf("3x-ui", "hiddify", "marzban", "marzneshin", "remnawave", "s-ui", "substore")) {
            assets.list("panels/$panel").orEmpty().filter { it.startsWith("subscription") && !it.endsWith(".info.json") }.sorted().forEach {
                fixtures["$panel/$it"] = assets.open("panels/$panel/$it").bufferedReader().use { reader -> reader.readText() }
            }
        }
        assertEquals(33, fixtures.size)
        val exporters = assets.list("exporters").orEmpty().filter { it.endsWith(".txt") }.sorted()
        assertEquals(4, exporters.size)
        exporters.forEach { name ->
            fixtures["exporters/$name"] = assets.open("exporters/$name").bufferedReader().use { it.readText() }
        }
        for (mode in listOf("default", "unshaped", "unsafe-raw")) {
            fixtures["snell6-$mode"] = "snell://203.0.113.10:19708?psk=fixture-shared-secret&version=6&mode=$mode#Snell"
        }
        fixtures["snell-default"] = "snell://203.0.113.10:19708?psk=fixture-shared-secret#Snell"

        // Synthetic 32-byte key material; the endpoints are documentation addresses, never dialed by -t.
        fixtures["wireguard-multiple-peers"] = """
            [Interface]
            PrivateKey = AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=
            Address = 10.0.0.2/32, fd00::2/128
            [Peer]
            PublicKey = ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=
            PresharedKey = QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=
            AllowedIPs = 192.0.2.0/24
            Endpoint = 192.0.2.1:51820
            PersistentKeepalive = 25
            [Peer]
            PublicKey = YGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn8=
            AllowedIPs = ::/0
            Endpoint = [2001:db8::1]:51821
            PersistentKeepalive = 25
        """.trimIndent()
        fixtures["amnezia-wireguard"] = fixtures.getValue("wireguard-multiple-peers").replace("[Interface]", "[Interface]\nJc = 4\nJmin = 40\nJmax = 70\nS1 = 0\nS2 = 0\nH1 = 1\nH2 = 2\nH3 = 3\nH4 = 4")
        fixtures["native-special"] = "proxies: [{name: m, type: mieru, server: 127.0.0.1, port-range: 2000-2010, transport: TCP, username: fixture, password: fixture}, {name: r, type: rematch, target-rematch-name: again}]\nrules: ['MATCH,m']"
        val core = CoreManager(context)
        val directory = File(context.cacheDir, "converter-core-validation").apply { mkdirs() }
        val failures = mutableListOf<String>()
        try {
            core.ensureGeoDatabases(directory)
            fixtures.forEach { (name, source) ->
                val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
                assertTrue("$name has no compatible conversion: ${outcome.warnings}", outcome.yaml.isNotBlank())
                val runtime = ConfigGenerator.generateRuntimeConfig(outcome.yaml, AppSettings(controllerSecret = "instrumentation-only-secret"))
                for ((kind, yaml) in listOf("converted" to outcome.yaml, "runtime" to runtime)) {
                    val config = File(directory, "config.yaml").apply { writeText(yaml) }
                    val process = ProcessBuilder(core.getBundledLibraryPath(), "-t", "-d", directory.absolutePath, "-f", config.absolutePath)
                        .redirectErrorStream(true).start()
                    try {
                        assertTrue("$name $kind timed out", process.waitFor(20, TimeUnit.SECONDS))
                        val output = process.inputStream.bufferedReader().use { it.readText() }
                        if (process.exitValue() != 0) failures.add("$name $kind: ${output.takeLast(1300)}")
                    } finally {
                        process.destroyForcibly()
                    }
                }
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }
}
