package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.subs.ProfileValidation

class XraySelectorVisibilityTest {
    private val source = requireNotNull(javaClass.classLoader!!.getResource("core-preflight/selector-visibility.json")).readText()

    @Test fun `wide balancer selector does not hide a manual node outside observer membership`() {
        val output = convert(source)
        val aliases = aliases(output)
        val main = mainMembers(output)
        assertTrue("unobserved manual leaf must remain selectable: $main", aliases.getValue("shared/manual") in main)
        assertFalse("the actual balanced leaf must be hidden", aliases.getValue("shared/observed") in main)
        assertFallback(output, aliases.getValue("outside/fallback"))
    }

    @Test fun `wide observer selector leaves observer-only node visible for narrower balancer`() {
        val root = Json.parseToJsonElement(source).jsonObject.toMutableMap()
        root["observatory"] = JsonObject(root.getValue("observatory").jsonObject + ("subjectSelector" to JsonArray(listOf(JsonPrimitive("shared/")))))
        val routing = root.getValue("routing").jsonObject
        val balancer = routing.getValue("balancers").jsonArray.single().jsonObject
        root["routing"] = JsonObject(routing + ("balancers" to JsonArray(listOf(JsonObject(balancer +
            ("selector" to JsonArray(listOf(JsonPrimitive("shared/observed")))))))))
        val output = convert(JsonObject(root).toString())
        val aliases = aliases(output)
        assertTrue(aliases.getValue("shared/manual") in mainMembers(output))
        assertFalse(aliases.getValue("shared/observed") in mainMembers(output))
        assertFallback(output, aliases.getValue("outside/fallback"))
    }

    @Test fun `multiple balancers with overlapping selectors hide only their observed union`() {
        val root = Json.parseToJsonElement(source).jsonObject.toMutableMap()
        val routing = root.getValue("routing").jsonObject
        val balancer = routing.getValue("balancers").jsonArray.single().jsonObject
        root["routing"] = JsonObject(routing + ("balancers" to JsonArray(listOf(balancer,
            JsonObject(balancer + mapOf("tag" to JsonPrimitive("second"), "selector" to JsonArray(listOf(JsonPrimitive("shared/observed")))))))))
        val output = convert(JsonObject(root).toString())
        val aliases = aliases(output)
        assertTrue(aliases.getValue("shared/manual") in mainMembers(output))
        assertFalse(aliases.getValue("shared/observed") in mainMembers(output))
        assertEquals(2, groups(output).count { it["strategy"] == "least-load" })
        assertFallback(output, aliases.getValue("outside/fallback"))
    }

    @Test fun `outbound and balancer references have separate namespaces even for prefixed tags`() {
        val input = source.replace("outside/fallback", "balancer:choose")
            .replace("\"rules\": [", "\"rules\": [{\"ip\":[\"192.0.2.0/24\"],\"outboundTag\":\"balancer:choose\"},")
        val output = convert(input)
        val fallback = aliases(output).getValue("balancer:choose")
        assertFallback(output, fallback)
        val rules = (output["rules"] as List<*>).map(Any?::toString)
        assertTrue(rules.toString(), "IP-CIDR,192.0.2.0/24,$fallback,no-resolve" in rules)
        assertTrue(rules.toString(), rules.any { it.endsWith(",choose") })
    }

    @Test fun `logical tags matching core adapters retain distinct routable aliases`() {
        val input = source.replace("shared/manual", "PASS").replace("outside/fallback", "REJECT-DROP")
            .replace("choose", "PASS-RULE")
        val output = convert(input)
        val aliases = aliases(output)
        assertTrue(aliases.getValue("PASS") in mainMembers(output))
        assertFallback(output, aliases.getValue("REJECT-DROP"))
        val names = aliases.values + groups(output).map { it["name"].toString() }
        assertTrue(names.toString(), names.none { it in setOf("PASS", "REJECT-DROP", "PASS-RULE") })
    }

    @Test fun `native balancers never silently discard malformed siblings or overwrite a tag`() {
        for (other in listOf("null", "{\"tag\":\"choose\",\"strategy\":{\"type\":\"random\"},\"selector\":[\"shared/\"]}")) {
            val input = source.replace("\"balancers\": [", "\"balancers\": [$other,")
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
            assertTrue(outcome.yaml.isBlank())
            assertTrue(requireNotNull(outcome.report).issues.any { it.code == org.mihomet.app.core.config.ConversionIssueCode.NATIVE_CONTRACT_REJECTED })
        }
    }

    @Test fun `stage7 parses scoped aliases with reserved names and conflicting tag namespaces`() = kotlinx.coroutines.runBlocking {
        val core = System.getenv("MIHOMET_TEST_CORE") ?: return@runBlocking
        val directory = java.nio.file.Files.createTempDirectory("scoped-aliases").toFile()
        try {
            val sources = mapOf(
                "namespace" to source.replace("outside/fallback", "balancer:choose"),
                "reserved" to source.replace("shared/manual", "PASS").replace("outside/fallback", "REJECT-DROP")
                    .replace("choose", "PASS-RULE")
            )
            for ((name, input) in sources) {
                val yaml = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input).yaml
                assertTrue(ProfileValidation.isValid(yaml))
                val file = directory.resolve("scoped-$name.yaml")
                file.writeText(yaml + "\ndns: {enable: false}\nprofile: {store-selected: false}\n")
                org.mihomet.app.core.capabilities.CapabilityDiscovery.checkConfig(
                    listOf(core, "-t", "-d", directory.path, "-f", file.path)
                )
                System.getenv("MIHOMET_TEST_EVIDENCE")?.let { file.copyTo(java.io.File(it, file.name), overwrite = true) }
            }
        } finally { directory.deleteRecursively() }
    }

    private fun convert(input: String): Map<String, Any> {
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
        assertTrue("import must succeed: ${outcome.warnings}", outcome.yaml.isNotEmpty())
        assertTrue(ProfileValidation.isValid(outcome.yaml))
        return ConverterSupport.newYaml().load(outcome.yaml)
    }

    private fun aliases(output: Map<String, Any>): Map<String, String> {
        val observer = (output["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        val entries = (observer["subject-map"] as Map<*, *>)["entries"] as List<*>
        return entries.map { it as Map<*, *> }.associate { it["tag"].toString() to it["proxy"].toString() }
    }

    private fun groups(output: Map<String, Any>) = (output["proxy-groups"] as List<*>).map { it as Map<*, *> }
    private fun mainMembers(output: Map<String, Any>) = groups(output).first()["proxies"] as List<*>
    private fun assertFallback(output: Map<String, Any>, expected: String) {
        assertTrue((output["proxies"] as List<*>).any { (it as Map<*, *>)["name"] == expected })
        groups(output).filter { it["strategy"] == "least-load" }.forEach { assertEquals(expected, it["fallback"]) }
    }
}
