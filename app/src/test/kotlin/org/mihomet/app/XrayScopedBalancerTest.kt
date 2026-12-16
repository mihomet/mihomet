package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.data.subs.ProfileValidation
import java.io.File

class XrayScopedBalancerTest {
    private fun node(tag: String, host: String = "127.0.0.1") = """{"tag":"$tag","protocol":"socks","settings":{"servers":[{"address":"$host","port":12345}]}}"""
    private fun source(observer: String = """"observatory":{"subjectSelector":["logical/"],"probeInterval":"1h"}""",
        extra: String = "", nodes: String = node("logical/z x0") + "," + node("logical/a x9") + "," + node("other/fallback"),
        settings: String = """{"expected":1,"costs":[{"match":"x[0-9]+","regexp":true,"value":0}],"baselines":["2s","1s"],"maxRTT":"4s","tolerance":0.25}""") =
        """{"remarks":"Pretty x7","outbounds":[$nodes],$observer,"routing":{"balancers":[{"tag":"choose","selector":["logical/a"],"fallbackTag":"other/fallback","strategy":{"type":"leastLoad","settings":$settings}}$extra],"rules":[{"network":"tcp,udp","balancerTag":"choose"}]}}"""
    private fun map(source: String): Map<String, Any> {
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        assertTrue("must convert: ${outcome.warnings}", outcome.yaml.isNotEmpty())
        assertTrue("whole-profile validator", ProfileValidation.isValid(outcome.yaml))
        assertFalse(outcome.report!!.issues.any { it.code == ConversionIssueCode.BALANCER_APPROXIMATION })
        return ConverterSupport.newYaml().load(outcome.yaml)
    }

