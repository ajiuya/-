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
import javax.inject.Inject

internal class XrayNodeStore(
    private val file: File,
    private val encrypt: (ByteArray) -> ByteArray,
    private val decrypt: (ByteArray) -> ByteArray
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        File(context.noBackupFilesDir, "xray-node.enc"), KeystoreCipher::encryptBytes, KeystoreCipher::decryptBytes
    )

    fun exists(): Boolean = Files.exists(file.toPath(), NOFOLLOW_LINKS)

    fun read(): XrayNode {
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..32768L)
        val bytes = decrypt(file.readBytes())
        return try {
            XrayNode.parse(bytes.decodeToString(throwOnInvalidSequence = true))
        } finally {
            bytes.fill(0)
        }
    }

    fun save(link: String) {
        val bytes = link.encodeToByteArray()
        val ciphertext = try {
            encrypt(bytes)
        } finally {
            bytes.fill(0)
        }
        val temporary = File.createTempFile("xray-", ".enc", file.parentFile)
        try {
            FileOutputStream(temporary).use {
                it.write(ciphertext)
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    fun delete() {
        Files.deleteIfExists(file.toPath())
    }
}
