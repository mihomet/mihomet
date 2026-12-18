package org.mihomet.app

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.*
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.data.preferences.AppSettings
import java.io.File

class CoreCapabilitiesAdmissionTest {
    private val report = """{"meta":true,"version":"same","schemaVersion":1,"implementation":"mihomet-core","capabilities":[{"id":"mihomet.least-load.scoped-subjects","revision":1}]}"""
    private fun rejects(block: () -> Unit) { try { block(); fail("must refuse") } catch (e: AppException) { assertFalse(e.message.orEmpty().contains("PRIVATE")) } }

    @Test fun `strict report rejects duplicates types noise schema and revisions without echo`() {
        val parsed = CoreCapabilities.decode(report.toByteArray())
        parsed.require(mapOf(CoreCapabilities.SCOPED to 1))
        rejects { parsed.require(mapOf(CoreCapabilities.SCOPED to 2)) }
        for (raw in listOf(report + "x", "log\n$report", report.replace("true", "1"), report.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            report.replace("\"revision\":1", "\"revision\":\"1\""), report.replace("\"revision\":1", "\"revision\":0"),
            report.replace("\"meta\":true", "\"meta\":false,\"meta\":true"), report.replace("\"revision\":1", "\"revision\":1,\"revision\":1"),
            report.replace("\"capabilities\":[", "\"capabilities\":[{\"id\":\"mihomet.least-load.scoped-subjects\",\"revision\":1},"),
            report.replace("\"version\":\"same\"", "\"version\":null"), report.replace("\"implementation\":\"mihomet-core\"", "\"implementation\":\"PRIVATE\""),
            report.replace("mihomet.least-load.scoped-subjects", "mihomet.least-load.unknown-feature"),
            "x".repeat(17000))) rejects { CoreCapabilities.decode(raw.toByteArray()) }
    }

    @Test fun `detached root adoption requires the authenticated capabilities for saved feature configs`() {
        val feature = mapOf(CoreCapabilities.SCOPED to 1L)
        val matching = CoreCapabilities.decode(report.toByteArray())
        CoreCapabilities.requireForAdoption(emptyMap(), null)
        CoreCapabilities.requireForAdoption(feature, matching)
        rejects { CoreCapabilities.requireForAdoption(feature, null) }
        rejects { CoreCapabilities.requireForAdoption(mapOf(CoreCapabilities.FINITE to 1L), matching) }
    }

    @Test fun `requirements survive overrides and are derived without marker`() {
        val profile = """proxies: [{name: node, type: direct}]
xray-observatories: {observer: {mode: basic, subject-selector: [node], max-nodes: 1}}
proxy-groups: [{name: choose, type: load-balance, strategy: least-load, fallback: DIRECT, least-load: {observatory: observer, selector: [node]}}]
rules: [MATCH,choose]
"""
        val yaml = ConfigGenerator.generateRuntimeConfig(profile, AppSettings(), overridePatch = "required-capabilities: []")
        assertEquals(1L, CoreRequirements.forYaml(yaml)[CoreCapabilities.FINITE])
        val marker = "required-capabilities: [{id: mihomet.least-load.scoped-subjects, revision: 1}]\n"
        assertEquals(1L, CoreRequirements.forYaml(ConfigGenerator.generateRuntimeConfig(marker + "rules: ['MATCH,DIRECT']", AppSettings(), overridePatch = "required-capabilities: []"))[CoreCapabilities.SCOPED])
        for (entry in listOf("null", "[{id: PRIVATE, revision: 1}]", "[{id: mihomet.least-load.scoped-subjects, revision: '1'}]",
            "[{id: mihomet.least-load.scoped-subjects, revision: 01}]", "[{id: mihomet.least-load.scoped-subjects, revision: 1.0}]",
            "[{id: mihomet.least-load.scoped-subjects, revision: 2}]", "[{id: mihomet.least-load.scoped-subjects, revision: 1, extra: PRIVATE}]",
            "[{id: mihomet.least-load.scoped-subjects, revision: 1}, {id: mihomet.least-load.scoped-subjects, revision: 1}]")) {
            rejects { CoreRequirements.read("required-capabilities: $entry") }
        }
        assertTrue(CoreRequirements.forYaml("rules: ['MATCH,DIRECT']").isEmpty())
        assertTrue(CoreRequirements.forYaml("key: &public abc\nproxies: [{name: legacy, type: vless, reality-opts: {public-key: *public}}]\nrules: ['MATCH,DIRECT']").isEmpty())
    }

