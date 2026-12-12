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
