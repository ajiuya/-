package com.aicode.feature.credentials.data.repository

import com.aicode.feature.credentials.domain.model.GitCredential
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One stable directory is shared read-only with CHROOT; only its children are atomically replaced. */
internal class GitCredentialFileStore(
    private val filesDir: File,
    private val expectedUid: Int = owner(filesDir)
) {
    val directory = File(filesDir, "aicode/git-auth")
    private val legacy = File(filesDir, "aicode/git-credentials")
    private val credentials = File(directory, "git-credentials")
    private val gate = gates.computeIfAbsent(filesDir.absolutePath) { Any() }

    fun read(): List<GitCredential> = synchronized(gate) {
        prepare()
        GitCredentialFileCodec.decode(readPrivate(credentials))
    }

    fun write(values: List<GitCredential>) = synchronized(gate) {
        prepare()
        // Refuse to overwrite damaged existing data or resurrect a legacy copy.
        GitCredentialFileCodec.decode(readPrivate(credentials))
        atomicPrivate(credentials, GitCredentialFileCodec.encode(values), executable = false)
    }

    fun publishHelper(helper: ByteArray) = synchronized(gate) {
        prepare()
        if (helper.isEmpty() || helper.size > 64 * 1024 || helper.any { it == 0.toByte() }) {
            throw IOException("Invalid Git credential helper resource")
        }
        atomicPrivate(File(directory, "git-credential-aicode"), helper, executable = true)
        val config = "[credential]\n    helper =\n    helper = \"!AICODE_CRED_NO_PROMPT=1 AICODE_CREDENTIAL_FILE=/root/.aicode/git-auth/git-credentials /bin/sh /root/.aicode/git-auth/git-credential-aicode\"\n"
        atomicPrivate(File(directory, "gitconfig.credential"), config.toByteArray(Charsets.US_ASCII), executable = false)
    }

    private fun prepare() {
        if (filesDir.absoluteFile != filesDir.canonicalFile) throw IOException("Invalid credential root")
        checkDirectory(filesDir, privateMode = false)
        ensurePrivateDirectory(File(filesDir, "aicode"))
        ensurePrivateDirectory(directory)
        if (!Files.exists(credentials.toPath(), NOFOLLOW_LINKS)) {
            val initial = when {
                !Files.exists(legacy.toPath(), NOFOLLOW_LINKS) -> emptyList()
                Files.isSymbolicLink(legacy.toPath()) -> {
                    requireLegacyAlias()
                    emptyList()
                }
                else -> GitCredentialFileCodec.decode(readPrivate(legacy))
            }
            atomicPrivate(credentials, GitCredentialFileCodec.encode(initial), executable = false)
        }
        GitCredentialFileCodec.decode(readPrivate(credentials))
        ensureLegacyAlias()
    }

    private fun ensurePrivateDirectory(file: File) {
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(file.toPath(), PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY))
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                // A concurrent preparer must still pass the same identity and permissions checks.
            }
        }
        checkDirectory(file, privateMode = file == directory)
    }

    private fun checkDirectory(file: File, privateMode: Boolean) {
        if (!Files.isDirectory(file.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(file.toPath()) || owner(file) != expectedUid) {
            throw IOException("Invalid Git credential directory")
        }
        val mode = Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS)
        if (privateMode && mode != PRIVATE_DIRECTORY) throw IOException("Git credential directory is not private")
        val group = (Files.getAttribute(file.toPath(), "unix:gid", NOFOLLOW_LINKS) as Number).toInt()
        if (java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE in mode ||
            java.nio.file.attribute.PosixFilePermission.GROUP_WRITE in mode && group != expectedUid) {
            throw IOException("Git credential directory is writable by another identity")
        }
    }

    private fun readPrivate(file: File): ByteArray {
        checkPrivateFile(file)
        val before = identity(file)
        val bytes = FileChannel.open(file.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            if (channel.size() !in 0..GitCredentialFileCodec.MAX_BYTES.toLong()) throw IOException("Git credential size exceeded")
            val buffer = ByteBuffer.allocate(channel.size().toInt() + 1)
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) { }
            if (buffer.position() > GitCredentialFileCodec.MAX_BYTES) throw IOException("Git credential size exceeded")
            buffer.array().copyOf(buffer.position())
        }
        if (before != identity(file)) throw IOException("Git credential source changed during read")
        return bytes
    }

    private fun checkPrivateFile(file: File) {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(file.toPath()) || owner(file) != expectedUid ||
            (Files.getAttribute(file.toPath(), "unix:nlink", NOFOLLOW_LINKS) as Number).toInt() != 1 ||
            Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS) != PRIVATE_FILE) {
            throw IOException("Invalid private Git credential file")
        }
    }

    private fun ensureLegacyAlias() {
        if (Files.isSymbolicLink(legacy.toPath())) {
            requireLegacyAlias()
            return
        }
        if (Files.exists(legacy.toPath(), NOFOLLOW_LINKS)) checkPrivateFile(legacy)
        val temporary = File(legacy.parentFile, ".git-credentials.${UUID.randomUUID()}.link")
        try {
            Files.createSymbolicLink(temporary.toPath(), java.nio.file.Paths.get("git-auth/git-credentials"))
            Files.move(temporary.toPath(), legacy.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory(legacy.parentFile)
            requireLegacyAlias()
        } finally { Files.deleteIfExists(temporary.toPath()) }
    }

    private fun requireLegacyAlias() {
        if (owner(legacy) != expectedUid || Files.readSymbolicLink(legacy.toPath()).toString() != "git-auth/git-credentials") {
            throw IOException("Invalid legacy Git credential alias")
        }
    }

    private fun atomicPrivate(file: File, bytes: ByteArray, executable: Boolean) {
        if (bytes.size > GitCredentialFileCodec.MAX_BYTES) throw IOException("Git credential size exceeded")
        checkDirectory(directory, privateMode = true)
        if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
            val expected = if (executable) PRIVATE_EXECUTABLE else PRIVATE_FILE
            // Legacy extraction follows the helper alias and adds execute bits for every user.
            val legacyHelperMode = executable &&
                ((Files.getAttribute(file.toPath(), "unix:mode", NOFOLLOW_LINKS) as Number).toInt() and 0xfff) == 0x1c9
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(file.toPath()) || owner(file) != expectedUid ||
                (Files.getAttribute(file.toPath(), "unix:nlink", NOFOLLOW_LINKS) as Number).toInt() != 1 ||
                Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS) != expected && !legacyHelperMode) {
                throw IOException("Invalid Git authentication resource")
            }
        }
        val before = identity(directory)
        val temporary = File(directory, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            val permissions = if (executable) PRIVATE_EXECUTABLE else PRIVATE_FILE
            FileChannel.open(temporary.toPath(), setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(permissions)).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            if (before != identity(directory)) throw IOException("Git authentication directory changed")
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory(directory)
        } finally { Files.deleteIfExists(temporary.toPath()) }
    }

    private fun syncDirectory(directory: File) {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun identity(file: File): Pair<Long, Long> =
        (Files.getAttribute(file.toPath(), "unix:dev", NOFOLLOW_LINKS) as Number).toLong() to
            (Files.getAttribute(file.toPath(), "unix:ino", NOFOLLOW_LINKS) as Number).toLong()

    companion object {
        private val gates = ConcurrentHashMap<String, Any>()
        private val PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------")
        private val PRIVATE_FILE = PosixFilePermissions.fromString("rw-------")
        private val PRIVATE_EXECUTABLE = PosixFilePermissions.fromString("rwx------")
        private fun owner(file: File): Int = (Files.getAttribute(file.toPath(), "unix:uid", NOFOLLOW_LINKS) as Number).toInt()
    }
}

