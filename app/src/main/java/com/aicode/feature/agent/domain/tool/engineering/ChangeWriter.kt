package com.aicode.feature.agent.domain.tool.engineering

import com.aicode.feature.agent.domain.analysis.AnalysisChanged
import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.FILE_LIMIT
import com.aicode.feature.agent.domain.analysis.summary
import com.aicode.feature.agent.domain.analysis.workspaceFile
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.tool.FileVersionRegistry
import com.aicode.feature.agent.domain.tool.RECOVERY_READ_REQUIRED_CODE
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.WorkspaceFileLock
import com.aicode.feature.workspace.domain.sha256Fingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class Change(val path: String, val before: String, val after: String) {
    val original = sha256Fingerprint(before.toByteArray())
    val updated = sha256Fingerprint(after.toByteArray())
    init {
        require(before != after && '\u0000' !in after)
        if (after.toByteArray().size > FILE_LIMIT) throw AnalysisLimit()
    }

    fun preview() = buildJsonObject {
        put("path", path)
        put("beforeSha256", original.substringAfter(':')); put("afterSha256", updated.substringAfter(':'))
        val first = before.commonPrefixWith(after).length
        val start = before.lastIndexOf('\n', first - 1) + 1
        put("firstLine", before.take(start).count { it == '\n' } + 1)
        fun fragment(value: String) = value.substring(start, minOf(value.length, start + 512)).lineSequence().take(4).joinToString("\n") { it.summary() }
        if (!sensitivePath(path)) {
            put("removedExcerpt", fragment(before)); put("addedExcerpt", fragment(after))
        }
    }
}

private fun replaceExact(source: String, edit: Args, checkpoint: () -> Unit): String {
    require(edit.keys.all { it in setOf("path", "old_string", "new_string", "replace_all") })
    val old = edit.string("old_string").replace("\r\n", "\n")
    val replacement = edit.string("new_string").replace("\r\n", "\n")
    val all = edit.flag("replace_all")
    require(old.isNotEmpty() && old != replacement && old.length <= FILE_LIMIT && replacement.length <= FILE_LIMIT)
    val normalized = source.replace("\r\n", "\n")
    var index = normalized.indexOf(old)
    require(index >= 0 && (all || normalized.indexOf(old, index + 1) == -1))
    val output = StringBuilder()
    var cursor = 0
    var original = 0
    var scanned = 0
    fun offset(end: Int): Int {
        while (scanned < end) {
            if (source[original] == '\r' && source.getOrNull(original + 1) == '\n') original++
            original++; scanned++
        }
        return original
    }
    val defaultEol = if (source.indexOf('\n').let { it > 0 && source[it - 1] == '\r' }) "\r\n" else "\n"
    var count = 0
    while (index >= 0) {
        if (count++ % 128 == 0) checkpoint()
        val start = offset(index)
        val end = offset(index + old.length)
        val newline = if ('\n' in old) source.indexOf('\n', start) else -1
        val eol = if (newline == -1) defaultEol else if (newline > 0 && source[newline - 1] == '\r') "\r\n" else "\n"
        output.append(source, cursor, start).append(replacement.replace("\n", eol))
        if (output.length > FILE_LIMIT) throw AnalysisLimit()
        cursor = end
        if (!all) break
        index = normalized.indexOf(old, index + old.length)
    }
    return output.append(source, cursor, source.length).toString()
}

