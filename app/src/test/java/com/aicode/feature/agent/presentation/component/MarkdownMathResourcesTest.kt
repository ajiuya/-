package com.aicode.feature.agent.presentation.component

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.aicode.core.util.FileLogger
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import ru.noties.jlatexmath.JLatexMathAndroid
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class MarkdownMathResourcesTest {
    @Before
    fun initializeFormulaAssets() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } answers {
            throw AssertionError("Unexpected formula layout warning: ${secondArg<String>()}", thirdArg<Throwable?>())
        }
        LatexCache.trim(clearAll = true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext<Application>())
    }

    @After
    fun releaseFormulaCacheReferencesAndMocks() {
        LatexCache.trim(clearAll = true)
        unmockkObject(FileLogger)
    }

    @Test
    fun realFormulaLayoutAndBitmapShareFlightsAndHaveMatchingExactDimensions() = runTest {
        val source = MarkdownPreprocessor.process("\$\$\\frac{a+b}{c} = x_1^2\$\$")
        val first = async { LatexCache.prepare(source, 20f, 0xff123456.toInt()) }
        val second = async { LatexCache.prepare(source, 20f, 0xff123456.toInt()) }
        val one = first.await()
        val two = second.await()
        val link = one.layouts.keys.single()
        val layout = one.layouts.getValue(link)
        val bitmap = one.bitmaps.getValue(link)
        assertSame(layout, two.layouts.getValue(link))
        assertSame(bitmap, two.bitmaps.getValue(link))
        assertNotNull(layout.drawable)
        assertEquals(layout.width, bitmap.width)
        assertEquals(layout.height, bitmap.height)
        assertFalse(bitmap.isRecycled)
        val recolored = LatexCache.prepare(source, 20f, 0xffabcdef.toInt())
        assertSame(layout, recolored.layouts.getValue(link))
        assertNotSame(bitmap, recolored.bitmaps.getValue(link))
        assertEquals(layout.width, recolored.bitmaps.getValue(link).width)
    }

    @Test
    fun fullOriginalFormulaLinksRemainPresentAndFontSizeInvalidatesLayout() = runTest {
        val source = MarkdownPreprocessor.process("\$a+b\$ and \$\$\\sum_{i=1}^{10} i\$\$")
        val normal = LatexCache.prepare(source, 18f, 0xff000000.toInt())
        val enlarged = LatexCache.prepare(source, 27f, 0xff000000.toInt())
        assertEquals(2, normal.layouts.size)
        assertEquals(normal.layouts.keys, normal.bitmaps.keys)
        assertEquals(normal.layouts.keys, enlarged.layouts.keys)
        normal.layouts.forEach { (link, layout) ->
            assertTrue(enlarged.layouts.getValue(link).height >= layout.height)
            assertNotSame(layout, enlarged.layouts.getValue(link))
            assertFalse(normal.bitmaps.getValue(link).isRecycled)
        }
        assertTrue(LatexCache.layoutStats().completedWeight <= MarkdownCacheBudget.FORMULA_LAYOUT)
        assertTrue(LatexCache.bitmapStats().completedWeight <= MarkdownCacheBudget.FORMULA_BITMAP)
    }

    @Test
    fun halfTrimReducesBothBudgetsWithoutRecyclingAndReloadPreservesFormulaDimensions() = runTest {
        val firstSource = MarkdownPreprocessor.process("\$a+b\$")
        val secondSource = MarkdownPreprocessor.process("\$x+y\$")
        val color = 0xff123456.toInt()
        val first = LatexCache.prepare(firstSource, 20f, color)
        val second = LatexCache.prepare(secondSource, 20f, color)
        val firstLink = first.layouts.keys.single()
        val secondLink = second.layouts.keys.single()
        val firstLayout = first.layouts.getValue(firstLink)
        val secondLayout = second.layouts.getValue(secondLink)
        val firstBitmap = first.bitmaps.getValue(firstLink)
        val secondBitmap = second.bitmaps.getValue(secondLink)
        assertNotNull(firstLayout.drawable)
        assertNotNull(secondLayout.drawable)
        val recentlyUsed = LatexCache.prepare(firstSource, 20f, color)
        assertSame(firstLayout, recentlyUsed.layouts.getValue(firstLink))
        assertSame(firstBitmap, recentlyUsed.bitmaps.getValue(firstLink))
        val beforeLayouts = LatexCache.layoutStats()
        val beforeBitmaps = LatexCache.bitmapStats()
        assertEquals(2, beforeLayouts.entries)
        assertEquals(2, beforeBitmaps.entries)
        assertTrue(beforeLayouts.completedWeight > 0L)
        assertTrue(beforeBitmaps.completedWeight > 0L)

        LatexCache.trim(clearAll = false)

        val trimmedLayouts = LatexCache.layoutStats()
        val trimmedBitmaps = LatexCache.bitmapStats()
        assertEquals(1, trimmedLayouts.entries)
        assertEquals(beforeLayouts.completedWeight / 2, trimmedLayouts.completedWeight)
        assertTrue(trimmedLayouts.completedWeight < beforeLayouts.completedWeight)
        assertTrue(trimmedBitmaps.entries < beforeBitmaps.entries)
        assertTrue(trimmedBitmaps.completedWeight <= beforeBitmaps.completedWeight / 2)
        assertTrue(trimmedBitmaps.completedWeight < beforeBitmaps.completedWeight)
        assertEquals(0, trimmedLayouts.inFlight)
        assertEquals(0, trimmedBitmaps.inFlight)
        assertFalse(firstBitmap.isRecycled)
        assertFalse(secondBitmap.isRecycled)
        assertEquals(firstLayout.width, firstBitmap.width)
        assertEquals(firstLayout.height, firstBitmap.height)
        assertEquals(secondLayout.width, secondBitmap.width)
        assertEquals(secondLayout.height, secondBitmap.height)
        val retainedFirst = LatexCache.prepare(firstSource, 20f, color)
        assertSame(firstLayout, retainedFirst.layouts.getValue(firstLink))
        val reloaded = LatexCache.prepare(secondSource, 20f, color)
        val reloadedLayout = reloaded.layouts.getValue(secondLink)
        val reloadedBitmap = reloaded.bitmaps.getValue(secondLink)
        assertNotSame(secondLayout, reloadedLayout)
        assertNotSame(secondBitmap, reloadedBitmap)
        assertNotNull(reloadedLayout.drawable)
        assertEquals(secondLayout.width, reloadedLayout.width)
        assertEquals(secondLayout.height, reloadedLayout.height)
        assertEquals(secondBitmap.width, reloadedBitmap.width)
        assertEquals(secondBitmap.height, reloadedBitmap.height)
        assertEquals(reloadedLayout.width, reloadedBitmap.width)
        assertEquals(reloadedLayout.height, reloadedBitmap.height)
        assertEquals(2, LatexCache.layoutStats().entries)
        assertEquals(2, LatexCache.bitmapStats().entries)
        assertEquals(beforeLayouts.completedWeight, LatexCache.layoutStats().completedWeight)
        assertEquals(beforeBitmaps.completedWeight, LatexCache.bitmapStats().completedWeight)
        assertFalse(firstBitmap.isRecycled)
        assertFalse(secondBitmap.isRecycled)
    }

    @Test
    fun fullTrimClearsLayoutsAndBitmapsWithoutInvalidatingDeliveredFormulaResources() = runTest {
        val source = MarkdownPreprocessor.process("\$a+b\$ and \$\$\\frac{x}{y}\$\$")
        val color = 0xffabcdef.toInt()
        val delivered = LatexCache.prepare(source, 22f, color)
        val beforeLayouts = LatexCache.layoutStats()
        val beforeBitmaps = LatexCache.bitmapStats()
        assertEquals(2, delivered.layouts.size)
        assertEquals(2, beforeLayouts.entries)
        assertEquals(2, beforeBitmaps.entries)
        assertTrue(beforeLayouts.completedWeight > 0L)
        assertTrue(beforeBitmaps.completedWeight > 0L)
        delivered.layouts.values.forEach { assertNotNull(it.drawable) }

        LatexCache.trim(clearAll = true)
        LatexCache.trim(clearAll = true)

        assertEquals(0, LatexCache.layoutStats().entries)
        assertEquals(0L, LatexCache.layoutStats().completedWeight)
        assertEquals(0, LatexCache.bitmapStats().entries)
        assertEquals(0L, LatexCache.bitmapStats().completedWeight)
        delivered.layouts.forEach { (link, layout) ->
            val bitmap = delivered.bitmaps.getValue(link)
            assertFalse(bitmap.isRecycled)
            assertEquals(layout.width, bitmap.width)
            assertEquals(layout.height, bitmap.height)
        }
        val reloaded = LatexCache.prepare(source, 22f, color)
        assertEquals(delivered.layouts.keys, reloaded.layouts.keys)
        assertEquals(delivered.bitmaps.keys, reloaded.bitmaps.keys)
        delivered.layouts.forEach { (link, layout) ->
            val bitmap = delivered.bitmaps.getValue(link)
            val freshLayout = reloaded.layouts.getValue(link)
            val freshBitmap = reloaded.bitmaps.getValue(link)
            assertNotSame(layout, freshLayout)
            assertNotSame(bitmap, freshBitmap)
            assertNotNull(freshLayout.drawable)
            assertEquals(layout.width, freshLayout.width)
            assertEquals(layout.height, freshLayout.height)
            assertEquals(bitmap.width, freshBitmap.width)
            assertEquals(bitmap.height, freshBitmap.height)
            assertEquals(freshLayout.width, freshBitmap.width)
            assertEquals(freshLayout.height, freshBitmap.height)
            assertFalse(bitmap.isRecycled)
        }
        assertEquals(2, LatexCache.layoutStats().entries)
        assertEquals(2, LatexCache.bitmapStats().entries)
        assertEquals(beforeLayouts.completedWeight, LatexCache.layoutStats().completedWeight)
        assertEquals(beforeBitmaps.completedWeight, LatexCache.bitmapStats().completedWeight)
        assertEquals(0, LatexCache.layoutStats().inFlight)
        assertEquals(0, LatexCache.bitmapStats().inFlight)
        assertEquals(0, LatexCache.layoutStats().consumers)
        assertEquals(0, LatexCache.bitmapStats().consumers)
    }
}
