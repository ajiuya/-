package com.aicode.feature.agent.domain.analysis

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.RootRead
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

internal const val FILE_LIMIT = 1024L * 1024
private val excludedDirectories = setOf("build", "out", "node_modules", "target", "dist", "vendor")

internal fun RootRead.analysisBytes(path: String, limit: Long, checkpoint: () -> Unit): ByteArray {
    val length = size(path)
    if (length !in 0..limit) throw AnalysisLimit()
    val bytes = ByteArray(length.toInt())
    openRead(path, limit).use { input ->
        var offset = 0
        while (offset < bytes.size) {
            checkpoint()
            val read = input.read(bytes, offset, minOf(64 * 1024, bytes.size - offset))
            if (read <= 0) throw AnalysisChanged()
            offset += read
        }
        if (input.read() != -1) throw AnalysisChanged()
    }
    return bytes
}

internal fun ProjectQuery.sources(access: FileAccessProvider, root: RootRead, checkpoint: () -> Unit): JsonObject =
    scanFiles(access, root, checkpoint, null)

internal fun ProjectQuery.scanFiles(
    access: FileAccessProvider, root: RootRead, checkpoint: () -> Unit,
    visitor: ((String, String, ByteArray) -> Unit)?,
): JsonObject = root.withScan(access) { scanAccess, scanRoot ->
    scanSources(scanAccess, scanRoot, checkpoint, visitor)
}

private fun ProjectQuery.scanSources(
    access: FileAccessProvider, root: RootRead, checkpoint: () -> Unit,
    visitor: ((String, String, ByteArray) -> Unit)?,
): JsonObject {
    val start = requireNotNull(path)
    val page = AnalysisPage(this)
    val digest = MessageDigest.getInstance("SHA-256")
    var scanned = 0
    var skipped = 0
    var budgetReached = false
    var limited = 0
    var remaining = 24L * 1024 * 1024
    var directories = 0
    var entries = 0
    val home = WorkspacePathMapper.CONTAINER_ROOT
    val canonical = access.resolvePath(home).trimEnd('/')
    fun contained(dir: String) = access.resolvePath(dir).trimEnd('/') == canonical + dir.removePrefix(home)
    if (!contained(start)) throw AnalysisInput()
    val directory = tool.acceptsDirectory && access.isDirectory(start)
    val relations = if (tool.selection || tool.graph) SourceRelations(this, page, checkpoint) else null
    val project = if (!tool.source) ProjectFiles(this, page, checkpoint) else null
    fun file(name: String) {
        val lang = sourceLanguage(name)
        val accepted = project?.accepts(name, directory) ?: (lang != null && (language == null || lang == language))
        if (!accepted) {
            if (!directory) throw AnalysisInput()
            return
        }
        if (scanned + skipped >= 2048 || remaining <= 0L) { budgetReached = true; return }
        checkpoint()
        try {
            if (project?.metadataOnly(name) == true) {
                val size = root.size(name)
                if (size < 0) throw AnalysisInput()
                digest.update("file:$name\u0000$size\u0000".toByteArray())
                project.accept(name, "")
                scanned++
                return
            }
            val limit = if (tool == ProjectTool.TEST || tool == ProjectTool.GRADLE) MAX_LOG_BYTES else FILE_LIMIT
            val bytes = root.analysisBytes(name, minOf(limit, remaining), checkpoint)
            remaining -= bytes.size
            if (directory) {
                digest.update(name.toByteArray())
                digest.update(0.toByte())
                digest.update(bytes.size.toString().toByteArray())
                digest.update(0.toByte())
            }
            digest.update(bytes)
            val source = bytes.decodeToString(throwOnInvalidSequence = true)
            if ('\u0000' in source) throw AnalysisInput()
            when {
                visitor != null -> {
                    if (!contained(name)) throw AnalysisInput()
                    visitor(name, source, bytes)
                }
                project != null -> project.accept(name, source)
                relations != null -> relations.accept(name, source, bytes)
                symbol == null || source.contains(symbol) -> scanSource(name, source, this, page, checkpoint)
            }
            scanned++
        } catch (e: IOException) {
            if (e is LocalRuntimeAuthorizationRequired || e is AnalysisChanged || !directory) throw e
            if (e is AnalysisLimit) limited++
            skipped++
        }
    }
    fun walk(dir: String, depth: Int) {
        if (depth > 32 || ++directories > 768) { budgetReached = true; return }
        checkpoint()
        if (!contained(dir)) { skipped++; return }
        val children = try {
            access.listFiles(dir)
        } catch (e: IOException) {
            if (e is LocalRuntimeAuthorizationRequired || depth == 0) throw e
            skipped++
            return
        }
        if (!contained(dir)) throw AnalysisChanged()
        if (project?.directory(dir) == true) digest.update("dir:$dir\u0000".toByteArray())
        entries += children.size
        if (entries > 32_768) { budgetReached = true; return }
        for ((index, child) in children.sortedBy { it.name }.withIndex()) {
            if (budgetReached) break
            if (index % 128 == 0) checkpoint()
            val name = child.name
            if (name.startsWith('.') || child.isDirectory && name in excludedDirectories) continue
            if (name.isBlank() || name.any { it == '/' || it == '\\' || it.isISOControl() } || dir.length + name.length >= 4096) {
                skipped++
                continue
            }
            val full = "$dir/$name"
            if (child.isDirectory) walk(full, depth + 1) else file(full)
        }
    }
    if (directory) walk(start, 0) else file(start)
    if (skipped != 0 || budgetReached) page.incomplete = true
    relations?.finish()
    project?.finish()
    return page.result(digest) {
        if (tool.source) put("analysis", "lexical")
        project?.metadata(this)
        relations?.metadata(this)
        put("scope", start)
        put("filesScanned", scanned)
        put(if (tool == ProjectTool.TEST) "filesSkipped" else "skipped", skipped)
        put("budgetReached", budgetReached || limited > 0)
        if (limited > 0) put("skippedByLimit", limited)
        if (tool == ProjectTool.REFERENCES) put("candidatesOnly", true)
    }
}
