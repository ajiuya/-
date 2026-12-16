package com.aicode.feature.settings.domain.model

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal class XrayNode private constructor(
    val displayName: String,
    private val config: JsonObject
) {
    fun outbound(): JsonObject = config

    companion object {
        const val MAX_LINK_CHARS = 8192
        private const val FLOW = "xtls-rprx-vision"
        private val vlessOptions = setOf(
            "type", "security", "flow", "encryption", "headerType", "fp", "sni", "pbk", "sid", "spx"
        )
        private val trojanOptions = setOf(
            "type", "security", "headerType", "sni", "fp", "alpn", "host", "path", "allowInsecure"
        )
        private val vmessOptions = setOf(
            "v", "ps", "add", "port", "id", "aid", "scy", "net", "type", "host", "path", "tls", "sni", "fp", "alpn", "allowInsecure"
        )
        private val fingerprints = setOf(
            "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized"
        )
        private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val dnsLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
        private val optionName = Regex("[a-zA-Z][a-zA-Z0-9_-]*")
        private val shortIdPattern = Regex("(?:[0-9a-fA-F]{2}){0,8}")
        private val path = Regex("/[a-zA-Z0-9._~/-]*")
        private val invisible = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")
        private val nameToken = Regex("[a-zA-Z0-9]+")
        private val sensitiveName = Regex(
            """[:=@?]|%[0-9a-f]{2}|[a-z0-9_-]{32,}|\bsk-[a-z0-9_-]+|""" +
                """\b(?:bearer|password|token|secret|api[-_ ]?key|uuid|pbk|sid)\b""",
            RegexOption.IGNORE_CASE
        )

        fun parse(link: String): XrayNode = try {
            require(link.length <= MAX_LINK_CHARS)
            val text = link.trim()
            val scheme = text.substringBefore("://", "").lowercase()
            require(scheme.isNotEmpty() && text.none { it.isISOControl() })
            require(text.indexOf("://", scheme.length + 3) == -1)
            when (scheme) {
                "vmess" -> parseVmess(text.substringAfter("://"))
                "vless", "trojan" -> parseUri(URI.create(text), scheme)
                else -> throw UnsupportedOperationException()
            }
        } catch (_: IllegalArgumentException) {
            // URI、Base64 和 JSON 解码错误可能包含整条分享链接，不能保留原异常。
            throw IllegalArgumentException()
        } catch (_: IOException) {
            throw IllegalArgumentException()
        } catch (_: IllegalStateException) {
            throw IllegalArgumentException()
        }

        private fun parseUri(uri: URI, scheme: String): XrayNode {
            require(uri.rawPath == "" || (scheme == "trojan" && uri.rawPath == "/"))
            val user = requireNotNull(uri.rawUserInfo)
            val address = requireNotNull(uri.host).removeSurrounding("[", "]")
            val host = if (':' in address) {
                require('%' !in address)
                "[$address]"
            } else {
                require(isDnsName(address) || isIpv4(address))
                address
            }
            val port = uri.port
            require(port in 1..65535 && uri.rawAuthority == "$user@$host:$port")
            val name = decode(uri.rawFragment.orEmpty())
            val params = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let(::parseQuery).orEmpty()
            if (scheme == "trojan") {
                if (params.keys.any { it !in trojanOptions } || (params["security"] ?: "tls").lowercase() != "tls") {
                    throw UnsupportedOperationException()
                }
                val password = decode(user)
                require(password.isNotBlank() && !invisible.containsMatchIn(password))
                val stream = transport(params, address, params["type"], params["headerType"], tls = true)
                val fallback = if (address.contains(password, ignoreCase = true)) "Trojan" else address
                return XrayNode(safeName(name, fallback, password), buildJsonObject {
                    put("protocol", "trojan")
                    putJsonObject("settings") {
                        put("address", address)
                        put("port", port)
                        put("password", password)
                    }
                    put("streamSettings", stream)
                })
            }

            require(uuid.matches(user))
            val network = params["type"]?.lowercase() ?: "tcp"
            val fp = params["fp"]?.lowercase() ?: "chrome"
            val header = params["headerType"].orEmpty()
            if (params.keys.any { it !in vlessOptions } || (network != "tcp" && network != "raw") ||
                params["security"]?.lowercase() != "reality" || params["flow"] != FLOW ||
                (params["encryption"] ?: "none") != "none" ||
                (header.isNotEmpty() && header != "none") || fp !in fingerprints
            ) throw UnsupportedOperationException()

            val sni = params["sni"]?.also { require(isDnsName(it)) } ?: address
            val password = requireNotNull(params["pbk"])
            require(password.length == 43 && Base64.getUrlDecoder().decode(password).size == 32)
            require(!address.contains(user, ignoreCase = true) && !address.contains(password, ignoreCase = true))
            val sid = params["sid"].orEmpty()
            require(shortIdPattern.matches(sid))
            val spx = params["spx"] ?: "/"
            require(path.matches(spx) && "//" !in spx && spx.split('/').none { it == "." || it == ".." })
            val fallback = if (sid.isNotEmpty() && address.contains(sid, ignoreCase = true)) "VLESS" else address
            return XrayNode(safeName(name, fallback, sid, shortId = true), buildJsonObject {
                put("protocol", "vless")
                putJsonObject("settings") {
                    put("address", address)
                    put("port", port)
                    put("id", user.lowercase())
                    put("encryption", "none")
                    put("flow", FLOW)
                }
                putJsonObject("streamSettings") {
                    put("network", "tcp")
                    put("security", "reality")
                    putJsonObject("realitySettings") {
                        put("serverName", sni)
                        put("fingerprint", fp)
                        put("password", password)
                        put("shortId", sid)
                        put("spiderX", spx)
                    }
                }
            })
        }

        private fun parseVmess(payload: String): XrayNode {
            val encoded = payload.substringBefore('#')
            if ('@' in encoded) throw UnsupportedOperationException()
            val decoder = if ('-' in encoded || '_' in encoded) Base64.getUrlDecoder() else Base64.getDecoder()
            val json = decoder.decode(encoded).decodeToString(throwOnInvalidSequence = true)
            val fields = mutableMapOf<String, String>()
            // v2 只接受平面字段，拒绝重复键、嵌套配置和尾随内容。
            JsonReader(json.reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (key !in vmessOptions) throw UnsupportedOperationException()
                    val value = when (reader.peek()) {
                        JsonToken.STRING -> reader.nextString()
                        JsonToken.NUMBER -> {
                            require(key == "port" || key == "aid" || key == "v" || key == "allowInsecure")
                            reader.nextString()
                        }
                        JsonToken.BOOLEAN -> {
                            require(key == "allowInsecure")
                            reader.nextBoolean().toString()
                        }
                        else -> throw IllegalArgumentException()
                    }
                    require(key == "ps" || !invisible.containsMatchIn(value))
                    require(fields.put(key, value) == null)
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            val address = requireNotNull(fields["add"]).removeSurrounding("[", "]")
            if (':' in address) {
                require('%' !in address && URI.create("//[$address]").host == "[$address]")
            } else require(isDnsName(address) || isIpv4(address))
            val rawPort = requireNotNull(fields["port"])
            val port = rawPort.toInt()
            require(port in 1..65535 && port.toString() == rawPort)
            val id = requireNotNull(fields["id"])
            require(uuid.matches(id) && !address.contains(id, ignoreCase = true))
            val security = fields["scy"].orEmpty().lowercase().ifEmpty { "auto" }
            val tls = fields["tls"].orEmpty().lowercase()
            if ((fields["v"] ?: "2") != "2" || fields["aid"].orEmpty().ifEmpty { "0" } != "0" ||
                tls !in setOf("", "none", "tls") || security !in setOf("auto", "aes-128-gcm", "chacha20-poly1305")
            ) throw UnsupportedOperationException()
            val stream = transport(fields, address, fields["net"], fields["type"], tls == "tls")
            val name = decode(payload.substringAfter('#', "")).ifBlank { fields["ps"].orEmpty() }
            return XrayNode(safeName(name, address, id), buildJsonObject {
                put("protocol", "vmess")
                putJsonObject("settings") {
                    put("address", address)
                    put("port", port)
                    put("id", id.lowercase())
                    put("security", security)
                }
                put("streamSettings", stream)
            })
        }

        private fun transport(
            fields: Map<String, String>, address: String, type: String?, header: String?, tls: Boolean
        ): JsonObject = buildJsonObject {
            val network = when (type.orEmpty().lowercase()) {
                "", "tcp", "raw" -> "tcp"
                "ws" -> "ws"
                else -> throw UnsupportedOperationException()
            }
            if (header.orEmpty() !in setOf("", "none") ||
                fields["allowInsecure"].orEmpty() !in setOf("", "0", "false")
            ) throw UnsupportedOperationException()
            put("network", network)
            val host = fields["host"].orEmpty()
            val wsPath = fields["path"].orEmpty().ifEmpty { "/" }
            if (network == "ws") {
                require(host.isEmpty() || isDnsName(host) || isIpv4(host))
                require(wsPath.startsWith('/') && !wsPath.startsWith("//") && '#' !in wsPath)
                require(URI.create(wsPath).rawAuthority == null)
                putJsonObject("wsSettings") {
                    put("path", wsPath)
                    if (host.isNotEmpty()) put("host", host)
                }
            } else if (host.isNotEmpty() || wsPath != "/") throw UnsupportedOperationException()
            put("security", if (tls) "tls" else "none")
            if (tls) putJsonObject("tlsSettings") {
                val sni = fields["sni"].orEmpty().ifEmpty { host.ifEmpty { address } }
                require(sni == address || isDnsName(sni) || isIpv4(sni))
                put("serverName", sni)
                fields["fp"]?.takeIf { it.isNotEmpty() }?.lowercase()?.let {
                    if (it !in fingerprints) throw UnsupportedOperationException()
                    put("fingerprint", it)
                }
                fields["alpn"]?.takeIf { it.isNotEmpty() }?.let { alpn ->
                    putJsonArray("alpn") {
                        for (protocol in alpn.split(',').map { it.trim() }) {
                            if (protocol != "http/1.1" && protocol != "h2") throw UnsupportedOperationException()
                            add(JsonPrimitive(protocol))
                        }
                    }
                }
            }
        }

        private fun parseQuery(query: String): Map<String, String> {
            val params = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
            for (pair in query.split('&')) {
                val separator = pair.indexOf('=')
                require(separator > 0)
                val key = decode(pair.substring(0, separator))
                val value = decode(pair.substring(separator + 1))
                require(optionName.matches(key) && !invisible.containsMatchIn(value))
                require(params.put(key, value) == null)
            }
            return params
        }

        private fun decode(raw: String): String {
            val decoded = URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name())
            require('\uFFFD' !in decoded)
            return decoded
        }

        private fun isDnsName(name: String): Boolean =
            name.length in 1..253 && name.substringAfterLast('.').any { it.isLetter() } &&
                name.split('.').all { dnsLabel.matches(it) }

        private fun isIpv4(address: String): Boolean {
            val parts = address.split('.')
            return parts.size == 4 && parts.all { part ->
                val number = part.toIntOrNull()
                number != null && number in 0..255 && number.toString() == part
            }
        }

        private fun safeName(label: String, fallback: String, secret: String, shortId: Boolean = false): String {
            val name = label.replace(invisible, "").trim()
            if (name.isEmpty() || sensitiveName.containsMatchIn(name)) return fallback
            if (secret.isNotEmpty() && name.contains(secret, ignoreCase = true)) {
                // 仅短的 REALITY ID 可能碰巧是普通单词的一部分；密码始终按完整子串匹配。
                if (!shortId || secret.length >= 8 || nameToken.findAll(name).any { it.value.equals(secret, ignoreCase = true) }) {
                    return fallback
                }
            }
            return name.take(64).trimEnd { it.isWhitespace() || it.isHighSurrogate() }
        }
    }
}