    @Test fun `feature patches cannot disappear on construction failures or a malformed least-load strategy`() {
        val legacy = "rules: ['MATCH,DIRECT']"
        val marker = "required-capabilities: [{id: ${CoreCapabilities.SCOPED}, revision: 1}]"
        val invalid = listOf(
            "$marker\nmetadata: !!int PRIVATE",
            "proxy-groups: [{name: choose, strategy: least-load, type: load-balance,",
            "proxy-groups: [{name: choose, type: load-balance, strategy: least-load, strategy: round-robin, proxies: [DIRECT]}]"
        )
        invalid.forEach { patch ->
            rejects { ConfigGenerator.generateRuntimeConfig(legacy, AppSettings(), overridePatch = patch) }
        }
        val generated = ConfigGenerator.generateRuntimeConfig(legacy, AppSettings(), overridePatch = marker)
        assertEquals(mapOf(CoreCapabilities.SCOPED to 1L), CoreRequirements.forYaml(generated))
    }

    @Test fun `schema one reports reject unknown fields even inside a known entry`() {
        rejects { CoreCapabilities.decode(report.replace("\"meta\"", "\"PRIVATE\":0,\"meta\"").toByteArray()) }
        rejects { CoreCapabilities.decode(report.replace("\"revision\"", "\"other\":\"PRIVATE\",\"revision\"").toByteArray()) }
    }

