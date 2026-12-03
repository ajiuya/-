package com.aicode.feature.settings.data.local

import android.content.Context
import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.domain.model.ModelMetadata
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 自定义模型元数据的本地缓存存储（存于 app 缓存目录，可随时被系统清理）。
 * key 为「提供商ID:模型名」复合键；优先级高于拉取/内置元数据。
 */
@Singleton
class CustomModelMetadataStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    suspend fun all(): Map<String, ModelMetadata> = mutex.withLock {
        withContext(Dispatchers.IO) { read() }
    }

    suspend fun get(providerId: String, model: String): ModelMetadata? =
        all()[key(providerId, model)]

    suspend fun getForEditing(providerId: String, model: String): ModelMetadata? = mutex.withLock {
        withContext(Dispatchers.IO) { readStrict()[key(providerId, model)] }
    }

    suspend fun put(providerId: String, model: String, metadata: ModelMetadata) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val map = read().toMutableMap()
            map[key(providerId, model)] = metadata
            write(map)
        }
    }

    suspend fun remove(providerId: String, model: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val map = read().toMutableMap()
            if (map.remove(key(providerId, model)) != null) {
                write(map)
            }
        }
    }

    suspend fun replace(
        providerId: String,
        oldModel: String?,
        newModel: String,
        metadata: ModelMetadata
    ): ModelMetadata = replace(providerId, oldModel, newModel, metadata) {}

    suspend fun replace(
        providerId: String,
        oldModel: String?,
        newModel: String,
        metadata: ModelMetadata,
        commitProvider: suspend () -> Unit
    ): ModelMetadata = mutex.withLock {
        val previous = withContext(Dispatchers.IO) { readStrict() }
        val saved = metadata.copy(id = newModel)
        val updated = previous.toMutableMap()
        if (oldModel != null && oldModel != newModel) updated.remove(key(providerId, oldModel))
        updated[key(providerId, newModel)] = saved
        withContext(Dispatchers.IO) { writeAtomic(updated) }
        try {
            commitProvider()
        } catch (failure: Exception) {
            try {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { writeAtomic(previous) }
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
        saved
    }

    private fun writeAtomic(map: Map<String, ModelMetadata>) {
        val target = file()
        val bytes = json.encodeToString(map).toByteArray(Charsets.UTF_8)
        val temporary = File.createTempFile("$FILE_NAME.", ".tmp", target.parentFile)
        try {
            temporary.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        } finally {
            temporary.delete()
        }
    }

    private fun key(providerId: String, model: String): String = "$providerId:$model"

    private fun readStrict(): Map<String, ModelMetadata> {
        val target = file()
        return if (target.exists()) json.decodeFromString(target.readText(Charsets.UTF_8)) else emptyMap()
    }

    private fun read(): Map<String, ModelMetadata> {
        val f = file()
        if (!f.isFile) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, ModelMetadata>>(f.readText(Charsets.UTF_8))
        }.getOrElse {
            FileLogger.w(TAG, "读取自定义模型元数据失败", it)
            emptyMap()
        }
    }

    private fun write(map: Map<String, ModelMetadata>) {
        runCatching {
            file().writeText(json.encodeToString(map), Charsets.UTF_8)
        }.onFailure {
            FileLogger.w(TAG, "写入自定义模型元数据失败", it)
        }
    }

    private fun file(): File = File(context.cacheDir, FILE_NAME)

    private companion object {
        const val TAG = "CustomModelMetadataStore"
        const val FILE_NAME = "custom-model-metadata.json"
    }
}