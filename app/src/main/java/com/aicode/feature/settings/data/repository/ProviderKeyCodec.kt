package com.aicode.feature.settings.data.repository

import com.aicode.feature.settings.domain.model.DEFAULT_KEY_WEIGHT
import com.aicode.feature.settings.domain.model.MAX_KEY_WEIGHT
import com.aicode.feature.settings.domain.model.ProviderKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

private const val PROVIDER_KEYS_PREFIX = "aicode-provider-keys:"
private const val PROVIDER_KEYS_VERSION = 1
private val providerKeysJson = Json { encodeDefaults = true }

@Serializable
private data class StoredProviderKeys(
    val version: Int,
    val keys: List<StoredProviderKey>
)

@Serializable
private data class StoredProviderKey(
    val value: String,
    val weight: Int = DEFAULT_KEY_WEIGHT,
    val baseUrl: String = ""
)

internal fun encodeProviderKeys(keys: List<ProviderKey>): String =
    PROVIDER_KEYS_PREFIX + providerKeysJson.encodeToString(
        StoredProviderKeys(PROVIDER_KEYS_VERSION, keys.map { StoredProviderKey(it.value, it.weight, it.baseUrl) })
    )

internal fun decodeProviderKeys(raw: String): List<ProviderKey> {
    val content = raw.trimStart()
    if (!content.startsWith(PROVIDER_KEYS_PREFIX)) return decodeLegacyProviderKeys(raw)
    val stored = try {
        val envelope = providerKeysJson.parseToJsonElement(content.removePrefix(PROVIDER_KEYS_PREFIX)) as? JsonObject
            ?: throw IllegalArgumentException()
        val version = envelope["version"] as? JsonPrimitive
        require(version != null && !version.isString)
        providerKeysJson.decodeFromJsonElement<StoredProviderKeys>(envelope)
    } catch (_: SerializationException) {
        throw IllegalArgumentException("Invalid provider key storage format")
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid provider key storage format")
    }
    require(stored.version == PROVIDER_KEYS_VERSION) { "Unsupported provider key storage version" }
    return stored.keys.map { ProviderKey(it.value, it.weight, it.baseUrl) }
}

private fun decodeLegacyProviderKeys(raw: String): List<ProviderKey> =
    raw.split("\n").mapNotNull { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@mapNotNull null
        val sep = trimmed.lastIndexOf('|')
        if (sep < 0) return@mapNotNull ProviderKey(trimmed)
        val value = trimmed.substring(0, sep).trim()
        if (value.isEmpty()) return@mapNotNull null
        val weight = trimmed.substring(sep + 1).trim().toIntOrNull() ?: DEFAULT_KEY_WEIGHT
        ProviderKey(value, weight.coerceIn(0, MAX_KEY_WEIGHT))
    }
