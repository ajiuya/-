package com.aicode.feature.settings.presentation.component

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal data class ModelMetadataFormFields(
    val supportsVision: Boolean,
    val supportsImageOutput: Boolean,
    val supportsTools: Boolean,
    val supportsReasoning: Boolean,
    val reasoningCanDisable: Boolean,
    val reasoningLevels: Set<String>,
    val contextTokens: String,
    val inputTokens: String,
    val outputTokens: String,
    val inputPrice: String,
    val outputPrice: String,
    val cacheReadPrice: String,
    val cacheWritePrice: String
) {
    companion object {
        fun from(meta: ModelMetadata) = ModelMetadataFormFields(
            supportsVision = meta.supportsVision,
            supportsImageOutput = meta.supportsImageOutput,
            supportsTools = meta.supportsTools,
            supportsReasoning = meta.supportsReasoning,
            reasoningCanDisable = meta.reasoningCanDisable,
            reasoningLevels = meta.reasoningLevels?.toSet().orEmpty(),
            contextTokens = meta.contextTokens.takeIf { it > 0 }?.toString().orEmpty(),
            inputTokens = meta.inputTokens?.toString().orEmpty(),
            outputTokens = meta.outputTokens?.toString().orEmpty(),
            inputPrice = meta.inputCostUsdPerM?.toString().orEmpty(),
            outputPrice = meta.outputCostUsdPerM?.toString().orEmpty(),
            cacheReadPrice = meta.cacheReadCostUsdPerM?.toString().orEmpty(),
            cacheWritePrice = meta.cacheWriteCostUsdPerM?.toString().orEmpty()
        )
    }
}

internal class ModelMetadataFormState(
    val providerId: String,
    val type: ProviderType,
    initial: ModelMetadata?
) {
    enum class Error { RESOLVE, SAVE }

    private data class Request(
        val identity: Any,
        val revision: Long,
        val providerId: String,
        val type: ProviderType,
        val model: String
    )

    private val identity = Any()
    private var revision = 0L
    private var active = true
    private var touched = initial != null
    private var baseMeta = initial ?: ModelMetadata(id = "", contextTokens = 0)
    private var resolvedModel by mutableStateOf(initial?.id)
    private var resolving by mutableStateOf(false)
    val initialModel = initial?.id
    var modelName by mutableStateOf(initial?.id.orEmpty())
        private set
    var fields by mutableStateOf(ModelMetadataFormFields.from(baseMeta))
        private set
    var saving by mutableStateOf(false)
        private set
    var error by mutableStateOf<Error?>(null)
        private set
    val trimmedModel: String get() = modelName.trim()
    val metadataReady: Boolean get() = !resolving && (touched || resolvedModel == trimmedModel)

    fun rename(value: String) {
        if (!active || saving || value == modelName) return
        revision++
        error = null
        modelName = value
        resolving = !touched && trimmedModel.isNotEmpty()
        if (!touched) resolvedModel = null
    }

    fun edit(change: ModelMetadataFormFields.() -> ModelMetadataFormFields) {
        if (!active || saving) return
        revision++
        touched = true
        resolving = false
        error = null
        fields = fields.change()
    }

    fun close() {
        active = false
        revision++
    }

    private fun request() = Request(identity, ++revision, providerId, type, trimmedModel)

    private fun isCurrent(request: Request): Boolean = active && request.identity === identity &&
        request.revision == revision && request.providerId == providerId && request.type == type &&
        request.model == trimmedModel

    suspend fun resolveDefault(reset: Boolean, resolve: suspend (String) -> ModelMetadata) {
        if (!active || saving || trimmedModel.isEmpty() || (!reset && touched)) return
        val request = request()
        resolving = true
        error = null
        try {
            if (!reset) delay(300)
            if (!isCurrent(request) || saving || (!reset && touched)) return
            val metadata = resolve(request.model)
            if (!isCurrent(request) || saving || (!reset && touched)) return
            baseMeta = metadata
            fields = ModelMetadataFormFields.from(metadata)
            resolvedModel = request.model
            resolving = false
            touched = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (isCurrent(request) && !saving) {
                resolving = false
                error = Error.RESOLVE
            }
        }
    }

    fun metadata(): ModelMetadata = baseMeta.copy(
        id = trimmedModel,
        displayName = if (baseMeta.displayName.isBlank() || baseMeta.displayName == baseMeta.id) {
            trimmedModel
        } else baseMeta.displayName,
        contextTokens = fields.contextTokens.trim().toIntOrNull() ?: 0,
        inputTokens = fields.inputTokens.trim().toIntOrNull(),
        outputTokens = fields.outputTokens.trim().toIntOrNull(),
        inputCostUsdPerM = fields.inputPrice.trim().toDoubleOrNull(),
        outputCostUsdPerM = fields.outputPrice.trim().toDoubleOrNull(),
        cacheReadCostUsdPerM = fields.cacheReadPrice.trim().toDoubleOrNull(),
        cacheWriteCostUsdPerM = fields.cacheWritePrice.trim().toDoubleOrNull(),
        supportsVision = fields.supportsVision,
        supportsImageOutput = fields.supportsImageOutput,
        supportsTools = fields.supportsTools,
        supportsReasoning = fields.supportsReasoning,
        reasoningLevels = fields.reasoningLevels
            .sortedBy { ReasoningEffort.fromApiValue(it)?.ordinal ?: Int.MAX_VALUE }
            .takeIf { it.isNotEmpty() },
        reasoningCanDisable = fields.reasoningCanDisable
    )

    suspend fun save(
        write: suspend (String, ModelMetadata) -> ModelMetadata,
        onSaved: (String, ModelMetadata) -> Unit
    ) {
        if (!active || saving || !metadataReady) return
        val request = request()
        val metadata = metadata()
        saving = true
        error = null
        val saved = try {
            write(request.model, metadata)
        } catch (cancelled: CancellationException) {
            if (isCurrent(request)) saving = false
            throw cancelled
        } catch (_: Exception) {
            if (isCurrent(request)) {
                saving = false
                error = Error.SAVE
            }
            return
        }
        if (!isCurrent(request)) return
        saving = false
        close()
        onSaved(request.model, saved)
    }
}

internal class ModelMetadataEditLoader {
    private var active = true
    private var revision = 0L
    var metadata by mutableStateOf<ModelMetadata?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun close() {
        active = false
        revision++
    }

    suspend fun load(read: suspend () -> ModelMetadata) {
        if (!active) return
        val request = ++revision
        failed = false
        try {
            val loaded = read()
            if (active && request == revision) metadata = loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (active && request == revision) failed = true
        }
    }
}
