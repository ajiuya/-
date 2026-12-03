package com.aicode.feature.settings.data.repository

import com.aicode.feature.settings.domain.model.DEFAULT_KEY_WEIGHT
import com.aicode.feature.settings.domain.model.MAX_KEY_WEIGHT
import com.aicode.feature.settings.domain.model.ProviderKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProviderKeyCodecTest {
    @Test
    fun emptyLegacyStorageHasNoKeys() {
        assertEquals(emptyList<ProviderKey>(), decodeProviderKeys(""))
        assertEquals(emptyList<ProviderKey>(), decodeProviderKeys(" \r\n\t\n"))
    }

    @Test
    fun legacyBareKeysKeepOrderAndDuplicates() {
        assertEquals(
            listOf(ProviderKey("first"), ProviderKey("second"), ProviderKey("first")),
            decodeProviderKeys(" first \r\n\nsecond\nfirst")
        )
    }

    @Test
    fun legacyWeightedKeysKeepOriginalClamping() {
        assertEquals(
            listOf(ProviderKey("a", 0), ProviderKey("b", 0), ProviderKey("c", MAX_KEY_WEIGHT), ProviderKey("d", 2)),
            decodeProviderKeys("a|-8\nb|0\nc|1000001\nd| 2 ")
        )
    }

    @Test
    fun legacyInvalidAndOverflowingWeightsUseDefault() {
        assertEquals(
            listOf("bad", "overflow", "underflow", "decimal", "empty").map { ProviderKey(it, DEFAULT_KEY_WEIGHT) },
            decodeProviderKeys("bad|oops\noverflow|2147483648\nunderflow|-2147483649\ndecimal|1.5\nempty|")
        )
    }

    @Test
    fun legacySignedIntegerBoundaryWeightsKeepOriginalSemantics() {
        assertEquals(
            listOf(ProviderKey("min", 0), ProviderKey("max", MAX_KEY_WEIGHT), ProviderKey("plus", 4)),
            decodeProviderKeys("min|-2147483648\nmax|2147483647\nplus|+4")
        )
    }

    @Test
    fun legacyAlwaysSplitsAtTheLastPipe() {
        assertEquals(
            listOf(ProviderKey("key|part", 7), ProviderKey("key|part", 1), ProviderKey("key|3", 1)),
            decodeProviderKeys("key|part|7\nkey|part|text\nkey|3|https://endpoint.test/v1")
        )
    }

    @Test
    fun legacyBarePipeSuffixIsNotReinterpretedAsAUrl() {
        assertEquals(listOf(ProviderKey("key", 1)), decodeProviderKeys("key|https://endpoint.test/v1"))
        assertEquals(listOf(ProviderKey("|", 1)), decodeProviderKeys("||"))
    }

    @Test
    fun legacyEmptyValuesAreDroppedButInternalWhitespaceIsPreserved() {
        assertEquals(
            listOf(ProviderKey("key with space", 9), ProviderKey("key\tpart")),
            decodeProviderKeys("|8\n | bad\nkey with space|9\nkey\tpart")
        )
    }

    @Test
    fun bareJsonLookingLegacyValuesRemainCredentials() {
        val bare = "{\"version\":1,\"keys\":[]}"
        assertEquals(listOf(ProviderKey(bare)), decodeProviderKeys(bare))
        assertEquals(listOf(ProviderKey("[\"one\",\"two\"]")), decodeProviderKeys("[\"one\",\"two\"]"))
    }

    @Test
    fun newStorageUsesAnExplicitPrefixAndVersion() {
        val encoded = encodeProviderKeys(listOf(ProviderKey("fixture", 3, "https://endpoint.test/v1")))
        assertTrue(encoded.startsWith("aicode-provider-keys:{"))
        assertTrue(encoded.contains("\"version\":1"))
        assertTrue(encoded.contains("\"baseUrl\":\"https://endpoint.test/v1\""))
        assertEquals(listOf(ProviderKey("fixture", 3, "https://endpoint.test/v1")), decodeProviderKeys(encoded))
    }

    @Test
    fun newEmptyListRoundTripsAsVersionedStorage() {
        val encoded = encodeProviderKeys(emptyList())
        assertTrue(encoded.startsWith("aicode-provider-keys:"))
        assertEquals(emptyList<ProviderKey>(), decodeProviderKeys(encoded))
    }

    @Test
    fun newStoragePreservesSpecialCharactersWithoutDelimiterGuessing() {
        val keys = listOf(
            ProviderKey("fixture|part\"\\\n\r\t中文", 8, "https://endpoint.test/v1?x=%7C&name=中文"),
            ProviderKey("[second]", 0, "http://[::1]:8080/path"),
            ProviderKey("third", MAX_KEY_WEIGHT, "")
        )
        assertEquals(keys, decodeProviderKeys(encodeProviderKeys(keys)))
    }

    @Test
    fun newStoragePreservesOrderingDuplicatesAndCompletePairs() {
        val keys = listOf(
            ProviderKey("same", 2, "https://first.test/v1"),
            ProviderKey("other", 3, "https://second.test/v1"),
            ProviderKey("same", 4, "https://third.test/v1")
        )
        assertEquals(keys, decodeProviderKeys(encodeProviderKeys(keys)))
        assertEquals(keys.reversed(), decodeProviderKeys(encodeProviderKeys(keys.reversed())))
        assertEquals(keys.drop(1), decodeProviderKeys(encodeProviderKeys(keys.drop(1))))
    }

    @Test
    fun newStorageTransportDoesNotSilentlyCleanValuesOrUrls() {
        val keys = listOf(ProviderKey(" padded fixture ", 5, "https://endpoint.test/a|b"))
        assertEquals(keys, decodeProviderKeys(encodeProviderKeys(keys)))
    }

    @Test
    fun newStorageAllowsOmittedOptionalKeyFields() {
        assertEquals(
            listOf(ProviderKey("fixture")),
            decodeProviderKeys("aicode-provider-keys:{\"version\":1,\"keys\":[{\"value\":\"fixture\"}]}")
        )
    }

    @Test
    fun unknownVersionsFailWithoutFallingBackToLegacyCredentials() {
        listOf(-1, 0, 2, Int.MAX_VALUE).forEach { version ->
            assertInvalid("aicode-provider-keys:{\"version\":$version,\"keys\":[]}", "Unsupported provider key storage version")
        }
    }

    @Test
    fun malformedJsonFailsWithoutReturningAnEmptyList() {
        listOf("", "{", "null", "[]", "{\"version\":1,\"keys\":[}", "{\"version\":1,\"keys\":[]}tail").forEach {
            assertInvalid("aicode-provider-keys:$it", "Invalid provider key storage format")
        }
    }

    @Test
    fun missingOrMistypedRequiredFieldsFailExplicitly() {
        listOf(
            "{}",
            "{\"keys\":[]}",
            "{\"version\":1}",
            "{\"version\":\"1\",\"keys\":[]}",
            "{\"version\":1,\"keys\":null}",
            "{\"version\":1,\"keys\":[{\"weight\":2}]}",
            "{\"version\":1,\"keys\":[{\"value\":null}]}",
            "{\"version\":1,\"keys\":[{\"value\":\"fixture\",\"weight\":\"bad\"}]}",
            "{\"version\":1,\"keys\":[{\"value\":\"fixture\",\"baseUrl\":null}]}"
        ).forEach { assertInvalid("aicode-provider-keys:$it", "Invalid provider key storage format") }
    }

    @Test
    fun unknownFieldsFailRatherThanDroppingFutureRoutingData() {
        assertInvalid(
            "aicode-provider-keys:{\"version\":1,\"keys\":[],\"futureRouting\":true}",
            "Invalid provider key storage format"
        )
        assertInvalid(
            "aicode-provider-keys:{\"version\":1,\"keys\":[{\"value\":\"fixture\",\"futureUrl\":\"https://other.test\"}]}",
            "Invalid provider key storage format"
        )
    }

    @Test
    fun malformedStorageExceptionsDoNotExposeSyntheticCredentials() {
        assertInvalid(
            "aicode-provider-keys:{\"version\":1,\"keys\":[{\"value\":\"synthetic-secret-marker\",\"weight\":false}]}",
            "Invalid provider key storage format"
        )
    }

    private fun assertInvalid(raw: String, message: String) {
        try {
            decodeProviderKeys(raw)
            fail("Invalid marked storage must throw")
        } catch (failure: IllegalArgumentException) {
            assertEquals(message, failure.message)
            assertFalse(failure.toString().contains("synthetic-secret-marker"))
            assertNull(failure.cause)
        }
    }
}
