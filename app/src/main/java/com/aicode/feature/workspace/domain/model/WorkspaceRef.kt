package com.aicode.feature.workspace.domain.model

import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
data class WorkspaceRef(val backendInstanceId: String, val workspaceId: String) {
    init {
        val kind = decode(backendInstanceId).first
        require(workspaceId.isNotBlank() && workspaceId.length <= 8192 && workspaceId.none { it.isISOControl() })
        if (kind != BackendKind.PLUGIN) require(workspaceId == normalizeRoot(workspaceId))
    }

    enum class BackendKind { NATIVE_LOCAL, NATIVE_SSH, PLUGIN }
    internal data class SshEndpoint(val host: String, val port: Int, val username: String)

    val backendKind: BackendKind get() = decode(backendInstanceId).first
    val pluginId: String? get() = decode(backendInstanceId).let { if (it.first == BackendKind.PLUGIN) it.second[0] else null }
    val backendLocalId: String? get() = decode(backendInstanceId).let { if (it.first == BackendKind.PLUGIN) it.second[1] else null }
    val profileId: String? get() = decode(backendInstanceId).let { if (it.first == BackendKind.NATIVE_LOCAL) it.second[0] else null }
    internal val sshEndpoint: SshEndpoint? get() {
        val (kind, parts) = decode(backendInstanceId)
        return if (kind == BackendKind.NATIVE_SSH) SshEndpoint(parts[0], parts[1].toInt(), parts[2]) else null
    }
    val stableKey: String get() = encodeParts(listOf(backendInstanceId, workspaceId))

    companion object {
        fun nativeLocal(profileId: String, root: String): WorkspaceRef =
            WorkspaceRef(encode(BackendKind.NATIVE_LOCAL, listOf(profileId)), normalizeRoot(root))

        fun nativeSsh(host: String, port: Int, user: String, root: String): WorkspaceRef {
            require(port in 1..65535)
            require(host.isNotBlank() && host.none { it.isISOControl() || it in "/\\@?#" })
            require(user.isNotBlank() && user.none { it.isISOControl() || it in "/\\@:" })
            return WorkspaceRef(encode(BackendKind.NATIVE_SSH, listOf(host.lowercase(Locale.ROOT), port.toString(), user)), normalizeRoot(root))
        }

        fun plugin(pluginId: String, backendLocalId: String, workspaceId: String): WorkspaceRef =
            WorkspaceRef(pluginBackendId(pluginId, backendLocalId), workspaceId)

        fun pluginBackendId(pluginId: String, localId: String): String {
            require(Regex("[a-z][a-z0-9-]{0,31}\\.[a-z][a-z0-9-]{0,31}").matches(pluginId))
            require(Regex("[A-Za-z][A-Za-z0-9_-]{0,63}").matches(localId))
            return encode(BackendKind.PLUGIN, listOf(pluginId, localId))
        }

        fun kindOf(backendInstanceId: String): BackendKind = decode(backendInstanceId).first

        private fun normalizeRoot(root: String): String {
            require(root.startsWith('/') && root.length <= 8192 && root.none { it.isISOControl() })
            val parts = ArrayList<String>()
            root.split('/').forEach { part ->
                when (part) {
                    "", "." -> Unit
                    ".." -> { require(parts.isNotEmpty()); parts.removeAt(parts.lastIndex) }
                    else -> parts += part
                }
            }
            return "/" + parts.joinToString("/")
        }

        private fun encode(kind: BackendKind, parts: List<String>): String {
            require(parts.all { it.isNotBlank() && it.length <= 8192 && it.none(Char::isISOControl) })
            return "v1:${kind.name}:" + encodeParts(parts)
        }

        private fun encodeParts(parts: List<String>): String = parts.joinToString("") { "${it.length}:$it" }

        private fun decode(value: String): Pair<BackendKind, List<String>> {
            require(value.length <= 32768 && value.startsWith("v1:"))
            val separator = value.indexOf(':', 3)
            require(separator > 3)
            val kind = BackendKind.entries.firstOrNull { it.name == value.substring(3, separator) }
                ?: throw IllegalArgumentException("Unknown execution backend kind")
            val parts = ArrayList<String>()
            var index = separator + 1
            while (index < value.length) {
                val colon = value.indexOf(':', index)
                require(colon > index)
                val lengthText = value.substring(index, colon)
                require(lengthText.all(Char::isDigit) && (lengthText.length == 1 || lengthText[0] != '0'))
                val length = lengthText.toIntOrNull() ?: throw IllegalArgumentException("Invalid execution backend identity")
                require(length in 1..8192 && length.toString() == lengthText && length <= value.length - colon - 1)
                val part = value.substring(colon + 1, colon + 1 + length)
                require(part.isNotBlank() && part.none(Char::isISOControl))
                parts += part
                index = colon + 1 + length
            }
            require(parts.size == when (kind) { BackendKind.NATIVE_LOCAL -> 1; BackendKind.NATIVE_SSH -> 3; BackendKind.PLUGIN -> 2 })
            if (kind == BackendKind.PLUGIN) {
                require(Regex("[a-z][a-z0-9-]{0,31}\\.[a-z][a-z0-9-]{0,31}").matches(parts[0]))
                require(Regex("[A-Za-z][A-Za-z0-9_-]{0,63}").matches(parts[1]))
            }
            if (kind == BackendKind.NATIVE_SSH) {
                require(parts[0] == parts[0].lowercase(Locale.ROOT) && parts[0].none { it in "/\\@?#" })
                require(parts[1].toIntOrNull()?.let { it in 1..65535 && it.toString() == parts[1] } == true)
                require(parts[2].none { it in "/\\@:" })
            }
            return kind to parts
        }
    }
}