    @Test fun `native selector cost and fallback preserve original tags with renamed runtime adapters`() {
        val output = map(source())
        val observer = (output["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        assertEquals(listOf("logical/"), observer["subject-selector"])
        val entries = ((observer["subject-map"] as Map<*, *>)["entries"] as List<Map<*, *>>)
        assertEquals(3, entries.map { it["proxy"] }.distinct().size)
        assertEquals(listOf("logical/z x0", "logical/a x9", "other/fallback"), entries.map { it["tag"] })
        val group = (output["proxy-groups"] as List<Map<*, *>>).first { it["strategy"] == "least-load" }
        assertNull(group["proxies"]); assertNull(group["url"]); assertNull(group["tolerance"])
        assertEquals(entries.last()["proxy"], group["fallback"])
        val least = group["least-load"] as Map<*, *>
        assertEquals(listOf("logical/a"), least["selector"])
        assertEquals(listOf("2000000000ns", "1000000000ns"), least["baselines"])
        assertEquals("x[0-9]+", ((least["costs"] as List<Map<*, *>>).single())["match"])
        assertEquals(setOf(CoreCapabilities.FINITE, CoreCapabilities.SCOPED), CoreRequirements.derive(output).keys)
    }

    @Test fun `scopes observer-only dedup and DIRECT REJECT remain separate identities`() {
        val source = source(nodes = node("logical/z x0") + "," + node("logical/a x9") + "," + """{"tag":"other/fallback","protocol":"freedom"},{"tag":"logical/block","protocol":"blackhole"}""")
        val output = map("[$source,$source]")
        val observers = (output["xray-observatories"] as Map<*, *>).values.map { it as Map<*, *> }
        val subjectMaps = observers.map { it["subject-map"] as Map<*, *> }
        assertEquals(2, subjectMaps.map { it["scope"] }.distinct().size)
        val entries = subjectMaps.flatMap { it["entries"] as List<Map<*, *>> }
        assertEquals(entries.size, entries.map { it["proxy"] }.distinct().size)
        assertFalse(entries.any { it["proxy"] in setOf("DIRECT", "REJECT") })
    }

    @Test fun `shared observer multiple balancers preserve separate prefix selection`() {
        val second = """,{"tag":"choose-2","selector":["logical/"],"fallbackTag":"other/fallback","strategy":{"type":"leastLoad"}}"""
        val output = map(source(extra = second))
        assertEquals(1, (output["xray-observatories"] as Map<*, *>).size)
        val groups = (output["proxy-groups"] as List<Map<*, *>>).filter { it["strategy"] == "least-load" }
        assertEquals(2, groups.size)
        assertEquals(1, groups.map { (it["least-load"] as Map<*, *>)["observatory"] }.distinct().size)
    }

    @Test fun `least load settings match Xray defaults and normalization`() {
        val output = map(source(settings = """{"expected":-2,"baselines":["0","-2s","1s"],"maxRTT":"-1s","tolerance":1.25}"""))
        val group = (output["proxy-groups"] as List<Map<*, *>>).first { it["strategy"] == "least-load" }
        val least = group["least-load"] as Map<*, *>
        assertEquals(0, least["expected"])
        assertEquals(listOf("1000000000ns"), least["baselines"])
        assertEquals("0ns", least["max-rtt"])
        assertEquals(1f, (least["failure-ratio"] as Number).toFloat())

        val defaults = map(source(settings = "{}"))
        val defaultGroup = (defaults["proxy-groups"] as List<Map<*, *>>).first { it["strategy"] == "least-load" }
        val defaultLeast = defaultGroup["least-load"] as Map<*, *>
        assertEquals(0, defaultLeast["expected"])
        assertEquals("0ns", defaultLeast["max-rtt"])
        assertEquals(0f, (defaultLeast["failure-ratio"] as Number).toFloat())
    }

    @Test fun `basic burst normalization uses source defaults and exact finite bounds`() {
        val burst = """"burstObservatory":{"subjectSelector":["logical/"],"pingConfig":{"interval":"1s","sampling":0,"timeout":"0","httpMethod":"GET"}}"""
        val output = map(source(observer = burst))
        val observer = (output["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        val ping = observer["ping-config"] as Map<*, *>
        assertEquals("10000000000ns", ping["interval"]); assertEquals(10, ping["sampling"])
        assertEquals("5000000000ns", ping["timeout"]); assertEquals("GET", ping["http-method"])
        val basic = map(source(observer = """"observatory":{"subjectSelector":["logical/"],"probeInterval":"0"}"""))
        assertEquals("10000000000ns", ((basic["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>)["probe-interval"])
    }

    @Test fun `malformed conflicting expanded absent fallback and budget requests refuse full native profile`() {
        val bad = listOf(
            source(observer = """"observatory":null"""), source(observer = """"observatory":{"subjectSelector":[]}"""),
            source(observer = """"observatory":{"subjectSelector":["logical/"]},"burstObservatory":{}"""),
            source(observer = """"observatory":{"subjectSelector":["logical/"],"probeInterval":"2h"}"""),
            source(observer = """"burstObservatory":{"subjectSelector":["logical/"],"pingConfig":{"connectivity":"https://PRIVATE.example"}}"""),
            source(observer = """"burstObservatory":{"subjectSelector":["logical/"],"pingConfig":{"sampling":65}}"""),
            source().replace("\"fallbackTag\":\"other/fallback\",", ""),
            source().replace("\"fallbackTag\":\"other/fallback\"", "\"fallbackTag\":\"logical/a x9\""),
            source().replace("\"port\":12345", "\"port\":12345,\"users\":[{\"user\":\"a\",\"pass\":\"x\"},{\"user\":\"b\",\"pass\":\"y\"}]"),
            source(settings = """{"costs":null}"""))
        bad.forEach { input ->
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
            assertTrue("must refuse $input", outcome.yaml.isEmpty())
            assertFalse(outcome.report?.toJson().orEmpty().contains("PRIVATE"))
        }
    }

    @Test fun `actual stage7 admission receives generated converter config`() {
        val executable = System.getenv("MIHOMET_TEST_CORE") ?: return
        val dir = java.nio.file.Files.createTempDirectory("scoped-generated").toFile()
        try {
            val output = map(source(observer = """"observatory":{"subjectSelector":["logical/"],"probeURL":"http://127.0.0.1:1/check","probeInterval":"1h"}"""))
            val yaml = MihomoYamlEmitter.emit(output + mapOf("dns" to mapOf("enable" to false), "profile" to mapOf("store-selected" to false)))
            val config = File(dir, "config.yaml").apply { writeText(yaml) }
            val log = validateCore(executable, dir, config)
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let { path -> File(path).mkdirs(); File(path, "generated-stage7.yaml").writeText(yaml); File(path, "generated-stage7.log").writeText(log) }
        } finally { dir.deleteRecursively() }
    }
    @Test fun `controls Unicode long tags renamed remarks and chained fallback survive scoped map`() {
        val original = "logical/z x0,\u0001東京" + "λ".repeat(200)
        val tagJson = kotlinx.serialization.json.JsonPrimitive(original).toString()
        val input = source().replace("\"logical/z x0\"", tagJson)
        val output = map(input)
        val observer = (output["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        val entries = (observer["subject-map"] as Map<*, *>)["entries"] as List<Map<*, *>>
        assertEquals(original, entries.first()["tag"])
        val emitted = MihomoYamlEmitter.emit(output)
        assertFalse("logical tag must remain a string rather than YAML binary", emitted.contains("!!binary"))
        val runtimeYaml = ConfigGenerator.generateRuntimeConfig(emitted, org.mihomet.app.data.preferences.AppSettings())
        assertEquals(setOf(CoreCapabilities.FINITE, CoreCapabilities.SCOPED), CoreRequirements.forYaml(runtimeYaml).keys)
        val runtime = entries.first()["proxy"].toString()
        assertFalse(runtime.contains('\u0001'))
        assertTrue(runtime.toByteArray().size <= 256)
        val single = source(nodes = node("logical/a x9") + "," + """{"tag":"other/fallback","protocol":"freedom"}""")
        val singleOutput = map(single)
        val proxies = singleOutput["proxies"] as List<Map<*, *>>
        assertTrue(proxies.any { it["name"] == "Pretty x7" })
        val obs = (singleOutput["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        val e = (obs["subject-map"] as Map<*, *>)["entries"] as List<Map<*, *>>
        assertEquals("logical/a x9", e.first()["tag"])
        assertEquals("Pretty x7", e.first()["proxy"])
    }

    @Test fun `native JSON rejects duplicate or escaped duplicate fields before values can be discarded`() {
        for (input in listOf(
            source().replace("\"expected\":1", "\"expected\":1,\"expected\":2"),
            source().replace("\"probeInterval\":\"1h\"", "\"probeInterval\":\"1h\",\"probeInterval\":\"10s\""),
            source().replace("\"probeInterval\":\"1h\"", "\"probeInterval\":\"1h\",\"probeInter\\u0076al\":\"10s\""))) {
            val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)
            assertTrue(outcome.yaml.isEmpty())
        }
    }

    @Test fun `finite source bounds permit more than discovery token budget and aggregate observers refuse overflow`() {
        val nodes = (0 until 160).joinToString(",") { node("logical/$it x$it") } + "," + node("other/fallback")
        val input = source(nodes = nodes)
        assertEquals(161, (map(input)["proxies"] as List<*>).size)
        assertEquals(4, (map("[" + List(4) { source() }.joinToString(",") + "]")["xray-observatories"] as Map<*, *>).size)
        assertTrue(UniversalConfigConverter.convertToMihomoYamlWithOutcome("[" + List(5) { source() }.joinToString(",") + "]").yaml.isEmpty())
        val burst = source(nodes = nodes, observer = "\"burstObservatory\":{\"subjectSelector\":[\"logical/\"],\"pingConfig\":{\"interval\":\"10s\",\"sampling\":64,\"timeout\":\"5m\"}}")
        assertTrue(UniversalConfigConverter.convertToMihomoYamlWithOutcome("[$burst,$burst]").yaml.isEmpty())
    }

    @Test fun `ordered substring regex auto zero costs and fallback dialer use logical identity`() {
        val settings = """{"costs":[{"match":"x","value":0},{"match":"x[0-9]+","regexp":true,"value":0},{"match":"logical/","value":2.5}]}"""
        val chained = source(settings = settings).replace("\"tag\":\"other/fallback\",", "\"tag\":\"other/fallback\",\"proxySettings\":{\"tag\":\"logical/z x0\"},")
        val result = map(chained)
        val proxies = result["proxies"] as List<Map<*, *>>
        val group = (result["proxy-groups"] as List<Map<*, *>>).first { it["strategy"] == "least-load" }
        val fallback = proxies.single { it["name"] == group["fallback"] }
        assertEquals("logical/z x0", fallback["dialer-proxy"])
        val costs = (group["least-load"] as Map<*, *>)["costs"] as List<Map<*, *>>
        assertEquals(listOf("x", "x[0-9]+", "logical/"), costs.map { it["match"] })
        assertEquals(listOf(false, true, false), costs.map { it["regexp"] })
        assertEquals(listOf(0.0, 0.0, 2.5), costs.map { (it["value"] as Number).toDouble() })
        val cycle = chained.replace("\"tag\":\"logical/z x0\",", "\"tag\":\"logical/z x0\",\"proxySettings\":{\"tag\":\"other/fallback\"},")
        assertTrue(UniversalConfigConverter.convertToMihomoYamlWithOutcome(cycle).yaml.isEmpty())
    }

    @Test fun `fixture same logical tags with distinct scope credentials preserves four balancers and exact leaves`() {
        val input = requireNotNull(javaClass.classLoader!!.getResource("core-preflight/scoped-multiple.json")).readText()
        val output = map(input)
        val observers = output["xray-observatories"] as Map<*, *>
        assertEquals(2, observers.size)
        assertEquals(4, (output["proxy-groups"] as List<Map<*, *>>).count { it["strategy"] == "least-load" })
        val nodes = output["proxies"] as List<Map<*, *>>
        assertEquals(6, nodes.size)
        assertEquals(setOf("synthetic-one", "synthetic-two"), nodes.mapNotNull { it["username"] }.toSet())
        assertEquals(nodes.size, nodes.map { it["name"] }.distinct().size)
        val executable = System.getenv("MIHOMET_TEST_CORE") ?: return
        val dir = java.nio.file.Files.createTempDirectory("scoped-multiple").toFile()
        try {
            val yaml = MihomoYamlEmitter.emit(output + mapOf("dns" to mapOf("enable" to false), "profile" to mapOf("store-selected" to false)))
            val config = File(dir, "config.yaml").apply { writeText(yaml) }
            val log = validateCore(executable, dir, config)
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let { path -> File(path, "multiple-generated.yaml").writeText(yaml); File(path, "multiple-generated.log").writeText(log) }
        } finally { dir.deleteRecursively() }
    }

    private fun validateCore(executable: String, directory: File, config: File): String {
        val output = File(directory, "validation.log")
        val process = ProcessBuilder(executable, "-t", "-d", directory.path, "-f", config.path)
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            val log = output.readText()
            assertEquals(log, 0, process.exitValue())
            return log
        } finally {
            if (process.isAlive) process.destroyForcibly()
            assertTrue(process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS))
        }
    }
}
