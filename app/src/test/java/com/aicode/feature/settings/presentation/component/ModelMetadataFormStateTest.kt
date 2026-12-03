package com.aicode.feature.settings.presentation.component

import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelMetadataFormStateTest {
    private fun meta(id: String = "sample", window: Int = 7000) = ModelMetadata(
        id = id, providerId = "catalog-provider", displayName = "Friendly model", contextTokens = window,
        supportsTools = true, supportsCustomTemperature = true, modelType = ModelMetadata.ModelType.EMBEDDING,
        source = ModelMetadata.Source.MODELS_DEV, reasoningBudgetMin = 100, reasoningBudgetMax = 2000,
        reasoningDefaultLevel = "medium", supportsReasoning = true, reasoningLevels = listOf("low", "high"),
        inputCostUsdPerM = 1.5
    )
    private fun form(initial: ModelMetadata? = null) = ModelMetadataFormState("provider-a", ProviderType.OPENAI, initial)

    @Test
    fun newNameWaitsForDebounceAndActualResolutionBeforeItCanSave() = runTest {
        val form = form()
        form.rename(" sample ")
        assertFalse(form.metadataReady)
        val result = CompletableDeferred<ModelMetadata>()
        var calls = 0
        val job = launch { form.resolveDefault(false) { calls++; result.await() } }
        advanceTimeBy(299)
        runCurrent()
        assertEquals(0, calls)
        assertFalse(form.metadataReady)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, calls)
        assertFalse(form.metadataReady)
        var writes = 0
        form.save({ _, metadata -> writes++; metadata }) { _, _ -> fail("Must not save a placeholder") }
        assertEquals(0, writes)
        result.complete(meta())
        job.join()
        assertTrue(form.metadataReady)
        assertEquals("7000", form.fields.contextTokens)
        assertEquals(meta(), form.metadata())
    }

    @Test
    fun existingModelIsProtectedAndManualEditDuringDebounceAvoidsEvenReadingCatalog() = runTest {
        val existing = form(meta())
        existing.rename("renamed")
        existing.resolveDefault(false) { fail("Existing metadata must stay protected"); meta() }
        assertEquals(meta().copy(id = "renamed"), existing.metadata())
        val fresh = form()
        fresh.rename("sample")
        val job = launch { fresh.resolveDefault(false) { fail("Debounced request was invalidated"); meta() } }
        runCurrent()
        fresh.edit { copy(contextTokens = "321") }
        advanceTimeBy(300)
        job.join()
        assertEquals("321", fresh.fields.contextTokens)
        assertTrue(fresh.metadataReady)
    }

    @Test
    fun everyManualCapabilityWindowPriceAndReasoningEditRejectsNonCooperatingLateResult() = runTest {
        val edits: List<ModelMetadataFormFields.() -> ModelMetadataFormFields> = listOf(
            { copy(supportsVision = true) }, { copy(supportsImageOutput = true) },
            { copy(supportsTools = true) }, { copy(supportsReasoning = true) },
            { copy(reasoningCanDisable = true) }, { copy(reasoningLevels = setOf("max")) },
            { copy(contextTokens = "123") }, { copy(inputTokens = "124") }, { copy(outputTokens = "125") },
            { copy(inputPrice = "2") }, { copy(outputPrice = "3") },
            { copy(cacheReadPrice = "4") }, { copy(cacheWritePrice = "5") }
        )
        for (edit in edits) {
            val form = form()
            form.rename("sample")
            val release = CompletableDeferred<ModelMetadata>()
            val job = launch { withContext(NonCancellable) { form.resolveDefault(false) { release.await() } } }
            advanceTimeBy(300)
            runCurrent()
            job.cancel()
            form.edit(edit)
            val manual = form.fields
            release.complete(meta())
            job.join()
            assertEquals(manual, form.fields)
            assertTrue(form.metadataReady)
        }
    }

    @Test
    fun nameAbaCannotApplyTheFirstAResult() = runTest {
        val form = form()
        form.rename("a")
        val first = CompletableDeferred<ModelMetadata>()
        val old = launch { form.resolveDefault(false) { first.await() } }
        advanceTimeBy(300)
        runCurrent()
        form.rename("b")
        form.rename("a")
        val latest = launch { form.resolveDefault(false) { meta("a", 9000) } }
        advanceTimeBy(300)
        latest.join()
        first.complete(meta("a", 1000))
        old.join()
        assertEquals("9000", form.fields.contextTokens)
    }

    @Test
    fun continuousResetsApplyOnlyLatestAndResetThenEditRejectsLateResult() = runTest {
        val form = form(meta())
        val first = CompletableDeferred<ModelMetadata>()
        val second = CompletableDeferred<ModelMetadata>()
        val old = launch { form.resolveDefault(true) { first.await() } }
        runCurrent()
        val latest = launch { form.resolveDefault(true) { second.await() } }
        runCurrent()
        assertFalse(form.metadataReady)
        second.complete(meta(window = 9000))
        latest.join()
        first.complete(meta(window = 1000))
        old.join()
        assertEquals("9000", form.fields.contextTokens)
        val pending = CompletableDeferred<ModelMetadata>()
        val reset = launch { form.resolveDefault(true) { pending.await() } }
        runCurrent()
        form.edit { copy(inputPrice = "17") }
        pending.complete(meta(window = 10))
        reset.join()
        assertEquals("17", form.fields.inputPrice)
        assertEquals("9000", form.fields.contextTokens)
        assertTrue(form.metadataReady)
    }

    @Test
    fun resetThenRenameKeepsExistingFieldsAndDoesNotLeaveSavePermanentlyDisabled() = runTest {
        val form = form(meta().copy(displayName = "sample"))
        val pending = CompletableDeferred<ModelMetadata>()
        val reset = launch { form.resolveDefault(true) { pending.await() } }
        runCurrent()
        assertFalse(form.metadataReady)
        form.rename("new-name")
        assertTrue(form.metadataReady)
        form.resolveDefault(false) { fail("Manual existing draft must stay protected"); meta() }
        pending.complete(meta(window = 10))
        reset.join()
        assertEquals("7000", form.fields.contextTokens)
        assertEquals("new-name", form.metadata().displayName)
    }

    @Test
    fun closedFormAndReopenedDifferentProviderTypeRejectOldResults() = runTest {
        val old = form(meta())
        val pending = CompletableDeferred<ModelMetadata>()
        val request = launch { withContext(NonCancellable) { old.resolveDefault(true) { pending.await() } } }
        runCurrent()
        val before = old.fields
        old.close()
        request.cancel()
        val reopened = ModelMetadataFormState("provider-b", ProviderType.GEMINI, meta(window = 8000))
        pending.complete(meta(window = 10))
        request.join()
        assertEquals(before, old.fields)
        assertEquals("8000", reopened.fields.contextTokens)
    }

    @Test
    fun resolutionFailureKeepsFieldsAndCancellationIsRethrown() = runTest {
        val form = form(meta())
        val before = form.fields
        form.resolveDefault(true) { throw IOException("fixture read failed") }
        assertEquals(before, form.fields)
        assertEquals(ModelMetadataFormState.Error.RESOLVE, form.error)
        try {
            form.resolveDefault(true) { throw CancellationException("fixture cancelled") }
            fail("Cancellation must escape")
        } catch (_: CancellationException) {
        }
        assertEquals(before, form.fields)
        assertNull(form.error)
    }

    @Test
    fun savePreservesHiddenMetadataAndResetReplacesTheWholeBase() = runTest {
        val form = form(meta())
        form.edit { copy(inputPrice = "8") }
        assertEquals(meta().copy(inputCostUsdPerM = 8.0), form.metadata())
        val auto = ModelMetadata(id = "sample", providerId = "other-catalog", contextTokens = 9000,
            source = ModelMetadata.Source.INFERRED)
        form.resolveDefault(true) { auto }
        assertEquals(auto, form.metadata())
        var saved: ModelMetadata? = null
        form.save({ _, value -> value }) { _, value -> saved = value }
        assertEquals(auto, saved)
        assertEquals(auto, form(saved).metadata())
    }

    @Test
    fun reasoningSaveSortsKnownValuesAndRoundTripsUnknownStringsWithHiddenMetadata() = runTest {
        val initial = meta().copy(
            supportsReasoning = false,
            reasoningLevels = listOf("max", "future effort", "none", "high", "default", "low", "high", "HIGH", " future "),
            reasoningDefaultLevel = "custom-default"
        )
        val form = form(initial)
        assertEquals(initial.copy(reasoningLevels = listOf(
            "none", "low", "high", "max", "future effort", "default", "HIGH", " future "
        )), form.metadata())
        form.edit { copy(reasoningLevels = reasoningLevels + "minimal", inputPrice = "8") }
        val expected = initial.copy(
            inputCostUsdPerM = 8.0,
            reasoningLevels = listOf("none", "minimal", "low", "high", "max", "future effort", "default", "HIGH", " future ")
        )
        var stored: ModelMetadata? = null
        form.save({ _, metadata -> stored = metadata; metadata }) { _, saved -> assertEquals(expected, saved) }
        assertEquals(expected, stored)
        assertEquals(expected, form(stored).metadata())
    }

    @Test
    fun reasoningSaveUsesEnumOrderAfterRemovingAndReaddingLevels() {
        val form = form(meta())
        form.edit { copy(reasoningLevels = reasoningLevels - "low") }
        form.edit { copy(reasoningLevels = reasoningLevels + "max") }
        form.edit { copy(reasoningLevels = reasoningLevels + "low") }
        form.edit { copy(reasoningLevels = reasoningLevels + "minimal") }
        assertEquals(listOf("minimal", "low", "high", "max"), form.metadata().reasoningLevels)
        form.edit { copy(reasoningLevels = emptySet()) }
        assertNull(form.metadata().reasoningLevels)
        assertTrue(form.metadata().supportsReasoning)
        assertEquals(meta().reasoningDefaultLevel, form.metadata().reasoningDefaultLevel)
    }

    @Test
    fun saveCancellationEscapesAndSuccessfulCallbackErrorsAreNotSwallowed() = runTest {
        val form = form(meta())
        try {
            form.save({ _, _ -> throw CancellationException("fixture cancelled save") }) { _, _ -> fail("Cancelled save cannot close form") }
            fail("Save cancellation must escape")
        } catch (_: CancellationException) {
        }
        assertFalse(form.saving)
        assertNull(form.error)
        assertEquals(meta(), form.metadata())
        try {
            form.save({ _, value -> value }) { _, _ -> throw IllegalStateException("fixture callback failed") }
            fail("An application callback error must not be swallowed as a persistence failure")
        } catch (expected: IllegalStateException) {
            assertEquals("fixture callback failed", expected.message)
        }
        assertNull(form.error)
    }

    @Test
    fun failedSaveRetainsDraftAndSuccessReturnsActualStoredValueWhileClosedSaveHasNoUiCallback() = runTest {
        val form = form(meta())
        form.save({ _, _ -> throw IOException("fixture write failed") }) { _, _ -> fail("Failure cannot close form") }
        assertEquals(ModelMetadataFormState.Error.SAVE, form.error)
        assertFalse(form.saving)
        assertEquals(meta(), form.metadata())
        val actual = meta(window = 8000)
        var readback: ModelMetadata? = null
        form.save({ _, _ -> actual }) { _, value -> readback = value }
        assertEquals(actual, readback)
        val closed = form(meta())
        val release = CompletableDeferred<ModelMetadata>()
        val job = launch { closed.save({ _, _ -> release.await() }) { _, _ -> fail("Disposed form cannot publish UI") } }
        runCurrent()
        closed.close()
        release.complete(actual)
        job.join()
    }
}
