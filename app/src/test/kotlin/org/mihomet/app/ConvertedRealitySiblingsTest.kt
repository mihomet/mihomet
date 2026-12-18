package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.config.*
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation
import org.mihomet.app.ui.screens.profiles.ConversionDiagnostic
import org.mihomet.app.ui.screens.profiles.buildConversionDiagnosticText
import java.io.File
import java.util.Base64

class ConvertedRealitySiblingsTest {
    private val uuid = "11111111-2222-4333-8444-555555555555"
    private fun key(size: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(size) { (it % 251).toByte() })
    private val publicKey = key(32)
    private val proof = key(1952)
    private val invalid = "PRIVATE_PROOF"
    private val blocked = "pool/PRIVATE_NODE"
    private val left = "pool/left"
    private val right = "right"
    private val good = """{"domain":["full:ok.invalid"],"outboundTag":"$right"}"""
    private val bad = """{"domain":["full:closed.invalid"],"outboundTag":"$blocked"}"""
    private val group = """{"network":"tcp","balancerTag":"pick"}"""
    private fun uri(tag: String, port: Int, value: String) =
        "vless://$uuid@127.0.0.1:$port?security=reality&pbk=$publicKey&sid=ab12&pqv=$value&type=tcp#$tag"
    private fun node(tag: String, port: Int, value: String) = """{"tag":"$tag","protocol":"vless",
        "settings":{"vnext":[{"address":"127.0.0.1","port":$port,"users":[{"id":"$uuid","encryption":"none"}]}]},
        "streamSettings":{"network":"tcp","security":"reality","realitySettings":{"publicKey":"$publicKey","shortId":"ab12","mldsa65Verify":$value}}}"""
    private val a = node(left, 1443, "\"$proof\"")
    private val b = node(blocked, 2443, "\"$invalid\"")
    private val c = node(right, 3443, "null")
    private fun source(rules: String = good, pool: String = "", middle: String = b, observer: String = "") =
        """{"outbounds":[$a,$middle,$c],$observer"routing":{"rules":[$rules],"balancers":[$pool]}}"""
    private fun pool(selector: String, strategy: String = "roundRobin", fallback: String = "") =
        """{"tag":"pick","selector":["$selector"],${if (fallback.isEmpty()) "" else "\"fallbackTag\":\"$fallback\","}"strategy":{"type":"$strategy"}}"""
    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun convert(input: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(input)

    private fun checked(input: String, label: String): ConversionOutcome {
        val result = convert(input)
        val report = requireNotNull(result.report)
        val evidence = System.getenv("MIHOMET_TEST_EVIDENCE")?.let(::File)
        evidence?.resolve("siblings-$label.json")?.writeText(report.toJson())
        assertEquals(report.toJson(), 3, report.sourceNodes)
        assertEquals(2, report.importedNodes)
        assertEquals(0, report.duplicateNodes)
        assertEquals(1, report.skippedNodes)
        assertTrue(report.toJson(), ProfileValidation.isValidRuntime(result.yaml, AppSettings()))
        val runtime = ConfigGenerator.generateRuntimeConfig(result.yaml, AppSettings(controllerSecret = "fixture-only"))
        for (yaml in listOf(result.yaml, runtime)) {
            assertFalse(yaml.contains("PRIVATE"))
            val nodes = (parse(yaml)["proxies"] as List<*>).map { it as Map<*, *> }
            assertEquals(listOf(left, right), nodes.map { it["name"] })
            assertEquals(listOf(1443, 3443), nodes.map { it["port"] })
            assertEquals(proof, (nodes.first()["reality-opts"] as Map<*, *>)["mldsa65-verify"])
            assertFalse((nodes.last()["reality-opts"] as Map<*, *>).containsKey("mldsa65-verify"))
            assertEquals(1L, CoreRequirements.forYaml(yaml)[CoreCapabilities.REALITY])
            assertEquals(parse(result.yaml)["rules"], parse(yaml)["rules"])
        }
        val restored = requireNotNull(ConversionReport.fromJson(report.toJson()))
        assertEquals(report, restored)
        val diagnostic = ConversionDiagnostic(restored, sourcePayload = input)
        assertTrue(result.warnings.isNotEmpty())
        assertEquals(result.warnings, diagnostic.safeWarnings)
        for (warning in result.warnings) {
            assertEquals(warning, ConversionWarning.fromStableKey(warning.toStableKey()))
            assertEquals(1, WarningLocalizer.resolve(warning).second.size)
        }
        val export = buildConversionDiagnosticText(diagnostic, "fixture", emptyList(), includeSource = true)
        for (value in listOf("PRIVATE", publicKey, proof, uuid, "127.0.0.1")) assertFalse(export.contains(value))
        evidence?.resolve("siblings-$label.yaml")?.writeText(runtime)
        return result
    }

    private fun parse(yaml: String): Map<String, Any> = ConverterSupport.newYaml().load(yaml)
    private fun ConversionOutcome.members(name: String) = (parse(yaml)["proxy-groups"] as List<*>)
        .map { it as Map<*, *> }.single { it["name"] == name }["proxies"]

    @Test fun `URI and base64 isolate one invalid pqv and preserve the other verification key`() {
        val list = listOf(uri(left, 1443, proof), uri(blocked, 2443, invalid), uri(right, 3443, "")).joinToString("\n")
        val plain = checked(list, "uri")
        assertEquals("uri-list", plain.format)
        assertEquals(listOf(left, right), plain.members("PROXY"))
        assertEquals(ConversionIssue(ConversionIssueCode.INVALID_NODE, "lines[1].pqv"), plain.report!!.issues.single())
        assertEquals(R.string.conv_xray_invalid_node, WarningLocalizer.resolve(plain.warnings.single()).first)
        assertEquals(plain, checked(encode(list), "base64"))
    }

    @Test fun `a bad active verification key is local to one Xray node including malformed typed values`() {
        for ((i, value) in listOf("\"$invalid\"", "true", "[]", "{}", "\" \"").withIndex()) {
            val input = source(middle = node(blocked, 2443, value))
            val result = checked(input, "json-$i")
            val issue = result.report!!.issues.single()
            assertEquals(ConversionIssueCode.INVALID_NODE, issue.code)
            assertTrue(issue.path.contains("outbounds[1]") && issue.path.endsWith("realitySettings.mldsa65Verify"))
            assertEquals(listOf("DOMAIN,ok.invalid,right", "MATCH,PROXY"), parse(result.yaml)["rules"])
            if (i == 0) assertEquals(result, checked(encode(input), "json-base64"))
        }
    }

    @Test fun `an invalid independent XHTTP download proof cannot discard unrelated siblings`() {
        val download = """"network":"xhttp","xhttpSettings":{"mode":"stream-up","extra":{"downloadSettings":{
            "network":"xhttp","address":"127.0.0.1","port":2444,"security":"reality",
            "realitySettings":{"publicKey":"$publicKey","shortId":"ab12","mldsa65Verify":"$invalid"}}}}"""
        val input = source(middle = b.replace("\"$invalid\"", "null").replace("\"network\":\"tcp\"", download))
        val issue = checked(input, "download").report!!.issues.single()
        assertTrue(issue.path.endsWith("downloadSettings.realitySettings.mldsa65Verify"))
    }

    @Test fun `rejected target cannot fall through to a later rule or enter a partially viable pool`() {
        val result = checked(source("$bad,$good,$group", pool("pool/")), "guard")
        assertEquals(listOf("DOMAIN,closed.invalid,REJECT", "DOMAIN,ok.invalid,right", "NETWORK,TCP,pick", "MATCH,PROXY"), parse(result.yaml)["rules"])
        assertEquals(listOf(left), result.members("pick"))
        val report = result.report!!
        assertEquals(3, report.sourceRules)
        assertEquals(2, report.importedRules)
        assertEquals(1, report.skippedRules)
        val warning = result.warnings.single { it.toStableKey() == "xray_loss|BLOCKED_RULE|configs[0].routing.rules[0]" }
        assertEquals(R.string.conv_blocked_rule, WarningLocalizer.resolve(warning).first)
        assertTrue(report.issues.any { it.path.startsWith("configs[0].routing.balancers[0]") })
    }

    @Test fun `mixed protocols keep the rule position when only the rejected outbound required REALITY`() {
        fun http(tag: String, port: Int) =
            """{"tag":"$tag","protocol":"http","settings":{"servers":[{"address":"127.0.0.1","port":$port}]}}"""
        val input = source("$bad,$good,$group", pool("pool/"),
            observer = """"observatory":{"probeURL":"http://127.0.0.1:1/check","probeInterval":"1h"},""")
            .replace(a, http(left, 11443)).replace(c, http(right, 13443))
        for ((label, target) in listOf("blocked" to "REJECT", "control" to right)) {
            val route = if (label == "blocked") bad else bad.replace(blocked, right)
            val outcome = convert(input.replace(bad, route))
            val report = requireNotNull(outcome.report)
            assertEquals(3, report.sourceNodes)
            assertEquals(2, report.importedNodes)
            assertEquals(1, report.skippedNodes)
            assertEquals(if (label == "blocked") 1 else 0, report.skippedRules)
            val runtime = ConfigGenerator.generateRuntimeConfig(outcome.yaml, AppSettings(controllerSecret = "fixture-only"))
            assertTrue(CoreRequirements.forYaml(runtime).isEmpty())
            assertEquals(listOf("DOMAIN,closed.invalid,$target", "DOMAIN,ok.invalid,right", "NETWORK,TCP,pick", "MATCH,PROXY"),
                parse(runtime)["rules"])
            assertEquals(listOf(left), outcome.members("pick"))
            System.getenv("MIHOMET_TEST_EVIDENCE")?.let { dir ->
                File(dir, "siblings-http-$label.yaml").writeText(runtime)
                File(dir, "siblings-http-$label.json").writeText(report.toJson())
            }
        }
    }

    @Test fun `a balancer that loses its only selected member cannot fall through to the main selector`() {
        val result = checked(source("$group,$good", pool(blocked)), "empty-pool")
        assertEquals(listOf("NETWORK,TCP,REJECT", "DOMAIN,ok.invalid,right", "MATCH,PROXY"), parse(result.yaml)["rules"])
        assertEquals(1, result.report!!.skippedRules)
    }

    @Test fun `a finite observer keeps only real surviving identities and the specified fallback`() {
        val input = source(group, pool("pool/", "leastLoad", right),
            observer = """"observatory":{"subjectSelector":["pool/"],"probeURL":"http://127.0.0.1:1/check","probeInterval":"1h"},""")
        val result = checked(input, "native")
        val root = parse(result.yaml)
        val observer = (root["xray-observatories"] as Map<*, *>).values.single() as Map<*, *>
        val entries = (observer["subject-map"] as Map<*, *>)["entries"] as List<*>
        assertEquals(listOf(left, right), entries.map { (it as Map<*, *>)["tag"] })
        assertEquals(1, observer["max-nodes"])
        val pool = (root["proxy-groups"] as List<*>).map { it as Map<*, *> }.single { it["name"] == "pick" }
        assertEquals(right, pool["fallback"])
        assertEquals(listOf("NETWORK,TCP,pick", "MATCH,PROXY"), root["rules"])
        assertEquals(setOf(CoreCapabilities.REALITY, CoreCapabilities.FINITE, CoreCapabilities.SCOPED), CoreRequirements.forYaml(result.yaml).keys)
    }

    @Test fun `a wide selector does not report a lost member outside the observatory scope`() {
        val input = source(group, pool("pool/", "leastLoad", right),
            observer = """"observatory":{"subjectSelector":["$left"],"probeInterval":"1h"},""")
        val result = checked(input, "observer-scope")
        assertEquals(ConversionIssueCode.INVALID_NODE, result.report!!.issues.single().code)
        assertEquals(listOf("NETWORK,TCP,pick", "MATCH,PROXY"), parse(result.yaml)["rules"])
    }

    @Test fun `a rule with two target fields cannot route past the rejected one`() {
        val ambiguous = bad.replace("{", """{"balancerTag":"pick",""")
        val result = convert(source(ambiguous, pool("pool/")))
        assertTrue(result.yaml.isEmpty())
        assertFalse(result.report!!.toJson().contains("PRIVATE"))
    }

    @Test fun `a lost dialer target cannot turn a dependent rule into a catch-all bypass`() {
        val chained = node("chained", 4443, "null").dropLast(1) + """, "proxySettings":{"tag":"$blocked"}}"""
        val input = source(bad.replace(blocked, "chained") + "," + good).replace("$b,", "$b,$chained,")
        val outcome = convert(input)
        assertEquals(4, outcome.report!!.sourceNodes)
        assertEquals(2, outcome.report.importedNodes)
        assertEquals(listOf("DOMAIN,closed.invalid,REJECT", "DOMAIN,ok.invalid,right", "MATCH,PROXY"), parse(outcome.yaml)["rules"])
        assertTrue(ProfileValidation.isValidRuntime(outcome.yaml, AppSettings()))
    }

    @Test fun `an unrepresentable blocked rule or lost native fallback refuses the profile with the source counts`() {
        val unsupported = bad.replace("{", """{"inboundTag":["PRIVATE_IN"],""")
        val observer = """"observatory":{"subjectSelector":["pool/"],"probeInterval":"1h"},"""
        for (input in listOf(source(unsupported), source(group, pool("pool/", "leastLoad", blocked), observer = observer))) {
            val outcome = convert(input)
            assertEquals("", outcome.yaml)
            val report = requireNotNull(outcome.report)
            assertEquals(3, report.sourceNodes)
            assertEquals(0, report.importedNodes)
            assertEquals(1, report.sourceRules)
            assertEquals(0, report.importedRules)
            assertTrue(report.issues.any { it.code == ConversionIssueCode.INVALID_NODE })
            assertTrue(report.issues.any { it.code == ConversionIssueCode.NATIVE_CONTRACT_REJECTED })
            assertFalse(report.toJson().contains("PRIVATE"))
        }
    }

    @Test fun `invalid proof never poisons a same-tag sibling in a separate source scope`() {
        val isolated = """[{"outbounds":[$b]}, {"outbounds":[$a,$c],"routing":{"rules":[$good]}}]"""
            .replaceFirst(blocked, right)
        val outcome = checked(isolated, "scopes")
        assertEquals(listOf("DOMAIN,ok.invalid,right", "MATCH,PROXY"), parse(outcome.yaml)["rules"])
        assertEquals(1, outcome.report!!.importedRules)
    }

    @Test fun `a valid fallback is used only when explicitly selected and the loss remains visible`() {
        val result = checked(source(group, pool(blocked, fallback = right)), "fallback")
        assertEquals(listOf(right), result.members("pick"))
        assertEquals(listOf("NETWORK,TCP,pick", "MATCH,PROXY"), parse(result.yaml)["rules"])
        assertTrue(result.report!!.issues.any { it.path.endsWith(".selector") })
    }

    @Test fun `removing the only active proof does not make compatible siblings require a new core`() {
        val outcome = convert(source().replace(proof, ""))
        assertEquals(2, outcome.report!!.importedNodes)
        assertTrue(CoreRequirements.forYaml(ConfigGenerator.generateRuntimeConfig(outcome.yaml, AppSettings())).isEmpty())
        val duplicate = source().replace("\"$invalid\"", "\"$invalid\",\"mldsa65Verify\":\"\"")
        assertTrue(convert(duplicate).yaml.isEmpty())
        assertTrue(convert(source().replace(blocked, right)).yaml.isEmpty())
    }
}
