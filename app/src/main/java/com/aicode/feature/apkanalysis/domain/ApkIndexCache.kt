package com.aicode.feature.apkanalysis.domain

import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val CACHE_BYTES = 128L * 1024 * 1024
private const val CACHE_AGE_MS = 30 * 60 * 1000L
private const val HASH_BYTES = 32
private const val DEX_SCAN_BYTES = 192L * 1024 * 1024
private val indexName = Regex("[a-f0-9]{64}\\.idx")

internal class ApkIndexCache(
    private val dir: File,
    private val source: String,
    private val hash: String,
    private val checkpoint: () -> Unit,
) {
    companion object {
        const val DIRECTORY_NAME = "apk-index"

        // Only memoize the DEX digest after hashing the APK again. No open file or workspace handle is retained.
        private val digests = object : LinkedHashMap<String, String>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 512
        }

        private fun indexFiles(directory: File, strict: Boolean = false): Sequence<File> {
            if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return emptySequence()
            val files = directory.listFiles() ?: if (strict) throw IOException() else return emptySequence()
            return files.asSequence().filter { file ->
                (indexName.matches(file.name) || file.name.startsWith("building-") && file.name.endsWith(".tmp")) &&
                    Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
            }
        }

        fun bytes(cacheDir: File, cancelled: () -> Boolean = { false }): Long =
            indexFiles(File(cacheDir, DIRECTORY_NAME)).takeWhile { !cancelled() }.sumOf { it.length() }

        fun clear(cacheDir: File, checkpoint: () -> Unit = {}): Long = ApkAnalysisProgress.whileIdle {
            checkpoint()
            synchronized(digests) { digests.clear() }
            AsyncCandidateCache.clear()
            var freed = 0L
            for (file in indexFiles(File(cacheDir, DIRECTORY_NAME), strict = true)) {
                checkpoint()
                val size = file.length()
                if (Files.deleteIfExists(file.toPath())) freed += size
            }
            freed
        }
    }

    private val directory = File(dir, DIRECTORY_NAME)
    var reused = 0
        private set

    fun trim() {
        val now = System.currentTimeMillis()
        val (indices, partials) = indexFiles(directory).partition { indexName.matches(it.name) }
        var bytes = 0L
        for (partial in partials) {
            if (!partial.delete()) bytes += partial.length()
        }
        for ((i, file) in indices.sortedByDescending { it.lastModified() }.withIndex()) {
            val expired = now - file.lastModified() !in 0L..CACHE_AGE_MS
            val size = file.length()
            if ((expired || i >= 512 || size > CACHE_BYTES - bytes) && file.delete()) continue
            bytes += size
        }
    }

    private fun load(file: File, key: ByteArray, limit: Int): ByteBuffer? {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        val data = file.inputStream().use {
            val size = it.channel.size()
            if (size !in (HASH_BYTES + 32L)..(limit + HASH_BYTES).toLong()) return null
            it.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
        }
        val end = data.limit() - HASH_BYTES
        val saved = ByteArray(HASH_BYTES)
        data.position(end)
        data.get(saved)
        data.flip()
        data.limit(end)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(key)
        while (data.hasRemaining()) {
            checkpoint()
            data.limit(minOf(end, data.position() + 256 * 1024))
            digest.update(data)
            data.limit(end)
        }
        if (!digest.digest().contentEquals(saved)) return null
        data.rewind()
        return data
    }

    fun read(entry: ApkDex, zip: ZipFile): DexAnalysisIndex {
        val dex = entry.file.path
        val identity = MessageDigest.getInstance("SHA-256").digest("$source:$hash:$dex".toByteArray()).digestHex()
        val input by lazy { zip.entryBuffer(entry.file, dir, checkpoint) }
        val content = synchronized(digests) { digests[identity] } ?: run {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = input.duplicate()
            val end = bytes.limit()
            while (bytes.position() < end) {
                checkpoint()
                bytes.limit(minOf(end, bytes.position() + 256 * 1024))
                digest.update(bytes)
            }
            digest.digest().digestHex().also { synchronized(digests) { digests[identity] = it } }
        }
        val key = MessageDigest.getInstance("SHA-256").digest("4:$source:$content".toByteArray())
        return index(key, DEX_INDEX_LIMIT, { data, _ -> DexAnalysisIndex(dex, data, checkpoint) }, prepare = {
            val buffer = input
            // Unused pool entries need bounds checks only. The index limits text when a referenced literal is decoded.
            validateDexStrings(buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN), requireNotNull(entry.header), buffer.limit(), checkpoint)
        }) { output -> writeDexIndex(input, output, checkpoint) }
    }

    fun <T : Any> mapping(
        limit: Int, decode: (ByteBuffer, Boolean) -> T, write: (DataOutputStream) -> Unit,
    ): T {
        val key = MessageDigest.getInstance("SHA-256").digest("r8:1:${source.length}:$source:$hash".toByteArray())
        trim()
        try {
            return index(key, limit, decode, write = write)
        } finally {
            trim()
        }
    }

    private fun <T : Any> index(
        key: ByteArray, limit: Int, decode: (ByteBuffer, Boolean) -> T,
        prepare: () -> Unit = {}, write: (DataOutputStream) -> Unit,
    ): T {
        val file = File(directory, key.digestHex() + ".idx")
        if (Files.isSymbolicLink(directory.toPath()) || Files.isSymbolicLink(file.toPath())) throw ApkCacheFailure(IOException())
        val cached = try { load(file, key, limit)?.let { decode(it, true) } } catch (_: IOException) { null }
        if (cached != null) {
            file.setLastModified(System.currentTimeMillis())
            reused++
            return cached
        }
        prepare()
        try {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException()
            val temp = File.createTempFile("building-", ".tmp", directory)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(key)
                val stream = DigestOutputStream(temp.outputStream(), digest)
                DataOutputStream(stream.buffered(64 * 1024)).use { output ->
                    write(output)
                    output.flush()
                    stream.on(false)
                    output.write(digest.digest())
                }
                checkpoint()
                val index = decode(load(temp, key, limit) ?: throw IOException(), false)
                checkpoint()
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                return index
            } finally {
                temp.delete()
            }
        } catch (bad: InvalidApk) {
            throw bad
        } catch (limit: ApkLimitExceeded) {
            throw limit
        } catch (bad: ApkDecodeFailed) {
            throw bad
        } catch (changed: ApkSourceChanged) {
            throw changed
        } catch (failure: IOException) {
            throw ApkCacheFailure(failure)
        }
    }
}

