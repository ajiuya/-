package com.aicode.feature.settings.data.repository

import android.content.Context
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.settings.domain.model.XrayNode
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import javax.inject.Inject
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal class StoredXrayNode(val id: String, private val link: String) {
    @Transient val parsed: XrayNode = XrayNode.parse(link)

    init {
        require(UUID.fromString(id).toString() == id)
    }
}

@Serializable
internal data class XrayNodes(
    val nodes: List<StoredXrayNode>,
    val selectedId: String,
    @Required private val version: Int = 1,
    val backupId: String? = null
) {
    init {
        require(version == 1 && nodes.size in 1..XrayNodeStore.MAX_NODES)
        require(nodes.distinctBy { it.id }.size == nodes.size && nodes.any { it.id == selectedId })
        require(backupId == null || (backupId != selectedId && nodes.any { it.id == backupId }))
    }

    val selected: StoredXrayNode get() = nodes.first { it.id == selectedId }
}

internal class XrayNodeStore(
    private val file: File,
    private val encrypt: (ByteArray) -> ByteArray,
    private val decrypt: (ByteArray) -> ByteArray
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        File(context.noBackupFilesDir, "xray-node.enc"), KeystoreCipher::encryptBytes, KeystoreCipher::decryptBytes
    )

    fun exists(): Boolean = !Files.notExists(file.toPath(), NOFOLLOW_LINKS)

    fun read(): XrayNodes {
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..MAX_FILE_BYTES)
        val bytes = decrypt(file.readBytes())
        return try {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            if (text.startsWith('{')) {
                Json.decodeFromString<XrayNodes>(text)
            } else {
                // 旧密文只包含一条链接。只读加载不重写，第一次编辑时才升级。
                val node = StoredXrayNode(UUID(0, 0).toString(), text)
                XrayNodes(listOf(node), node.id)
            }
        } catch (_: Exception) {
            // 解码异常可能携带原始链接或 JSON 片段。
            throw IllegalStateException()
        } finally {
            bytes.fill(0)
        }
    }

    fun save(value: XrayNodes, beforeCommit: () -> Unit = {}) {
        val bytes = Json.encodeToString(value).encodeToByteArray()
        val ciphertext = try {
            encrypt(bytes)
        } finally {
            bytes.fill(0)
        }
        check(ciphertext.size.toLong() in 1..MAX_FILE_BYTES)
        val temporary = File.createTempFile("xray-", ".enc", file.parentFile)
        try {
            FileOutputStream(temporary).use {
                it.write(ciphertext)
                it.fd.sync()
            }
            beforeCommit()
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    fun delete() {
        Files.deleteIfExists(file.toPath())
    }

    companion object {
        const val MAX_NODES = 64
        const val MAX_IMPORT_CHARS = 262_144
        private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    }
}