/** The persisted representation remains reverse(base64(UTF-8 Git credential-store rows)). */
internal object GitCredentialFileCodec {
    const val MAX_BYTES = 1024 * 1024
    private val invalidEscape = Regex("%(?![0-9a-fA-F]{2})")

    fun encode(values: List<GitCredential>): ByteArray {
        require(values.size <= 256 && values.map { it.host.lowercase(Locale.ROOT) }.distinct().size == values.size)
        val plain = values.sortedBy { it.host }.joinToString(separator = "", transform = { credential ->
            val host = normalizeHost(credential.host)
            require(host == credential.host && validValue(credential.username, 4096) && credential.username.isNotBlank() && validValue(credential.token, 65536))
            "https://${URLEncoder.encode(credential.username, "UTF-8")}:${URLEncoder.encode(credential.token, "UTF-8")}@$host\n"
        })
        val bytes = Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8)).reversed().toByteArray(Charsets.US_ASCII)
        require(bytes.size <= MAX_BYTES)
        return bytes
    }

    fun decode(bytes: ByteArray): List<GitCredential> {
        if (bytes.size > MAX_BYTES) throw IOException("Git credential size exceeded")
        try {
            val raw = utf8(bytes)
            require(raw.none { it == '\u0000' || it == '\r' })
            val trimmed = raw.trim()
            val plain = if (trimmed.isEmpty() || trimmed.startsWith("https://")) trimmed else {
                val decoded = Base64.getDecoder().decode(trimmed.reversed())
                require(Base64.getEncoder().encodeToString(decoded).reversed() == trimmed)
                utf8(decoded)
            }
            require(plain.none { it == '\u0000' || it == '\r' })
            val result = plain.lineSequence().filter { it.isNotBlank() }.map { line ->
                require(line.startsWith("https://") && line.none { it.isISOControl() })
                val at = line.lastIndexOf('@')
                require(at > 8 && line.indexOf('@') == at)
                val host = normalizeHost(line.substring(at + 1))
                val account = line.substring(8, at)
                val colon = account.indexOf(':')
                require(colon > 0)
                val username = decodePart(account.substring(0, colon))
                val token = decodePart(account.substring(colon + 1))
                require(username.isNotBlank() && validValue(username, 4096) && validValue(token, 65536))
                GitCredential(host, host, username, token)
            }.toList()
            require(result.size <= 256 && result.map { it.host }.distinct().size == result.size)
            return result
        } catch (_: Exception) { throw IOException("Git credential data is invalid") }
    }

    fun normalizeHost(value: String): String {
        require(value.none { it.isISOControl() })
        val host = value.trim().lowercase(Locale.ROOT)
        require(host.isNotEmpty() && host.length <= 320 && host.all { it.code in 33..126 } && host.none { it in "/@?#\\" })
        val uri = URI("https://$host")
        require(uri.rawAuthority == host && uri.userInfo == null && !uri.host.isNullOrBlank() && uri.port in -1..65535)
        return host
    }

    private fun validValue(value: String, maximum: Int): Boolean = value.length <= maximum && value.none { it.isISOControl() }
    private fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()

    private fun decodePart(value: String): String {
        require(!invalidEscape.containsMatchIn(value))
        val result = java.io.ByteArrayOutputStream()
        var index = 0
        while (index < value.length) {
            val c = value[index]
            when (c) {
                '%' -> { result.write(value.substring(index + 1, index + 3).toInt(16)); index += 3 }
                '+' -> { result.write(32); index++ }
                else -> { require(c.code in 33..126); result.write(c.code); index++ }
            }
        }
        return utf8(result.toByteArray())
    }
}
