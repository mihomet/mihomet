package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.*
import org.mihomet.app.data.subs.ProfileValidation
import org.yaml.snakeyaml.Yaml

@Suppress("UNCHECKED_CAST")
class SingBoxFidelityTest {
    private val node = """{"type":"vless","tag":"p","server":"node.invalid","server_port":443,"uuid":"u"}"""
    private fun convert(route: String = "{}", outbounds: String = node) = UniversalConfigConverter.convertToMihomoYamlWithOutcome("""{"outbounds":[$outbounds],"route":$route}""")
    private fun root(result: ConversionOutcome) = Yaml().load<Map<String, Any>>(result.yaml)
    private fun rules(result: ConversionOutcome) = root(result)["rules"] as List<String>
    private fun nodes(result: ConversionOutcome) = root(result)["proxies"] as List<Map<String, Any>>

    @Test fun `domain and destination port stay conjunctive and final follows the actual direct alias`() {
        val result = convert("""{"final":"bypass","rules":[{"domain":["target.invalid"],"port":[443],"outbound":"bypass"}]}""", "$node,{\"type\":\"direct\",\"tag\":\"bypass\"}")
        assertEquals(listOf("AND,((DOMAIN,target.invalid),(DST-PORT,443)),DIRECT", "MATCH,DIRECT"), rules(result))
        assertEquals(1, result.report!!.importedRules)
        assertEquals(1, result.report!!.sourceRules)
    }

    @Test fun `domain and destination IP are alternatives in sing-box not Xray AND fields`() {
        val result = convert("""{"rules":[{"domain":"target.invalid","ip_cidr":"192.0.2.0/24","port":[443,8443],"outbound":"p"}]}""")
        assertEquals("AND,((OR,((DOMAIN,target.invalid),(IP-CIDR,192.0.2.0/24))),(OR,((DST-PORT,443),(DST-PORT,8443)))),p", rules(result).first())
        assertEquals(1, result.report!!.importedRules)
    }

    @Test fun `selector default and detour resolve actual tags including builtin-looking names`() {
        val outbounds = """$node,
            {"type":"vless","tag":"DIRECT","server":"second.invalid","server_port":443,"uuid":"u2","detour":"p"},
            {"type":"selector","tag":"s","default":"DIRECT","outbounds":["p","DIRECT"]}"""
        val result = convert("""{"final":"s"}""", outbounds)
        val groups = root(result)["proxy-groups"] as List<Map<String, Any>>
        assertEquals(listOf("DIRECT (2)", "p"), groups.single()["proxies"])
        assertEquals("p", nodes(result).last()["dialer-proxy"])
        assertEquals(listOf("MATCH,s"), rules(result))
        assertTrue(ProfileValidation.isValid(result.yaml))
    }

    @Test fun `broken and cyclic dependencies are removed transitively while siblings survive`() {
        val outbounds = """$node,
          {"type":"vless","tag":"a","server":"a.invalid","server_port":443,"uuid":"u","detour":"b"},
          {"type":"vless","tag":"b","server":"b.invalid","server_port":443,"uuid":"u","detour":"a"},
          {"type":"vless","tag":"c","server":"c.invalid","server_port":443,"uuid":"u","detour":"a"},
          {"type":"vless","tag":"d","server":"d.invalid","server_port":443,"uuid":"u","detour":"missing"},
          {"type":"selector","tag":"s","outbounds":["a","p"]}"""
        val result = convert(outbounds = outbounds)
        assertEquals(listOf("p"), nodes(result).map { it["name"] })
        assertEquals(5, result.report!!.sourceNodes)
        assertEquals(4, result.report!!.skippedNodes)
        assertEquals(2, result.report!!.issues.count { it.code == ConversionIssueCode.REFERENCE_CYCLE })
        assertEquals(listOf("p"), (root(result)["proxy-groups"] as List<Map<String, Any>>).single()["proxies"])
    }

    @Test fun `one malformed outbound cannot discard compatible siblings`() {
        val result = convert(outbounds = "$node,42,{\"type\":\"vless\",\"tag\":\"bad\",\"server\":{},\"server_port\":443}")
        assertEquals(3, result.report!!.sourceNodes)
        assertEquals(1, result.report!!.importedNodes)
        assertEquals(2, result.report!!.issues.size)
    }

    @Test fun `incompatible TLS verification and transports reject the affected node`() {
        for (option in listOf(""""tls":{"enabled":true,"certificate":["PEM"]}""", """"tls":{"enabled":true,"certificate_public_key_sha256":["private-pin"]}""", """"tls":{"enabled":true,"ech":{"enabled":true}}""", """"transport":{"type":"quic"}""")) {
            val bad = """{"type":"vless","tag":"bad","server":"bad.invalid","server_port":443,"uuid":"private-uuid",$option}"""
            val result = convert(outbounds = "$node,$bad")
            assertEquals(1, result.report!!.importedNodes)
            assertEquals(1, result.report!!.skippedNodes)
            assertFalse(result.report!!.toJson().contains("private-"))
        }
    }

