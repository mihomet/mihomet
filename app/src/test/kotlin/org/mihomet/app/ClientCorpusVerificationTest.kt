package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.security.MessageDigest

/** Existing provenance-bearing corpora plus explicitly synthetic name-collision regressions. */
class ClientCorpusVerificationTest {
    @Test fun `converted and runtime corpus keeps valid graphs and exports a native validation inventory`() {
        val inputs = linkedMapOf<String, String>()
        val resources = File("src/test/resources")
        resources.resolve("panels").walkTopDown().filter {
            it.isFile && it.name.startsWith("subscription") && !it.name.endsWith(".info.json") && it.length() > 0
        }.sortedBy { it.path }.forEach { inputs[it.relativeTo(resources).invariantSeparatorsPath] = it.readText() }
        assertEquals(33, inputs.size)
        for ((folder, extension) in listOf("exporters" to "txt", "wireguard" to "conf", "xray-public" to "jsonc")) {
            resources.resolve(folder).listFiles().orEmpty().filter { it.extension == extension }.sortedBy { it.name }
                .forEach { inputs[it.relativeTo(resources).invariantSeparatorsPath] = it.readText() }
        }
        inputs["synthetic/AUTO-node-PROXY-node"] = """
            proxies:
            - {name: AUTO, type: socks5, server: 127.0.0.1, port: 1080}
            - {name: PROXY, type: socks5, server: 127.0.0.1, port: 1081}
            rules: ['MATCH,AUTO']
        """.trimIndent()
        inputs["synthetic/panel-PROXY-default"] = """
            proxies:
            - {name: one, type: socks5, server: 127.0.0.1, port: 1080}
            - {name: two, type: socks5, server: 127.0.0.1, port: 1081}
            proxy-groups:
            - {name: PROXY, type: select, proxies: [two, one]}
            rules: ['MATCH,PROXY']
        """.trimIndent()
        val directory = File("build/reports/client-quality/native-configs").apply { mkdirs() }
        val inventory = mutableListOf<JsonElement>()
        var rejected = 0
        inputs.forEach { (name, source) ->
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            val report = requireNotNull(outcome.report)
            assertEquals(name, report.sourceNodes, report.importedNodes + report.duplicateNodes + report.skippedNodes)
            if (name == "xray-public/vless-kcp-unsupported.jsonc") {
                assertTrue(name, outcome.yaml.isBlank())
                assertEquals(1, report.skippedNodes)
                rejected++
            } else {
                assertTrue("$name produced no compatible content", outcome.yaml.isNotBlank())
                val runtime = ConfigGenerator.generateRuntimeConfig(outcome.yaml, AppSettings(controllerSecret = "fixture-only-controller"))
                for ((kind, yaml) in listOf("converted" to outcome.yaml, "runtime" to runtime)) {
                    assertTrue("$name $kind graph is invalid", ProfileValidation.isValid(yaml))
                    val output = directory.resolve("case-${inventory.size}.yaml").apply { writeText(yaml) }
                    inventory += buildJsonObject {
                        put("name", name); put("kind", kind); put("file", output.name)
                        put("sha256", MessageDigest.getInstance("SHA-256").digest(yaml.toByteArray()).joinToString("") { "%02x".format(it) })
                    }
                }
                val root = Yaml().load<Map<String, Any>>(runtime)
                assertEquals(false, root["allow-lan"])
                assertEquals("127.0.0.1", root["bind-address"])
            }
        }
        assertEquals(1, rejected)
        assertEquals((inputs.size - rejected) * 2, inventory.size)
        directory.resolve("inventory.json").writeText(Json.encodeToString(JsonElement.serializer(), JsonArray(inventory)))
    }
}
