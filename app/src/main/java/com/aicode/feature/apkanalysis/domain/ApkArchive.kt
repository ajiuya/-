package com.aicode.feature.apkanalysis.domain

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal const val MAX_APK_BYTES = 256L * 1024 * 1024
private const val MAX_ENTRIES = 32_768
private const val MAX_HEADERS = 512
internal const val MAX_DEX_BYTES = 16L * 1024 * 1024
internal const val DEX_BATCH_BYTES = 48L * 1024 * 1024
private const val MAX_CLASSES = 30_000
internal val dexPath = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
internal val libraryPath = Regex("lib/([a-zA-Z0-9_-]{1,40})/[^/]+\\.so")

internal class ApkLimitExceeded : IOException("APK analysis limit exceeded")
internal class InvalidApk : IOException("Invalid or unsupported APK")
// CRC is declared ZIP metadata. It is useful for comparisons, not proof of identical contents.
internal data class ApkFile(val path: String, val bytes: Long, val packedBytes: Long, val crc32: Long? = null)
internal data class ApkDex(val file: ApkFile, val header: DexHeader?)
internal data class ApkLibrary(val file: ApkFile, val abi: String, val header: ElfHeader?)
internal data class ApkClass(val name: String, val dex: String)
internal data class ApkMemberIndex(
    val requestedClass: String,
    val dex: String?,
    val classFound: Boolean,
    val complete: Boolean,
    val lookupComplete: Boolean,
    val items: List<ApkClassMember>,
)
internal data class ApkArchive(
    val files: List<ApkFile>,
    val dex: List<ApkDex>,
    val libraries: List<ApkLibrary>,
    val classes: List<ApkClass>,
    val frameworks: List<String>,
    val binaryManifest: ApkBinaryManifest? = null,
    val resourceTable: ApkResourceTable? = null,
    val resourceTableIndexed: Boolean = false,
    val memberIndex: ApkMemberIndex? = null,
    val methodSearch: DexMethodScan? = null,
    val methodCodeScan: DexMethodCodeScan? = null,
) {
    val abis = libraries.map { it.abi }.distinct().sorted()
    val classCount = dex.sumOf { it.header?.classes?.toLong() ?: 0L }
    val classesComplete = dex.all { it.header != null } && classes.size.toLong() == classCount
    val resourceCount = files.count { it.path.startsWith("res/") || it.path == "resources.arsc" }
    val assetCount = files.count { it.path.startsWith("assets/") }
}

// Bound the central directory before ZipFile allocates its index. Android APKs use a
// single-disk ZIP, not ZIP64. Content is never extracted to entry-controlled paths.
internal fun checkDirectory(file: File): Int = RandomAccessFile(file, "r").use { input ->
    val length = input.length()
    if (length > MAX_APK_BYTES) throw ApkLimitExceeded()
    val tail = ByteArray(minOf(length, 22L + 65535).toInt())
    input.seek(length - tail.size)
    input.readFully(tail)
    val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
    fun short(at: Int) = buffer.getShort(at).toInt() and 0xffff
    for (i in tail.size - 22 downTo 0) {
        if (buffer.getInt(i) != 0x06054b50 || short(i + 20) != tail.size - i - 22) continue
        val count = short(i + 10)
        val directoryLength = buffer.getInt(i + 12).toLong() and 0xffff_ffffL
        val start = buffer.getInt(i + 16).toLong() and 0xffff_ffffL
        if (count > MAX_ENTRIES || directoryLength > 8L * 1024 * 1024) throw ApkLimitExceeded()
        if (buffer.getInt(i + 4) != 0 || short(i + 8) != count || count == 0 ||
            directoryLength < count * 46L || start + directoryLength != length - tail.size + i) throw InvalidApk()
        return@use count
    }
    throw InvalidApk()
}

private fun InputStream.readExactly(size: Int, checkpoint: () -> Unit): ByteArray {
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < size) {
        checkpoint()
        val count = read(bytes, offset, minOf(size - offset, 64 * 1024))
        if (count <= 0) throw InvalidApk()
        offset += count
    }
    return bytes
}

