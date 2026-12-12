package com.aicode

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.aicode.core.ui.THUMBNAIL_MAX_EDGE
import com.aicode.core.ui.ThumbnailCache
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.presentation.component.LatexCache
import com.aicode.feature.settings.data.remote.SponsorCallFactory
import com.aicode.feature.settings.presentation.component.SponsorImageLoader
import io.mockk.clearMocks
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test(timeout = 10_000)
    fun memoryCallbacksTrimRegisteredSponsorImagesByWeightOutsideCrashProcess() = runBlocking {
        val factory = SponsorCallFactory()
        val loader = SponsorImageLoader(this, factory) { bytes, _, _ ->
            Bitmap.createBitmap(bytes.single().toInt(), 32, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
        suspend fun load(index: Int, width: Int = 16): ImageBitmap {
            val pending = async { loader.load("http://127.0.0.1/avatar/$index", THUMBNAIL_MAX_EDGE) }
            factory.nextCall().respond(byteArrayOf(width.toByte()).toResponseBody("image/png".toMediaType()))
            return requireNotNull(withTimeout(2_000) { pending.await() })
        }

        loader.registerForMemoryPressure().use {
            val large = load(1, width = 96)
            val small = load(2)
            load(3)
            load(4)
            val before = loader.stats()
            assertEquals(4, before.entries)
            application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
            application.onTrimMemory(21)
            every { AIEditorApp.isCrashProcess(any()) } returns true
            application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            application.onLowMemory()
            assertEquals(before, loader.stats())

            every { AIEditorApp.isCrashProcess(any()) } returns false
            application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals(3, loader.stats().entries)
            assertTrue(loader.stats().completedWeight <= before.completedWeight / 2)
            assertFalse(large.asAndroidBitmap().isRecycled)
            for (level in listOf(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
                ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            )) {
                application.onTrimMemory(level)
                assertEquals(0L, loader.stats().completedWeight)
                load(2)
                load(3)
                assertEquals(2, loader.stats().entries)
            }
            application.onLowMemory()
            assertEquals(0, loader.stats().entries)
            assertEquals(0L, loader.stats().completedWeight)
            assertFalse(small.asAndroidBitmap().isRecycled)
        }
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