    @Test fun `bounded subprocess rejects floods no output nonzero and sanitized environment`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("capability-test").toFile()
        try {
            val script = File(dir, "core.sh")
            suspend fun run(body: String, timeout: Long = 300): Result<CoreCapabilities.Report> {
                script.writeText(body)
                return runCatching { CapabilityDiscovery.discover(listOf("/bin/sh", script.path), timeout) }
            }
            assertTrue(run("printf '%s\\n' '$report'").isSuccess)
            assertTrue(run("exit 2").isFailure)
            assertTrue(run("while :; do :; done").isFailure)
            assertTrue(run("while :; do printf '%0100d' 0; done").isFailure)
            assertTrue(run("printf 'PRIVATE' >&2; printf '%s' '$report'").isFailure)
            assertTrue(run("[ -z \"\$HOME\$HTTP_PROXY\$LD_PRELOAD\" ] || exit 9; printf '%s' '$report'").isSuccess)
            val job = launch(Dispatchers.Default) { run("while :; do :; done", 3000) }
            delay(50); job.cancelAndJoin()
            assertTrue(job.isCancelled)
        } finally { dir.deleteRecursively() }
    }
    @Test fun `actual same path same version discovery admits new old parent new without cache`() = runBlocking {
        val directory = System.getenv("MIHOMET_TEST_BINARIES") ?: return@runBlocking
        val output = System.getenv("MIHOMET_TEST_EVIDENCE")?.let(::File)?.apply { mkdirs() }
        val dir = java.nio.file.Files.createTempDirectory("actual-preflight").toFile()
        try {
            val selected = File(dir, "selected")
            val names = listOf("stage7-linux-amd64", "stock-control-linux-amd64", "accepted-stage5-linux-amd64", "stage7-linux-amd64")
            val evidence = mutableListOf<String>()
            for ((index, name) in names.withIndex()) {
                File(directory, name).copyTo(File(dir, "next"), overwrite = true).apply { setExecutable(true) }
                java.nio.file.Files.move(File(dir, "next").toPath(), selected.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                val actual = runCatching {
                    CapabilityDiscovery.discover(listOf(selected.path, "-capabilities")).also { it.require(mapOf(CoreCapabilities.FINITE to 1, CoreCapabilities.SCOPED to 1)) }
                }
                assertEquals(name, index == 0 || index == 3, actual.isSuccess)
                evidence.add("$name: ${if (actual.isSuccess) "admit" else "reject"}")
                // Every old core still admits an ordinary legacy config.
                val config = File(dir, "config.yaml").apply { writeText("profile: {store-selected: false}\ndns: {enable: false}\nrules: ['MATCH,DIRECT']\n") }
                val process = ProcessBuilder(selected.path, "-t", "-d", dir.path, "-f", config.path).redirectErrorStream(true).start()
                val log = process.inputStream.bufferedReader().readText()
                assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(log, 0, process.exitValue())
                output?.resolve("legacy-$index.log")?.writeText(log)
            }
            output?.resolve("selected-replacement.txt")?.writeText(evidence.joinToString("\n"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun `YAML inherited requirements scalar types aliases and duplicates are strict`() {
        val id = CoreCapabilities.SCOPED
        assertEquals(mapOf(id to 1L), CoreRequirements.read("<<: {required-capabilities: [{id: $id, revision: 1}]}"))
        assertTrue(CoreRequirements.read("<<: {required-capabilities: [{id: $id, revision: 1}]}\nrequired-capabilities: []").isEmpty())
        for (entry in listOf("+1", "0x1", "1_0", "4294967296", "true", "null", "1.00")) {
            rejects { CoreRequirements.read("required-capabilities: [{id: $id, revision: $entry}]") }
        }
        rejects { CoreRequirements.read("required-capabilities: [{id: $id, id: $id, revision: 1}]") }
        rejects { CoreRequirements.read("required-capabilities: []\nrequired-capabilities: []") }
        rejects { CoreRequirements.read("private: &key $id\nrequired-capabilities: [{id: *key, revision: 1}]") }
        rejects { CoreRequirements.read("required-capabilities: [" + List(33) { "{id: $id, revision: 1}" }.joinToString() + "]") }
    }

    @Test fun `generic invalid override values and comments do not create capability fields`() {
        val plain = "rules: ['MATCH,DIRECT']"
        for (patch in listOf(
            """# required-capabilities: []
unknown: [""",
            """note: "required-capabilities: []"
unknown: [""",
            """note: 'x, {least-load: []}'
unknown: [""",
            """note: least-load
unknown: [""",
            """note: 'mldsa65-verify'
unknown: ["""
        )) {
            assertFalse(CoreRequirements.containsFeatureFields(patch))
            val actual = ConfigGenerator.generateRuntimeConfig(plain, AppSettings(controllerSecret = "fixed-for-test"), overridePatch = patch)
            val baseline = ConfigGenerator.generateRuntimeConfig(plain, AppSettings(controllerSecret = "fixed-for-test"))
            assertEquals(baseline, actual)
        }
        rejects { ConfigGenerator.generateRuntimeConfig(plain, AppSettings(), overridePatch = "'required-capabilities': [") }
    }

    @Test fun `native group settings follow the same typed contract as the stage seven parser`() {
        val base = """proxies: [{name: node, type: direct}]
proxy-groups: [{name: choice, type: load-balance, strategy: least-load, proxies: [node], fallback: DIRECT, least-load: {observer: {cadence: bounded-burst, url: 'http://127.0.0.1:1/check', interval: 10s, sampling: 1, timeout: 1s}}}]
rules: ['MATCH,choice']"""
        for (invalid in listOf(
            base.replace("proxies: [node]", "proxies: [node, node]"),
            base.replace("observer:", "selector: [node], observer:"),
            base.replace("fallback: DIRECT", "fallback: choice"),
            base.replace("fallback: DIRECT", "fallback: missing"),
            base.replace("fallback: DIRECT", "disable-udp: 'false'"),
            base.replace("fallback: DIRECT", "hidden: 1"),
            base.replace("fallback: DIRECT", "icon: true"),
            base.replace("strategy: least-load", "strategy: least-load, strategy: least-load"),
            base.replace("interval: 10s", "interval: 10s, interval: 10s").replace("least-load", "\"least-\\u006coad\"")
        )) rejects { CoreRequirements.forYaml(invalid) }
    }

    @Test fun `native inline bounded burst derives its own contract and refuses unsupported observer modes`() {
        val yaml = """proxies: [{name: node, type: direct}]
proxy-groups: [{name: choose, type: load-balance, strategy: least-load, proxies: [node], fallback: DIRECT, least-load: {observer: {cadence: bounded-burst, url: 'http://127.0.0.1:1/check', interval: 10s, sampling: 1, timeout: 1s}}}]
rules: ['MATCH,choose']
"""
        assertEquals(setOf(CoreCapabilities.NATIVE), CoreRequirements.forYaml(yaml).keys)
        for (bad in listOf(yaml.replace("bounded-burst", "PRIVATE_MODE"), yaml.replace("10s", "1s"), yaml.replace("sampling: 1", "sampling: 65"))) rejects { CoreRequirements.forYaml(bad) }
    }

}