internal fun ApkReport.indexDex(file: File, source: String, page: AnalysisPage, checkpoint: () -> Unit): List<DexAnalysisIndex> {
    val cache = ApkIndexCache(requireNotNull(file.parentFile), source, sha256, checkpoint)
    val parts = mutableListOf<DexAnalysisIndex>()
    var remaining = if (page.request.tool.semanticBatch) page.request.semanticScanBytes else DEX_SCAN_BYTES
    var indexBytes = 0L
    cache.trim()
    try {
        ZipFile(file).use { zip ->
            page.dexTotal = archive.dex.size
            val start = page.request.startDex
            if (start > 0 && start >= archive.dex.size) throw InvalidDexPosition()
            for ((position, entry) in archive.dex.withIndex()) {
                if (position < start) continue
                if (position - start >= (page.request.dexLimit ?: Int.MAX_VALUE)) {
                    page.nextDex = position
                    break
                }
                checkpoint()
                val size = entry.file.bytes
                if (size > remaining && size <= DEX_BATCH_BYTES || indexBytes >= CACHE_BYTES) {
                    page.skip(entry.file.path, "batch_limit")
                    if (page.request.tool.resumable) page.nextDex = position
                    break
                }
                if (entry.header == null || size > DEX_BATCH_BYTES) {
                    page.skip(entry.file.path, if (entry.header == null) "header_unavailable" else "dex_size")
                    continue
                }
                remaining -= size
                ApkAnalysisProgress.processingDex(position + 1, page.dexTotal)
                val index = try {
                    cache.read(entry, zip)
                } catch (_: InvalidApk) {
                    page.skip(entry.file.path, "invalid_dex")
                    continue
                } catch (_: ApkLimitExceeded) {
                    page.skip(entry.file.path, "index_limit")
                    continue
                }
                if (index.bytes > CACHE_BYTES - indexBytes) {
                    page.skip(entry.file.path, "batch_limit")
                    if (page.request.tool.resumable) page.nextDex = position
                    break
                }
                parts.add(index)
                indexBytes += index.bytes
                page.dexScanned++
            }
        }
        page.indexHits = minOf(cache.reused, parts.size)
        return parts
    } finally {
        ApkAnalysisProgress.finishDex()
        cache.trim()
    }
}
