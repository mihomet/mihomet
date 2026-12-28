package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.security.MessageDigest

/** Reviewed exact snapshots pin every node field, group/reference and source-rule accounting. */
class PanelExactExpectationsTest {
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun canonical(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Map<*, *> -> JsonObject(value.entries.sortedBy { it.key.toString() }.associate { it.key.toString() to canonical(it.value) })
        is List<*> -> JsonArray(value.map(::canonical))
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    @Test fun `all captured panels match reviewed exact expectations`() {
        val directory = File("src/test/resources/panels")
        val snapshots = linkedMapOf<String, JsonElement>()
        directory.walkTopDown().filter { it.isFile && it.name.startsWith("subscription") && !it.name.endsWith(".info.json") && it.length() > 0 }.sortedBy { it.path }.forEach { file ->
            val source = file.readText()
            val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            val report = requireNotNull(result.report) { "Missing report: ${file.name}" }
            val parsed = Yaml().load<Map<String, Any>>(result.yaml)
            assertTrue(file.path, ProfileValidation.isValid(result.yaml))
            val nodes = (parsed["proxies"] as? List<*>).orEmpty()
            if (report.format == "xray") {
                assertEquals(file.path, report.importedNodes + report.duplicateNodes, nodes.size)
            } else {
                assertEquals(file.path, report.importedNodes, nodes.size)
            }
            assertEquals(report.sourceNodes, report.importedNodes + report.duplicateNodes + report.skippedNodes)
            assertTrue(file.path, report.sourceRules >= report.importedRules)
            snapshots[file.relativeTo(directory).invariantSeparatorsPath] = buildJsonObject {
                put("sourceSha256", hash(source))
                put("nodesSha256", hash(canonical(parsed["proxies"]).toString()))
                put("groupsSha256", hash(canonical(parsed["proxy-groups"]).toString()))
                put("rulesSha256", hash(canonical(parsed["rules"]).toString()))
                put("report", Json.parseToJsonElement(report.toJson()))
            }
        }
        assertEquals(33, snapshots.size)
        val actual = JsonObject(snapshots)
        val output = File("build/reports/panel-expectations.actual.json").apply { parentFile.mkdirs() }
        output.writeText(Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), actual))
        val expected = File(directory, "expectations.json")
        assertTrue("Review $output and commit expectations.json", expected.isFile)
        val baseline = Json.parseToJsonElement(expected.readText()).jsonObject
        val reviewed = baseline.toMutableMap()
        fun overlay(name: String) {
            reviewed.putAll(Json.parseToJsonElement(File(directory, name).readText()).jsonObject)
        }
        if (BuildConfig.REALITY_SPIDER_PATH) overlay("expectations-spider-path.json")
        if (BuildConfig.XRAY_ROUTING_IPS) overlay("expectations-routing-ips.json")
        if (BuildConfig.LOCAL_AUTH) overlay("expectations-local-auth.json")
        if (BuildConfig.XRAY_BITTORRENT) {
            val name = "remnawave/subscription.xray.json"
            val original = reviewed.getValue(name).jsonObject
            val report = requireNotNull(ConversionReport.fromJson(original.getValue("report").toString()))
            val protocol = ConversionIssue(ConversionIssueCode.UNSUPPORTED_RULE, "configs[0].routing.rules[0].protocol")
            assertTrue(protocol in report.issues)
            val rules = listOf("XRAY-PROTOCOL,bittorrent,DIRECT", "MATCH,PROXY")
            reviewed[name] = JsonObject(original + mapOf(
                "rulesSha256" to JsonPrimitive(hash(canonical(rules).toString())),
                "report" to Json.parseToJsonElement(report.copy(importedRules = 1, issues = report.issues - protocol).toJson())
            ))
        }
        assertEquals(JsonObject(reviewed), actual)
    }
}