private fun ZipFile.prefix(entry: ZipEntry, length: Int, checkpoint: () -> Unit): ByteArray =
    getInputStream(entry).use { input ->
        if (entry.size < 0) throw InvalidApk()
        val bytes = input.readExactly(minOf(entry.size, length.toLong()).toInt(), checkpoint)
        if (entry.size <= length && input.read() != -1) throw InvalidApk()
        bytes
    }

internal fun ZipFile.readApkEntry(name: String, maxBytes: Long, checkpoint: () -> Unit): ByteArray {
    val entry = getEntry(name)?.takeUnless { it.isDirectory } ?: throw ApkEntryMissing()
    if (entry.size !in 0L..maxBytes) throw ApkLimitExceeded()
    checkpoint()
    return prefix(entry, entry.size.toInt(), checkpoint)
}

internal fun ZipFile.readAnalysisDex(entry: ApkDex, checkpoint: () -> Unit): ByteArray {
    val header = entry.header ?: throw InvalidApk()
    if (header.methods > 65_536 || header.fields > 65_536 || header.strings > 524_288) throw ApkLimitExceeded()
    val bytes = readApkEntry(entry.file.path, MAX_DEX_BYTES, checkpoint)
    val dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val dataStart = dex.getInt(108)
    val dataEnd = dataStart + dex.getInt(104)
    // Both JADX and dexlib allocate character buffers from the declared length before decoding.
    validateDexStrings(dex, header, 262_144, checkpoint)
    val protos = dex.getInt(76)
    repeat(dex.getInt(72)) { i ->
        if (i % 512 == 0) checkpoint()
        val offset = dex.getInt(protos + i * 12 + 8)
        if (offset != 0) {
            if (offset !in dataStart..dataEnd - 4) throw InvalidApk()
            val count = dex.getInt(offset)
            if (count !in 0..(dataEnd - offset - 4) / 2) throw InvalidApk()
            if (count > 512) throw ApkLimitExceeded()
        }
    }
    return bytes
}

internal fun validateDexStrings(dex: ByteBuffer, header: DexHeader, maxLength: Int, checkpoint: () -> Unit) {
    if (header.strings > 524_288) throw ApkLimitExceeded()
    val dataStart = dex.getInt(108)
    val dataEnd = dataStart + dex.getInt(104)
    val strings = dex.getInt(60)
    repeat(header.strings) { i ->
        if (i % 512 == 0) checkpoint()
        val offset = dex.getInt(strings + i * 4)
        if (offset < dataStart) throw InvalidApk()
        val (length, start) = readMethodUleb(dex, offset, dataEnd) ?: throw InvalidApk()
        if (length >= dataEnd - start) throw InvalidApk()
        if (length > maxLength) throw ApkLimitExceeded()
    }
}

// The snapshot lives in private cache. Map larger entries read-only to keep them off the Java heap.
internal fun ZipFile.entryBuffer(file: ApkFile, cache: File, checkpoint: () -> Unit): ByteBuffer =
    entryBuffer(file, cache, checkpoint, MAX_DEX_BYTES)

internal fun ZipFile.entryBuffer(file: ApkFile, cache: File, checkpoint: () -> Unit, heapLimit: Long): ByteBuffer {
    if (file.bytes !in 1L..DEX_BATCH_BYTES) throw InvalidApk()
    val entry = getEntry(file.path) ?: throw InvalidApk()
    return getInputStream(entry).use { input ->
        if (file.bytes <= minOf(heapLimit, MAX_DEX_BYTES)) {
            val bytes = input.readExactly(file.bytes.toInt(), checkpoint)
            if (input.read() != -1) throw InvalidApk()
            return@use ByteBuffer.wrap(bytes)
        }
        val temp = File.createTempFile("apk-entry-", ".tmp", cache)
        Closeable { Files.deleteIfExists(temp.toPath()) }.use {
            temp.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var left = file.bytes
                while (left > 0) {
                    checkpoint()
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n <= 0) throw InvalidApk()
                    out.write(buffer, 0, n)
                    left -= n
                }
                if (input.read() != -1) throw InvalidApk()
            }
            temp.inputStream().use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.bytes) }
        }
    }
}

