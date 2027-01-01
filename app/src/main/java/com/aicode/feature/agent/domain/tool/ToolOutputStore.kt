package com.aicode.feature.agent.domain.tool

import android.content.Context
import com.aicode.R
import com.aicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.PathHomeResolver
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

data class StoredToolOutput(
    val preview: String,
    val truncated: Boolean,
    val totalChars: Long,
    val outputPath: String? = null,
    val storageError: String? = null
)

@Singleton
class ToolOutputStore @Inject constructor(
    private val containerInstaller: ContainerInstaller,
    private val fileAccess: FileAccessProvider,
    private val pathHomeResolver: PathHomeResolver,
    @param:ApplicationContext private val appContext: Context
) {
    private companion object {
        const val TAG = "ToolOutputStore"
        const val OUTPUT_DIR = "tool-output"
        const val HEAD_CHARS = 20_000
        const val TAIL_CHARS = 20_000
        const val MAX_INLINE_CHARS = HEAD_CHARS + TAIL_CHARS
        const val DEVICE_DATA_LIMIT = MAX_INLINE_CHARS - 2_048
        val DEVICE_ROWS = setOf("nodes", "items", "reports", "durations")
        val DEVICE_SECTIONS = setOf("result", "observation", "memory", "frames", "launch")
        val DEVICE_OUTCOMES = setOf("passed", "completedSteps", "totalSteps", "dispatched", "accepted", "targetVisible", "matched",
            "step", "state", "action", "code", "status", "id", "screenshotId", "installId", "sessionId", "absenceIsEvidence")
        val LARGE_TEXT_FIELDS = listOf("output", "content", "text", "stdout", "stderr", "body", "result")
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    }

    private val json = Json { encodeDefaults = true }

    /**
     * 设备本地存档目录（宿主路径），仅供本机存储占用统计与清理。
     * 写入落在当前执行环境（本地即此目录；远程经 SFTP 落到服务器 home 下的 `.aicode/tool-output`），
     * 故远程模式下本目录为空、实际存档在远端。
     */
    val outputDir: File get() = File(containerInstaller.aicodeDir, OUTPUT_DIR)

    fun process(toolName: String, callId: String, result: ToolResult): ToolResult {
        // 宿主输出由执行器限长，不能沿当前 SSH 环境自动归档到远端。
        if (toolName == "Root" || toolName == "Shizuku") return result
        if (toolName in DeviceToolsCatalog.names) return when (result) {
            is ToolResult.Success -> ToolResult.Success(deviceData(result.data))
            is ToolResult.Partial -> ToolResult.Partial(deviceData(result.data), result.message.take(256))
            is ToolResult.Error -> result.copy(message = result.message.take(2_048))
        }
        return when (result) {
            is ToolResult.Success -> ToolResult.Success(processElement(toolName, callId, result.data))
            is ToolResult.Partial -> ToolResult.Partial(processElement(toolName, callId, result.data), result.message)
            is ToolResult.Error -> result
        }
    }

    fun boundText(toolName: String, callId: String, text: String): StoredToolOutput {
        if (text.length <= MAX_INLINE_CHARS) {
            return StoredToolOutput(
                preview = text,
                truncated = false,
                totalChars = text.length.toLong()
            )
        }

        if (toolName in DeviceToolsCatalog.names) {
            return StoredToolOutput(text.take(HEAD_CHARS) + "…", true, text.length.toLong())
        }
        val writeResult = writeFullOutput(toolName, callId, text)
        val preview = buildPreview(text, writeResult.outputPath)
        return StoredToolOutput(
            preview = preview,
            truncated = true,
            totalChars = text.length.toLong(),
            outputPath = writeResult.outputPath,
            storageError = writeResult.storageError
        )
    }

    private fun deviceData(data: JsonElement): JsonElement {
        val size = data.toString().length
        if (size <= DEVICE_DATA_LIMIT) return data
        val source = data as? JsonObject ?: JsonObject(emptyMap())
        val metadata = mapOf(
            "output_truncated" to JsonPrimitive(true), "output_total_chars" to JsonPrimitive(size),
            "truncated" to JsonPrimitive(true), "absenceIsEvidence" to JsonPrimitive(false),
        )
        var rowBudget = HEAD_CHARS
        fun project(obj: JsonObject, summaryOnly: Boolean): JsonObject {
            val fields = linkedMapOf<String, JsonElement>()
            var omitted = false
            for ((key, value) in obj) {
                when {
                    key == "steps" && value is JsonArray -> fields[key] = JsonArray(
                        value.take(20).filterIsInstance<JsonObject>().map { project(it, summaryOnly) }
                    )
                    key in DEVICE_SECTIONS && value is JsonObject -> fields[key] = project(value, summaryOnly)
                    key in DEVICE_ROWS && value is JsonArray -> {
                        val rows = value.takeWhile { row ->
                            val cost = row.toString().length + 1
                            if (cost > rowBudget) false else { rowBudget -= cost; true }
                        }
                        fields[key] = JsonArray(rows)
                        if (rows.size < value.size) omitted = true
                    }
                    (!summaryOnly || key in DEVICE_OUTCOMES) && value.toString().length <= 1_024 -> fields[key] = value
                    else -> omitted = true
                }
            }
            if (omitted) fields["truncated"] = JsonPrimitive(true)
            return JsonObject(fields)
        }
        val projected = JsonObject(project(source, false) + metadata)
        if (projected.toString().length <= DEVICE_DATA_LIMIT) return projected
        rowBudget = 0
        val summary = JsonObject(project(source, true) + metadata)
        if (summary.toString().length <= DEVICE_DATA_LIMIT) return summary
        return JsonObject(source.filter { (key, value) -> key in DEVICE_OUTCOMES && value is JsonPrimitive && value.content.length <= 256 } + metadata)
    }

    private fun processElement(toolName: String, callId: String, element: JsonElement): JsonElement {
        val primitive = element as? JsonPrimitive
        if (primitive?.isString == true) {
            val stored = boundText(toolName, callId, primitive.content)
            return if (stored.truncated) stored.toJsonObject("output") else element
        }

        val obj = element as? JsonObject
        if (obj != null) {
            val largeField = LARGE_TEXT_FIELDS
                .mapNotNull { key ->
                    val field = obj[key] as? JsonPrimitive
                    val value = if (field?.isString == true) field.content else null
                    if (value != null && value.length > MAX_INLINE_CHARS) key to value else null
                }
                .maxByOrNull { it.second.length }

            if (largeField != null) {
                val stored = boundText(toolName, callId, largeField.second)
                val updated = obj.toMutableMap()
                updated[largeField.first] = JsonPrimitive(stored.preview)
                addMetadata(updated, stored)
                return JsonObject(updated)
            }
        }

        val serialized = json.encodeToString(element)
        if (serialized.length <= MAX_INLINE_CHARS) return element

        val stored = boundText(toolName, callId, serialized)
        return stored.toJsonObject("content")
    }

    private fun addMetadata(target: MutableMap<String, JsonElement>, stored: StoredToolOutput) {
        target["output_truncated"] = JsonPrimitive(stored.truncated)
        target["output_total_chars"] = JsonPrimitive(stored.totalChars)
        stored.outputPath?.let { target["output_path"] = JsonPrimitive(it) }
        stored.storageError?.let { target["output_storage_error"] = JsonPrimitive(it) }
    }

    private fun StoredToolOutput.toJsonObject(primaryField: String): JsonObject {
        val data = mutableMapOf<String, JsonElement>(
            primaryField to JsonPrimitive(preview),
            "output_truncated" to JsonPrimitive(truncated),
            "output_total_chars" to JsonPrimitive(totalChars)
        )
        outputPath?.let { data["output_path"] = JsonPrimitive(it) }
        storageError?.let { data["output_storage_error"] = JsonPrimitive(it) }
        return JsonObject(data)
    }

    private fun buildPreview(text: String, outputPath: String?): String {
        val omitted = text.length - HEAD_CHARS - TAIL_CHARS
        val storageHint = if (outputPath != null) {
            appContext.getString(R.string.tool_output_saved_hint, outputPath)
        } else {
            appContext.getString(R.string.tool_output_unsaved_hint)
        }
        return buildString {
            append(text.take(HEAD_CHARS))
            append(appContext.getString(R.string.tool_output_omitted, omitted, storageHint))
            append(text.takeLast(TAIL_CHARS))
        }
    }

    private fun writeFullOutput(toolName: String, callId: String, text: String): StoredPathResult {
        return try {
            val dir = "${pathHomeResolver.aicodeRoot()}/$OUTPUT_DIR"
            fileAccess.mkdirs(dir)
            val path = uniqueOutputPath(dir, toolName, callId)
            fileAccess.writeFile(path, text, overwrite = false)
            FileLogger.i(TAG, "工具输出已保存: $path (${text.length} chars)")
            StoredPathResult(outputPath = path)
        } catch (e: Exception) {
            FileLogger.w(TAG, "保存工具输出失败: ${e.message}", e)
            StoredPathResult(storageError = e.message ?: "保存工具输出失败")
        }
    }

    private fun uniqueOutputPath(dir: String, toolName: String, callId: String): String {
        val timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT)
        val baseName = buildString {
            append(timestamp)
            append('-')
            append(sanitize(toolName).ifBlank { "tool" })
            val id = sanitize(callId).take(12)
            if (id.isNotBlank()) {
                append('-')
                append(id)
            }
        }

        val dirSlash = dir.trimEnd('/')
        var candidate = "$dirSlash/$baseName.log"
        var index = 1
        while (fileAccess.exists(candidate)) {
            candidate = "$dirSlash/$baseName-$index.log"
            index++
        }
        return candidate
    }

    private fun sanitize(value: String): String {
        return value.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '-'
        }.joinToString("").trim('-')
    }

    private data class StoredPathResult(
        val outputPath: String? = null,
        val storageError: String? = null
    )
}
