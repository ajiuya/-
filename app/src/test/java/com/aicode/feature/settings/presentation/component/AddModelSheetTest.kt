package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h1000dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class AddModelSheetTest {
    @Test(timeout = 90_000)
    fun newNameWaitsForDebouncedMetadataBeforeSaving(): Unit = render {
        openNew()
        assertSaveEnabled(false)
        setField(R.string.provider_model_name, "  pasted-model  ")
        assertSaveEnabled(false)
        assertTrue(writes.isEmpty())
        assertTrue(resolutions.isEmpty())

        advanceBy(299)
        assertTrue(resolutions.isEmpty())
        assertSaveEnabled(false)
        advanceBy(1)
        assertEquals(listOf("pasted-model"), resolutions.map { it.model })
        assertSaveEnabled(false)
        assertField(R.string.provider_model_context_total, "")
        assertTrue(writes.isEmpty())

        val automatic = catalog("pasted-model")
        resolutions.single().reply.complete(automatic)
        sync()
        assertMetadataFields(automatic)
        assertSaveEnabled(true)
        clickSave()
        assertEquals(1, writes.size)
        assertEquals("pasted-model", writes.single().model)
        assertEquals(automatic, writes.single().metadata)
        writes.single().reply.complete(automatic)
        awaitClosed()
        assertEquals(listOf("pasted-model" to automatic), saved)
        assertEquals(0, dismissals)
    }

    @Config(qualifiers = "en-rUS-w800dp-h1000dp")
    @Test(timeout = 90_000)
    fun thinkingRowsStayVisibleWhenDisabledAndLevelChangesEnableReasoning(): Unit = render {
        openNew()
        assertSwitch(R.string.provider_model_capability_reasoning, false)
        assertReasoningRowsInEnumOrder()
        setField(R.string.provider_model_name, "reasoning-model")
        clickReasoningLevel(R.string.chat_reasoning_effort_max, "max")
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        clickReasoningLevel(R.string.chat_reasoning_effort_max, "max")
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        clickSwitch(R.string.provider_model_capability_reasoning)
        assertSwitch(R.string.provider_model_capability_reasoning, false)
        assertReasoningRowsInEnumOrder()
        clickReasoningLevel(R.string.chat_reasoning_effort_high, "high")
        clickReasoningLevel(R.string.chat_reasoning_effort_low, "low")
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        advanceBy(600)
        assertTrue(resolutions.isEmpty())
        assertSaveEnabled(true)
        clickSave()
        val expected = ModelMetadata(id = "reasoning-model", contextTokens = 0,
            supportsReasoning = true, reasoningLevels = listOf("low", "high"))
        assertEquals(expected, writes.single().metadata)
        writes.single().reply.complete(expected)
        awaitClosed()
        assertEquals(listOf("reasoning-model" to expected), saved)
    }

    @Test(timeout = 90_000)
    fun canDisableEnablesReasoningAndEditsRejectPendingAutomaticMetadata(): Unit = render {
        openNew()
        setField(R.string.provider_model_name, "toggle-model")
        advanceBy(300)
        val pending = resolutions.single()
        assertSwitch(R.string.provider_model_capability_reasoning, false)
        clickSwitch(R.string.provider_model_reasoning_can_disable)
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        clickSwitch(R.string.provider_model_reasoning_can_disable)
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        clickSwitch(R.string.provider_model_capability_reasoning)
        clickSwitch(R.string.provider_model_reasoning_can_disable)
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        assertSwitch(R.string.provider_model_reasoning_can_disable, true)
        pending.reply.complete(catalog("toggle-model"))
        sync()
        assertTrue(pending.returned)
        assertField(R.string.provider_model_context_total, "")
        assertSwitch(R.string.provider_model_cap_vision, false)
        assertSaveEnabled(true)
        clickSave()
        val expected = ModelMetadata(id = "toggle-model", contextTokens = 0,
            supportsReasoning = true, reasoningCanDisable = true)
        assertEquals(expected, writes.single().metadata)
        writes.single().reply.complete(expected)
        awaitClosed()
    }

    @Test(timeout = 90_000)
    fun reasoningEditsDuringResetKeepUnknownValuesAndRejectLateDefaults(): Unit = render {
        val initial = custom("custom-reasoning").copy(
            supportsReasoning = false, reasoningCanDisable = false,
            reasoningLevels = listOf("max", "vendor:custom", "default", "high", "low", "high", "none"),
            reasoningDefaultLevel = "vendor-default"
        )
        openEdit(initial.id)
        finishInitial(initial)
        assertReasoningRowsInEnumOrder()
        assertSwitch(R.string.provider_model_capability_reasoning, false)
        clickReset()
        val pending = resolutions.single()
        assertSaveEnabled(false)
        clickReasoningLevel(R.string.chat_reasoning_effort_high, "high")
        assertSwitch(R.string.provider_model_capability_reasoning, false)
        clickReasoningLevel(R.string.chat_reasoning_effort_minimal, "minimal")
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        setField(R.string.provider_model_name, "renamed-reasoning")
        assertSaveEnabled(true)
        pending.reply.complete(catalog(initial.id))
        sync()
        assertTrue(pending.returned)
        assertField(R.string.provider_model_context_total, initial.contextTokens.toString())
        assertField(R.string.provider_model_price_input, initial.inputCostUsdPerM.toString())
        assertSwitch(R.string.provider_model_reasoning_can_disable, false)
        clickSave()
        val expected = initial.copy(id = "renamed-reasoning", supportsReasoning = true,
            reasoningLevels = listOf("none", "minimal", "low", "max", "vendor:custom", "default"))
        assertEquals(expected, writes.single().metadata)
        writes.single().reply.complete(expected)
        awaitClosed()
        openEdit(expected.id)
        finishInitial(expected)
        assertMetadataFields(expected)
        clickSave()
        assertEquals(expected, writes.last().metadata)
        writes.last().reply.complete(expected)
        awaitClosed()
    }

    @Test(timeout = 90_000)
    fun resetRestoresDisabledReasoningAndCancellationDiscardsFurtherSelection(): Unit = render {
        val persisted = custom("reset-reasoning")
        openEdit(persisted.id)
        finishInitial(persisted)
        clickReasoningLevel(R.string.chat_reasoning_effort_minimal, "minimal")
        clickReset()
        val defaults = catalog(persisted.id).copy(
            supportsReasoning = false, reasoningCanDisable = false, reasoningLevels = null
        )
        resolutions.single().reply.complete(defaults)
        sync()
        assertMetadataFields(defaults)
        assertSwitch(R.string.provider_model_reasoning_can_disable, false)
        assertReasoningRowsInEnumOrder()
        clickSave()
        assertEquals(defaults, writes.single().metadata)
        writes.single().reply.complete(defaults)
        awaitClosed()
        openEdit(defaults.id)
        finishInitial(defaults)
        clickReasoningLevel(R.string.chat_reasoning_effort_max, "max")
        clickSwitch(R.string.provider_model_reasoning_can_disable)
        assertSwitch(R.string.provider_model_capability_reasoning, true)
        cancelWithBack()
        awaitClosed()
        assertEquals(1, writes.size)
        assertEquals(listOf(defaults.id to defaults), saved)
        openEdit(defaults.id)
        finishInitial(defaults)
        assertMetadataFields(defaults)
        clickSave()
        assertEquals(defaults, writes.last().metadata)
        writes.last().reply.complete(defaults)
        awaitClosed()
    }

    @Test(timeout = 90_000)
    fun manualPriceEditTakesOverFromPendingAutomaticMetadata(): Unit = render {
        openNew()
        setField(R.string.provider_model_name, "manual-model")
        advanceBy(300)
        val pending = resolutions.single()
        setField(R.string.provider_model_price_input, "9.5")
        assertSaveEnabled(true)
        pending.reply.complete(catalog("manual-model"))
        sync()
        assertTrue(pending.returned)
        assertField(R.string.provider_model_price_input, "9.5")
        assertField(R.string.provider_model_context_total, "")
        assertSwitch(R.string.provider_model_cap_vision, false)
        assertSwitch(R.string.provider_model_capability_tools, false)
        clickSave()
        val expected = ModelMetadata(id = "manual-model", contextTokens = 0, inputCostUsdPerM = 9.5)
        assertEquals(expected, writes.single().metadata)
        writes.single().reply.complete(expected)
        awaitClosed()
        assertEquals(listOf("manual-model" to expected), saved)
    }

    @Test(timeout = 90_000)
    fun renamedModelRejectsLateAbaResults(): Unit = render {
        openNew()
        setField(R.string.provider_model_name, "model-a")
        advanceBy(300)
        val firstA = resolutions.single()
        setField(R.string.provider_model_name, "model-b")
        advanceBy(300)
        val b = resolutions.last()
        setField(R.string.provider_model_name, "model-a")
        advanceBy(300)
        val latestA = resolutions.last()
        assertEquals(listOf("model-a", "model-b", "model-a"), resolutions.map { it.model })
        assertSaveEnabled(false)

        val latest = catalog("model-a").copy(contextTokens = 96_000, inputCostUsdPerM = 7.25)
        latestA.reply.complete(latest)
        sync()
        assertMetadataFields(latest)
        firstA.reply.complete(catalog("model-a").copy(contextTokens = 12_000))
        b.reply.complete(catalog("model-b").copy(contextTokens = 24_000))
        sync()
        assertTrue(firstA.returned)
        assertTrue(b.returned)
        assertMetadataFields(latest)
        assertSaveEnabled(true)
        clickSave()
        assertEquals(latest, writes.single().metadata)
        writes.single().reply.complete(latest)
        awaitClosed()
    }

    @Test(timeout = 90_000)
    fun consecutiveResetClicksKeepOnlyTheLatestResult(): Unit = render {
        val custom = custom("existing-model")
        openEdit(custom.id)
        finishInitial(custom)
        clickReset()
        clickReset()
        assertEquals(2, resolutions.size)
        assertSaveEnabled(false)
        val first = resolutions.first()
        val latest = catalog(custom.id).copy(contextTokens = 128_000, inputCostUsdPerM = 4.5)
        resolutions.last().reply.complete(latest)
        sync()
        assertMetadataFields(latest)
        first.reply.complete(catalog(custom.id).copy(contextTokens = 16_000))
        sync()
        assertTrue(first.returned)
        assertMetadataFields(latest)
        assertSaveEnabled(true)
        assertTrue(writes.isEmpty())
    }

    @Test(timeout = 90_000)
    fun editWaitsForInitialMetadataAndSavesRealFieldChanges(): Unit = render {
        val initial = custom("existing-model")
        openEdit(initial.id, existingModels = listOf(initial.id))
        assertInitialLoading()
        advanceBy(600)
        assertTrue(resolutions.isEmpty())
        assertTrue(writes.isEmpty())
        finishInitial(initial)
        assertMetadataFields(initial)
        assertSaveEnabled(true)
        advanceBy(600)
        assertTrue(resolutions.isEmpty())

        setField(R.string.provider_model_context_total, "45000")
        setField(R.string.provider_model_context_input, "33000")
        setField(R.string.provider_model_context_output, "6000")
        setField(R.string.provider_model_price_input, "2.75")
        setField(R.string.provider_model_price_output, "8.5")
        setField(R.string.provider_model_price_cache_read, "0.25")
        setField(R.string.provider_model_price_cache_write, "3.25")
        clickSwitch(R.string.provider_model_cap_vision)
        clickSwitch(R.string.provider_model_cap_image_output)
        clickSwitch(R.string.provider_model_capability_tools)
        clickSwitch(R.string.provider_model_capability_reasoning)
        assertSwitch(R.string.provider_model_capability_reasoning, false)
        clickSwitch(R.string.provider_model_capability_reasoning)
        clickSwitch(R.string.provider_model_reasoning_can_disable)
        clickReasoningLevel(R.string.chat_reasoning_effort_high, "high")
        clickReasoningLevel(R.string.chat_reasoning_effort_max, "max")
        setField(R.string.provider_model_name, "renamed-custom")
        advanceBy(600)
        assertTrue(resolutions.isEmpty())
        assertSaveEnabled(true)
        val expected = initial.copy(
            id = "renamed-custom",
            contextTokens = 45_000,
            inputTokens = 33_000,
            outputTokens = 6_000,
            inputCostUsdPerM = 2.75,
            outputCostUsdPerM = 8.5,
            cacheReadCostUsdPerM = 0.25,
            cacheWriteCostUsdPerM = 3.25,
            supportsVision = !initial.supportsVision,
            supportsImageOutput = !initial.supportsImageOutput,
            supportsTools = !initial.supportsTools,
            reasoningCanDisable = !initial.reasoningCanDisable,
            reasoningLevels = listOf("low", "max")
        )
        clickSave()
        assertEquals("renamed-custom", writes.single().model)
        assertEquals(expected, writes.single().metadata)
        writes.single().reply.complete(expected)
        awaitClosed()
        assertEquals(listOf("renamed-custom" to expected), saved)
    }

    @Test(timeout = 90_000)
    fun initialLoadFailureRetriesWithoutOfferingAnEmptyForm(): Unit = render {
        openEdit("retry-model")
        assertInitialLoading()
        initialLoads.single().reply.completeExceptionally(IllegalStateException("fixture initial read failure"))
        sync()
        assertTrue(hasText(R.string.provider_model_metadata_resolve_failed))
        assertFalse(hasText(R.string.provider_model_metadata_loading))
        assertNoEditableForm()
        assertTrue(resolutions.isEmpty())
        clickText(R.string.common_retry)
        assertEquals(2, initialLoads.size)
        assertInitialLoading()
        val metadata = custom("retry-model")
        finishInitial(metadata)
        assertMetadataFields(metadata)
        assertSaveEnabled(true)
        assertTrue(writes.isEmpty())
        assertTrue(resolutions.isEmpty())
    }

    @Test(timeout = 90_000)
    fun dismissingInitialLoadAndReopeningAnotherProviderRejectsOldResult(): Unit = render {
        openEdit("shared-model")
        val old = initialLoads.single()
        assertInitialLoading()
        cancelWithBack()
        awaitClosed()
        assertEquals(1, dismissals)
        openEdit("shared-model", providerId = "provider-b", type = ProviderType.ANTHROPIC)
        val current = initialLoads.last()
        assertEquals("provider-b", current.providerId)
        assertEquals(ProviderType.ANTHROPIC, current.type)
        assertInitialLoading()
        old.reply.complete(custom("shared-model").copy(contextTokens = 11_000))
        sync()
        assertTrue(old.returned)
        assertInitialLoading()
        val expected = custom("shared-model").copy(contextTokens = 77_000, inputCostUsdPerM = 6.75)
        current.reply.complete(expected)
        sync()
        assertMetadataFields(expected)
        assertSaveEnabled(true)
        assertTrue(resolutions.isEmpty())
        assertTrue(writes.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test(timeout = 90_000)
    fun resettingAnExistingModelThenCancellingKeepsPersistedMetadata(): Unit = render {
        val persisted = custom("custom-model")
        openEdit(persisted.id)
        finishInitial(persisted)
        clickReset()
        assertEquals(1, resolutions.size)
        val defaults = catalog(persisted.id)
        resolutions.single().reply.complete(defaults)
        sync()
        assertMetadataFields(defaults)
        assertTrue(hasText(R.string.provider_model_restore_metadata_hint))
        assertTrue(writes.isEmpty())
        cancelWithBack()
        awaitClosed()
        assertTrue(writes.isEmpty())
        assertTrue(saved.isEmpty())
        openEdit(persisted.id)
        assertInitialLoading()
        finishInitial(persisted)
        assertMetadataFields(persisted)
        assertEquals(1, resolutions.size)
        assertTrue(writes.isEmpty())
    }

    @Test(timeout = 90_000)
    fun savingAfterResetLocksControlsAndRetriesWithoutLosingTheDraft(): Unit = render {
        val persisted = custom("save-model")
        openEdit(persisted.id)
        finishInitial(persisted)
        clickReset()
        val defaults = catalog(persisted.id)
        resolutions.single().reply.complete(defaults)
        sync()
        val submit = requireNotNull(saveButton().config.getOrNull(SemanticsActions.OnClick)?.action)
        assertTrue(submit.invoke())
        assertTrue(submit.invoke())
        sync()
        assertEquals(1, writes.size)
        assertEquals(defaults, writes.single().metadata)
        assertSavingLocksControls()
        cancelWithBack()
        assertTrue(isOpen())
        assertEquals(0, dismissals)
        assertEquals(1, resolutions.size)
        assertEquals(1, writes.size)

        writes.single().reply.completeExceptionally(IllegalStateException("fixture save failure"))
        sync()
        assertTrue(hasText(R.string.provider_model_metadata_save_failed))
        assertMetadataFields(defaults)
        assertSaveEnabled(true)
        assertTrue(saved.isEmpty())
        clickSave()
        assertEquals(2, writes.size)
        assertEquals(listOf(defaults, defaults), writes.map { it.metadata })
        val normalized = defaults.copy(providerId = "persisted-provider")
        writes.last().reply.complete(normalized)
        awaitClosed()
        assertEquals(listOf(persisted.id to normalized), saved)
        assertEquals(0, dismissals)
    }

    @Test(timeout = 90_000)
    fun renamingAfterPendingResetKeepsTheManualDraftSaveable(): Unit = render {
        val persisted = custom("old-name")
        openEdit(persisted.id)
        finishInitial(persisted)
        setField(R.string.provider_model_price_input, "14.5")
        clickReset()
        val pending = resolutions.single()
        assertSaveEnabled(false)
        setField(R.string.provider_model_name, "new-name")
        assertSaveEnabled(true)
        pending.reply.complete(catalog(persisted.id))
        sync()
        assertTrue(pending.returned)
        assertField(R.string.provider_model_name, "new-name")
        assertField(R.string.provider_model_price_input, "14.5")
        assertField(R.string.provider_model_context_total, persisted.contextTokens.toString())
        assertSaveEnabled(true)
        clickSave()
        val expected = persisted.copy(id = "new-name", inputCostUsdPerM = 14.5)
        assertEquals(expected, writes.single().metadata)
        writes.single().reply.complete(expected)
        awaitClosed()
    }

    @Test(timeout = 90_000)
    fun blankDuplicateAndInvalidWindowsDisableSave(): Unit = render {
        openNew(existingModels = listOf("already-added"))
        setField(R.string.provider_model_context_total, "32000")
        assertSaveEnabled(false)
        setField(R.string.provider_model_name, "   ")
        assertSaveEnabled(false)
        setField(R.string.provider_model_name, " already-added ")
        assertSaveEnabled(false)
        assertTrue(hasText(R.string.provider_model_already_added))
        setField(R.string.provider_model_name, "valid-model")
        assertSaveEnabled(true)
        for (resource in windowResources) {
            for (invalid in listOf("0", "-1", "2147483648", "not-a-number")) {
                setField(resource, invalid)
                assertSaveEnabled(false)
                assertTrue(hasText(R.string.provider_model_window_invalid))
                assertTrue("Invalid windows must not write metadata", writes.isEmpty())
            }
            setField(resource, "2147483647")
            assertSaveEnabled(true)
            setField(resource, "")
            assertSaveEnabled(true)
        }
        advanceBy(600)
        assertTrue(resolutions.isEmpty())
        assertTrue(writes.isEmpty())
    }

    @Test(timeout = 90_000)
    fun automaticResolutionFailureKeepsTheDraftAndResetRetriesImmediately(): Unit = render {
        openNew()
        setField(R.string.provider_model_name, "unresolved-model")
        advanceBy(300)
        resolutions.single().reply.completeExceptionally(IllegalStateException("fixture resolver failure"))
        sync()
        assertTrue(hasText(R.string.provider_model_metadata_resolve_failed))
        assertField(R.string.provider_model_name, "unresolved-model")
        assertSaveEnabled(false)
        assertTrue(writes.isEmpty())
        clickReset()
        assertEquals(2, resolutions.size)
        assertFalse(hasText(R.string.provider_model_metadata_resolve_failed))
        assertSaveEnabled(false)
        val expected = catalog("unresolved-model")
        resolutions.last().reply.complete(expected)
        sync()
        assertMetadataFields(expected)
        assertSaveEnabled(true)
    }

    @Config(qualifiers = "w400dp-h900dp")
    @Test(timeout = 90_000)
    fun compactSheetUsesItsModalRootAndCanDismissPendingResolution(): Unit = render(width = 400, height = 900) {
        openNew()
        pump(32)
        assertModalRoot()
        assertTrue(panelNodes().any { it.config.getOrNull(SemanticsActions.Dismiss)?.action != null })
        setField(R.string.provider_model_name, "phone-model")
        advanceBy(300)
        val pending = resolutions.single()
        assertSaveEnabled(false)
        val save = saveButton().boundsInRoot
        val root = requireNotNull(panelRoot())
        assertTrue("Save must be laid out in the phone modal", save.width > 0f && save.height > 0f)
        assertTrue("Save must remain within the phone modal", save.top >= 0f && save.bottom <= root.view.height)
        val dismiss = panelNodes().firstNotNullOf { it.config.getOrNull(SemanticsActions.Dismiss)?.action }
        assertTrue(dismiss.invoke())
        awaitClosed()
        openNew(providerId = "provider-b", type = ProviderType.GEMINI)
        pending.reply.complete(catalog("phone-model"))
        sync()
        assertTrue(pending.returned)
        assertEquals(1, dismissals)
        assertTrue(writes.isEmpty())
        assertTrue(saved.isEmpty())
        assertField(R.string.provider_model_name, "")
        assertField(R.string.provider_model_context_total, "")
        assertSaveEnabled(false)
    }

    private data class Sheet(
        val providerId: String = "provider-a",
        val type: ProviderType = ProviderType.OPENAI,
        val editingModel: String? = null,
        val existingModels: List<String> = emptyList()
    )

    private class ReadCall(val providerId: String, val type: ProviderType, val model: String) {
        val reply = CompletableDeferred<ModelMetadata>()
        var returned = false
            private set

        suspend fun await(): ModelMetadata = withContext(NonCancellable) {
            reply.await().also { returned = true }
        }
    }

    private class WriteCall(val model: String, val metadata: ModelMetadata) {
        val reply = CompletableDeferred<ModelMetadata>()

        suspend fun await(): ModelMetadata = withContext(NonCancellable) { reply.await() }
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        private val step: (Long) -> Unit
    ) {
        private var sheet by mutableStateOf<Sheet?>(null)
        val initialLoads = mutableListOf<ReadCall>()
        val resolutions = mutableListOf<ReadCall>()
        val writes = mutableListOf<WriteCall>()
        val saved = mutableListOf<Pair<String, ModelMetadata>>()
        var dismissals = 0
            private set

        @Composable
        fun Content() {
            sheet?.let { current ->
                AddModelSheet(
                    providerId = current.providerId,
                    type = current.type,
                    existingModels = current.existingModels,
                    title = label(if (current.editingModel == null) R.string.provider_add_model else R.string.provider_edit_model),
                    confirmLabel = label(R.string.common_save),
                    editingModel = current.editingModel,
                    loadInitial = { model ->
                        ReadCall(current.providerId, current.type, model).also { initialLoads += it }.await()
                    },
                    resolveDefault = { model ->
                        ReadCall(current.providerId, current.type, model).also { resolutions += it }.await()
                    },
                    onSave = { model, metadata ->
                        WriteCall(model, metadata).also { writes += it }.await()
                    },
                    onSaved = { model, metadata ->
                        saved += model to metadata
                        sheet = null
                    },
                    onDismiss = {
                        dismissals++
                        sheet = null
                    }
                )
            }
        }

        fun label(resource: Int, vararg args: Any): String = activity.getString(resource, *args)

        fun sync() = repeat(3) { step(0) }

        fun pump(count: Int) = repeat(count) { step(16) }

        fun advanceBy(millis: Long) {
            step(millis)
            sync()
        }

        fun openNew(
            providerId: String = "provider-a",
            type: ProviderType = ProviderType.OPENAI,
            existingModels: List<String> = emptyList()
        ) = open(Sheet(providerId, type, existingModels = existingModels))

        fun openEdit(
            model: String,
            providerId: String = "provider-a",
            type: ProviderType = ProviderType.OPENAI,
            existingModels: List<String> = emptyList()
        ) = open(Sheet(providerId, type, model, existingModels))

        private fun open(value: Sheet) {
            sheet = value
            sync()
            await("Model modal opening") {
                panelRoot()?.let { root ->
                    val expected = if (value.editingModel == null) R.string.provider_model_name
                    else R.string.provider_model_metadata_loading
                    nodes(root).any { containsText(it, label(expected)) }
                } == true
            }
            assertModalRoot()
        }

        fun finishInitial(metadata: ModelMetadata) {
            assertEquals(metadata.id, initialLoads.last().model)
            assertTrue(initialLoads.last().reply.complete(metadata))
            sync()
            await("Loaded editable model form") { hasText(R.string.provider_model_name) }
        }

        private fun panelRoots(): List<ViewRootForTest> = modalRoots(view).filter { root ->
            if (!root.view.isAttachedToWindow) return@filter false
            val content = nodes(root)
            fun contains(resource: Int): Boolean = content.any { containsText(it, label(resource)) }
            (contains(R.string.provider_model_name) && contains(R.string.common_save)) ||
                contains(R.string.provider_model_metadata_loading) ||
                (contains(R.string.provider_model_metadata_resolve_failed) && contains(R.string.common_retry))
        }

        fun panelRoot(): ViewRootForTest? = panelRoots().singleOrNull()

        fun panelNodes(): List<SemanticsNode> = panelRoot()?.let(::nodes).orEmpty()

        fun hasText(resource: Int): Boolean = panelNodes().any { containsText(it, label(resource)) }

        private fun textNode(resource: Int): SemanticsNode = textNode(label(resource))

        private fun textNode(value: String): SemanticsNode = panelNodes().single { containsText(it, value) }

        private fun relatedControl(resource: Int, matches: (SemanticsNode) -> Boolean): SemanticsNode {
            val labelNode = textNode(resource)
            val candidates = panelNodes().filter(matches)
            return requireNotNull(generateSequence(labelNode.layoutInfo) { it.parentInfo }.firstNotNullOfOrNull { ancestor ->
                candidates.singleOrNull { candidate ->
                    generateSequence(candidate.layoutInfo) { it.parentInfo }.any { it === ancestor }
                }
            }) {
                "No unique layout control for ${label(resource)}; label=${labelNode.id}, " +
                    "candidates=${candidates.map { "${it.id}:${it.config}" }}"
            }
        }

        private fun field(resource: Int): SemanticsNode = relatedControl(resource) {
            it.config.contains(SemanticsProperties.EditableText)
        }

        private fun toggle(resource: Int): SemanticsNode = relatedControl(resource) {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Switch
        }

        private fun action(node: SemanticsNode): SemanticsNode = generateSequence(node) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick)?.action != null }

        fun saveButton(): SemanticsNode = action(textNode(R.string.common_save))

        private fun resetButton(): SemanticsNode = action(panelNodes().single {
            label(R.string.provider_model_restore_metadata) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        })

        private fun click(node: SemanticsNode) {
            assertFalse("The UI action must be enabled", node.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
            sync()
        }

        fun clickSave() = click(saveButton())

        fun clickReset() = click(resetButton())

        fun clickText(resource: Int) = click(action(textNode(resource)))

        fun clickSwitch(resource: Int) = click(toggle(resource))

        fun clickReasoningLevel(resource: Int, apiValue: String) =
            click(action(textNode(label(R.string.common_label_with_api, label(resource), apiValue))))

        fun setField(resource: Int, value: String) {
            val input = field(resource)
            assertFalse(input.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(input.config.getOrNull(SemanticsActions.SetText)?.action).invoke(AnnotatedString(value)))
            sync()
            assertField(resource, value)
        }

        fun assertField(resource: Int, expected: String) {
            assertEquals(label(resource), expected, field(resource).config.getOrNull(SemanticsProperties.EditableText)?.text)
        }

        fun assertSwitch(resource: Int, checked: Boolean) {
            assertEquals(label(resource), if (checked) ToggleableState.On else ToggleableState.Off,
                toggle(resource).config.getOrNull(SemanticsProperties.ToggleableState))
        }

        fun assertSaveEnabled(expected: Boolean) {
            assertEquals("Save enabled state", !expected, saveButton().config.contains(SemanticsProperties.Disabled))
        }

        fun assertMetadataFields(metadata: ModelMetadata) {
            assertField(R.string.provider_model_context_total, metadata.contextTokens.toString())
            assertField(R.string.provider_model_context_input, metadata.inputTokens?.toString().orEmpty())
            assertField(R.string.provider_model_context_output, metadata.outputTokens?.toString().orEmpty())
            assertField(R.string.provider_model_price_input, metadata.inputCostUsdPerM?.toString().orEmpty())
            assertField(R.string.provider_model_price_output, metadata.outputCostUsdPerM?.toString().orEmpty())
            assertField(R.string.provider_model_price_cache_read, metadata.cacheReadCostUsdPerM?.toString().orEmpty())
            assertField(R.string.provider_model_price_cache_write, metadata.cacheWriteCostUsdPerM?.toString().orEmpty())
            assertSwitch(R.string.provider_model_cap_vision, metadata.supportsVision)
            assertSwitch(R.string.provider_model_cap_image_output, metadata.supportsImageOutput)
            assertSwitch(R.string.provider_model_capability_tools, metadata.supportsTools)
            assertSwitch(R.string.provider_model_capability_reasoning, metadata.supportsReasoning)
            assertSwitch(R.string.provider_model_reasoning_can_disable, metadata.reasoningCanDisable)
        }

        fun assertReasoningRowsInEnumOrder() {
            assertTrue(hasText(R.string.provider_model_section_reasoning))
            assertTrue(hasText(R.string.provider_model_reasoning_hint))
            val rows = listOf(
                R.string.chat_reasoning_effort_minimal to "minimal",
                R.string.chat_reasoning_effort_low to "low",
                R.string.chat_reasoning_effort_medium to "medium",
                R.string.chat_reasoning_effort_high to "high",
                R.string.chat_reasoning_effort_xhigh to "xhigh",
                R.string.chat_reasoning_effort_max to "max"
            ).map { (resource, apiValue) ->
                textNode(label(R.string.common_label_with_api, label(resource), apiValue))
            }
            rows.zipWithNext().forEach { (lower, higher) ->
                assertTrue("Reasoning rows must follow enum order", lower.positionInRoot.y < higher.positionInRoot.y)
            }
            val none = label(R.string.common_label_with_api, label(R.string.chat_reasoning_effort_none), "none")
            assertFalse(panelNodes().any { containsText(it, none) })
        }

        fun assertNoEditableForm() {
            assertFalse(hasText(R.string.common_save))
            assertFalse(hasText(R.string.provider_model_name))
            assertFalse(panelNodes().any { it.config.contains(SemanticsProperties.EditableText) })
        }

        fun assertInitialLoading() {
            assertTrue(hasText(R.string.provider_model_metadata_loading))
            assertNoEditableForm()
        }

        fun assertSavingLocksControls() {
            (listOf(R.string.provider_model_name) + windowResources + priceResources).forEach { resource ->
                assertTrue(label(resource), field(resource).config.contains(SemanticsProperties.Disabled))
            }
            (capabilityResources + R.string.provider_model_reasoning_can_disable).forEach { resource ->
                assertTrue(label(resource), toggle(resource).config.contains(SemanticsProperties.Disabled))
            }
            assertTrue(resetButton().config.contains(SemanticsProperties.Disabled))
            assertSaveEnabled(false)
            val high = action(textNode(label(R.string.common_label_with_api, label(R.string.chat_reasoning_effort_high), "high")))
            assertTrue(high.config.contains(SemanticsProperties.Disabled))
        }

        fun cancelWithBack() {
            val dialog = ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog
            dialog.onBackPressedDispatcher.onBackPressed()
            sync()
        }

        fun isOpen(): Boolean = panelRoots().isNotEmpty()

        fun assertModalRoot() {
            val modal = requireNotNull(panelRoot()) {
                "A single Compose model modal root must be attached; roots=${rootDiagnostics()}"
            }
            assertTrue("The model modal root must be attached", modal.view.isAttachedToWindow)
            assertNotSame(findRoot(view), modal)
        }

        private fun rootDiagnostics(): String = modalRoots(view).joinToString { root ->
            val texts = nodes(root).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            "${root.view.javaClass.name}(attached=${root.view.isAttachedToWindow}, " +
                "size=${root.view.width}x${root.view.height}, texts=$texts)"
        }

        fun awaitClosed() = await("Model modal dismissal") { !isOpen() }

        private fun await(message: String, condition: () -> Boolean) {
            repeat(64) {
                if (condition()) return
                pump(1)
            }
            fail("$message did not complete within 64 controlled frames; roots=${rootDiagnostics()}; " +
                "modal=${panelNodes().map { it.config }}")
        }

        fun releasePendingIo() {
            (initialLoads + resolutions).forEach { it.reply.complete(ModelMetadata(id = it.model, contextTokens = 0)) }
            writes.forEach { it.reply.complete(it.metadata) }
        }
    }

    private fun render(width: Int = 800, height: Int = 1000, inspect: Ui.() -> Unit): Unit = runTest(timeout = 60.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val looper = shadowOf(Looper.getMainLooper())
        var frame = 0L
        fun layout(target: View) {
            target.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            target.layout(0, 0, target.measuredWidth, target.measuredHeight)
            findRoot(target)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view) { millis ->
            repeat(4) { looper.runOneTask() }
            testScheduler.advanceTimeBy(millis)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout(view)
            windowViews().filter { it !== view.rootView }.forEach(::layout)
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
            Snapshot.sendApplyNotifications()
            modalRoots(view).forEach { it.measureAndLayoutForTest() }
        }
        try {
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    AIEditorTheme(darkTheme = false) { ui.Content() }
                }
            }
            activity.setContentView(view)
            ui.sync()
            ui.inspect()
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            ui.releasePendingIo()
            runCurrent()
            controller.pause().stop().destroy()
        }
    }

    companion object {
        private val windowResources = listOf(R.string.provider_model_context_total, R.string.provider_model_context_input,
            R.string.provider_model_context_output)
        private val priceResources = listOf(R.string.provider_model_price_input, R.string.provider_model_price_output,
            R.string.provider_model_price_cache_read, R.string.provider_model_price_cache_write)
        private val capabilityResources = listOf(R.string.provider_model_cap_vision, R.string.provider_model_cap_image_output,
            R.string.provider_model_capability_tools, R.string.provider_model_capability_reasoning)

        private fun catalog(model: String) = ModelMetadata(
            id = model,
            providerId = "catalog-provider",
            displayName = "Catalog $model",
            contextTokens = 64_000,
            inputTokens = 48_000,
            outputTokens = 8_000,
            supportsTools = true,
            supportsVision = true,
            supportsReasoning = true,
            supportsCustomTemperature = true,
            modelType = ModelMetadata.ModelType.EMBEDDING,
            supportsImageOutput = true,
            source = ModelMetadata.Source.MODELS_DEV,
            reasoningLevels = listOf("low", "high"),
            reasoningCanDisable = true,
            reasoningBudgetMin = 128,
            reasoningBudgetMax = 4_096,
            reasoningDefaultLevel = "high",
            inputCostUsdPerM = 1.25,
            outputCostUsdPerM = 5.0,
            cacheReadCostUsdPerM = 0.125,
            cacheWriteCostUsdPerM = 2.0
        )

        private fun custom(model: String) = catalog(model).copy(
            providerId = "custom-provider",
            displayName = "Custom $model",
            contextTokens = 32_000,
            inputTokens = 24_000,
            outputTokens = 4_000,
            supportsTools = false,
            supportsVision = false,
            supportsImageOutput = false,
            inputCostUsdPerM = 12.5,
            outputCostUsdPerM = 25.0,
            cacheReadCostUsdPerM = 1.5,
            cacheWriteCostUsdPerM = 15.0
        )

        private fun containsText(node: SemanticsNode, value: String): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

        private fun nodes(root: ViewRootForTest): List<SemanticsNode> =
            root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)

        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }

        private fun modalRoots(host: ComposeView): List<ViewRootForTest> {
            val hostRoot = findRoot(host)
            return windowViews().mapNotNull(::findRoot).filter { it !== hostRoot }.distinctBy { it.view }
        }

        private fun windowViews(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            val names = type.getMethod("getViewRootNames").invoke(manager) as Array<*>
            val getRoot = type.getMethod("getRootView", String::class.java)
            val registered = names.mapNotNull { getRoot.invoke(manager, it as String) as? View }
            val dialogs = ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            return (registered + dialogs).distinct()
        }
    }
}