    @Test fun `Trojan SNI and explicit certificate checking are preserved`() {
        val result = convert(outbounds = """{"type":"trojan","tag":"t","server":"t.invalid","server_port":443,"password":"pw",
          "tls":{"enabled":true,"server_name":"cert.invalid","insecure":false,"alpn":["h2"]}}""")
        val proxy = nodes(result).single()
        assertEquals("cert.invalid", proxy["sni"])
        assertNull(proxy["certificate"])
        assertNull(proxy["skip-cert-verify"])
        assertEquals(listOf("h2"), proxy["alpn"])
    }

    @Test fun `logical and invert conditions preserve order and count source rules once`() {
        val result = convert("""{"rules":[{"type":"logical","mode":"or","invert":true,"rules":[{"domain":"a.invalid"},{"port":443}],"outbound":"p"},{"domain":"b.invalid","outbound":"p"}]}""")
        assertEquals("NOT,((OR,((DOMAIN,a.invalid),(DST-PORT,443)))),p", rules(result).first())
        assertEquals("DOMAIN,b.invalid,p", rules(result)[1])
        assertEquals(2, result.report!!.importedRules)
    }

    @Test fun `external rule set names are never guessed as geo databases`() {
        val result = convert("""{"rule_set":[{"type":"remote","tag":"geoip-secret","url":"https://private.invalid/token","format":"binary"}],"rules":[{"rule_set":"geoip-secret","domain":"target.invalid","outbound":"p"}]}""")
        assertEquals(listOf("MATCH,p"), rules(result))
        assertEquals(1, result.report!!.skippedRules)
        assertFalse(result.report!!.toJson().contains("private"))
        assertFalse(result.report!!.toJson().contains("geoip-secret"))
    }

    @Test fun `single inline default rule set merges destination alternatives with outer fields`() {
        val result = convert("""{"rule_set":[{"type":"inline","tag":"set","rules":[{"ip_cidr":"192.0.2.0/24"}]}],"rules":[{"rule_set":"set","domain":"a.invalid","port":443,"outbound":"p"}]}""")
        assertEquals("AND,((OR,((DOMAIN,a.invalid),(IP-CIDR,192.0.2.0/24))),(DST-PORT,443)),p", rules(result).first())
        assertEquals(1, result.report!!.importedRules)
    }

    @Test fun `all unsupported proxy input remains invalid even when direct rules survive in source`() {
        val result = convert("""{"final":"bypass","rules":[{"outbound":"bypass"}]}""", """{"type":"unknown","tag":"lost"},{"type":"direct","tag":"bypass"}""")
        assertEquals(0, result.report!!.importedNodes)
        assertFalse(ProfileValidation.isValid(result.yaml))
    }
    @Test fun `multiple inline sets retain branch union and merge boolean alternatives`() {
        val result = convert("""{"rule_set":[{"type":"inline","tag":"one","rules":[{"ip_cidr":"192.0.2.0/24","ip_is_private":true}]},{"type":"inline","tag":"two","rules":[{"domain":"b.invalid"}]}],"rules":[{"rule_set":["one","two"],"domain":"a.invalid","ip_is_private":true,"port":443,"outbound":"p"}]}""")
        assertEquals(1, result.report!!.importedRules)
        assertEquals("OR,((AND,((OR,((DOMAIN,a.invalid),(GEOIP,private),(IP-CIDR,192.0.2.0/24))),(DST-PORT,443))),(AND,((OR,((DOMAIN,a.invalid),(DOMAIN,b.invalid),(GEOIP,private))),(DST-PORT,443)))),p", rules(result).first())
    }
    @Test fun `identical sing-box tags deduplicate without breaking references`() {
        val result = convert("""{"final":"p","rules":[{"outbound":"p"}]}""", "$node,$node")
        assertEquals(1, result.report!!.importedNodes)
        assertEquals(1, result.report!!.duplicateNodes)
        assertEquals(0, result.report!!.skippedNodes)
        assertEquals(listOf("MATCH,p"), rules(result))
    }

    @Test fun `unnamed outbounds need only one generated selector`() {
        val result = convert(outbounds = node.replace("\"tag\":\"p\",", ""))
        assertEquals(1, (root(result)["proxy-groups"] as List<*>).size)
        assertEquals(listOf("MATCH,PROXY"), rules(result))
    }

}
