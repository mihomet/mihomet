package org.mihomet.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.ui.screens.profiles.anonymizeDiagnosticSource
import org.yaml.snakeyaml.Yaml

class XrayExplicitDefaultsTest {
    private val edge = "configs[0].outbounds[0].settings[0]"
    private val direct = "configs[0].outbounds[1]"
    private val route = "configs[0].routing"
    private val downloadPath = "$edge.streamSettings.xhttpSettings.downloadSettings"
    private val publicKey = "A".repeat(43)

    private fun config(
        stream: String = "", mux: String = "", freedom: String = "", routing: String = "",
        condition: String = """"domain":["full:synthetic.invalid"]""", extra: String = ""
    ) = """{
        "outbounds":[
            {"tag":"edge","protocol":"vless","settings":{"address":"edge.invalid","port":443,
                "id":"11111111-2222-4333-8444-555555555555"},"streamSettings":{$stream}$mux},
            {"tag":"local","protocol":"freedom","settings":{$freedom}}
        ],"routing":{${routing}"rules":[{$condition,"outboundTag":"local"}]}$extra
    }"""

    private fun tls(fields: String = "") = """"security":"tls","tlsSettings":{$fields}"""
    private fun reality(fields: String = "") =
        """"security":"reality","realitySettings":{"publicKey":"$publicKey","serverName":"sni.invalid"$fields}"""
    private fun download(stream: String) = """"network":"xhttp","xhttpSettings":{"downloadSettings":{
        "network":"xhttp","address":"down.invalid","port":443,$stream}}"""
    private fun convert(source: String) = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)

    private fun imported(source: String, expectedProxies: Int = 1): ConversionOutcome {
        val result = convert(source)
        val report = requireNotNull(result.report)
        assertEquals(report.toJson(), listOf(1, 1, 0, 1, 1), listOf(report.sourceNodes, report.importedNodes,
            report.duplicateNodes, report.sourceRules, report.importedRules))
        assertEquals(report.issues.map { ConversionWarning.XrayLoss(it) }, result.warnings)
        assertFalse(report.toJson().contains("PRIVATE"))
        val yaml = Yaml().load<Map<String, Any>>(result.yaml)
        assertEquals(expectedProxies, (yaml["proxies"] as List<*>).size)
        assertEquals(2, (yaml["rules"] as List<*>).size) // explicit rule and fallback
        return result
    }

    private fun sameAsOmitted(baseline: String, explicit: String) {
        val expected = imported(baseline)
        assertTrue(expected.warnings.toString(), expected.warnings.isEmpty())
        assertEquals(expected, imported(explicit))
    }

    private fun losses(source: String, vararg paths: String) {
        val report = requireNotNull(imported(source).report)
        assertEquals(paths.map { ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, it) }.toSet(), report.issues.toSet())
    }

    @Test fun `WebSocket listener flags and disabled heartbeat preserve outbound behavior`() {
        fun ws(option: String) = config(""""network":"ws","wsSettings":{"path":"/socket"$option}""")
        val path = "$edge.streamSettings.wsSettings"
        for (flag in listOf(true, false)) {
            sameAsOmitted(ws(""), ws(""","acceptProxyProtocol":$flag,"heartbeatPeriod":0"""))
        }
        for (bad in listOf("null", "0", "[]", "\"false\"")) {
            losses(ws(""","acceptProxyProtocol":$bad"""), "$path.acceptProxyProtocol")
        }
        for (period in listOf(13L, 4294967295L)) {
            val source = ws(""","heartbeatPeriod":$period""")
            if (BuildConfig.XRAY_WS_HEARTBEAT) {
                val result = imported(source)
                assertTrue(result.report!!.issues.isEmpty())
                assertTrue("xray-heartbeat: $period" in result.yaml)
                assertTrue("mihomet.ws.xray-heartbeat" in result.yaml)
            } else losses(source, "$path.heartbeatPeriod")
        }
        for (bad in listOf("null", "4294967296", "-1", "0.0", "false", "\"0\"")) {
            losses(ws(""","heartbeatPeriod":$bad"""), "$path.heartbeatPeriod")
        }
        losses(ws(""","PRIVATE":true,"heartbeatPeriod":0"""), "$path.unmapped")
        val report = requireNotNull(anonymizeDiagnosticSource(ws(""","acceptProxyProtocol":false,"heartbeatPeriod":31337""")))
        assertTrue("acceptProxyProtocol" in report && "heartbeatPeriod" in report)
        assertFalse("31337" in report)
    }

    @Test fun `AsIs follows ASCII case folding without accepting lookalikes or coerced JSON`() {
        for (value in listOf("AsIs", "asis", "ASIS", "aSiS", "")) {
            val field = """"domainStrategy":"$value""""
            sameAsOmitted(config(), config(freedom = field, routing = "$field,"))
        }
        for (value in listOf("null", "{}", "[]", "false", "0", "\" AsIs\"", "\"ASıS\"", "\"PRIVATE\"")) {
            val field = """"domainStrategy":$value"""
            losses(config(freedom = field, routing = "$field,"), "$direct.settings.domainStrategy", "$route.domainStrategy")
        }
    }

    @Test fun `UseIP on DIRECT keeps fallback differences explicit and respects overrides`() {
        val field = """"domainStrategy":"UseIP""""
        val outcome = imported(config(freedom = field), if (BuildConfig.XRAY_USE_IP) 2 else 1)
        if (BuildConfig.XRAY_USE_IP) {
            assertTrue(outcome.report!!.issues.isEmpty())
            assertTrue("mihomet.direct.xray-use-ip" in outcome.yaml)
            val root = Yaml().load<Map<String, Any>>(outcome.yaml)
            val service = (root["proxies"] as List<*>).filterIsInstance<Map<*, *>>().single { it["type"] == "direct" }
            assertEquals(true, service["xray-use-ip"])
            assertEquals("DOMAIN,synthetic.invalid," + service["name"], (root["rules"] as List<*>).first())
            val group = (root["proxy-groups"] as List<*>).first() as Map<*, *>
            assertFalse(service["name"] in (group["proxies"] as List<*>))
        } else {
            assertEquals(imported(config()).yaml, outcome.yaml)
            assertEquals(listOf(ConversionIssue(ConversionIssueCode.DIRECT_DNS_APPROXIMATION,
                "$direct.settings.domainStrategy")), outcome.report!!.issues)
        }
        losses(config(freedom = """$field,"targetStrategy":"ForceIP""""), "$direct.settings.domainStrategy",
            "$direct.settings.unmapped")
        losses(config(freedom = """"domainStrategy":"ForceIP""""), "$direct.settings.domainStrategy")
        losses(config(routing = "$field,"), "$route.domainStrategy")
        for (strategy in listOf("IPOnDemand", "IPIfNonMatch")) {
            val routing = """"domainStrategy":"$strategy""""
            sameAsOmitted(config(), config(routing = "$routing,"))
            losses(config(freedom = routing), "$direct.settings.domainStrategy")
        }
    }

    @Test fun `AsIs preserves IP rules without resolving and still reports DNS and freedom overrides`() {
        val field = """"domainStrategy":"asis""""
        for (ip in listOf("192.0.2.1", "geoip:private")) {
            val condition = """"ip":["$ip"]"""
            val explicit = config(routing = "$field,", condition = condition)
            sameAsOmitted(config(condition = condition), explicit)
            assertTrue(imported(explicit).yaml.contains(",no-resolve"))
        }
        val src = """"source":["192.0.2.1"]"""
        sameAsOmitted(config(condition = src), config(routing = "$field,", condition = src))
        losses(config(freedom = """$field,"targetStrategy":"ForceIPv4","fragment":{}""", routing = "$field,",
            extra = ""","dns":{"servers":["PRIVATE"]}"""), "$direct.settings.unmapped", "$direct.settings.fragment", "configs[0].dns")
    }

    @Test fun `malformed routing cannot turn into an apparently empty set of rules`() {
        val source = config(routing = """"domainStrategy":"AsIs",""")
        val routing = Json.parseToJsonElement(source).jsonObject.getValue("routing").jsonObject
        for (bad in listOf("null", "false", "{}", "\"PRIVATE\"")) {
            val result = convert(source.replace(routing.getValue("rules").toString(), bad))
            val report = requireNotNull(result.report)
            assertEquals(1, report.importedNodes)
            assertEquals(0, report.importedRules)
            assertTrue(report.issues.contains(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "$route.domainStrategy")))
        }
    }

    @Test fun `only empty mask lists and literal TLS false disappear on either stream`() {
        for (mask in listOf("{}", """{"tcp":[]}""", """{"udp":[],"tcp":[]}""")) {
            val stream = tls(""""enableSessionResumption":false""") + ""","finalmask":$mask"""
            sameAsOmitted(config(tls()), config(stream))
            sameAsOmitted(config(download(tls())), config(download(stream)))
        }
    }

    @Test fun `active masks quic parameters and malformed containers are never treated as empty`() {
        for (mask in listOf("null", "[]", "false", "\"\"", """{"tcp":null}""", """{"udp":{}}""", """{"quicParams":{}}""",
            """{"tcp":[],"PRIVATE":[]}""", """{"udp":[{"type":"noise"}]}""")) {
            val stream = """"finalmask":$mask"""
            losses(config(stream), "$edge.streamSettings.finalmask")
            losses(config(download(stream)), "$downloadPath.finalmask")
        }
    }

    @Test fun `resumption true malformed false and unsupported TLS settings remain visible`() {
        for (value in listOf("true", "\"false\"", "0", "null", "[]", "{}", "\"PRIVATE\"")) {
            val stream = tls(""""enableSessionResumption":$value""")
            losses(config(stream), "$edge.streamSettings.tlsSettings.enableSessionResumption")
            losses(config(download(stream)), "$downloadPath.tlsSettings.enableSessionResumption")
        }
        val off = """"enableSessionResumption":false"""
        losses(config(""""security":"tls","xtlsSettings":{$off}"""), "$edge.streamSettings.tlsSettings.enableSessionResumption")
        losses(config(tls("""$off,"minVersion":"1.3","PRIVATE":true""")),
            "$edge.streamSettings.tlsSettings.minVersion", "$edge.streamSettings.tlsSettings.unmapped")
        val unsafe = tls("""$off,"disableSystemRoot":true""")
        for (stream in listOf(unsafe, download(unsafe))) {
            val result = convert(config(stream))
            assertEquals("", result.yaml)
            assertTrue(result.warnings.isNotEmpty())
        }
    }

    @Test fun `REALITY paths require a matching core for both primary and download connections`() {
        val stream = reality(""" ,"spiderX":"/PRIVATE" """)
        for (input in listOf(stream, download(stream))) {
            val result = imported(config(input))
            val report = requireNotNull(result.report)
            assertEquals(!BuildConfig.REALITY_SPIDER_PATH, report.issues.any { it.path.endsWith(".spiderX") })
            assertEquals(BuildConfig.REALITY_SPIDER_PATH, result.yaml.contains("spider-path: /PRIVATE"))
            assertEquals(BuildConfig.REALITY_SPIDER_PATH, result.yaml.contains("mihomet.reality.spider-path"))
        }
        losses(config(""" "network":"ws",$stream """), "$edge.streamSettings.realitySettings.spiderX")
        val requirements = org.mihomet.app.core.capabilities.CoreRequirements
        val proxy = mapOf("type" to "vless", "tls" to true)
        fun profile(path: String) = mapOf("proxies" to listOf(proxy + ("reality-opts" to
            mapOf("public-key" to publicKey, "spider-path" to path))))
        assertEquals(1L, requirements.derive(profile("/example"))["mihomet.reality.spider-path"])
        for (bad in listOf("//other.invalid", "/x?p=1", "/x#z", "/%20", "/x\n", "/" + "x".repeat(2048))) {
            assertTrue(runCatching { requirements.derive(profile(bad)) }.isFailure)
        }
    }

    @Test fun `REALITY client root path alone is the default and proof checks are not bypassed`() {
        for (value in listOf("", "/")) {
            val stream = reality(""","spiderX":"$value"""")
            sameAsOmitted(config(reality()), config(stream))
            sameAsOmitted(config(download(reality())), config(download(stream)))
        }
        for (value in listOf("null", "false", "{}", "[]", "\" \"", "\"/?p=1\"", "\"//\"")) {
            val stream = reality(""","spiderX":$value""")
            losses(config(stream), "$edge.streamSettings.realitySettings.spiderX")
            losses(config(download(stream)), "$downloadPath.realitySettings.spiderX")
        }
        val badProof = reality(""","spiderX":"/","mldsa65Verify":"PRIVATE"""")
        for (stream in listOf(badProof, download(badProof))) {
            val result = convert(config(stream))
            assertEquals("", result.yaml)
            assertTrue(requireNotNull(result.report).issues.any { it.path.endsWith("mldsa65Verify") })
        }
    }

    @Test fun `disabled mux still requires typed int16 values and a known UDP policy`() {
        fun source(value: String) = config(mux = ""","mux":$value""")
        for (mux in listOf("{}", """{"enabled":false}""", """{"concurrency":8}""",
            """{"enabled":false,"concurrency":-1,"xudpConcurrency":16,"xudpProxyUDP443":"reject"}""")) {
            sameAsOmitted(config(), source(mux))
        }
        for (mux in listOf("false", "null", "[]", """{"enabled":"false"}""", """{"enabled":null}""",
            """{"enabled":false,"PRIVATE":true}""", """{"concurrency":"8"}""", """{"concurrency":1.5}""",
            """{"xudpConcurrency":32768}""", """{"xudpProxyUDP443":"PRIVATE"}""")) {
            val issues = requireNotNull(imported(source(mux)).report).issues
            assertTrue(mux, issues.any { it.code == ConversionIssueCode.UNSUPPORTED_FIELD && it.path.startsWith("$edge.mux") })
        }
        val enabled = imported(source("""{"enabled":true,"concurrency":-1,"xudpConcurrency":-1}"""))
        assertTrue(requireNotNull(enabled.report).issues.contains(ConversionIssue(ConversionIssueCode.MUX_UNSUPPORTED, "$edge.mux")))
        assertFalse(enabled.yaml.contains("smux"))
    }

    @Test fun `TLS hello mask respects arrays capability and diagnostic privacy`() {
        fun source(fields: String, transport: String = tls()) = config(
            """$transport,"finalmask":{"tcp":[{"type":"fragment","settings":{"packets":"tlshello",$fields}}]}"""
        )
        for ((fields, option) in listOf(
            """"length":"19371-19372","delay":2""" to "tlshello:19371-19372:2:0",
            """"length":5,"lengths":[0,"4-9"],"delays":[1,2],"maxSplit":3""" to "tlshello:0,4-9:1,2:3"
        )) {
            for (transport in listOf(tls(), tls() + ""","network":"ws" """, tls() + ""","network":"grpc" """, reality())) {
                val input = source(fields, transport)
                val result = imported(input)
                assertEquals(BuildConfig.XRAY_FRAGMENT, result.yaml.contains(option))
                assertEquals(BuildConfig.XRAY_FRAGMENT, result.yaml.contains("mihomet.tls.xray-fragment"))
                assertEquals(BuildConfig.XRAY_FRAGMENT, result.warnings.isEmpty())
                val safe = requireNotNull(anonymizeDiagnosticSource(input))
                // Random replacement UUIDs may also contain "4-9". Check the entire exported mask.
                val node = Json.parseToJsonElement(safe).jsonObject.getValue("outbounds").jsonArray.first().jsonObject
                val mask = node.getValue("streamSettings").jsonObject.getValue("finalmask")
                assertEquals(Json.parseToJsonElement(
                    """{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","length":1}}]}"""
                ), mask)
                assertEquals(result.warnings, imported(safe).warnings)
            }
        }
        val interval = imported(source(""""length":5,"interval":9"""))
        assertTrue(interval.warnings.isNotEmpty())
        assertEquals(BuildConfig.XRAY_FRAGMENT, interval.yaml.contains("tlshello:5:0:0"))
        for (fields in listOf(""""length":0""", """"lengths":[1,0]""", """"length":"1,2" """,
            """"length":2,"delay":1001""", """"length":5,"unknown":true""")) {
            val result = imported(source(fields))
            assertFalse(result.yaml.contains("xray-fragment"))
            assertTrue(result.warnings.isNotEmpty())
        }
    }

    @Test fun `native fragment requires a supported TLS outbound and strict ranges`() {
        val requirements = org.mihomet.app.core.capabilities.CoreRequirements
        val node = mapOf("type" to "vless", "tls" to true, "xray-fragment" to "tlshello:10-20:0:0")
        fun profile(proxy: Map<String, Any>) = mapOf("proxies" to listOf(proxy))
        assertEquals(1L, requirements.derive(profile(node))["mihomet.tls.xray-fragment"])
        assertTrue(runCatching { requirements.derive(node) }.isFailure)
        for (pair in listOf("tls" to false, "network" to "xhttp", "xray-fragment" to "tlshello:1,0:0:0",
            "xray-fragment" to "tlshello:3-1:0:0", "xray-fragment" to "tlshello:5:0:01")) {
            assertTrue(runCatching { requirements.derive(profile(node + pair)) }.isFailure)
        }
    }

    @Test fun `active VLESS mux requires explicit core support and an exact transport mapping`() {
        fun source(fields: String, stream: String = "") = config(stream, """ ,"mux":{"enabled":true$fields} """)
        for ((fields, option) in listOf(
            "" to "0:0:reject",
            """ ,"concurrency":32767,"xudpConcurrency":32767""" to "32767:32767:reject",
            """ ,"concurrency":8,"xudpConcurrency":16""" to "8:16:reject",
            """ ,"xudpProxyUDP443":"allow" """ to "0:0:allow"
        )) {
            for (network in listOf("tcp", "ws")) {
                val result = imported(source(fields, """ "network":"$network" """))
                assertEquals(BuildConfig.XRAY_MUX, result.yaml.contains(option))
                assertEquals(BuildConfig.XRAY_MUX, result.yaml.contains("mihomet.vless.xray-mux"))
                assertEquals(!BuildConfig.XRAY_MUX, result.report!!.issues.any { it.code == ConversionIssueCode.MUX_UNSUPPORTED })
            }
        }
        for (invalid in listOf(
            source(""" ,"concurrency":-1"""), source(""" ,"xudpProxyUDP443":"skip" """),
            source(""" ,"concurrency":"8" """), source(""" ,"unrecognized":0"""),
            source("", """ "network":"grpc" """)
        )) {
            val result = imported(invalid)
            assertFalse(result.yaml.contains("xray-mux"))
            assertTrue(result.report!!.issues.any { it.code == ConversionIssueCode.MUX_UNSUPPORTED })
        }
    }

    @Test fun `native mux only belongs on compatible VLESS outbounds`() {
        val requirements = org.mihomet.app.core.capabilities.CoreRequirements
        val proxy = mapOf("type" to "vless", "xray-mux" to "8:16:reject")
        fun profile(node: Map<String, String>) = mapOf("proxies" to listOf(node))
        assertEquals(1L, requirements.derive(profile(proxy))["mihomet.vless.xray-mux"])
        assertTrue(runCatching { requirements.derive(proxy) }.isFailure)
        for (pair in listOf("type" to "vmess", "flow" to "xtls-rprx-vision", "network" to "grpc",
            "xray-mux" to "8:32768:allow", "xray-mux" to "8:16:skip", "xray-mux" to "8:01:allow")) {
            assertTrue(runCatching { requirements.derive(profile(proxy + pair)) }.isFailure)
        }
    }

    @Test fun `service outbounds cannot silently discard active or invalid mux`() {
        fun service(mux: String) = config().replace("\"protocol\":\"freedom\"", "\"protocol\":\"freedom\",\"mux\":$mux")
        sameAsOmitted(config(), service("""{"enabled":false,"xudpProxyUDP443":"skip"}"""))
        losses(service("""{"enabled":"false","concurrency":-32769,"PRIVATE":123}"""),
            "$direct.mux.enabled", "$direct.mux.concurrency", "$direct.mux.unmapped")
        val report = requireNotNull(imported(service("""{"enabled":true}""")).report)
        assertEquals(listOf(ConversionIssue(ConversionIssueCode.MUX_UNSUPPORTED, "$direct.mux")), report.issues)
    }

    @Test fun `diagnostic export keeps strategy and option classes without paths or packet data`() {
        val stream = reality(""","spiderX":"/PRIVATE"""") +
            ""","finalmask":{"tcp":[{"type":"fragment","settings":{"length":"19371","header":"PRIVATE"}}]}"""
        val original = config(stream, mux = ""","mux":{"enabled":true,"concurrency":-123,"xudpConcurrency":19371}""",
            freedom = """"domainStrategy":"UseIP"""", routing = """"domainStrategy":"IPIfNonMatch",""")
        val safe = requireNotNull(anonymizeDiagnosticSource(original))
        for (secret in listOf("PRIVATE", "19371", "-123", "edge.invalid")) assertFalse(safe.contains(secret))
        for (option in listOf("/example", "IPIfNonMatch", "UseIP", "fragment")) assertTrue(option, safe.contains(option))
        val mux = Json.parseToJsonElement(safe).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["mux"]!!.jsonObject
        assertEquals(JsonPrimitive(-1), mux["concurrency"])
        assertEquals(JsonPrimitive(1), mux["xudpConcurrency"])
        val proxies = if (BuildConfig.XRAY_USE_IP) 2 else 1
        assertEquals(imported(original, proxies).warnings, imported(safe, proxies).warnings)
    }

    @Test fun `anonymized active and malformed options still produce the same losses`() {
        val active = config(tls(""""enableSessionResumption":true""") + ""","finalmask":{"tcp":[{"type":"PRIVATE"}]}""",
            mux = ""","mux":{"enabled":true,"concurrency":19371}""",
            freedom = """"domainStrategy":"UseIP"""", routing = """"domainStrategy":"IPOnDemand",""")
        val invalid = config(download(tls(""""enableSessionResumption":"false"""") + ""","finalmask":[]"""),
            mux = ""","mux":{"enabled":"false","xudpConcurrency":"19371","xudpProxyUDP443":"PRIVATE"}""",
            freedom = """"domainStrategy":null""", routing = """"domainStrategy":{},""")
        val custom = config(download(reality(""","spiderX":"/PRIVATE?c=19371"""")))
        for (original in listOf(active, invalid, custom)) {
            val safe = requireNotNull(anonymizeDiagnosticSource(original))
            for (secret in listOf("PRIVATE", "19371", "edge.invalid", "down.invalid", "sni.invalid", publicKey)) {
                assertFalse(safe.contains(secret))
            }
            val proxies = if (BuildConfig.XRAY_USE_IP && original == active) 2 else 1
            val expected = imported(original, proxies).warnings
            assertTrue(expected.isNotEmpty())
            assertEquals(expected, imported(safe, proxies).warnings)
        }
    }

    @Test fun `bare outbound and outbound array preserve the same losses without a synthetic wrapper`() {
        for (enabled in listOf(false, true)) {
            val stream = tls(""""enableSessionResumption":$enabled""") + """, "finalmask":{"udp":[]}"""
            val mux = """, "mux":{"enabled":$enabled,"concurrency":19371}"""
            val source = config(stream, mux, freedom = """"domainStrategy":"AsIs"""")
            val outbounds = Json.parseToJsonElement(source).jsonObject.getValue("outbounds").jsonArray
            for (root in listOf(outbounds.first(), outbounds)) {
                val original = convert(root.toString())
                assertEquals(1, requireNotNull(original.report).importedNodes)
                val expected = if (!enabled) 0 else if (BuildConfig.XRAY_MUX) 1 else 2
                assertEquals(expected, original.warnings.size)
                val safe = requireNotNull(anonymizeDiagnosticSource(root.toString()))
                for (secret in listOf("19371", "edge.invalid", "11111111-2222")) assertFalse(safe.contains(secret))
                assertEquals(root is JsonArray, Json.parseToJsonElement(safe) is JsonArray)
                assertEquals(original.report, convert(safe).report)
            }
        }
    }

    @Test fun `diagnostic defaults are not copied from headers or malformed containers`() {
        val fake = """{"finalmask":{"tcp":[]},"enableSessionResumption":true,"spiderX":"/","mux":{"enabled":false}}"""
        val source = config(""""network":"ws","wsSettings":{"headers":$fake},"tlsSettings":[$fake],"realitySettings":[$fake]""")
        val safe = requireNotNull(anonymizeDiagnosticSource(source))
        for (name in listOf("finalmask", "enableSessionResumption", "spiderX", "mux")) assertFalse(safe.contains(name))
        val unrelated = config(""""network":"xhttp","xhttpSettings":{"extra":{"enabled":true,"protocol":"vmess","PRIVATE":19371}}""")
        val copy = requireNotNull(anonymizeDiagnosticSource(unrelated))
        for (value in listOf("true", "vmess", "PRIVATE", "19371")) assertFalse(copy.contains(value))
    }

    @Test fun `XHTTP extra carries the independent download stream through diagnostics`() {
        for (transport in listOf("xhttp", "splithttp")) {
            fun viaExtra(stream: String) = config(""""network":"$transport","${transport}Settings":{"extra":{
                "downloadSettings":{"network":"xhttp","address":"down.invalid","port":443,$stream}}}""")
            val inert = viaExtra(tls(""""enableSessionResumption":false""") + """, "finalmask":{"udp":[]}""")
            sameAsOmitted(viaExtra(tls()), inert)
            val enabled = viaExtra(tls(""""enableSessionResumption":true""") + """, "finalmask":{"PRIVATE":[]}""")
            losses(enabled, "$downloadPath.tlsSettings.enableSessionResumption", "$downloadPath.finalmask")
            val custom = viaExtra(reality(""", "spiderX":"/PRIVATE?c=19371""""))
            losses(custom, "$downloadPath.realitySettings.spiderX")
            for (source in listOf(inert, enabled, custom)) {
                val safe = requireNotNull(anonymizeDiagnosticSource(source))
                for (secret in listOf("PRIVATE", "19371", "down.invalid", publicKey)) assertFalse(safe.contains(secret))
                assertEquals(imported(source).warnings, imported(safe).warnings)
            }
        }
    }

    @Test fun `routing scripts and server REALITY fields preclude default suppression`() {
        val scripted = config(routing = """"domainStrategy":"AsIs","script":"PRIVATE",""")
        losses(scripted, "$route.domainStrategy")
        val sources = listOf("dest", "target").map { key ->
            val source = config(reality(""", "$key":"PRIVATE", "spiderX":"/""""))
            losses(source, "$edge.streamSettings.realitySettings.spiderX", "$edge.streamSettings.realitySettings.unmapped")
            source
        }
        for (source in sources + scripted) {
            val safe = requireNotNull(anonymizeDiagnosticSource(source))
            assertFalse(safe.contains("PRIVATE"))
            assertEquals(imported(source).warnings, imported(safe).warnings)
        }
    }

    @Test fun `diagnostics preserve only schema scoped inert shapes without provider keys paths or numbers`() {
        val stream = tls(""""enableSessionResumption":false""") + ""","finalmask":{"tcp":[],"udp":[]}"""
        val source = config(stream, mux = ""","mux":{"enabled":false,"concurrency":19371}""",
            freedom = """"domainStrategy":"AsIs"""", routing = """"domainStrategy":"ASIS",""")
        val safe = requireNotNull(anonymizeDiagnosticSource(source))
        assertFalse(safe.contains("19371"))
        val ob = Json.parseToJsonElement(safe).jsonObject.getValue("outbounds").jsonArray.first().jsonObject
        val options = ob.getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive(false), options.getValue("tlsSettings").jsonObject["enableSessionResumption"])
        assertEquals(JsonArray(emptyList()), options.getValue("finalmask").jsonObject["tcp"])
        assertTrue(imported(safe).warnings.isEmpty())

        val secret = config(reality(""","spiderX":"/PRIVATE?c=19371"""") +
            ""","finalmask":{"PRIVATE":[{"type":"PRIVATE"}]}""", mux = ""","mux":{"PRIVATE":19371}""")
        val redacted = requireNotNull(anonymizeDiagnosticSource(secret))
        for (value in listOf("PRIVATE", "19371", publicKey, "sni.invalid", "edge.invalid")) assertFalse(redacted.contains(value))
        assertNotEquals(JsonPrimitive("/"), Json.parseToJsonElement(redacted).jsonObject.getValue("outbounds").jsonArray.first()
            .jsonObject.getValue("streamSettings").jsonObject.getValue("realitySettings").jsonObject.getValue("spiderX"))
    }
}
