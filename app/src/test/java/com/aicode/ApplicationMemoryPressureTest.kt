package com.aicode

import android.app.Application
import android.content.ComponentCallbacks2
import com.aicode.core.ui.ThumbnailCache
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.presentation.component.LatexCache
import io.mockk.clearMocks
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ApplicationMemoryPressureTest {
    private lateinit var application: AIEditorApp

    @Before
    fun createUnattachedApplicationAndMockOnlyCallbackCollaborators() {
        mockkObject(AIEditorApp.Companion, ThumbnailCache, LatexCache, FileLogger)
        every { AIEditorApp.isCrashProcess(any()) } returns false
        every { ThumbnailCache.trim(any()) } returns Unit
        every { LatexCache.trim(any()) } returns Unit
        every { FileLogger.memoryCheckpoint(any(), any(), any(), any()) } returns Unit
        application = AIEditorApp()
        assertNull(application.baseContext)
    }

    @After
    fun releaseCallbackMocks() {
        unmockkObject(AIEditorApp.Companion, ThumbnailCache, LatexCache, FileLogger)
    }

    @Test
    fun uiHiddenRequestsHalfTrimFromBothCaches() {
        application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

        verifyTrim(clearAll = false, level = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
    }

    @Test
    fun runningPressureRangeRequestsFullTrimAtAndBetweenItsBounds() {
        for (level in listOf(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            12,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        )) {
            clearCallbackCalls()

            application.onTrimMemory(level)

            verifyTrim(clearAll = true, level = level)
        }
    }

    @Test
    fun backgroundModerateAndCompletePressureRequestFullTrim() {
        for (level in listOf(
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
        )) {
            clearCallbackCalls()

            application.onTrimMemory(level)

            verifyTrim(clearAll = true, level = level)
        }
    }

    @Test
    fun runningModerateLeavesBothCachesAndLoggerUntouched() {
        application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)

        verifyNoTrim()
    }

    @Test
    fun levelsOutsidePressureRangeAndUiHiddenLeaveCachesUntouched() {
        for (level in listOf(0, 9, 16, 19, 21, 39)) {
            clearCallbackCalls()

            application.onTrimMemory(level)

            verifyNoTrim()
        }
    }

    @Test
    fun lowMemoryRequestsFullTrimFromBothCaches() {
        application.onLowMemory()

        verify(exactly = 1) { AIEditorApp.isCrashProcess(application) }
        verify(exactly = 1) { ThumbnailCache.trim(clearAll = true) }
        verify(exactly = 1) { LatexCache.trim(clearAll = true) }
        verify(exactly = 1) { FileLogger.memoryCheckpoint(AIEditorApp.TAG, "low-memory", null, "") }
        confirmVerified(AIEditorApp.Companion, ThumbnailCache, LatexCache, FileLogger)
    }

    @Test
    fun crashProcessSkipsBothCachesForEveryHandledTrimLevel() {
        every { AIEditorApp.isCrashProcess(any()) } returns true
        for (level in listOf(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
        )) {
            clearCallbackCalls()

            application.onTrimMemory(level)

            verifyNoTrim()
        }
    }

    @Test
    fun crashProcessSkipsBothCachesOnLowMemory() {
        every { AIEditorApp.isCrashProcess(any()) } returns true

        application.onLowMemory()

        verifyNoTrim()
    }

    private fun verifyTrim(clearAll: Boolean, level: Int) {
        verify(exactly = 1) { AIEditorApp.isCrashProcess(application) }
        verify(exactly = 1) { ThumbnailCache.trim(clearAll) }
        verify(exactly = 1) { LatexCache.trim(clearAll) }
        verify(exactly = 1) {
            FileLogger.memoryCheckpoint(AIEditorApp.TAG, "trim-memory", null, "level=$level clearAll=$clearAll")
        }
        confirmVerified(AIEditorApp.Companion, ThumbnailCache, LatexCache, FileLogger)
    }

    private fun verifyNoTrim() {
        verify(exactly = 1) { AIEditorApp.isCrashProcess(application) }
        verify(exactly = 0) { ThumbnailCache.trim(any()) }
        verify(exactly = 0) { LatexCache.trim(any()) }
        verify(exactly = 0) { FileLogger.memoryCheckpoint(any(), any(), any(), any()) }
        confirmVerified(AIEditorApp.Companion, ThumbnailCache, LatexCache, FileLogger)
    }

    private fun clearCallbackCalls() {
        clearMocks(AIEditorApp.Companion, ThumbnailCache, LatexCache, FileLogger, answers = false)
    }
}
