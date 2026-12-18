package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.ui.screens.profiles.anonymizeDiagnosticSource

/** Project-authored redaction regressions; no production subscription data. */
class DiagnosticSourceSemanticsTest {
    @Test fun `unknown subtrees never promote familiar numeric or enum keys into public schema`() {
        val source = """{"outbounds":[{"tag":"private-node","protocol":"vless"}],"privateMetadata":{"value":9876543210123,"nested":{"expected":9876543210123,"v":9876543210123,"version":"9876543210123","enabled":true,"protocol":"vless","tag":"private-tag"}}}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(output.contains("9876543210123"))
        assertFalse(output.contains("privateMetadata"))
        assertFalse(output.contains("private-tag"))
        val root = Json.parseToJsonElement(output).jsonObject
        val metadata = root.entries.single { it.key != "outbounds" }.value.jsonObject
        assertTrue(metadata.values.filterIsInstance<JsonPrimitive>().all { it.content == "[redacted]" })
        assertEquals("vless", root["outbounds"]!!.jsonArray.single().jsonObject["protocol"]!!.jsonPrimitive.content)
    }

    @Test fun `familiar numeric fields in VLESS settings stay private outside their schema paths`() {
        val canary = "9876543210123"
        val source = """{"outbounds":[{"tag":"fixture-leaf","protocol":"vless","settings":{"id":"11111111-2222-4333-8444-555555555555","value":$canary,"expected":$canary,"version":"$canary","mtu":$canary,"interval":$canary,"v":$canary,"costs":[{"match":"fixture-leaf","value":$canary}]},"streamSettings":{"wsSettings":{"headers":{"version":"$canary","value":$canary,"type":"vless"}}}}]}"""
        val output = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse("A familiar key in the wrong context leaked its value", output.contains(canary))
        val outbound = Json.parseToJsonElement(output).jsonObject["outbounds"]!!.jsonArray.single().jsonObject
        val settings = outbound["settings"]!!.jsonObject
        for (key in listOf("value", "expected", "version", "mtu", "interval", "v")) {
            assertEquals(key, "[redacted]", settings[key]!!.jsonPrimitive.content)
        }
        assertFalse("Misplaced costs must not generate public numeric metadata", settings.containsKey("_mihometDiagnosticCosts"))
        val headers = outbound["streamSettings"]!!.jsonObject["wsSettings"]!!.jsonObject["headers"]!!.jsonObject
        assertTrue(headers.values.all { it.jsonPrimitive.content == "[redacted]" })
        assertEquals("vless", outbound["protocol"]!!.jsonPrimitive.content)
    }

    @Test fun `public numbers keep their meaning in actual strategy WireGuard and group contexts`() {
        val source = """{"outbounds":[{"tag":"private-wg","protocol":"wireguard","settings":{"mtu":1420}}],"routing":{"balancers":[{"strategy":{"type":"leastLoad","settings":{"expected":2,"maxRTT":1500,"tolerance":0.25,"costs":[{"match":"private-wg","value":2.5}]}}}]},"proxies":[{"name":"private-snell","type":"snell","version":"3"},{"name":"private-wg","type":"wireguard","mtu":1280}],"proxy-groups":[{"name":"private-group","type":"url-test","interval":45,"tolerance":50}]}"""
        val root = Json.parseToJsonElement(requireNotNull(anonymizeDiagnosticSource(source))).jsonObject
        val strategy = settings(root)
        assertEquals(2, strategy["expected"]!!.jsonPrimitive.int)
        assertEquals(1500, strategy["maxRTT"]!!.jsonPrimitive.int)
        assertEquals(0.25, strategy["tolerance"]!!.jsonPrimitive.double, 0.0)
        assertEquals(2.5, strategy["costs"]!!.jsonArray.single().jsonObject["value"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1420, root["outbounds"]!!.jsonArray.single().jsonObject["settings"]!!.jsonObject["mtu"]!!.jsonPrimitive.int)
        assertEquals("3", root["proxies"]!!.jsonArray[0].jsonObject["version"]!!.jsonPrimitive.content)
        assertEquals(1280, root["proxies"]!!.jsonArray[1].jsonObject["mtu"]!!.jsonPrimitive.int)
        val group = root["proxy-groups"]!!.jsonArray.single().jsonObject
        assertEquals(45, group["interval"]!!.jsonPrimitive.int)
        assertEquals(50, group["tolerance"]!!.jsonPrimitive.int)
    }

    @Test fun `Xray user and client array entries keep public schema keys`() {
        for (container in listOf("users", "clients")) {
            val source = """{"outbounds":[{"tag":"private-node","protocol":"vless","settings":{"vnext":[{"address":"private.example","port":443,"$container":[{"id":"11111111-2222-4333-8444-555555555555","flow":"xtls-rprx-vision","encryption":"none","private-field":89123456789}]}]}}]}"""
            val output = requireNotNull(anonymizeDiagnosticSource(source))
            val entry = Json.parseToJsonElement(output).jsonObject["outbounds"]!!.jsonArray.single()
                .jsonObject["settings"]!!.jsonObject["vnext"]!!.jsonArray.single()
                .jsonObject[container]!!.jsonArray.single().jsonObject
            assertTrue(entry.keys.containsAll(listOf("id", "flow", "encryption")))
            assertEquals("xtls-rprx-vision", entry["flow"]!!.jsonPrimitive.content)
            assertEquals("none", entry["encryption"]!!.jsonPrimitive.content)
            listOf("11111111-2222-4333-8444-555555555555", "private-field", "89123456789", "private.example").forEach {
                assertFalse(output.contains(it))
            }
        }
    }

    @Test fun `undefined references never resolve to a defined tag regardless of traversal order`() {
        val references = """"routing":{"rules":[{"outboundTag":"undefined-private"},{"outboundTag":"defined-private"},{"outboundTag":"undefined-other"},{"outboundTag":"undefined-private"}]}"""
        val definitions = """"outbounds":[{"tag":"defined-private","protocol":"vless"},{"tag":"second-private","protocol":"vless"}]"""
        for (source in listOf("{$references,$definitions}", "{$definitions,$references}")) {
            val root = Json.parseToJsonElement(requireNotNull(anonymizeDiagnosticSource(source))).jsonObject
            val tags = root["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
            val refs = root["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject["outboundTag"]!!.jsonPrimitive.content }
            assertEquals(2, tags.distinct().size)
            assertEquals(tags[0], refs[1])
            assertFalse(tags.contains(refs[0]))
            assertFalse(tags.contains(refs[2]))
            assertNotEquals(refs[0], refs[2])
            assertEquals(refs[0], refs[3])
        }
    }

    @Test fun `automatic cost metadata retains effective first match weights including fractions and zero`() {
        val tags = listOf("private-pool-12", "private-pool-2.75", "private-pool-0", "private-pool-word",
            "other-12", "private-node-99", "nomatch", "fraction-3.625", "implicit-8")
        val costs = """[
            {"match":"pool-12","regexp":false,"value":0},
            {"match":"pool-(?:[0-9]+(?:\\.[0-9]+)?|word)","regexp":true,"value":0},
            {"match":"private-node","regexp":false,"value":4.5},
            {"match":"12","regexp":false,"value":8},
            {"match":"fraction-[0-9]+\\.[0-9]+","regexp":true,"value":-1},
            {"match":"implicit-8","regexp":false},
            {"match":"","value":77},
            {"match":"$","regexp":true,"value":42}
        ]"""
        val root = redactCosts(tags, costs)
        val settings = settings(root)
        val metadata = settings["_mihometDiagnosticCosts"]!!.jsonObject
        assertEquals("AUTOMATIC_COST_TEXT_REDACTED", metadata["limitation"]!!.jsonPrimitive.content)
        val weights = metadata["effectiveWeights"]!!.jsonArray.map { it.jsonObject }
        assertEquals(root["outbounds"]!!.jsonArray.map { it.jsonObject["tag"] }, weights.map { it["tag"] })
        assertEquals(listOf(12.0, 2.75, 0.0, 1.0, 8.0, 4.5, 1.0, 3.625, 8.0),
            weights.map { it["weight"]!!.jsonPrimitive.double })
        assertEquals(listOf(0, 1, 1, 1, 3, 2, null, 4, 5),
            weights.map { (it["ruleIndex"] as? JsonPrimitive)?.intOrNull })
        assertFalse(root.toString().contains("private-pool"))
        assertFalse(root.toString().contains("fraction-3.625"))
    }

    @Test fun `literal and regexp auto costs expose original effective values instead of renamed ordinals`() {
        for (regexp in listOf(false, true)) {
            val root = redactCosts(listOf("private-12", "private-0", "private-2.5", "private-word"),
                if (regexp) """[{"match":"[0-9]+(?:\\.[0-9]+)?","regexp":true,"value":0}]"""
                else """[{"match":"12","regexp":false,"value":0}]""")
            val weights = settings(root)["_mihometDiagnosticCosts"]!!.jsonObject["effectiveWeights"]!!.jsonArray
                .map { it.jsonObject["weight"]!!.jsonPrimitive.double }
            assertEquals(if (regexp) listOf(12.0, 0.0, 2.5, 1.0) else listOf(12.0, 1.0, 1.0, 1.0), weights)
        }
        val explicit = redactCosts(listOf("private-12"), """[{"match":"12","value":2.5}]""")
        assertFalse(settings(explicit).containsKey("_mihometDiagnosticCosts"))
    }

    private fun redactCosts(tags: List<String>, costs: String): JsonObject {
        val outbounds = JsonArray(tags.map { buildJsonObject { put("tag", it); put("protocol", "vless") } })
        val source = """{"outbounds":$outbounds,"routing":{"balancers":[{"selector":["private-"],"strategy":{"type":"leastLoad","settings":{"costs":$costs}}}]}}"""
        return Json.parseToJsonElement(requireNotNull(anonymizeDiagnosticSource(source))).jsonObject
    }

    private fun settings(root: JsonObject): JsonObject = root["routing"]!!.jsonObject["balancers"]!!.jsonArray.single()
        .jsonObject["strategy"]!!.jsonObject["settings"]!!.jsonObject
}