internal class ChangeWriter(
    private val locks: WorkspaceFileLock,
    private val versions: FileVersionRegistry,
    private val snapshot: suspend (String, String) -> Unit,
) {
    suspend fun execute(session: EngineeringSession, name: String, args: Args): ToolResult = with(session) {
        val sid = context.sessionId?.takeIf { it.isNotBlank() } ?: return ToolResult.Error("Session required.", "SESSION_REQUIRED")
        val apply = args.flag("apply")
        var scopeHash = ""
        val changes = when (name) {
            "batchEdit" -> {
                val edits = args["edits"] as? JsonArray ?: throw IllegalArgumentException()
                require(edits.size in 1..32)
                var bytes = 0L
                edits.map { it as? JsonObject ?: throw IllegalArgumentException() }.groupBy { it.string("path") }.map { (path, steps) ->
                    val original = read(path)
                    bytes += original.toByteArray().size
                    if (bytes > 4 * FILE_LIMIT) throw AnalysisLimit()
                    Change(path, original, steps.fold(original) { text, edit -> replaceExact(text, edit, checkpoint) })
                }
            }
            "structuredEdit" -> {
                val path = args.string("path")
                val text = read(path)
                val fields = args["fields"] as? JsonArray ?: throw IllegalArgumentException()
                require(fields.size in 1..32)
                val parts = fields.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString && p.content.length in 1..256 }?.content ?: throw IllegalArgumentException() }
                val value = args.string("value")
                require(value.length <= 65536)
                listOf(Change(path, text, updateField(path, text, parts, value)))
            }
            "renameSymbol" -> {
                val rename = renamePlan(args)
                if (rename.problem != null) return ToolResult.Partial(rename.problem, "Unresolved candidates. No files written.")
                scopeHash = rename.scopeHash
                rename.changes
            }
            else -> throw IllegalArgumentException()
        }
        if (changes.size !in 1..32 || changes.sumOf { it.before.toByteArray().size.toLong() + it.after.toByteArray().size } > 8 * FILE_LIMIT) throw AnalysisLimit()
        val keys = changes.associate { it.path to files.toDisplayPath(it.path) }
        require(keys.values.toSet().size == changes.size && keys.all { (path, key) -> workspaceFile(path) && key == path })
        val hash = sha256Fingerprint(buildString {
            append(listOf(ref.backendInstanceId, ref.workspaceId, identity, sid, name, scopeHash).joinToString("\u0000"))
            changes.forEach { append("\u0000${it.path}\u0000${it.original}\u0000${it.updated}") }
        }.toByteArray()).substringAfter(':')
        if (!apply) return ToolResult.Success(buildJsonObject {
            put("applied", false); put("previewSha256", hash)
            put("files", JsonArray(changes.map { it.preview() }))
        }.also { if (it.toString().toByteArray().size > 64 * 1024) throw AnalysisLimit() })
        if (hash != args.string("previewSha256")) throw AnalysisChanged()
        fun check(change: Change): ToolResult.Error? {
            checkPath(change.path)
            val key = keys.getValue(change.path)
            if (!versions.wasReadSinceRecovery(sid, key)) return ToolResult.Error("Read ${change.path} before applying.", RECOVERY_READ_REQUIRED_CODE)
            if (versions.get(sid, key) != change.original || files.fingerprint(change.path) != change.original) {
                return ToolResult.Error("Changed file: ${change.path}", "STALE_FILE")
            }
            return null
        }
        locks.withLock(keys.values) {
            changes.forEach { check(it)?.let { issue -> return@withLock issue } }
            changes.forEach { snapshot(sid, it.path) }
            if (name == "renameSymbol") {
                val verified = renamePlan(args)
                if (verified.problem != null || verified.scopeHash != scopeHash || verified.changes != changes) throw AnalysisChanged()
            }
            changes.forEach { check(it)?.let { issue -> return@withLock issue } }
            val states = changes.associate { it.path to "untouched" }.toMutableMap()
            val attempted = mutableListOf<Change>()
            fun report(applied: Boolean) = buildJsonObject {
                put("applied", applied)
                put("files", JsonObject(states.mapValues { JsonPrimitive(it.value) }))
            }
            try {
                for (change in changes) {
                    if (check(change) != null) throw AnalysisChanged()
                    attempted.add(change)
                    states[change.path] = "unknown"
                    files.writeFile(change.path, change.after)
                    checkPath(change.path)
                    if (files.fingerprint(change.path) != change.updated) throw AnalysisChanged()
                    versions.record(sid, keys.getValue(change.path), change.updated)
                    states[change.path] = "written"
                }
                checkpoint()
                ToolResult.Success(report(true))
            } catch (revoked: LocalRuntimeAuthorizationRequired) {
                attempted.forEach { versions.invalidateWrite(sid, keys.getValue(it.path)) }
                throw revoked
            } catch (failure: Exception) {
                // A cancelled edit can still unwind its own writes, but not after the captured source is revoked.
                withContext(NonCancellable) {
                    for (change in attempted.asReversed()) {
                        val path = change.path
                        val key = keys.getValue(path)
                        states[path] = try {
                            checkPath(path, restoring = true)
                            when (files.fingerprint(path)) {
                                change.original -> "unchanged"
                                change.updated -> {
                                    checkPath(path, restoring = true)
                                    files.writeFile(path, change.before)
                                    checkPath(path, restoring = true)
                                    if (files.fingerprint(path) == change.original) "restored" else "unknown"
                                }
                                else -> "conflict"
                            }
                        } catch (revoked: LocalRuntimeAuthorizationRequired) {
                            attempted.forEach { versions.invalidateWrite(sid, keys.getValue(it.path)) }
                            throw revoked
                        } catch (_: Exception) { "unknown" }
                        if (states[path] in setOf("restored", "unchanged")) versions.record(sid, key, change.original)
                        else versions.invalidateWrite(sid, key)
                    }
                }
                if (failure is CancellationException) throw failure
                checkpoint()
                ToolResult.Partial(report(false), "Write interrupted. Check each file before retrying.")
            }
        }
    }
}