private fun frameworkHints(files: List<ApkFile>): List<String> = buildList {
    // Only packaging clues, not a verdict on the runtime in use.
    if (files.any { it.path.startsWith("assets/flutter_assets/") || it.path.endsWith("/libflutter.so") }) add("Flutter")
    if (files.any { it.path.endsWith("/libunity.so") || it.path.startsWith("assets/bin/Data/Managed/") }) add("Unity")
    if (files.any { it.path == "assets/index.android.bundle" || it.path.endsWith("/libreactnative.so") }) add("React Native")
    if (files.any { it.path.endsWith("/libhermes.so") }) add("Hermes")
    if (files.any { it.path == "assets/www/cordova.js" }) add("Cordova")
}

internal fun inspectApkArchive(
    file: File,
    indexClasses: Boolean,
    memberClassName: String? = null,
    indexResources: Boolean = false,
    selectedDex: String? = null,
    methodQuery: String? = null,
    methodLimit: Int = 20,
    codeDexPath: String? = null,
    codeMethodIndex: Int? = null,
    decodeInstructions: Boolean = false,
    offset: Int = 0,
    stringQuery: String? = null,
    extraQueries: List<String> = emptyList(),
    collectValues: Boolean = false,
    checkpoint: () -> Unit = {},
): ApkArchive {
    val count = checkDirectory(file)
    val length = file.length()
    return ZipFile(file).use { zip ->
        if (zip.size() != count) throw InvalidApk()
        val manifest = zip.getEntry("AndroidManifest.xml") ?: throw InvalidApk()
        if (manifest.isDirectory || manifest.size < 0) throw InvalidApk()
        if (manifest.size > 4L * 1024 * 1024) throw ApkLimitExceeded()
        val manifestBytes = zip.prefix(manifest, manifest.size.toInt(), checkpoint)
        val binaryManifest = parseBinaryManifest(manifestBytes, checkpoint)
        val resourceEntry = if (indexResources) zip.getEntry("resources.arsc")?.takeIf {
            it.size in 12L..(32L * 1024 * 1024)
        } else null
        val resourceTable = resourceEntry?.let { entry ->
            try {
                parseResourceTable(zip.prefix(entry, entry.size.toInt(), checkpoint), stringQuery, extraQueries, collectValues, checkpoint)
            } catch (limit: ApkLimitExceeded) {
                throw limit
            } catch (_: IOException) {
                null // A corrupt resource stream degrades only the resource-table view.
            }
        }

        val files = ArrayList<ApkFile>(count)
        val dex = mutableListOf<ApkDex>()
        val libraries = mutableListOf<ApkLibrary>()
        val classes = mutableListOf<ApkClass>()
        val seen = HashSet<String>()
        var nameBudget = 2_000_000
        // PackageManager may read all META-INF entries together for legacy v1 signers.
        var metadataBudget = 8L * 1024 * 1024
        var expandedBudget = 1024L * 1024 * 1024
        var indexBudget = DEX_BATCH_BYTES
        var classNameBudget = 1_500_000
        var memberIndex: ApkMemberIndex? = null
        var memberLookupComplete = true
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            checkpoint()
            val entry = entries.nextElement()
            val path = entry.name
            nameBudget -= path.length
            if (path.length > 512 || nameBudget < 0) throw ApkLimitExceeded()
            if (!seen.add(path) || path.any { it.isISOControl() } || entry.size < 0 || entry.compressedSize !in 0L..length) {
                throw InvalidApk()
            }
            if (entry.size > expandedBudget) throw ApkLimitExceeded()
            expandedBudget -= entry.size
            if (path.startsWith("META-INF/", ignoreCase = true)) {
                if (entry.size > metadataBudget) throw ApkLimitExceeded()
                metadataBudget -= entry.size
            }
            if (entry.isDirectory) continue
            val item = ApkFile(path, entry.size, entry.compressedSize, entry.crc.takeIf { it >= 0L })
            files.add(item)
            if (dexPath.matches(path)) {
                if (selectedDex != null && path != selectedDex) continue
                val header = if (dex.size < MAX_HEADERS) {
                    parseDexHeader(zip.prefix(entry, 112, checkpoint), entry.size)
                } else null
                dex.add(ApkDex(item, header))
                if ((indexClasses || memberClassName != null) && header != null && header.classes > 0 &&
                    (memberClassName != null || classes.size < MAX_CLASSES) &&
                    (memberClassName != null || classNameBudget > 0) && entry.size <= minOf(MAX_DEX_BYTES, indexBudget)) {
                    indexBudget -= entry.size
                    val bytes = zip.getInputStream(entry).use { input ->
                        input.readExactly(entry.size.toInt(), checkpoint).also { if (input.read() != -1) throw InvalidApk() }
                    }
                    val names = readDexClassNames(bytes,
                        if (memberClassName != null) MAX_CLASSES else MAX_CLASSES - classes.size, checkpoint)
                    if (names == null) {
                        if (memberClassName != null) memberLookupComplete = false
                    } else {
                        if (indexClasses) for (name in names) {
                            classNameBudget -= name.length
                            if (classNameBudget < 0) break
                            classes.add(ApkClass(name, path))
                        }
                        if (memberClassName != null) {
                            if (names.size != header.classes) memberLookupComplete = false
                            if (memberClassName in names) {
                                val members = readDexClassMembers(bytes, memberClassName, path, checkpoint, names)
                                if (memberIndex?.classFound == true) {
                                    memberLookupComplete = false
                                    memberIndex = memberIndex?.copy(complete = false)
                                } else {
                                    memberIndex = ApkMemberIndex(memberClassName, path, true, members != null,
                                        lookupComplete = true, items = members?.items.orEmpty())
                                }
                                if (members == null) memberLookupComplete = false
                            }
                        }
                    }
                } else if (memberClassName != null && (header == null || header.classes > 0)) {
                    memberLookupComplete = false
                }
            } else {
                val abi = libraryPath.matchEntire(path)?.groupValues?.get(1) ?: continue
                val header = if (libraries.size < MAX_HEADERS) {
                    parseElfHeader(zip.prefix(entry, 64, checkpoint), entry.size)
                } else null
                libraries.add(ApkLibrary(item, abi, header))
            }
        }
        if (memberClassName != null && memberIndex == null) {
            memberIndex = ApkMemberIndex(memberClassName, null, false, complete = false,
                lookupComplete = memberLookupComplete, items = emptyList())
        } else if (memberClassName != null) {
            memberIndex = memberIndex?.copy(lookupComplete = memberLookupComplete)
        }
        fun readDex(entry: ApkDex) = zip.entryBuffer(entry.file, file.absoluteFile.parentFile ?: throw InvalidApk(), checkpoint)
        if (selectedDex != null && dex.isEmpty()) throw InvalidDexPosition()
        val methodSearch = methodQuery?.let {
            scanMethods(dex, it, offset, methodLimit, checkpoint, ::readDex)
        }
        val selectedMethodCode = if (codeDexPath != null && codeMethodIndex != null) {
            try {
                val entry = dex.singleOrNull { it.file.path == codeDexPath } ?: throw InvalidApk()
                readDexMethodCode(readDex(entry), codeDexPath, codeMethodIndex, decodeInstructions, offset, checkpoint)
            } catch (_: IOException) {
                DexMethodCodeScan(false, null)
            }
        } else null
        ApkArchive(files.sortedByDescending { it.bytes }, dex, libraries, classes, frameworkHints(files),
            binaryManifest, resourceTable, indexResources, memberIndex, methodSearch, selectedMethodCode)
    }
}
