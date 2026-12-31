package com.aicode.feature.apkanalysis.domain

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

internal data class ApkReport(
    val sha256: String,
    val bytes: Long,
    val archive: ApkArchive,
    val signerSha256: List<String>?,
    val methods: ApkMethodIndex? = null,
)

internal data class ApkManifest(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val permissions: List<String>,
    val components: List<ApkComponent>,
    val permissionsComplete: Boolean,
    val componentsComplete: Boolean,
)

internal data class ApkComponent(val kind: String, val name: String)

internal const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private val permissionNodes = setOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
private val componentNodes = setOf("activity", "activity-alias", "service", "receiver", "provider")

internal fun ApkManifestElement.literal(key: String, ns: String? = ANDROID_NAMESPACE): String? =
    attributes.singleOrNull { it.namespace == ns && it.name == key }?.takeIf { it.referenceId == null }?.value?.takeIf {
        it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) &&
            !it.startsWith('@') && !it.startsWith('?') && !it.startsWith("typed(")
    }

private fun String.versionWord(): UInt? = if (startsWith("0x", ignoreCase = true)) {
    substring(2).takeUnless { it.startsWith('+') }?.toUIntOrNull(16)
} else toUIntOrNull()

internal fun ApkBinaryManifest.declarations(): ApkManifest? {
    val root = elements.firstOrNull()?.takeIf { it.name == "manifest" && it.namespace == null } ?: return null
    val pkg = root.literal("package", null) ?: return null
    val permissions = mutableListOf<String>()
    val components = mutableListOf<ApkComponent>()
    var permissionsComplete = true
    var componentsComplete = true
    var inApplication = false
    var sdk: ApkManifestElement? = null
    for (node in elements) {
        if (node.depth == 1) inApplication = node.namespace == null && node.name == "application"
        if (node.namespace != null) continue
        when {
            node.depth == 1 && node.name == "uses-sdk" -> sdk = node
            node.depth == 1 && node.name in permissionNodes -> {
                val name = node.literal("name")
                if (name == null) permissionsComplete = false else permissions.add(name)
            }
            inApplication && node.depth == 2 && node.name in componentNodes -> {
                val name = node.literal("name")
                val qualified = when {
                    name == null -> null
                    name.startsWith('.') -> pkg + name
                    '.' !in name -> "$pkg.$name"
                    else -> name
                }
                if (qualified == null || qualified.length > 512) componentsComplete = false
                else components.add(ApkComponent(node.name, qualified))
            }
        }
    }
    val low = root.literal("versionCode")?.versionWord()
    val high = if (root.attributes.any { it.name == "versionCodeMajor" && it.namespace == ANDROID_NAMESPACE }) {
        root.literal("versionCodeMajor")?.versionWord()?.takeIf { it <= 0x7fff_ffffu }
    } else 0u
    return ApkManifest(
        pkg, root.literal("versionName"),
        if (low != null && high != null) (high.toLong() shl 32) or low.toLong() else null,
        sdk?.literal("minSdkVersion")?.toIntOrNull(), sdk?.literal("targetSdkVersion")?.toIntOrNull(),
        permissions.distinct(), components, permissionsComplete, componentsComplete,
    )
}

internal fun ByteArray.digestHex(): String = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@digestHex) {
        append(digits[(byte.toInt() ushr 4) and 15])
        append(digits[byte.toInt() and 15])
    }
}

internal class ApkCacheFailure(cause: IOException) : IOException("APK snapshot cache unavailable", cause)

private inline fun <T> cacheIo(block: () -> T): T = try {
    block()
} catch (failure: IOException) {
    throw ApkCacheFailure(failure)
}

/** Both the package manager and ZIP reader must see exactly the bytes that were hashed. */
internal inline fun <T> withApkSnapshot(
    cache: File,
    open: () -> InputStream,
    checkpoint: () -> Unit,
    maxBytes: Long = MAX_APK_BYTES,
    inspect: (File, String) -> T,
): T {
    val temp = cacheIo { File.createTempFile("apk-analysis-", ".apk", cache) }
    Closeable { cacheIo { Files.deleteIfExists(temp.toPath()) } }.use {
        val digest = MessageDigest.getInstance("SHA-256")
        open().use { source ->
            val out = cacheIo { temp.outputStream() }
            Closeable { cacheIo { out.close() } }.use {
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    checkpoint()
                    val read = source.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - size + 1).toInt())
                    if (read == -1) break
                    if (read <= 0) throw IOException("APK read made no progress")
                    size += read
                    if (size > maxBytes) throw ApkLimitExceeded()
                    cacheIo { out.write(buffer, 0, read) }
                    digest.update(buffer, 0, read)
                }
            }
        }
        checkpoint()
        return inspect(temp, digest.digest().digestHex())
    }
}
