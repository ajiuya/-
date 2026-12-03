package com.aicode.feature.agent.presentation.component

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.aicode.feature.agent.presentation.ChatNavigationMarker
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageNavigatorTest {
    @Test
    fun previewBoundKeepsShortTextAndDoesNotSplitASurrogatePair() {
        assertEquals("🙂 <b>plain</b> e\u0301", boundedNavigatorPreview("🙂 <b>plain</b> e\u0301"))
        val boundary = "x".repeat(159) + "🙂" + "tail"
        assertEquals("x".repeat(159), boundedNavigatorPreview(boundary))
        assertEquals("x".repeat(158) + "🙂", boundedNavigatorPreview("x".repeat(158) + "🙂tail"))
    }

    @Test
    fun middleWindowKeepsThreeTurnsOnEitherSide() {
        assertEquals(7..13, chatNavigatorWindow(30, 10))
    }

    @Test
    fun topAndBottomFillAllSevenSlotsFromTheAvailableSide() {
        assertEquals(0..6, chatNavigatorWindow(20, 0))
        assertEquals(0..6, chatNavigatorWindow(20, 2))
        assertEquals(13..19, chatNavigatorWindow(20, 18))
        assertEquals(13..19, chatNavigatorWindow(20, 19))
    }

    @Test
    fun shortListsUseOnlyTheirActualSlots() {
        assertEquals(IntRange.EMPTY, chatNavigatorWindow(0, 10))
        assertEquals(0..0, chatNavigatorWindow(1, 0))
        assertEquals(0..2, chatNavigatorWindow(3, 1))
        assertEquals(0..5, chatNavigatorWindow(6, 5))
    }

    @Test
    fun outOfRangeCurrentIndicesClampWithoutChangingTheWindowSize() {
        assertEquals(0..6, chatNavigatorWindow(50, Int.MIN_VALUE))
        assertEquals(43..49, chatNavigatorWindow(50, Int.MAX_VALUE))
    }

    @Test
    fun hugeWindowStaysSevenWithoutIntegerOverflow() {
        assertEquals((Int.MAX_VALUE - 7)..(Int.MAX_VALUE - 1), chatNavigatorWindow(Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(7, chatNavigatorWindow(Int.MAX_VALUE, Int.MAX_VALUE / 2).count())
        assertEquals(33, CHAT_NAVIGATOR_WHEEL_TICKS)
    }

    @Test
    fun angleSweepIsSymmetricAndCentersOnTheLeft() {
        val top = wheelAngleRadians(0f, 5)
        val middle = wheelAngleRadians(2f, 5)
        val bottom = wheelAngleRadians(4f, 5)
        assertEquals(PI.toFloat(), middle, 0.0001f)
        assertTrue(cos(top) < 0f && sin(top) < 0f)
        assertTrue(cos(bottom) < 0f && sin(bottom) > 0f)
        assertEquals(cos(top), cos(bottom), 0.0001f)
        assertEquals(-sin(top), sin(bottom), 0.0001f)
    }

    @Test
    fun hubAndEmptyCountsDoNotProduceAnAccidentalTarget() {
        assertNull(wheelSlotAt(Offset(195f, 200f), 200f, 200f, 30f, 10))
        assertNull(wheelSlotAt(Offset(110f, 200f), 200f, 200f, 30f, 0))
        assertNull(wheelSlotAt(Offset(Float.NaN, 20f), 200f, 200f, 30f, 10))
    }

    @Test
    fun endpointsAndMidpointMapToTheExpectedTurns() {
        assertEquals(0, wheelSlotAt(Offset(195f, 100f), 200f, 200f, 30f, 11))
        assertEquals(5, wheelSlotAt(Offset(100f, 200f), 200f, 200f, 30f, 11))
        assertEquals(10, wheelSlotAt(Offset(195f, 300f), 200f, 200f, 30f, 11))
        assertEquals(0, wheelSlotAt(Offset(100f, 200f), 200f, 200f, 30f, 1))
    }

    @Test
    fun arcMappingIsMonotonicAndReachesEveryTurn() {
        val results = (0..100).map { index ->
            val angle = wheelAngleRadians(index.toFloat(), 101)
            wheelSlotAt(Offset(300f + cos(angle) * 90f, 300f + sin(angle) * 90f), 300f, 300f, 20f, 101)
        }
        assertEquals((0..100).toList(), results)
    }

    @Test
    fun hugeCountsRemainBoundedAndIncludeBothEndpoints() {
        assertEquals(0, wheelSlotAt(Offset(399f, 0f), 400f, 400f, 10f, Int.MAX_VALUE))
        assertEquals(Int.MAX_VALUE - 1, wheelSlotAt(Offset(399f, 800f), 400f, 400f, 10f, Int.MAX_VALUE))
        assertEquals((Int.MAX_VALUE - 1) / 2, wheelSlotAt(Offset(100f, 400f), 400f, 400f, 10f, Int.MAX_VALUE))
    }

    @Test
    fun ordinaryGeometryCentersTheStripAndLeavesRoomForThePreview() {
        val geometry = chatNavigatorGeometry(400, 320, 7, 1f)
        assertEquals(Rect(376f, 118f, 400f, 202f), geometry.strip)
        assertEquals(104f, geometry.radius, 0.001f)
        assertTrue(geometry.sidePreview)
        assertTrue(geometry.preview.right < geometry.wheel.left)
        assertInside(geometry.previewAt(0, 10), 400, 320)
        assertInside(geometry.previewAt(9, 10), 400, 320)
    }

    @Test
    fun hitTestingUsesOnlyVisibleSlotsAndTheMeasuredStrip() {
        val geometry = chatNavigatorGeometry(400, 320, 7, 1f)
        val window = chatNavigatorWindow(30, 10)
        assertEquals(7, geometry.stripSlotAt(Offset(390f, 119f), window))
        assertEquals(10, geometry.stripSlotAt(Offset(390f, 160f), window))
        assertEquals(13, geometry.stripSlotAt(Offset(390f, 201f), window))
        assertNull(geometry.stripSlotAt(Offset(375f, 160f), window))
        assertNull(geometry.stripSlotAt(Offset(390f, 202f), window))
    }

    @Test
    fun shortListsHaveNoHiddenFourthHitTarget() {
        val geometry = chatNavigatorGeometry(200, 160, 3, 1f)
        assertEquals(36f, geometry.strip.height, 0f)
        assertEquals(2, geometry.stripSlotAt(Offset(195f, geometry.strip.bottom - 1f), 0..2))
        assertNull(geometry.stripSlotAt(Offset(195f, geometry.strip.bottom + 1f), 0..2))
    }

    @Test
    fun narrowBoundsMoveThePreviewAboveTheWheelAndShrinkBoth() {
        val geometry = chatNavigatorGeometry(80, 96, 7, 1f)
        assertFalse(geometry.sidePreview)
        assertTrue(geometry.preview.width < 124f)
        assertTrue(geometry.preview.bottom < geometry.wheel.top)
        assertInside(geometry.strip, 80, 96)
        assertInside(geometry.wheel, 80, 96)
        assertInside(geometry.previewAt(999, 1_000), 80, 96)
    }

    @Test
    fun tinyAndZeroBoundsNeverProduceNegativeOrOutOfBoundsGeometry() {
        for ((width, height) in listOf(1 to 1, 6 to 4, 0 to 0, 0 to 50, 50 to 0, 240 to 24)) {
            val geometry = chatNavigatorGeometry(width, height, 7, 3f)
            assertInside(geometry.strip, width, height)
            assertInside(geometry.wheel, width, height)
            assertInside(geometry.previewAt(500, 1_000), width, height)
        }
    }

    @Test
    fun snapshotSelectionCommitsByIdAfterPrependingAndReordering() {
        val original = markers(10)
        val selection = ChatNavigatorSelection(original, 4)
        assertTrue(selection.select(8))
        val newest = original[8].copy(timestamp = 999L, preview = "Latest preview")
        val changed = listOf(ChatNavigationMarker("new", 0, "new"), newest) + original.filterNot { it.messageId == newest.messageId }
        val target = selection.commit(changed, 6)
        assertEquals(newest, target)
        assertEquals("turn-8", target?.messageId)
        assertEquals(10, selection.ids.size)
    }

    @Test
    fun selectedIdDeletionCannotSeekAnAdjacentReplacement() {
        val original = markers(8)
        val selection = ChatNavigatorSelection(original, 2)
        selection.select(5)
        assertNull(selection.commit(original.filterNot { it.messageId == "turn-5" }, 2))
    }

    @Test
    fun unchangedCurrentAndNewlyCurrentTargetsDoNotSeek() {
        val original = markers(8)
        assertNull(ChatNavigatorSelection(original, 3).commit(original, 3))
        val selection = ChatNavigatorSelection(original, 3)
        selection.select(6)
        assertNull(selection.commit(original, 6))
    }

    @Test
    fun cancellationIsStickyEvenIfThePointerMovesAgain() {
        val original = markers(8)
        val selection = ChatNavigatorSelection(original, 3)
        selection.select(6)
        selection.cancel()
        assertFalse(selection.select(7))
        assertNull(selection.commit(original, 3))
    }

    @Test
    fun releaseCanCommitOnlyOnce() {
        val original = markers(8)
        val selection = ChatNavigatorSelection(original, 3)
        selection.select(6)
        assertEquals(original[6], selection.commit(original, 3))
        assertNull(selection.commit(original, 3))
        assertFalse(selection.select(7))
    }

    @Test
    fun emptySnapshotsAndInvalidSelectionsHaveNoTarget() {
        val selection = ChatNavigatorSelection(emptyList(), Int.MAX_VALUE)
        assertNull(selection.selectedId)
        assertFalse(selection.select(-1))
        assertFalse(selection.select(0))
        assertNull(selection.commit(emptyList(), 0))
    }

    private fun markers(count: Int) = List(count) { ChatNavigationMarker("turn-$it", it.toLong(), "Preview $it") }

    private fun assertInside(rect: Rect, width: Int, height: Int) {
        assertTrue("Invalid rect: $rect", rect.left.isFinite() && rect.top.isFinite() && rect.right.isFinite() && rect.bottom.isFinite())
        assertTrue("Negative size: $rect", rect.width >= 0f && rect.height >= 0f)
        assertTrue("Outside ${width}x$height: $rect", rect.left >= -0.001f && rect.top >= -0.001f &&
            rect.right <= width + 0.001f && rect.bottom <= height + 0.001f)
    }
}
