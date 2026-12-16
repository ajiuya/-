package com.aicode.feature.settings.domain.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class VlessNodeTest {
    private val id = "12345678-1234-4abc-8def-0123456789ab"
    private val address = "node.example.test"
    private val pbk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (251 - it).toByte() })
    private val sid = "0123456789abcDEF"
    private val endpoint = "vless://$id@$address:443"
    private val required = "security=reality&flow=xtls-rprx-vision&pbk=$pbk"
    private val link = "$endpoint?$required&type=tcp&encryption=none&headerType=none" +
        "&fp=chrome&sni=www.example.test&sid=$sid&spx=%2F"

    @Test
    fun singleOutboundUsesTypedSettingsAndRealityPassword() {
        val node = XrayNode.parse("\t $link#%E6%B5%8B%E8%AF%95%20A+B%2BC\r\n")

        assertEquals("测试 A+B+C", node.displayName)
        val expected = Json.parseToJsonElement(
            """
            {
              "protocol": "vless",
              "settings": {
                "address": "$address", "port": 443, "id": "$id",
                "encryption": "none", "flow": "xtls-rprx-vision"
              },
              "streamSettings": {
                "network": "tcp", "security": "reality",
                "realitySettings": {
                  "serverName": "www.example.test", "fingerprint": "chrome",
                  "password": "$pbk", "shortId": "$sid", "spiderX": "/"
                }
              }
            }
            """.trimIndent()
        )
        assertEquals(expected, node.outbound())
    }

    @Test
    fun rawIpv6KeepsSniAndDecodesAnOrdinaryPath() {
        val node = XrayNode.parse(
            "vless://${id.uppercase()}@[2001:db8::1]:65535?$required&type=raw&headerType=" +
                "&fp=firefox&sni=www%2Eexample.test&sid=&spx=%2Fdir%2Fa_b-1.2~"
        )
        val outbound = node.outbound()
        val settings = outbound.getValue("settings").jsonObject
        val stream = outbound.getValue("streamSettings").jsonObject
        val reality = stream.getValue("realitySettings").jsonObject

        assertEquals("2001:db8::1", node.displayName)
        assertEquals("2001:db8::1", settings.getValue("address").jsonPrimitive.content)
        assertEquals(id, settings.getValue("id").jsonPrimitive.content)
        assertEquals("65535", settings.getValue("port").jsonPrimitive.content)
        assertEquals("tcp", stream.getValue("network").jsonPrimitive.content)
        assertEquals("www.example.test", reality.getValue("serverName").jsonPrimitive.content)
        assertEquals("firefox", reality.getValue("fingerprint").jsonPrimitive.content)
        assertEquals("", reality.getValue("shortId").jsonPrimitive.content)
        assertEquals("/dir/a_b-1.2~", reality.getValue("spiderX").jsonPrimitive.content)
    }

    @Test
    fun defaultsMatchShareFormatAndAddressIsTheOnlyFallback() {
        val node = XrayNode.parse("vless://$id@192.0.2.1:1?$required#%20")
        val stream = node.outbound().getValue("streamSettings").jsonObject
        val reality = stream.getValue("realitySettings").jsonObject

        assertEquals("192.0.2.1", node.displayName)
        assertEquals("192.0.2.1", reality.getValue("serverName").jsonPrimitive.content)
        assertEquals("chrome", reality.getValue("fingerprint").jsonPrimitive.content)
        assertEquals("", reality.getValue("shortId").jsonPrimitive.content)
        assertEquals("/", reality.getValue("spiderX").jsonPrimitive.content)
        assertEquals(address, XrayNode.parse("$link#").displayName)
        assertEquals(address, XrayNode.parse(link).displayName)
    }

    @Test
    fun displayNameRemovesControlAndBidiCharactersAndHidesSensitiveFragments() {
        val node = XrayNode.parse("$link#%00%E2%80%AE测试%0D%0A%1BNode%E2%81%A6")
        assertEquals("测试Node", node.displayName)
        listOf(
            "%00%0D%E2%80%AE", id, id.uppercase(), pbk, sid, "Node-$sid", "test%40example.test",
            "vless%3A%2F%2F$id%40$address%3A443", "token%3Ddummy", "sk-fictional-test-only",
            "pbk%3D$pbk", "user%3Apass%40$address", "vless%253A%252F%252F$id"
        ).forEach { assertEquals(address, XrayNode.parse("$link#$it").displayName) }
        val shortIdLink = link.replace(sid, "ab")
        assertEquals(address, XrayNode.parse("$shortIdLink#Node-AB").displayName)
        assertEquals("Lab", XrayNode.parse("$shortIdLink#Lab").displayName)
        listOf(id, pbk, sid, address, "测试Node", "vless://").forEach { assertFalse(node.toString().contains(it)) }
    }

    @Test
    fun limitsOriginalInputBeforeTrimAndShortensDisplayName() {
        val atLimit = "$link#".padEnd(8192, '名')
        assertEquals("名".repeat(64), XrayNode.parse(atLimit).displayName)
        assertRejected(" $atLimit")
        assertRejected(atLimit + "x")
    }

    @Test
    fun rejectsNonLinksSubscriptionsAndMultipleEntries() {
        listOf("", "{}", "{\"outbounds\":[]}", "bm90LWEtbm9kZQ==", "$link\n$link", "$link#$link").forEach {
            assertRejected(it)
        }
        listOf("https://subscription.example.test/list", link.replace("vless://", "vmess://")).forEach {
            assertRejected(it, UnsupportedOperationException::class.java)
        }
    }

    @Test
    fun rejectsNonCanonicalUserInfoAuthorityAndPort() {
        listOf(
            "", "1-2-3-4-5", id.replace("-", ""), id.dropLast(1), id.dropLast(1) + "g",
            "$id:dummy", "$id@$id", id.replace("-", "%2D"), "%31${id.drop(1)}"
        ).forEach { assertRejected(link.replace(id, it)) }
        listOf(
            "", "0", "65536", "-1", "+443", "0443", "%3443", "４４３", "443:443", "443/extra", "9".repeat(80)
        ).forEach { assertRejected(link.replace(":443?", ":$it?")) }
        assertRejected(link.replace(":443?", "?"))
        listOf(
            "", "-bad.test", "node..test", "node%2Etest", "192.0.2.256", "192.0.02.1",
            "2001:db8::1", "[2001:::1]", "[2001:db8::1%25test]", "$id.example.test"
        ).forEach { assertRejected(link.replace(address, it)) }
    }

    @Test
    fun rejectsDuplicateDecodedKeysAndMalformedPairs() {
        listOf("fp=chrome", "%66p=firefox", "PBK=$pbk", "security=tls", "sid=", "=x", "fp", "", "&key=x").forEach {
            assertRejected("$link&$it")
        }
    }

    @Test
    fun optionalFlowAndAlternativeRealityKeysKeepTheSameSecuritySettings() {
        val original = XrayNode.parse(link).outbound()
        val withoutFlow = XrayNode.parse(link.replace("flow=xtls-rprx-vision&", "")).outbound()
        assertNull(withoutFlow.getValue("settings").jsonObject["flow"])
        assertEquals(original["streamSettings"], withoutFlow["streamSettings"])
        val aliases = link.replace("type=tcp", "network=raw").replace("pbk=", "publicKey=")
            .replace("sid=", "shortId=").replace("sni=", "serverName=").replace("fp=", "fingerprint=")
        assertEquals(original, XrayNode.parse(aliases).outbound())
        listOf("publicKey=$pbk", "serverName=other.example.test", "network=tcp").forEach { assertRejected("$link&$it") }
    }

    @Test
    fun rejectsUnsupportedOptionsRatherThanIgnoringOrDowngradingThem() {
        listOf(
            "type=tcp" to "type=ws", "security=reality" to "security=tls", "security=reality" to "security=none",
            "flow=xtls-rprx-vision" to "flow=xtls-rprx-vision-udp443", "encryption=none" to "encryption=other",
            "headerType=none" to "headerType=http", "fp=chrome" to "fp=unsafe", "fp=chrome" to "fp=hellogolang",
            "fp=chrome" to "fp=unknown", "security=reality&" to "", "type=tcp" to "type=grpc"
        ).forEach { (from, to) -> assertRejected(link.replace(from, to), UnsupportedOperationException::class.java) }
        listOf(
            "allowInsecure=1", "alpn=h2", "pqv=dummy", "ech=dummy", "pcs=x", "vcn=x",
            "password=dummy", "host=example.test", "unknown="
        ).forEach { assertRejected("$link&$it", UnsupportedOperationException::class.java) }
    }

    @Test
    fun validatesRealityKeyLengthAlphabetAndShortIdPairs() {
        assertRejected(link.replace("&pbk=$pbk", ""))
        listOf("", pbk.drop(1), pbk + "A", "$pbk=", "+${pbk.drop(1)}", "/${pbk.drop(1)}", "%25${pbk.drop(1)}").forEach {
            assertRejected(link.replace(pbk, it))
        }
        listOf("0", "ABC", "0g", " 0", "ff".repeat(9)).forEach { assertRejected(link.replace(sid, it)) }
        assertEquals(address, XrayNode.parse(link.replace(sid, "aB")).displayName)
    }

    @Test
    fun rejectsMalformedSniAndEscapesWithoutExposingParserErrors() {
        listOf(
            "", "a..test", "-a.test", "a-.test", "a_b.test", "*.test", "www.example.test%3A443", "a%40b.test",
            "a%00.test", "a%0D%0A.test", "a%E2%80%AE.test", "a".repeat(64) + ".test"
        ).forEach { assertRejected(link.replace("www.example.test", it)) }
        listOf("%", "%0", "%GG", "%FF", "%C0%AF", "%E4%B8").forEach {
            assertRejected("$link#test$it")
            assertRejected(link.replace("%2F", "%2F$it"))
        }
        assertRejected(link.replace("fp=chrome", "fp=chr\tome"))
        assertRejected(link.replace("fp=chrome", "fp=chrome%00"))
    }

    @Test
    fun spiderXAllowsOnlySimpleAbsolutePaths() {
        listOf(
            "", "dir", "https%3A%2F%2Fexample.test", "%2F%2Fexample.test", "%2Fdir%2F%2Ftest", "%2F%5Ctest",
            "%2F%2e%2e%2Ftest", "%2F.%2Ftest", "%2F%25", "%2F%252F", "%2Ftest%20name", "%2F%0A",
            "%2F%23fragment", "%2F%3Fp%3D1-2", "%2F%3Fc%3D9999999999999999999999", "%2F%26x%3D1"
        ).forEach { assertRejected(link.replace("spx=%2F", "spx=$it")) }
    }

    private fun assertRejected(input: String, type: Class<out RuntimeException> = IllegalArgumentException::class.java) {
        val failure = assertThrows(type) { XrayNode.parse(input) }
        assertNull(failure.message)
        assertNull(failure.cause)
    }
}
