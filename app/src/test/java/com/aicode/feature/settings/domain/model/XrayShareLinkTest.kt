package com.aicode.feature.settings.domain.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class XrayShareLinkTest {
    private val id = "12345678-1234-4abc-8def-0123456789ab"
    private val address = "node.example.test"
    private val sni = "tls.example.test"
    private val encodedPassword = "sample%40p%3Ass%2B42"
    private val password = "sample@p:ss+42"
    private val trojan = "trojan://$encodedPassword@$address:443?type=tcp&security=tls&sni=$sni&headerType="

    @Test
    fun vmessV2ReadsWebSocketAndEmptyTlsFieldsFromStandardBase64() {
        val node = XrayNode.parse(vmessLink())
        val outbound = node.outbound()
        val settings = outbound.getValue("settings").jsonObject
        val stream = outbound.getValue("streamSettings").jsonObject
        val ws = stream.getValue("wsSettings").jsonObject

        assertEquals("测试线路", node.displayName)
        assertEquals(JsonPrimitive("vmess"), outbound["protocol"])
        assertEquals(JsonPrimitive(address), settings["address"])
        assertEquals(JsonPrimitive(8080), settings["port"])
        assertEquals(JsonPrimitive(id), settings["id"])
        assertEquals(JsonPrimitive("auto"), settings["security"])
        assertEquals(JsonPrimitive("ws"), stream["network"])
        assertEquals(JsonPrimitive("none"), stream["security"])
        assertEquals(JsonPrimitive("ws.example.test"), ws["host"])
        assertEquals(JsonPrimitive("/socket"), ws["path"])
    }

    @Test
    fun vmessDisabledCertificateFlagsAndEmptyExtensionsPreserveOutbound() {
        val expected = XrayNode.parse(vmessLink { put("tls", "tls") }).outbound()
        for (flag in listOf(JsonPrimitive("0"), JsonPrimitive("false"), JsonPrimitive(0), JsonPrimitive(false))) {
            val link = vmessLink {
                put("tls", "tls"); put("insecure", flag); put("allowInsecure", false)
                put("pcs", ""); put("vcn", "")
            }
            assertEquals(expected, XrayNode.parse(link).outbound())
        }
    }

    @Test
    fun vmessRejectsUnsafeFlagsAndUnsupportedExtensions() {
        for (link in listOf(
            vmessLink { put("insecure", "1"); put("allowInsecure", 0) },
            vmessLink { put("tls", "tls"); put("allowInsecure", false); put("insecure", true) },
            vmessLink { put("tls", "tls"); put("allowInsecure", true); put("insecure", false) },
            vmessLink { put("insecure", "unknown") }
        )) assertRejected(link, XrayNode.UnsupportedSecurity::class.java)
        for (key in listOf("pcs", "vcn")) {
            assertRejected(vmessLink { put(key, "value") }, UnsupportedOperationException::class.java)
            assertRejected(vmessLink { put(key, " ") }, UnsupportedOperationException::class.java)
            assertRejected(vmessLink { put(key, false) })
        }
        assertRejected(vmessLink { put("unknown", "") }, UnsupportedOperationException::class.java)
    }

    @Test
    fun vmessTcpHttpPreservesIpv6EndpointAndRequestHeader() {
        val outbound = XrayNode.parse(vmessLink {
            put("add", "[2001:db8::8]"); put("port", "80"); put("fp", "chrome")
            put("net", "tcp"); put("type", "http"); put("host", "edge.example.test"); put("path", "/")
        }).outbound()
        val settings = outbound.getValue("settings").jsonObject
        assertEquals(JsonPrimitive("2001:db8::8"), settings["address"])
        assertEquals(JsonPrimitive(80), settings["port"])
        assertEquals(JsonPrimitive(id), settings["id"])
        val stream = outbound.getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("tcp"), stream["network"])
        assertEquals(JsonPrimitive("none"), stream["security"])
        assertNull(stream["tlsSettings"])
        val header = stream.getValue("tcpSettings").jsonObject.getValue("header").jsonObject
        assertEquals(JsonPrimitive("http"), header["type"])
        val request = header.getValue("request").jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive("/"))), request["path"])
        assertEquals(JsonArray(listOf(JsonPrimitive("edge.example.test"))), request.getValue("headers").jsonObject["Host"])
    }

    @Test
    fun vmessRawHttpKeepsHostChoicesAndPathsSeparateFromTlsSni() {
        val stream = XrayNode.parse(vmessLink {
            put("net", "raw"); put("type", "http"); put("tls", "tls"); put("sni", sni)
            put("host", "one.example.test, two.example.test"); put("path", "/chat?m=1,/second")
        }).outbound().getValue("streamSettings").jsonObject
        val request = stream.getValue("tcpSettings").jsonObject.getValue("header").jsonObject.getValue("request").jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive("one.example.test"), JsonPrimitive("two.example.test"))),
            request.getValue("headers").jsonObject["Host"])
        assertEquals(JsonArray(listOf(JsonPrimitive("/chat?m=1"), JsonPrimitive("/second"))), request["path"])
        assertEquals(JsonPrimitive(sni), stream.getValue("tlsSettings").jsonObject["serverName"])
    }

    @Test
    fun omittedSniUsesTheFirstTransportDomainWithoutChangingTheDialAddress() {
        for (server in listOf("192.0.2.8", "[2001:db8::8]", address)) {
            val outbound = XrayNode.parse(vmessLink {
                put("add", server); put("net", "tcp"); put("type", "http"); put("tls", "tls")
                put("host", "edge.example.test, other.example.test")
            }).outbound()
            assertEquals(JsonPrimitive(server.removeSurrounding("[", "]")), outbound.getValue("settings").jsonObject["address"])
            val stream = outbound.getValue("streamSettings").jsonObject
            assertEquals(JsonPrimitive("edge.example.test"), stream.getValue("tlsSettings").jsonObject["serverName"])
        }
        val numericHost = XrayNode.parse(vmessLink {
            put("net", "tcp"); put("type", "http"); put("tls", "tls"); put("host", "192.0.2.1, other.example.test")
        }).outbound().getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive(address), numericHost.getValue("tlsSettings").jsonObject["serverName"])
    }

    @Test
    fun realityUsesTransportAuthorityForMissingSniButNeverOverridesExplicitSni() {
        val base = "vless://$id@192.0.2.9:443?security=reality&pbk=${"A".repeat(43)}"
        for (transport in listOf("type=grpc&authority=edge.example.test", "type=xhttp&host=edge.example.test")) {
            for (extra in listOf("", "&sni=$sni")) {
                val outbound = XrayNode.parse("$base&$transport$extra").outbound()
                val stream = outbound.getValue("streamSettings").jsonObject
                assertEquals(JsonPrimitive(if (extra.isEmpty()) "edge.example.test" else sni),
                    stream.getValue("realitySettings").jsonObject["serverName"])
                assertEquals(JsonPrimitive("192.0.2.9"), outbound.getValue("settings").jsonObject["address"])
            }
        }
    }

    @Test
    fun httpHeaderRejectsUnsafeFieldsAndConflictingTransports() {
        for (host in listOf("invalid host", "a.test,,b.test", "host.test\r\nX: 1", "a.test/extra", "user@host.test")) {
            assertRejected(vmessLink { put("net", "tcp"); put("type", "http"); put("host", host) })
        }
        for (path in listOf("relative", "//host", "/ok,//bad", "/x#fragment", "/bad\nline", "/x%0D%0Ay")) {
            assertRejected(vmessLink { put("net", "tcp"); put("type", "http"); put("path", path) })
        }
        assertRejected(vmessLink { put("net", "ws"); put("type", "http") }, XrayNode.UnsupportedTransport::class.java)
        assertRejected(vmessLink { put("net", "tcp"); put("type", "none") }, XrayNode.UnsupportedTransport::class.java)
        assertRejected(trojan + "http", XrayNode.UnsupportedTransport::class.java)
        assertRejected(vmessLink {
            put("net", "tcp"); put("type", "http"); put("tls", "tls"); put("allowInsecure", true)
        }, XrayNode.UnsupportedSecurity::class.java)
    }

    @Test
    fun vmessV2ReadsNumericPortAndTlsSniFromUnpaddedUrlSafeBase64() {
        val link = vmessLink(Base64.getUrlEncoder().withoutPadding()) {
            put("port", 8443)
            put("aid", 0)
            put("tls", "tls")
            put("sni", sni)
        }
        val outbound = XrayNode.parse(link).outbound()
        val stream = outbound.getValue("streamSettings").jsonObject

        assertEquals(JsonPrimitive(8443), outbound.getValue("settings").jsonObject["port"])
        assertEquals(JsonPrimitive("ws"), stream["network"])
        assertEquals(JsonPrimitive("tls"), stream["security"])
        assertEquals(JsonPrimitive(sni), stream.getValue("tlsSettings").jsonObject["serverName"])
        assertEquals(JsonPrimitive("ws.example.test"), stream.getValue("wsSettings").jsonObject["host"])
    }

    @Test
    fun trojanDecodesPasswordAndLabelWithExplicitTcpTlsAndEmptyHeaderType() {
        val node = XrayNode.parse("$trojan#%E6%B5%8B%E8%AF%95%20%7C%20A")
        val outbound = node.outbound()
        val settings = outbound.getValue("settings").jsonObject
        val stream = outbound.getValue("streamSettings").jsonObject

        assertEquals("测试 | A", node.displayName)
        assertEquals(JsonPrimitive("trojan"), outbound["protocol"])
        assertEquals(JsonPrimitive(address), settings["address"])
        assertEquals(JsonPrimitive(443), settings["port"])
        assertEquals(JsonPrimitive(password), settings["password"])
        assertEquals(JsonPrimitive("tcp"), stream["network"])
        assertEquals(JsonPrimitive("tls"), stream["security"])
        assertEquals(JsonPrimitive(sni), stream.getValue("tlsSettings").jsonObject["serverName"])
        assertFalse(password in node.toString())
        assertFalse(encodedPassword in node.toString())
    }

    @Test
    fun trojanAcceptsBothCertificateFlagsWithoutChangingTlsSettings() {
        val link = trojan.replace(sni, "192.0.2.7") + "&fp=firefox"
        val expected = XrayNode.parse(link).outbound()
        for (flags in listOf("insecure=0&allowInsecure=0", "allowInsecure=false&INSECURE=0", "insecure=FALSE&allowInsecure=0")) {
            assertEquals(expected, XrayNode.parse("$link&$flags").outbound())
        }
        val tls = expected.getValue("streamSettings").jsonObject.getValue("tlsSettings").jsonObject
        assertEquals(JsonPrimitive("192.0.2.7"), tls["serverName"])
        assertEquals(JsonPrimitive("firefox"), tls["fingerprint"])
        assertNull(tls["allowInsecure"])
    }

    @Test
    fun neitherCertificateFlagCanOverrideTheOtherOrRepeat() {
        for (flags in listOf("insecure=1&allowInsecure=0", "allowInsecure=0&insecure=1",
            "allowInsecure=true&insecure=false", "insecure=0&allowInsecure=true", "insecure=unknown&allowInsecure=0")) {
            assertRejected("$trojan&$flags", XrayNode.UnsupportedSecurity::class.java)
        }
        assertRejected("$trojan&insecure=0&%69nsecure=0")
        assertRejected("$trojan&allowInsecure=0&ALLOWINSECURE=0")
    }

    @Test
    fun credentialsStayOutOfDisplayNamesAndNodeDescriptions() {
        val link = vmessLink { put("ps", id) }
        val vmess = XrayNode.parse(link)
        assertFalse(id in vmess.displayName)
        assertFalse(id in vmess.toString())
        assertFalse(link.substringAfter("://") in vmess.toString())

        val plain = "fixture7Z9"
        val node = XrayNode.parse(trojan.replace(encodedPassword, plain) + "#A%20%7C%20$plain")
        assertFalse(plain in node.displayName)
        assertFalse(plain in node.toString())
        for (short in listOf("ab-1", "a%2Bb", "a%21")) {
            val repeated = trojan.replace(encodedPassword, short) + "#A%20%7C%20$short"
            assertEquals(address, XrayNode.parse(repeated).displayName)
        }
        val host = trojan.replace(encodedPassword, "test").replace(address, "test.example.test")
        assertFalse("test" in XrayNode.parse(host).displayName)
    }

    @Test
    fun vlessTlsWebSocketPreservesHostPathSniAndPlainTextLabel() {
        val node = XrayNode.parse("vless://$id@$address:443/?encryption=none&security=tls&type=ws" +
            "&host=ws.example.test&path=%2Fchat%3Fed%3D2048&serverName=$sni&allowInsecure=false&flow=#West | Route 1")
        assertEquals("West | Route 1", node.displayName)
        val outbound = node.outbound()
        assertNull(outbound.getValue("settings").jsonObject["flow"])
        val stream = outbound.getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("tls"), stream["security"])
        assertEquals(JsonPrimitive(sni), stream.getValue("tlsSettings").jsonObject["serverName"])
        val ws = stream.getValue("wsSettings").jsonObject
        assertEquals(JsonPrimitive("ws.example.test"), ws["host"])
        assertEquals(JsonPrimitive("/chat?ed=2048"), ws["path"])
    }

    @Test
    fun vlessTlsWebSocketPreservesUnderscoreSniAndEncodedLabel() {
        val node = XrayNode.parse("vless://$id@$address:443?path=%2Fsocket%2Fus&security=tls&encryption=none" +
            "&host=cdn-us1.example.test&fp=safari&type=ws&sni=cdn_us1.example.test" +
            "#%F0%9F%87%BA%F0%9F%87%B8%E6%B5%8B%E8%AF%95%2002%7CCTCU%7C0.1x")
        assertEquals("\uD83C\uDDFA\uD83C\uDDF8测试 02|CTCU|0.1x", node.displayName)
        val outbound = node.outbound()
        val settings = outbound.getValue("settings").jsonObject
        assertEquals(JsonPrimitive(address), settings["address"])
        assertEquals(JsonPrimitive(443), settings["port"])
        assertEquals(JsonPrimitive(id), settings["id"])
        assertEquals(JsonPrimitive("none"), settings["encryption"])
        val stream = outbound.getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("ws"), stream["network"])
        assertEquals(JsonPrimitive("tls"), stream["security"])
        assertEquals(buildJsonObject {
            put("serverName", "cdn_us1.example.test")
            put("fingerprint", "safari")
        }, stream["tlsSettings"])
        assertEquals(buildJsonObject {
            put("host", "cdn-us1.example.test")
            put("path", "/socket/us")
        }, stream["wsSettings"])
    }

    @Test
    fun tlsSniAllowsUnderscoresAcrossProtocolsWithoutChangingCertificateFlags() {
        for (serverName in listOf("cdn_us1.example.test", "_edge.example.test", "edge_.example.test")) {
            val links = listOf(
                "vless://$id@$address:443?security=tls&sni=$serverName",
                trojan.replace(sni, serverName),
                vmessLink { put("tls", "tls"); put("sni", serverName) }
            )
            for (link in links) {
                val stream = XrayNode.parse(link).outbound().getValue("streamSettings").jsonObject
                assertEquals(JsonPrimitive("tls"), stream["security"])
                assertEquals(JsonPrimitive(serverName), stream.getValue("tlsSettings").jsonObject["serverName"])
                assertNull(stream.getValue("tlsSettings").jsonObject["allowInsecure"])
            }
        }
    }

    @Test
    fun underscoreTlsSniStillRejectsMalformedNamesUnsafeFlagsAndInvalidEndpoints() {
        val link = "vless://$id@$address:443?type=ws&security=tls&sni=cdn_us1.example.test"
        for (serverName in listOf(
            "cdn_us1..test", "-cdn_us1.test", "cdn_us1-.test", "*.example.test", "cdn_us1.test%3A443",
            "cdn_us1%40example.test", "cdn_us1.test%2Fextra", "cdn_us1%20.test", "cdn_us1%00.test",
            "cdn_us1%0D%0AX.test", "cdn_us1%E2%80%AE.test", "a".repeat(63) + "_.test",
            List(4) { "a".repeat(62) }.joinToString(".") + "_.test"
        )) assertRejected(link.replace("cdn_us1.example.test", serverName))
        for (flag in listOf("allowInsecure=1", "insecure=true")) {
            assertRejected("$link&$flag", XrayNode.UnsupportedSecurity::class.java)
        }
        assertRejected("$link&serverName=other.example.test")
        assertRejected(link.replace(address, "node_name.example.test"))
        assertRejected("$link&host=cdn_us1.example.test")
        assertRejected("vless://$id@$address:443?security=reality&pbk=${"A".repeat(43)}&sni=cdn_us1.example.test")
    }

    @Test
    fun realityAllowsRawWithoutVisionAndGrpcWithServiceAndAuthority() {
        val key = "A".repeat(43)
        val link = "vless://$id@$address:443?security=reality&publicKey=$key&shortId=1122&sni=$sni&fp=chrome"
        val raw = XrayNode.parse("$link&type=raw").outbound()
        assertNull(raw.getValue("settings").jsonObject["flow"])
        assertEquals(JsonPrimitive("tcp"), raw.getValue("streamSettings").jsonObject["network"])
        val grpc = XrayNode.parse("$link&type=grpc&serviceName=api&authority=$sni&mode=multi").outbound()
            .getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive(key), grpc.getValue("realitySettings").jsonObject["password"])
        assertEquals(JsonPrimitive("1122"), grpc.getValue("realitySettings").jsonObject["shortId"])
        val options = grpc.getValue("grpcSettings").jsonObject
        assertEquals(JsonPrimitive("api"), options["serviceName"])
        assertEquals(JsonPrimitive(sni), options["authority"])
        assertEquals(JsonPrimitive(true), options["multiMode"])
        assertRejected("$link&type=grpc&flow=xtls-rprx-vision", UnsupportedOperationException::class.java)
    }

    @Test
    fun httpUpgradeXhttpAndVmessGrpcUseTransportSpecificKeys() {
        val upgrade = XrayNode.parse(trojan.replace("type=tcp", "type=httpupgrade") + "&host=$sni&path=%2Fup")
            .outbound().getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("/up"), upgrade.getValue("httpupgradeSettings").jsonObject["path"])
        val xhttp = XrayNode.parse("vless://$id@$address:443?type=xhttp&security=tls&mode=stream-up&host=$sni&path=%2Fx")
            .outbound().getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("stream-up"), xhttp.getValue("xhttpSettings").jsonObject["mode"])
        assertEquals(JsonPrimitive(sni), xhttp.getValue("tlsSettings").jsonObject["serverName"])
        val grpc = XrayNode.parse(vmessLink {
            put("net", "grpc"); put("type", "gun"); put("path", "echo"); put("tls", "tls")
        }).outbound().getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("echo"), grpc.getValue("grpcSettings").jsonObject["serviceName"])
    }

    @Test
    fun shadowsocksAeadReadsSip002AndLegacyLinksWithoutExposingCredentials() {
        val login = "aes-256-gcm:$password"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(login.encodeToByteArray())
        val legacy = Base64.getEncoder().encodeToString("$login@$address:8388".encodeToByteArray())
        val node = XrayNode.parse("ss://$encoded@$address:8388/#Edge 3")
        assertEquals("Edge 3", node.displayName)
        assertEquals(node.outbound(), XrayNode.parse("ss://$legacy").outbound())
        assertEquals(JsonPrimitive("shadowsocks"), node.outbound()["protocol"])
        val server = node.outbound().getValue("settings").jsonObject
        assertEquals(JsonPrimitive("aes-256-gcm"), server["method"])
        assertEquals(JsonPrimitive(password), server["password"])
        assertEquals(JsonPrimitive(8388), server["port"])
        assertFalse(password in XrayNode.parse("ss://$legacy#$encodedPassword").displayName)
        assertFalse(encoded in XrayNode.parse("ss://$encoded@$address:8388#$encoded").displayName)
        assertRejected("ss://$encoded@$address:8388/?plugin=other", UnsupportedOperationException::class.java)
        assertRejected("ss://none:test@$address:8388", UnsupportedOperationException::class.java)
    }

    @Test
    fun supportedTransportMatrixKeepsTlsAndUsesOnlyTheRightTransportSettings() {
        for (network in listOf("tcp", "ws", "grpc", "httpupgrade", "xhttp")) {
            val links = listOf(
                "vless://$id@$address:443?type=$network&security=tls&sni=$sni",
                trojan.replace("type=tcp", "type=$network"),
                vmessLink {
                    put("net", network)
                    put("tls", "tls")
                    put("sni", sni)
                    put("host", "")
                    put("path", "")
                }
            )
            for (link in links) {
                val stream = XrayNode.parse(link).outbound().getValue("streamSettings").jsonObject
                assertEquals(JsonPrimitive(network), stream["network"])
                assertEquals(JsonPrimitive("tls"), stream["security"])
                assertEquals(JsonPrimitive(sni), stream.getValue("tlsSettings").jsonObject["serverName"])
                val expected = setOf("network", "security", "tlsSettings")
                assertEquals(if (network == "tcp") expected else expected + "${network}Settings", stream.keys)
            }
        }
        val reality = "vless://$id@$address:443?security=reality&pbk=${"A".repeat(43)}"
        val stream = XrayNode.parse("$reality&type=splithttp&mode=packet-up").outbound().getValue("streamSettings").jsonObject
        assertEquals(JsonPrimitive("reality"), stream["security"])
        assertEquals(JsonPrimitive("packet-up"), stream.getValue("xhttpSettings").jsonObject["mode"])
        for (network in listOf("ws", "httpupgrade")) {
            assertRejected("$reality&type=$network", XrayNode.UnsupportedTransport::class.java)
        }
    }

    @Test
    fun shadowsocksRequiresAValidEndpointAndAeadCredentials() {
        val method = "chacha20-ietf-poly1305"
        val node = XrayNode.parse("ss://$method:$encodedPassword@[2001:db8::1]:8888#Test")
        val server = node.outbound().getValue("settings").jsonObject
        assertEquals(JsonPrimitive(method), server["method"])
        assertEquals(JsonPrimitive("2001:db8::1"), server["address"])
        assertEquals(JsonPrimitive(password), server["password"])
        for (link in listOf("$method:@$address:443", "$method:p%00@$address:443", "$method:p@$address:0",
            "$method:p@$address:443/extra", "$method:p@wrong@$address:443", "not*base64")) {
            assertRejected("ss://$link")
        }
    }

    @Test
    fun expandedTransportsRejectUnsafeOrConflictingOptions() {
        val link = "vless://$id@$address:443?security=tls&sni=$sni"
        assertRejected("$link&serverName=other.example.test")
        assertRejected("$link&type=ws&path=%2Fx%0Ainjected")
        for (option in listOf("insecure=1", "allowInsecure=true", "type=xhttp&extra=%7B%7D", "type=grpc&mode=unknown", "type=ws&flow=xtls-rprx-vision")) {
            assertRejected("$link&$option", UnsupportedOperationException::class.java)
        }
    }

    @Test
    fun rejectsUnsupportedProtocolAndInsecureTrojanOptions() {
        assertRejected("ss://fixture@$address:443")
        assertRejected("unsupported://fixture@$address:443", XrayNode.UnsupportedProtocol::class.java)
        assertRejected(trojan.replace("security=tls", "security=none"), UnsupportedOperationException::class.java)
        assertRejected("$trojan&allowInsecure=1", UnsupportedOperationException::class.java)
    }

    @Test
    fun rejectsMalformedEncodingsAndJsonWithoutExposingParserErrors() {
        assertRejected("vmess://not*base64!")
        val brokenJson = """{"id":"$id","port":}"""
        assertRejected("vmess://" + Base64.getEncoder().encodeToString(brokenJson.toByteArray()))
        assertRejected(trojan.replace(encodedPassword, "fixture%GG"))
    }

    @Test
    fun rejectsInvalidPortsUuidAndControlCharacters() {
        assertRejected(vmessLink { put("port", "invalid") })
        assertRejected(vmessLink { put("port", 65536) })
        assertRejected(trojan.replace(":443?", ":0?"))
        assertRejected(vmessLink { put("id", id.dropLast(1) + "g") })
        assertRejected(vmessLink { put("path", "/socket\r\nnext") })
        assertRejected(trojan.replace(encodedPassword, "fixture%00value"))
    }

    @Test
    fun rejectsMixedLinksEvenWhenTheSecondIsInAFragment() {
        val vmess = vmessLink()
        assertRejected("$vmess\n$trojan")
        assertRejected("$trojan#$vmess")
    }

    @Test
    fun trojanWebSocketKeepsTlsAndSeparatesHostPathAndSni() {
        val ws = trojan.replace("type=tcp", "type=ws") +
            "&host=ws.example.test&path=%2Fchat%3Fed%3D2048&fp=chrome&alpn=http%2F1.1"
        val stream = XrayNode.parse(ws).outbound().getValue("streamSettings").jsonObject
        val settings = stream.getValue("wsSettings").jsonObject
        assertEquals(JsonPrimitive("ws.example.test"), settings["host"])
        assertEquals(JsonPrimitive("/chat?ed=2048"), settings["path"])
        assertEquals(JsonPrimitive(sni), stream.getValue("tlsSettings").jsonObject["serverName"])
        assertEquals(JsonPrimitive("tls"), stream["security"])
        assertRejected("$trojan&security=none")
        assertRejected(ws.replace("%2Fchat", "%2Fchat%0A"))
    }

    @Test
    fun vmessCannotInjectDuplicateOrNestedConfigurationOrSkipTlsChecks() {
        val payload = String(Base64.getDecoder().decode(vmessLink().substringAfter("://")), Charsets.UTF_8)
        for (json in listOf(payload.dropLast(1) + ",\"port\":443}", payload + "{}", payload.replace("\"8080\"", "[8080]"))) {
            assertRejected("vmess://" + Base64.getEncoder().encodeToString(json.toByteArray()))
        }
        for (key in listOf("insecure", "pcs", "vcn")) {
            val duplicate = payload.dropLast(1) + ""","$key":"","$key":""}"""
            assertRejected("vmess://" + Base64.getEncoder().encodeToString(duplicate.toByteArray()))
        }
        for (raw in listOf(
            vmessLink { put("aid", 1) },
            vmessLink { put("net", "grpc"); put("type", "http") },
            vmessLink { put("net", "kcp") },
            vmessLink { put("tls", "tls"); put("allowInsecure", true) }
        )) assertRejected(raw, UnsupportedOperationException::class.java)
    }

    private fun vmessLink(
        encoder: Base64.Encoder = Base64.getEncoder(),
        customize: JsonObjectBuilder.() -> Unit = {}
    ): String {
        val json = buildJsonObject {
            put("v", "2")
            put("ps", "测试线路")
            put("add", address)
            put("port", "8080")
            put("id", id)
            put("aid", "0")
            put("scy", "auto")
            put("net", "ws")
            put("type", "none")
            put("host", "ws.example.test")
            put("path", "/socket")
            put("tls", "")
            put("sni", "")
            put("fp", "")
            put("alpn", "")
            customize()
        }
        return "vmess://" + encoder.encodeToString(json.toString().toByteArray())
    }

    private fun assertRejected(input: String, type: Class<out RuntimeException> = IllegalArgumentException::class.java) {
        val failure = assertThrows(type) { XrayNode.parse(input) }
        assertNull(failure.message)
        assertNull(failure.cause)
    }
}
