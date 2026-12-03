package com.aicode.feature.settings.domain.model

import com.aicode.feature.settings.data.repository.decodeProviderKeys
import com.aicode.feature.settings.data.repository.encodeProviderKeys
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class ProviderKeyEntryIdentityTest {
    private val first = ProviderKey("synthetic-shared-token", 2, "https://first.example.test/v1")
    private val second = first.copy(baseUrl = "https://second.example.test/v2")

    private fun config() = AIProviderConfig(
        id = "entry-identity", name = "Entry identity", type = ProviderType.OPENAI,
        apiKey = first.value, baseUrl = "https://default.example.test/", defaultModel = "fixture-model",
        multiKeyEnabled = true, apiKeys = listOf(first, second)
    )

    @Test
    fun identityIncludesValueAndTrimmedOverrideButNotWeight() {
        assertEquals(first.value + '\u0000' + first.baseUrl, first.id)
        assertEquals(first.id, first.copy(weight = 0, baseUrl = " \n${first.baseUrl}\t ").id)
        assertNotEquals(first.id, second.id)
        assertNotEquals(first.id, first.copy(value = "synthetic-other-token").id)
        assertEquals(ProviderKey(first.value).id, ProviderKey(first.value, 9, " \n\t ").id)
    }

    @Test
    fun sanitizationKeepsDifferentRelaysAndDeduplicatesOnlyCompleteIdentities() {
        val cleaned = config().copy(apiKeys = listOf(
            first.copy(value = " ${first.value} ", baseUrl = " ${first.baseUrl} "),
            first.copy(weight = 99), second, ProviderKey(" \n", 8, "https://empty.example.test/")
        )).sanitized()

        assertEquals(listOf(first, second), cleaned.apiKeys)
        assertEquals(cleaned, cleaned.sanitized())
    }

    @Test
    fun typedAddressUsesItsOwnRelayWhileStringLookupKeepsFirstMatch() {
        val config = config()
        assertEquals(first.baseUrl, config.effectiveBaseUrl(first))
        assertEquals(second.baseUrl, config.effectiveBaseUrl(second.copy(baseUrl = " ${second.baseUrl} ")))
        assertEquals(first.baseUrl, config.effectiveBaseUrl(first.value))
        assertEquals(config.baseUrl, config.effectiveBaseUrl("unknown"))
    }

    @Test
    fun emptyOverrideReturnsProviderAddressInsteadOfPreviousRelay() {
        val config = config()
        assertEquals(config.baseUrl, config.effectiveBaseUrl(first.copy(baseUrl = " \n\t ")))
        assertEquals(config.baseUrl, config.effectiveBaseUrl(first.copy(baseUrl = "")))
    }

    @Test
    fun disabledMultiKeyAndBlankCredentialsIgnoreStoredOverrides() {
        val config = config()
        val invalid = first.copy(baseUrl = "file:///synthetic-route")
        assertEquals(config.baseUrl, config.copy(multiKeyEnabled = false).effectiveBaseUrl(invalid))
        assertEquals(config.baseUrl, config.effectiveBaseUrl(invalid.copy(value = " \n")))
        assertEquals(config.baseUrl, config.copy(multiKeyEnabled = false).effectiveBaseUrl(first.value))
    }

    @Test
    fun typedAddressRetainsHttpValidationAndDoesNotExposeInvalidInputs() {
        val config = config()
        val urls = listOf(
            "ftp://invalid.example.test/", "/relative", "https://invalid.example.test/a b",
            "https://user:synthetic-password@invalid.example.test/", "https://invalid.example.test/#fragment",
            "https://invalid.example.test:0/", "https://invalid.example.test/a\u0000b"
        )
        for (url in urls) {
            try {
                config.effectiveBaseUrl(first.copy(baseUrl = url))
                fail("Invalid override must be rejected")
            } catch (error: IllegalArgumentException) {
                assertEquals("Invalid provider key base URL", error.message)
                assertNull(error.cause)
                assertFalse(error.toString().contains(first.value))
                assertFalse(error.toString().contains(url))
            }
        }
    }

    @Test
    fun computedIdentityAddsNoBackingFieldOrPersistedCodecField() {
        assertFalse(ProviderKey::class.java.declaredFields.any { it.name == "id" })
        assertFalse(Gson().toJsonTree(first).asJsonObject.has("id"))
        val entries = listOf(first, second, ProviderKey("synthetic-legacy"))
        val encoded = encodeProviderKeys(entries)
        assertFalse(encoded.contains("\"id\""))
        val decoded = decodeProviderKeys(encoded)
        assertEquals(entries, decoded)
        assertEquals(entries.map { it.id }, decoded.map { it.id })
        assertEquals(ProviderKey("synthetic-legacy").id, decodeProviderKeys("synthetic-legacy").single().id)
    }
}
