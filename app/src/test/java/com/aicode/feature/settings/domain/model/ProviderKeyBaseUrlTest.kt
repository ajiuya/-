package com.aicode.feature.settings.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderKeyBaseUrlTest {
    @Test
    fun existingProviderKeyConstructorKeepsDefaultWeightAndEmptyUrl() {
        assertEquals(ProviderKey("fixture", 1, ""), ProviderKey("fixture"))
        assertEquals(ProviderKey("fixture", 7, ""), ProviderKey("fixture", 7))
    }

    @Test
    fun matchingKeyUsesOnlyItsOwnUrl() {
        val config = config()
        assertEquals("https://first.test/v1", config.effectiveBaseUrl("first"))
        assertEquals("http://second.test:8080/v2", config.effectiveBaseUrl("second"))
    }

    @Test
    fun defaultLookupUsesTheFirstUsableKey() {
        val config = config().copy(apiKeys = listOf(ProviderKey("")) + config().apiKeys)
        assertEquals("first", config.firstUsableApiKey)
        assertEquals("https://first.test/v1", config.effectiveBaseUrl())
    }

    @Test
    fun unknownKeyFallsBackToProviderUrl() {
        assertEquals("https://provider.test/", config().effectiveBaseUrl("unknown"))
        assertEquals("https://provider.test/", config().effectiveBaseUrl("single"))
    }

    @Test
    fun emptyKeyNeverPicksABlankCandidateOverride() {
        val config = config().copy(apiKeys = listOf(ProviderKey("", 1, "https://ignored.test/")))
        assertEquals("https://provider.test/", config.effectiveBaseUrl(""))
        assertEquals("https://provider.test/", config.effectiveBaseUrl(" "))
    }

    @Test
    fun emptyOverrideFallsBackWithoutReusingAnotherKeysUrl() {
        val config = config().copy(apiKeys = config().apiKeys + ProviderKey("third", 5))
        assertEquals("https://first.test/v1", config.effectiveBaseUrl("first"))
        assertEquals("https://provider.test/", config.effectiveBaseUrl("third"))
    }

    @Test
    fun disabledMultiKeyModeAlwaysUsesProviderUrl() {
        val config = config().copy(multiKeyEnabled = false)
        assertEquals("single", config.firstUsableApiKey)
        assertEquals("https://provider.test/", config.effectiveBaseUrl())
        assertEquals("https://provider.test/", config.effectiveBaseUrl("first"))
        assertEquals("https://provider.test/", config.effectiveBaseUrl("second"))
        assertEquals(config().apiKeys, config.apiKeys)
    }

    @Test
    fun blankOverrideIsTrimmedAndFallsBack() {
        val config = config().copy(apiKeys = listOf(ProviderKey("first", 2, " \n\t ")))
        assertEquals("https://provider.test/", config.effectiveBaseUrl("first"))
    }

    @Test
    fun effectiveUrlTrimsOnlyOuterWhitespace() {
        val config = config().copy(apiKeys = listOf(ProviderKey("first", 2, " \nhttps://first.test/v1\t ")))
        assertEquals("https://first.test/v1", config.effectiveBaseUrl())
    }

    @Test
    fun invalidOverrideIsNeverSelectedOrSilentlyRetargeted() {
        listOf("https://first.test/a b", "https://first.test/a|b", "ftp://first.test", "/relative",
            "https://fixture-user:fixture-password@first.test", "https://first.test/#fragment").forEach { url ->
            val config = config().copy(apiKeys = listOf(ProviderKey("first", 2, url)))
            assertEquals(url, config.apiKeys.single().baseUrl)
            try {
                config.effectiveBaseUrl("first")
                fail("Invalid nonempty overrides must reject the request")
            } catch (failure: IllegalArgumentException) {
                assertEquals("Invalid provider key base URL", failure.message)
                assertNull(failure.cause)
                assertFalse(failure.toString().contains(url))
            }
        }
    }

    @Test
    fun sameValueDifferentAddressesKeepWholeEntriesAfterSanitizing() {
        val config = config().copy(apiKeys = listOf(
            ProviderKey("first", 2, "https://first.test/v1"),
            ProviderKey(" first ", 9, "https://duplicate.test/v9"),
            ProviderKey("second", 3, "http://second.test:8080/v2")
        )).sanitized()
        assertEquals(listOf("first", "first", "second"), config.apiKeys.map { it.value })
        assertEquals(listOf(2, 9, 3), config.apiKeys.map { it.weight })
        assertEquals("https://first.test/v1", config.effectiveBaseUrl("first"))
        assertEquals("https://duplicate.test/v9", config.effectiveBaseUrl(config.apiKeys[1]))
    }

    @Test
    fun sameValueDefaultAndOverrideEntriesStayIndependentWithoutBorrowingAddress() {
        val config = config().copy(apiKeys = listOf(
            ProviderKey("first", 2), ProviderKey("first", 9, "https://duplicate.test/v9")
        ))
        assertEquals("https://provider.test/", config.effectiveBaseUrl("first"))
        val sanitized = config.sanitized()
        assertEquals(listOf(ProviderKey("first", 2), ProviderKey("first", 9, "https://duplicate.test/v9")), sanitized.apiKeys)
        assertEquals("https://provider.test/", sanitized.effectiveBaseUrl(sanitized.apiKeys[0]))
        assertEquals("https://duplicate.test/v9", sanitized.effectiveBaseUrl(sanitized.apiKeys[1]))
    }

    @Test
    fun reorderingMovesTheCompleteKeyWeightAndUrlPair() {
        val original = config()
        val reordered = original.copy(apiKeys = original.apiKeys.reversed()).sanitized()
        assertEquals("second", reordered.firstUsableApiKey)
        assertEquals("http://second.test:8080/v2", reordered.effectiveBaseUrl())
        assertEquals("https://first.test/v1", reordered.effectiveBaseUrl("first"))
        assertEquals(listOf(3, 2), reordered.apiKeys.map { it.weight })
        assertEquals(listOf("first", "second"), original.apiKeys.map { it.value })
    }

    @Test
    fun deletingAKeyNeverTransfersItsUrlToTheNextKey() {
        val remaining = config().copy(apiKeys = config().apiKeys.drop(1))
        assertEquals("http://second.test:8080/v2", remaining.effectiveBaseUrl())
        assertEquals("https://provider.test/", remaining.effectiveBaseUrl("first"))
        assertEquals(3, remaining.apiKeys.single().weight)
    }

    @Test
    fun urlOverrideDoesNotChangeExistingWeightOrProviderProtocolFlags() {
        val config = config().copy(useFullUrl = true, useResponseApi = true, apiKeys = listOf(
            ProviderKey("first", 0, "https://first.test/v1/responses?route=two")
        )).sanitized()
        assertEquals("https://first.test/v1/responses?route=two", config.effectiveBaseUrl())
        assertEquals(0, config.apiKeys.single().weight)
        assertTrue(config.useFullUrl)
        assertTrue(config.useResponseApi)
    }

    @Test
    fun validatorAcceptsEmptyAndAbsoluteHttpUrlsWithoutChangingThem() {
        listOf("", " \n\t ", "https://example.test", "http://localhost:8080/v1", "https://127.0.0.1/",
            "HTTP://example.test/v1", "https://[::1]:8443/v1", "https://example.test/路径?route=a%7Cb&x=2").forEach {
            assertTrue(it, isValidProviderKeyBaseUrl(it))
        }
    }

    @Test
    fun validatorRejectsInternalWhitespaceInvalidSyntaxAndOtherSchemes() {
        listOf("example.test/v1", "/v1", "//example.test/v1", "ftp://example.test", "file:///tmp/model",
            "javascript:alert(1)", "https:///missing-host", "https://", "https://example.test/a b",
            "https://exa\nmple.test", "https://example.test/a|b", "https://example.test/a\\b",
            "https://example.test/%zz", "https://example.test:0", "https://example.test:65536",
            "https://example.test/\u0000path", "https://user@example.test", "https://user:password@example.test",
            "https://example.test/#fragment", "https://example.test/#").forEach {
            assertFalse(it, isValidProviderKeyBaseUrl(it))
        }
    }

    private fun config() = AIProviderConfig(
        id = "fixture-provider",
        name = "Fixture",
        type = ProviderType.OPENAI,
        apiKey = "single",
        multiKeyEnabled = true,
        apiKeys = listOf(
            ProviderKey("first", 2, "https://first.test/v1"),
            ProviderKey("second", 3, "http://second.test:8080/v2")
        ),
        baseUrl = "https://provider.test/",
        defaultModel = "fixture-model"
    )
}
