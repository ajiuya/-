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

    class UnsupportedProtocol : UnsupportedOperationException()
    class UnsupportedTransport : UnsupportedOperationException()
    class UnsupportedSecurity : UnsupportedOperationException()

    companion object {
        const val MAX_LINK_CHARS = 8192
        private const val FLOW = "xtls-rprx-vision"
        private val insecureFlags = setOf("insecure", "allowInsecure")
        private val streamOptions = insecureFlags + setOf(
            "type", "host", "path", "sni", "fp", "alpn", "serviceName", "authority", "mode"
        )
        private val uriOptions = streamOptions + setOf("security", "headerType", "encryption")
        private val vlessOptions = uriOptions + setOf("flow", "pbk", "sid", "spx")
        private val vmessEmptyOptions = setOf("pcs", "vcn")
        private val vmessOptions = streamOptions + vmessEmptyOptions + setOf(
            "v", "ps", "add", "port", "id", "aid", "scy", "net", "tls"
        )
        private val queryAliases = mapOf(
            "network" to "type", "servername" to "sni", "peer" to "sni", "fingerprint" to "fp",
            "publickey" to "pbk", "shortid" to "sid", "spiderx" to "spx",
            "allowinsecure" to "allowInsecure", "headertype" to "headerType", "servicename" to "serviceName"
        )
        private val fingerprints = setOf(
            "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized"
        )
        private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val dnsLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
        private val tlsDnsLabel = Regex("[a-zA-Z0-9_](?:[a-zA-Z0-9_-]{0,61}[a-zA-Z0-9_])?")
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
            // 导出工具常直接拼接带空格的备注，不能让备注影响 URI 的主机和端口校验。
            val body = text.substringBefore('#')
            val name = decode(text.substringAfter('#', ""))
            when (scheme) {
                "vmess" -> parseVmess(body.substringAfter("://"), name)
                "ss" -> parseShadowsocks(body.substringAfter("://"), name)
                "vless", "trojan" -> parseUri(URI.create(body), scheme, name)
                else -> throw UnsupportedProtocol()
            }
        } catch (_: IllegalArgumentException) {
            // URI、Base64 和 JSON 解码错误可能包含整条分享链接，不能保留原异常。
            throw IllegalArgumentException()
        } catch (_: IOException) {
            throw IllegalArgumentException()
        } catch (_: IllegalStateException) {
            throw IllegalArgumentException()
        }

        private fun endpointAddress(uri: URI): String {
            require(uri.rawPath.isEmpty() || uri.rawPath == "/")
            val address = requireNotNull(uri.host).removeSurrounding("[", "]")
            val host = if (':' in address) {
                require('%' !in address)
                "[$address]"
            } else {
                require(isDnsName(address) || isIpv4(address))
                address
            }
            val prefix = uri.rawUserInfo?.let { "$it@" }.orEmpty()
            require(uri.port in 1..65535 && uri.rawAuthority == "$prefix$host:${uri.port}")
            return address
        }

        private fun parseUri(uri: URI, scheme: String, name: String): XrayNode {
            val user = requireNotNull(uri.rawUserInfo)
            val address = endpointAddress(uri)
            val port = uri.port
            val params = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let(::parseQuery).orEmpty()
            val allowed = if (scheme == "trojan") uriOptions else vlessOptions
            if (params.keys.any { it !in allowed }) throw UnsupportedOperationException()
            if (params["encryption"].orEmpty().lowercase() !in setOf("", "none")) throw UnsupportedSecurity()
            val security = params["security"].orEmpty().lowercase()
            if (scheme == "trojan") {
                if (security !in setOf("", "tls")) throw UnsupportedSecurity()
                val password = decode(user)
                require(password.isNotBlank() && !invisible.containsMatchIn(password))
                val stream = transport(params, address, params["type"], params["headerType"], "tls")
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

            require(uuid.matches(user) && !address.contains(user, ignoreCase = true))
            if (security != "reality" && security != "tls") throw UnsupportedSecurity()
            if (security == "tls" && listOf("pbk", "sid", "spx").any { !params[it].isNullOrEmpty() }) {
                throw UnsupportedSecurity()
            }
            val flow = params["flow"].orEmpty()
            if (flow.isNotEmpty() && flow != FLOW) throw UnsupportedSecurity()
            val stream = transport(params, address, params["type"], params["headerType"], security)
            val sid = params["sid"].orEmpty()
            val fallback = if (sid.isNotEmpty() && address.contains(sid, ignoreCase = true)) "VLESS" else address
            return XrayNode(safeName(name, fallback, sid, shortId = true), buildJsonObject {
                put("protocol", "vless")
                putJsonObject("settings") {
                    put("address", address)
                    put("port", port)
                    put("id", user.lowercase())
                    put("encryption", "none")
                    if (flow.isNotEmpty()) put("flow", flow)
                }
                put("streamSettings", stream)
            })
        }

        private fun decodeBase64(encoded: String): String {
            val decoder = if ('-' in encoded || '_' in encoded) Base64.getUrlDecoder() else Base64.getDecoder()
            return decoder.decode(encoded).decodeToString(throwOnInvalidSequence = true)
        }

        private fun parseShadowsocks(payload: String, name: String): XrayNode {
            if (payload.substringAfter('?', "").isNotEmpty()) throw UnsupportedTransport()
            val body = payload.substringBefore('?')
            val login: String
            val endpoint: String
            val credentials = decode(body.substringBefore('@'))
            if ('@' in body) {
                login = if (':' in credentials) credentials else decodeBase64(credentials)
                endpoint = body.substringAfter('@')
            } else {
                val decoded = decodeBase64(credentials)
                require('@' in decoded && !invisible.containsMatchIn(decoded))
                login = decoded.substringBeforeLast('@')
                endpoint = decoded.substringAfterLast('@')
            }
            val uri = URI.create("ss://$endpoint")
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            val address = endpointAddress(uri)
            require(':' in login)
            val method = when (val cipher = login.substringBefore(':').lowercase()) {
                "aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305" -> cipher
                "chacha20-poly1305" -> "chacha20-ietf-poly1305"
                else -> throw UnsupportedSecurity()
            }
            val password = login.substringAfter(':')
            require(password.isNotBlank() && !invisible.containsMatchIn(password))
            val fallback = if (address.contains(password, ignoreCase = true)) "Shadowsocks" else address
            val label = safeName(name, fallback, password)
            val display = if (label.contains(credentials.trimEnd('='))) fallback else label
            return XrayNode(display, buildJsonObject {
                put("protocol", "shadowsocks")
                putJsonObject("settings") {
                    put("address", address)
                    put("port", uri.port)
                    put("method", method)
                    put("password", password)
                }
            })
        }

        private fun parseVmess(encoded: String, alias: String): XrayNode {
            if ('@' in encoded) throw UnsupportedProtocol()
            val json = decodeBase64(encoded)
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
                            require(key == "port" || key == "aid" || key == "v" || key in insecureFlags)
                            reader.nextString()
                        }
                        JsonToken.BOOLEAN -> {
                            require(key in insecureFlags)
                            reader.nextBoolean().toString()
                        }
                        else -> throw IllegalArgumentException()
                    }
                    if (key in vmessEmptyOptions && value.isNotEmpty()) throw UnsupportedOperationException()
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
            if ((fields["v"] ?: "2") != "2" || fields["aid"].orEmpty().ifEmpty { "0" } != "0") throw UnsupportedProtocol()
            if (tls !in setOf("", "none", "tls") || security !in setOf("auto", "aes-128-gcm", "chacha20-poly1305")) {
                throw UnsupportedSecurity()
            }
            val stream = transport(fields, address, fields["net"], fields["type"], tls.ifEmpty { "none" })
            val name = alias.ifBlank { fields["ps"].orEmpty() }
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
            fields: Map<String, String>, address: String, type: String?, header: String?, security: String
        ): JsonObject = buildJsonObject {
            val network = when (val value = type.orEmpty().lowercase()) {
                "", "tcp", "raw" -> "tcp"
                "websocket" -> "ws"
                "splithttp" -> "xhttp"
                "ws", "grpc", "httpupgrade", "xhttp" -> value
                else -> throw UnsupportedTransport()
            }
            // 有些导出器同时写入两个证书选项，必须分别校验，不能让后一个覆盖前一个。
            for (key in insecureFlags) {
                if (fields[key].orEmpty().lowercase() !in setOf("", "0", "false")) throw UnsupportedSecurity()
            }
            if (!fields["flow"].isNullOrEmpty() && network != "tcp") throw UnsupportedOperationException()
            if (security == "reality" && network !in setOf("tcp", "grpc", "xhttp")) throw UnsupportedTransport()
            val headerType = header.orEmpty().lowercase()
            val vmessHttp = "net" in fields && network == "tcp" && headerType == "http"
            val vmessGrpc = "net" in fields && network == "grpc" && headerType in setOf("gun", "multi")
            if (headerType !in setOf("", "none") && !vmessHttp && !vmessGrpc) {
                throw UnsupportedTransport()
            }
            val mode = fields["mode"].orEmpty().lowercase()
            if (network != "grpc" && (!fields["serviceName"].isNullOrEmpty() || !fields["authority"].isNullOrEmpty())) {
                throw UnsupportedTransport()
            }
            if (network !in setOf("grpc", "xhttp") && mode.isNotEmpty()) throw UnsupportedTransport()
            put("network", network)
            val host = fields["host"].orEmpty()
            val path = fields["path"].orEmpty()
            val serverHost = when (network) {
                "tcp" -> {
                    if (vmessHttp) {
                        put("tcpSettings", tcpHttpSettings(host, path))
                        host.substringBefore(',').trim().takeIf(::isDnsName) ?: address
                    } else {
                        if (host.isNotEmpty() || (path.isNotEmpty() && path != "/")) throw UnsupportedTransport()
                        address
                    }
                }
                "grpc" -> {
                    val service = fields["serviceName"].orEmpty().ifEmpty { path }
                    val authority = fields["authority"].orEmpty().ifEmpty { host }
                    if ((path.isNotEmpty() && service != path) || (host.isNotEmpty() && host != authority)) {
                        throw UnsupportedTransport()
                    }
                    val rpcMode = mode.ifEmpty { if (headerType == "multi") "multi" else "gun" }
                    if (rpcMode !in setOf("gun", "multi") || (headerType in setOf("gun", "multi") && rpcMode != headerType)) {
                        throw UnsupportedTransport()
                    }
                    require(service.none { it.isWhitespace() || it in "?#\\" } && !service.startsWith("//"))
                    putJsonObject("grpcSettings") {
                        put("serviceName", service)
                        if (authority.isNotEmpty()) put("authority", authority)
                        put("multiMode", rpcMode == "multi")
                    }
                    authority.ifEmpty { address }
                }
                else -> {
                    val requestPath = path.ifEmpty { "/" }
                    require(requestPath.startsWith('/') && !requestPath.startsWith("//") && '#' !in requestPath)
                    require(URI.create(requestPath).rawAuthority == null)
                    putJsonObject("${network}Settings") {
                        put("path", requestPath)
                        if (host.isNotEmpty()) put("host", host)
                        if (network == "xhttp") {
                            if (mode !in setOf("", "auto", "packet-up", "stream-up", "stream-one")) throw UnsupportedTransport()
                            put("mode", mode.ifEmpty { "auto" })
                        }
                    }
                    host.ifEmpty { address }
                }
            }
            require(serverHost == address || isDnsName(serverHost) || isIpv4(serverHost))
            put("security", security)
            val defaultSni = serverHost.takeIf(::isDnsName) ?: address
            when (security) {
                "tls" -> put("tlsSettings", tlsSettings(fields, address, defaultSni))
                "reality" -> put("realitySettings", realitySettings(fields, address, defaultSni))
            }
        }

        private fun tcpHttpSettings(host: String, path: String) = buildJsonObject {
            val hosts = if (host.isEmpty()) emptyList() else host.split(',').map { it.trim() }
            require(hosts.all { isDnsName(it) || isIpv4(it) })
            val paths = path.ifEmpty { "/" }.split(',').map { it.trim() }
            for (value in paths) {
                require(value.startsWith('/') && !value.startsWith("//") && '#' !in value)
                require(URI.create(value).rawAuthority == null && !invisible.containsMatchIn(decode(value)))
            }
            putJsonObject("header") {
                put("type", "http")
                putJsonObject("request") {
                    putJsonArray("path") { paths.forEach { add(JsonPrimitive(it)) } }
                    if (hosts.isNotEmpty()) putJsonObject("headers") {
                        putJsonArray("Host") { hosts.forEach { add(JsonPrimitive(it)) } }
                    }
                }
            }
        }

        private fun tlsSettings(fields: Map<String, String>, address: String, serverHost: String) = buildJsonObject {
            val sni = fields["sni"].orEmpty().ifEmpty { serverHost }
            require(sni == address || isDnsName(sni, tlsDnsLabel) || isIpv4(sni))
            put("serverName", sni)
            fields["fp"]?.takeIf { it.isNotEmpty() }?.lowercase()?.let {
                if (it !in fingerprints) throw UnsupportedSecurity()
                put("fingerprint", it)
            }
            fields["alpn"]?.takeIf { it.isNotEmpty() }?.let { alpn ->
                putJsonArray("alpn") {
                    for (protocol in alpn.split(',').map { it.trim() }) {
                        if (protocol != "http/1.1" && protocol != "h2") throw UnsupportedSecurity()
                        add(JsonPrimitive(protocol))
                    }
                }
            }
        }

        private fun realitySettings(fields: Map<String, String>, address: String, defaultSni: String) = buildJsonObject {
            val fp = fields["fp"].orEmpty().lowercase().ifEmpty { "chrome" }
            if (fp !in fingerprints || !fields["alpn"].isNullOrEmpty()) throw UnsupportedSecurity()
            val sni = fields["sni"]?.also { require(isDnsName(it)) } ?: defaultSni
            val password = requireNotNull(fields["pbk"])
            require(password.length == 43 && Base64.getUrlDecoder().decode(password).size == 32)
            require(!address.contains(password, ignoreCase = true))
            val sid = fields["sid"].orEmpty()
            require(shortIdPattern.matches(sid))
            val spx = fields["spx"] ?: "/"
            require(path.matches(spx) && "//" !in spx && spx.split('/').none { it == "." || it == ".." })
            put("serverName", sni)
            put("fingerprint", fp)
            put("password", password)
            put("shortId", sid)
            put("spiderX", spx)
        }

        private fun parseQuery(query: String): Map<String, String> {
            val params = mutableMapOf<String, String>()
            for (pair in query.split('&')) {
                val separator = pair.indexOf('=')
                require(separator > 0)
                val key = decode(pair.substring(0, separator)).lowercase()
                val value = decode(pair.substring(separator + 1))
                require(optionName.matches(key) && !invisible.containsMatchIn(value))
                require(params.put(queryAliases[key] ?: key, value) == null)
            }
            return params
        }

        private fun decode(raw: String): String {
            val decoded = URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name())
            require('\uFFFD' !in decoded)
            return decoded
        }

        private fun isDnsName(name: String): Boolean = isDnsName(name, dnsLabel)

        private fun isDnsName(name: String, label: Regex): Boolean =
            name.length in 1..253 && name.substringAfterLast('.').any { it.isLetter() } &&
                name.split('.').all { label.matches(it) }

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
