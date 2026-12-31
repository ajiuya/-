package com.aicode.feature.apkanalysis.domain

import com.android.apksig.ApkVerifier
import com.android.apksig.util.DataSink
import com.android.apksig.util.DataSource
import com.android.apksig.util.DataSources
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private data class Verification(
    val status: String,
    val signers: List<String> = emptyList(),
    val schemes: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

private class VerificationSource(private val source: DataSource, private val checkpoint: () -> Unit) : DataSource by source {
    override fun slice(offset: Long, size: Long) = VerificationSource(source.slice(offset, size), checkpoint)

    override fun getByteBuffer(offset: Long, size: Int): ByteBuffer {
        checkpoint()
        if (size !in 0..16 * 1024 * 1024) throw ApkLimitExceeded()
        return source.getByteBuffer(offset, size)
    }

    override fun copyTo(offset: Long, size: Int, dest: ByteBuffer) {
        checkpoint()
        source.copyTo(offset, size, dest)
    }

    override fun feed(offset: Long, size: Long, sink: DataSink) {
        checkpoint()
        source.feed(offset, size, sink)
    }
}

private fun verify(file: File, checkpoint: () -> Unit): Verification {
    checkpoint()
    val result = try {
        RandomAccessFile(file, "r").use { input ->
            val source = VerificationSource(DataSources.asDataSource(input), checkpoint)
            ApkVerifier.Builder(source).build().verify()
        }
    } catch (limit: ApkLimitExceeded) {
        throw limit
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return Verification("unavailable")
    } catch (_: LinkageError) {
        return Verification("unavailable")
    }
    checkpoint()
    val certificates = result.signerCertificates
    if (certificates.size > 16) throw ApkLimitExceeded()
    val fingerprints = certificates.map { MessageDigest.getInstance("SHA-256").digest(it.encoded).digestHex() }.distinct().sorted()
    val schemes = buildList {
        if (result.isVerifiedUsingV1Scheme) add("v1")
        if (result.isVerifiedUsingV2Scheme) add("v2")
        if (result.isVerifiedUsingV3Scheme) add("v3")
        if (result.isVerifiedUsingV31Scheme) add("v3.1")
    }
    val errors = result.allErrors.map { it.issue.name }.distinct()
    val status = when {
        result.isVerified && fingerprints.isNotEmpty() -> "verified"
        errors.any { it == "JAR_SIG_NO_SIGNATURES" || it == "JAR_SIG_NO_MANIFEST" } && schemes.isEmpty() -> "unsigned_or_missing_signature"
        else -> "invalid"
    }
    return Verification(status, fingerprints, schemes, errors, result.warnings.map { it.issue.name }.distinct())
}

private fun JsonObjectBuilder.verification(result: Verification) {
    put("status", result.status)
    put("verified", result.status == "verified")
    put("schemes", JsonArray(result.schemes.map(::JsonPrimitive)))
    put("signerSha256", JsonArray(result.signers.map(::JsonPrimitive)))
    put("errors", JsonArray(result.errors.take(16).map(::JsonPrimitive)))
    put("warnings", JsonArray(result.warnings.take(16).map(::JsonPrimitive)))
    put("issuesTruncated", result.errors.size > 16 || result.warnings.size > 16)
}

internal fun ApkReport.verifySignatures(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val result = verify(file, checkpoint)
    return buildJsonObject {
        put("sha256", sha256)
        put("section", request.section)
        verification(result)
        request.expectedSignerSha256?.let { put("signerMatches", result.status == "verified" && it in result.signers) }
        put("complete", result.status != "unavailable" && result.errors.size <= 16 && result.warnings.size <= 16)
    }
}

private val splitTypeName = Regex("[A-Za-z_][A-Za-z0-9_.-]{0,255}")

private data class SplitRequirements(
    val isSplitRequired: Boolean? = null,
    val requiredSplitTypes: Set<String>? = null,
    val splitTypes: Set<String>? = null,
) {
    val known get() = isSplitRequired != null && requiredSplitTypes != null && splitTypes != null
}

private fun ApkBinaryManifest.splitRequirements(): SplitRequirements {
    val root = elements.first()
    val flags = elements.filter { node ->
        (node === root || node.depth == 1 && node.namespace == null && node.name == "application") &&
            node.attributes.any { it.namespace == ANDROID_NAMESPACE && it.name == "isSplitRequired" }
    }
    val required = if (flags.isEmpty()) false else when (flags.singleOrNull()?.literal("isSplitRequired")) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
    fun types(key: String): Set<String>? {
        val found = root.attributes.filter { it.namespace == ANDROID_NAMESPACE && it.name == key }
        if (found.isEmpty()) return emptySet()
        val attr = found.singleOrNull()?.takeIf { it.referenceId == null } ?: return null
        if (attr.value.isEmpty()) return emptySet()
        val text = root.literal(key) ?: return null
        val result = linkedSetOf<String>()
        for (token in text.split(',')) {
            val type = token.trim()
            if (!splitTypeName.matches(type)) return null
            result.add(type)
            if (result.size > 32) return null
        }
        return result
    }
    return SplitRequirements(required, types("requiredSplitTypes"), types("splitTypes"))
}

private data class SplitPart(
    val path: String,
    val hash: String,
    val manifest: ApkManifest?,
    val split: String?,
    val dependencies: List<String>,
    val requirements: SplitRequirements,
    val verified: Verification,
)

internal fun ApkQuery.splitPackages(
    file: File, hash: String, openSplit: ((String) -> InputStream)?, checkpoint: () -> Unit,
    onPart: ((path: String, fingerprint: String, split: String?, archive: ApkArchive) -> Unit)? = null,
): JsonObject {
    val parts = mutableListOf<SplitPart>()
    val cache = requireNotNull(file.parentFile)
    fun add(name: String, apk: File, fingerprint: String) {
        if (parts.size >= 32) throw ApkLimitExceeded()
        val archive = inspectApkArchive(apk, false, checkpoint = checkpoint)
        val xml = archive.binaryManifest
        val root = xml?.elements?.firstOrNull()
        fun ApkManifestElement.attr(key: String, namespace: String?): String? {
            val found = attributes.filter { it.name == key && it.namespace == namespace }
            if (found.isEmpty()) return null
            return found.singleOrNull()?.value?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
                ?: throw InvalidApk()
        }
        val split = root?.attr("split", null)
        val dependencies = buildSet {
            root?.attr("configForSplit", null)?.let(::add)
            for (element in xml?.elements.orEmpty()) {
                if (element.depth == 1 && element.name == "uses-split" && element.namespace == null) {
                    add(element.attr("name", ANDROID_NAMESPACE) ?: throw InvalidApk())
                    if (size > 32) throw ApkLimitExceeded()
                }
            }
        }
        onPart?.invoke(name, fingerprint, split, archive)
        parts.add(SplitPart(name, fingerprint, xml?.declarations(), split, dependencies.toList(),
            xml?.splitRequirements() ?: SplitRequirements(), verify(apk, checkpoint)))
    }
    if (path.endsWith(".apk", true)) {
        add(path, file, hash)
        var remaining = MAX_APK_BYTES - file.length()
        for (name in splitPaths) {
            withApkSnapshot(cache, { requireNotNull(openSplit)(name) }, checkpoint, remaining) { apk, fingerprint ->
                remaining -= apk.length()
                add(name, apk, fingerprint)
            }
        }
    } else {
        val count = checkDirectory(file)
        ZipFile(file).use { zip ->
            if (zip.size() != count) throw InvalidApk()
            val names = hashSetOf<String>()
            var remaining = MAX_APK_BYTES
            for (entry in zip.entries()) {
                checkpoint()
                val name = entry.name.removeSuffix("/")
                if (name.length > 512 || name.any { it == '\\' || it == ':' || it.isISOControl() } ||
                    name.split('/').any { it.isBlank() || it == "." || it == ".." } || !names.add(name) ||
                    name.endsWith(".apks", true) || name.endsWith(".xapk", true)) throw InvalidApk()
                if (entry.isDirectory || !name.endsWith(".apk", true)) continue
                if (parts.size >= 32 || entry.size !in 1L..remaining) throw ApkLimitExceeded()
                remaining -= entry.size
                val crc = CRC32()
                withApkSnapshot(cache, { CheckedInputStream(zip.getInputStream(entry), crc) }, checkpoint, entry.size) { apk, fingerprint ->
                    if (apk.length() != entry.size || crc.value != entry.crc) throw InvalidApk()
                    add(name, apk, fingerprint)
                }
            }
        }
    }
    if (parts.isEmpty()) throw ApkEntryMissing()
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) digest.update("${part.path.length}:${part.path}${part.hash}".toByteArray())
    val setHash = digest.digest().digestHex()
    if (expectedSetSha256 != null && setHash != expectedSetSha256) throw ApkSourceChanged()
    val names = parts.mapNotNull { it.split }.toSet()
    val base = parts.filter { it.split == null && it.manifest != null }
    val missing = parts.flatMap { it.dependencies }.distinct().filter { it !in names }
    val requirementsKnown = parts.all { it.manifest != null && it.requirements.known }
    val providedTypes = parts.filter { it.split != null }.flatMap { it.requirements.splitTypes.orEmpty() }.toSet()
    val missingTypes = parts.flatMap { it.requirements.requiredSplitTypes.orEmpty() }.distinct().filter { it !in providedTypes }
    val needsSplit = names.isEmpty() && parts.any { it.requirements.isSplitRequired == true }
    val missingCount = maxOf(missing.size + missingTypes.size, if (needsSplit) 1 else 0)
    val requirementsMet = base.size == 1 && requirementsKnown && missingCount == 0
    val packageMatch = parts.all { it.manifest != null } && parts.map { it.manifest?.packageName }.distinct().size == 1
    val versions = parts.map { it.manifest?.versionCode }
    val versionMatch = if (null in versions) null else versions.distinct().size == 1
    val signersMatch = parts.all { it.verified.status == "verified" } && parts.map { it.verified.signers }.distinct().size == 1
    val unique = names.size + base.size == parts.size
    val dependencies = parts.filter { it.split != null }.associate { it.split!! to it.dependencies }
    val visiting = hashSetOf<String>()
    val checked = hashSetOf<String>()
    fun cyclic(name: String): Boolean {
        if (name in checked) return false
        if (!visiting.add(name)) return true
        if (dependencies[name].orEmpty().any(::cyclic)) return true
        visiting.remove(name)
        checked.add(name)
        return false
    }
    val cycle = names.any(::cyclic)
    val page = ApkPage(this)
    for (part in parts) if (!page.add { buildJsonObject {
        put("entry", part.path)
        put("sha256", part.hash)
        put("packageName", part.manifest?.packageName)
        put("versionCode", part.manifest?.versionCode)
        put("versionName", part.manifest?.versionName)
        put("split", part.split)
        put("dependencies", JsonArray(part.dependencies.map(::JsonPrimitive)))
        put("isSplitRequired", part.requirements.isSplitRequired)
        put("requiredSplitTypes", part.requirements.requiredSplitTypes?.let { JsonArray(it.map(::JsonPrimitive)) } ?: JsonNull)
        put("splitTypes", part.requirements.splitTypes?.let { JsonArray(it.map(::JsonPrimitive)) } ?: JsonNull)
        verification(part.verified)
    } }) break
    return buildJsonObject {
        put("sha256", hash)
        put("setSha256", setHash)
        put("section", section)
        put("packages", parts.size)
        put("baseCount", base.size)
        put("uniqueSplits", unique)
        put("samePackage", packageMatch)
        put("sameVersion", versionMatch)
        put("sameVerifiedSigners", signersMatch)
        put("missingDependencies", JsonArray(missing.take(8).map(::JsonPrimitive)))
        put("splitRequirementsKnown", requirementsKnown)
        put("missingRequiredSplit", (missingCount > 0).takeIf { it || requirementsKnown })
        put("missingSplitTypes", JsonArray(missingTypes.take(8).map(::JsonPrimitive)))
        put("missingSplitTypeCount", missingTypes.size)
        put("missingCount", missingCount)
        put("dependencyCycle", cycle)
        put("consistent", requirementsMet && unique && packageMatch && versionMatch == true && signersMatch && !cycle)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("complete", page.nextOffset == null && requirementsMet && versionMatch != null && parts.all { it.verified.status != "unavailable" })
    }
}
