package com.aicode.feature.settings.domain.model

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
    fun rejectsUnsupportedProtocolAndInsecureTrojanOptions() {
        assertRejected("ss://fixture@$address:443", UnsupportedOperationException::class.java)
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
        for (raw in listOf(
            vmessLink { put("aid", 1) },
            vmessLink { put("net", "grpc") },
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
