package com.aicode.feature.agent.presentation.component

import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputEventHandler
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.view.ViewCompat
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.feature.agent.presentation.ChatNavigationMarker
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val CHAT_NAVIGATOR_MIN_MARKERS = 3
internal val CHAT_NAVIGATOR_WIDTH: Dp = Spacing.xl
internal const val CHAT_NAVIGATOR_WHEEL_TICKS = 33
private const val WINDOW_SLOTS = 7
private const val MAX_PREVIEW_CHARS = 160
private const val WHEEL_START_DEGREES = 258f
private const val WHEEL_SWEEP_DEGREES = 156f

internal fun boundedNavigatorPreview(preview: String): String {
    if (preview.length <= MAX_PREVIEW_CHARS) return preview
    val end = if (preview[MAX_PREVIEW_CHARS - 1].isHighSurrogate() && preview[MAX_PREVIEW_CHARS].isLowSurrogate()) {
        MAX_PREVIEW_CHARS - 1
    } else MAX_PREVIEW_CHARS
    return preview.take(end)
}

internal fun chatNavigatorWindow(count: Int, currentIndex: Int): IntRange {
    if (count <= 0) return IntRange.EMPTY
    val current = currentIndex.coerceIn(0, count - 1)
    val start = (current - WINDOW_SLOTS / 2).coerceIn(0, (count - WINDOW_SLOTS).coerceAtLeast(0))
    return start until start + minOf(WINDOW_SLOTS, count)
}

internal fun wheelAngleRadians(index: Float, count: Int): Float {
    val fraction = if (count <= 1) 0.5 else (index.toDouble() / (count - 1)).coerceIn(0.0, 1.0)
    return ((WHEEL_START_DEGREES - WHEEL_SWEEP_DEGREES * fraction) * PI / 180.0).toFloat()
}

internal fun wheelSlotAt(
    position: Offset,
    centerX: Float,
    centerY: Float,
    hubRadiusPx: Float,
    count: Int,
): Int? {
    if (count <= 0 || !position.x.isFinite() || !position.y.isFinite()) return null
    val dx = position.x - centerX
    val dy = position.y - centerY
    if (hypot(dx, dy) < hubRadiusPx.coerceAtLeast(0f)) return null
    if (count == 1) return 0
    val halfSweep = WHEEL_SWEEP_DEGREES * PI / 360.0
    val angle = atan2(dy.toDouble(), (-dx).coerceAtLeast(0f).toDouble())
    val fraction = ((angle + halfSweep) / (2.0 * halfSweep)).coerceIn(0.0, 1.0)
    return (fraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
}

internal data class ChatNavigatorGeometry(
    val bounds: IntSize,
    val strip: Rect,
    val wheel: Rect,
    val preview: Rect,
    val sidePreview: Boolean,
) {
    val center: Offset get() = Offset(wheel.right, wheel.center.y)
    val radius: Float get() = wheel.width

    fun stripSlotAt(position: Offset, window: IntRange): Int? {
        if (window.isEmpty() || !strip.contains(position) || strip.height <= 0f) return null
        val slot = ((position.y - strip.top) / strip.height * window.count()).toInt()
            .coerceIn(0, window.count() - 1)
        return window.first + slot
    }

    fun previewAt(index: Int, count: Int): Rect {
        if (!sidePreview) return preview
        val pointerY = center.y + sin(wheelAngleRadians(index.toFloat(), count)) * radius * 0.8f
        val top = (pointerY - preview.height / 2f)
            .coerceIn(preview.top, (bounds.height - preview.top - preview.height).coerceAtLeast(preview.top))
        return Rect(preview.left, top, preview.right, top + preview.height)
    }
}

internal fun chatNavigatorGeometry(widthPx: Int, heightPx: Int, visibleSlots: Int, density: Float): ChatNavigatorGeometry {
    val width = widthPx.coerceAtLeast(0).toFloat()
    val height = heightPx.coerceAtLeast(0).toFloat()
    val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
    val margin = minOf(Spacing.xs.value * scale, width / 8f, height / 8f)
    val availableWidth = (width - margin * 2f).coerceAtLeast(0f)
    val availableHeight = (height - margin * 2f).coerceAtLeast(0f)
    val stripHeight = minOf(height, Spacing.md.value * scale * visibleSlots.coerceIn(0, WINDOW_SLOTS))
    val stripWidth = minOf(width, CHAT_NAVIGATOR_WIDTH.value * scale)
    val strip = Rect(width - stripWidth, (height - stripHeight) / 2f, width, (height + stripHeight) / 2f)
    val gap = minOf(Spacing.sm.value * scale, availableWidth / 16f, availableHeight / 16f)
    val sideRadius = minOf((Spacing.xxl.value * 3f + Spacing.sm.value) * scale, availableHeight / 2f, availableWidth * 0.45f)
    val sideWidth = availableWidth - sideRadius - gap
    val sidePreview = sideWidth >= Spacing.xl.value * 3f * scale
    val radius: Float
    val centerY: Float
    val preview: Rect
    if (sidePreview) {
        radius = sideRadius
        centerY = height / 2f
        val previewWidth = minOf((Spacing.xxl.value * 6f + Spacing.md.value) * scale, sideWidth)
        val previewHeight = minOf(Spacing.xl.value * 4f * scale, availableHeight)
        val right = width - margin - radius - gap
        preview = Rect(right - previewWidth, margin, right, margin + previewHeight)
    } else {
        val previewHeight = minOf(Spacing.xl.value * 4f * scale, availableHeight * 0.4f)
        radius = minOf((Spacing.xxl.value * 3f + Spacing.sm.value) * scale,
            ((availableHeight - previewHeight - gap) / 2f).coerceAtLeast(0f), availableWidth)
        centerY = margin + previewHeight + gap + radius
        preview = Rect(margin, margin, width - margin, margin + previewHeight)
    }
    val centerX = width - margin
    return ChatNavigatorGeometry(IntSize(widthPx.coerceAtLeast(0), heightPx.coerceAtLeast(0)), strip,
        Rect(centerX - radius, centerY - radius, centerX, centerY + radius), preview, sidePreview)
}

internal class ChatNavigatorSelection(markers: List<ChatNavigationMarker>, currentIndex: Int) {
    val ids: List<String> = markers.map { it.messageId }
    private val indices = ids.withIndex().associate { it.value to it.index }
    val initialIndex: Int = currentIndex.coerceIn(0, (ids.size - 1).coerceAtLeast(0))
    var index by mutableIntStateOf(initialIndex)
        private set
    var cancelled by mutableStateOf(false)
        private set
    private var finished = false
    val selectedId: String? get() = ids.getOrNull(index)

    fun indexOf(id: String?): Int? = indices[id]

    fun select(index: Int): Boolean {
        if (cancelled || finished || index !in ids.indices || this.index == index) return false
        this.index = index
        return true
    }

    fun cancel() { cancelled = true }

    fun commit(markers: List<ChatNavigationMarker>, currentIndex: Int): ChatNavigationMarker? {
        if (cancelled || finished) return null
        finished = true
        val id = selectedId ?: return null
        if (markers.getOrNull(currentIndex.coerceIn(0, (markers.size - 1).coerceAtLeast(0)))?.messageId == id) return null
        return markers.firstOrNull { it.messageId == id }
    }
}

private data class NavigatorPointerElement(val handler: PointerInputEventHandler) : ModifierNodeElement<NavigatorPointerNode>() {
    override fun create() = NavigatorPointerNode(handler)
    override fun update(node: NavigatorPointerNode) { node.handler = handler }
    override fun InspectorInfo.inspectableProperties() { name = "chatNavigatorPointerInput" }
}

private class NavigatorPointerNode(handler: PointerInputEventHandler) : DelegatingNode(), PointerInputModifierNode {
    private val input = delegate(SuspendingPointerInputModifierNode(handler))
    var handler: PointerInputEventHandler
        get() = input.pointerInputEventHandler
        set(value) { input.pointerInputEventHandler = value }
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        input.onPointerEvent(pointerEvent, pass, bounds)
    }
    override fun onCancelPointerInput() { input.onCancelPointerInput() }
    override fun sharePointerInputWithSiblings(): Boolean = true
}

@Composable
internal fun ChatMessageNavigator(
    markers: List<ChatNavigationMarker>,
    currentIndex: Int,
    onSeek: (ChatNavigationMarker) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (markers.size < CHAT_NAVIGATOR_MIN_MARKERS) return
    val current = currentIndex.coerceIn(0, markers.lastIndex)
    val window = chatNavigatorWindow(markers.size, current)
    val byId = remember(markers) { markers.associateBy { it.messageId } }
    val indices = remember(markers) { markers.withIndex().associate { it.value.messageId to it.index } }
    val latestMarkers by rememberUpdatedState(markers)
    val latestById by rememberUpdatedState(byId)
    val latestCurrent by rememberUpdatedState(current)
    val latestWindow by rememberUpdatedState(window)
    val latestSeek by rememberUpdatedState(onSeek)
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    var selection by remember { mutableStateOf<ChatNavigatorSelection?>(null) }
    var selectionGeometry by remember { mutableStateOf<ChatNavigatorGeometry?>(null) }
    var pointerActive by remember { mutableStateOf(false) }
    var wheelOpen by remember { mutableStateOf(false) }

    fun cancel() {
        selection?.cancel()
        selection = null
        selectionGeometry = null
        pointerActive = false
        wheelOpen = false
    }

    fun seekId(id: String?, allowCurrent: Boolean = false): Boolean {
        val target = latestById[id] ?: return false
        if (!allowCurrent && target.messageId == latestMarkers.getOrNull(latestCurrent)?.messageId) return false
        latestSeek(target)
        return true
    }

    fun confirm(): Boolean {
        val target = selection?.commit(latestMarkers, latestCurrent)
        cancel()
        if (target == null) return false
        latestSeek(target)
        return true
    }

    fun select(session: ChatNavigatorSelection, index: Int) {
        if (session.ids.getOrNull(index) !in latestById) {
            cancel()
        } else if (session.select(index)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    val title = stringResource(R.string.chat_navigator_title)
    val previousLabel = stringResource(R.string.chat_navigator_previous)
    val nextLabel = stringResource(R.string.chat_navigator_next)
    val currentLabel = stringResource(R.string.chat_navigator_current_turn)
    val emptyLabel = stringResource(R.string.chat_navigator_empty_preview)
    val displayedMarker = selection?.selectedId?.let(byId::get) ?: markers[current]
    val displayedIndex = indices[displayedMarker.messageId] ?: current
    val turnLabel = stringResource(R.string.chat_navigator_turn, displayedIndex + 1, markers.size)
    val seekLabel = stringResource(R.string.chat_navigator_seek, displayedIndex + 1, markers.size)
    val description = listOfNotNull(turnLabel, formatClockTime(displayedMarker.timestamp),
        currentLabel.takeIf { displayedMarker.messageId == markers[current].messageId },
        boundedNavigatorPreview(displayedMarker.preview).ifBlank { emptyLabel }).joinToString(" · ")
    val activeColor = MaterialTheme.colorScheme.primary
    val idleColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f)
    val view = LocalView.current
    BackHandler(enabled = selection != null) { cancel() }
    DisposableEffect(view) {
        val listener = ViewCompat.OnUnhandledKeyEventListenerCompat { _, event ->
            if (event.keyCode == AndroidKeyEvent.KEYCODE_ESCAPE && selection != null) {
                if (event.action == AndroidKeyEvent.ACTION_DOWN) cancel()
                true
            } else false
        }
        ViewCompat.addOnUnhandledKeyEventListener(view, listener)
        onDispose { ViewCompat.removeOnUnhandledKeyEventListener(view, listener) }
    }
    val openProgress by animateFloatAsState(if (wheelOpen) 1f else 0f,
        animationSpec = if (chatAnimationsEnabled()) tween(120) else snap(), label = "chat-navigator-open")

    var latestGeometry by remember { mutableStateOf(chatNavigatorGeometry(0, 0, 0, 1f)) }
    val pointerHandler = remember {
            PointerInputEventHandler {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val startGeometry = latestGeometry
                    val startWindow = latestWindow
                    val slot = startGeometry.stripSlotAt(down.position, startWindow)
                        ?: return@awaitEachGesture
                    if (down.isConsumed || currentEvent.changes.size != 1) return@awaitEachGesture
                    cancel()
                    val session = ChatNavigatorSelection(latestMarkers, latestCurrent)
                    selection = session
                    selectionGeometry = startGeometry
                    pointerActive = true
                    val tapId = session.ids.getOrNull(slot)
                    var tapped = false
                    try {
                        val endedBeforeLongPress = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.singleOrNull()
                                if (session.cancelled || change == null || change.id != down.id || change.isConsumed ||
                                    !startGeometry.strip.contains(change.position) ||
                                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                    return@withTimeoutOrNull true
                                }
                                if (change.changedToUpIgnoreConsumed()) {
                                    change.consume()
                                    tapped = true
                                    return@withTimeoutOrNull true
                                }
                                if (!change.pressed) return@withTimeoutOrNull true
                                if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) {
                                    return@withTimeoutOrNull true
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            true
                        }
                        if (endedBeforeLongPress != null) {
                            if (tapped && !session.cancelled) seekId(tapId, allowCurrent = true)
                            return@awaitEachGesture
                        }
                        if (session.cancelled || currentEvent.changes.singleOrNull()?.let {
                                it.id == down.id && it.pressed && !it.isConsumed
                            } != true) return@awaitEachGesture
                        wheelOpen = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val center = startGeometry.center
                        val hubRadius = minOf(Spacing.xxl.toPx(), startGeometry.radius * 0.3f)
                        val wheelStartPosition = currentEvent.changes.single().position
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.singleOrNull()
                            if (session.cancelled || change == null || change.id != down.id || change.isConsumed ||
                                change.position.x < 0f || change.position.y < 0f ||
                                change.position.x >= size.width || change.position.y >= size.height) break
                            moved = moved || (change.position - wheelStartPosition).getDistance() > viewConfiguration.touchSlop
                            if (moved) {
                                val index = wheelSlotAt(change.position, center.x, center.y, hubRadius, session.ids.size)
                                    ?: session.initialIndex
                                select(session, index)
                            }
                            if (session.cancelled) break
                            if (change.changedToUpIgnoreConsumed()) {
                                change.consume()
                                confirm()
                                break
                            }
                            if (!change.pressed) break
                            change.consume()
                        }
                    } finally {
                        if (selection === session) cancel()
                    }
                }
            }
    }
    BoxWithConstraints(
        modifier = modifier.fillMaxSize().clipToBounds().then(NavigatorPointerElement(pointerHandler)),
        contentAlignment = AbsoluteAlignment.TopLeft,
    ) {
        val density = LocalDensity.current
        val geometry = chatNavigatorGeometry(constraints.maxWidth, constraints.maxHeight, window.count(), density.density)
        SideEffect {
            latestGeometry = geometry
            val session = selection
            if (session != null && (session.selectedId !in byId || selectionGeometry?.bounds != geometry.bounds)) cancel()
        }
        Canvas(Modifier.fillMaxSize()) {
            if (wheelOpen) return@Canvas
            val count = window.count()
            if (count == 0 || geometry.strip.height <= 0f) return@Canvas
            val slotHeight = geometry.strip.height / count
            val tickHeight = minOf(Spacing.xs.toPx() * 0.75f, slotHeight / 2f)
            val inset = minOf(Spacing.xs.toPx(), geometry.strip.width / 6f)
            for (slot in 0 until count) {
                val active = window.first + slot == current
                val width = minOf(geometry.strip.width - inset, Spacing.sm.toPx() * if (active) 2.5f else 1.25f)
                drawRoundRect(color = if (active) activeColor else idleColor,
                    topLeft = Offset(geometry.strip.right - inset - width,
                        geometry.strip.top + slotHeight * (slot + 0.5f) - tickHeight / 2f),
                    size = Size(width.coerceAtLeast(0f), tickHeight), cornerRadius = CornerRadius(tickHeight / 2f))
            }
        }
        Canvas(Modifier
            .absoluteOffset { IntOffset(geometry.strip.left.roundToInt(), geometry.strip.top.roundToInt()) }
            .size(with(density) { geometry.strip.width.toDp() }, with(density) { geometry.strip.height.toDp() })
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Escape -> if (selection != null) { cancel(); true } else false
                    Key.DirectionUp, Key.DirectionDown, Key.MoveHome, Key.MoveEnd -> {
                        if (!pointerActive) {
                            val session = selection ?: ChatNavigatorSelection(latestMarkers, latestCurrent).also {
                                selection = it
                                selectionGeometry = latestGeometry
                            }
                            val index = when (event.key) {
                                Key.MoveHome -> 0
                                Key.MoveEnd -> session.ids.lastIndex
                                Key.DirectionUp -> (session.index - 1).coerceAtLeast(0)
                                else -> (session.index + 1).coerceAtMost(session.ids.lastIndex)
                            }
                            wheelOpen = true
                            select(session, index)
                        }
                        true
                    }
                    Key.Enter, Key.NumPadEnter -> { if (!pointerActive) confirm(); true }
                    else -> false
                }
            }
            .onFocusChanged { if (!it.isFocused && !pointerActive) cancel() }
            .semantics {
                contentDescription = title
                stateDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(displayedIndex.toFloat(), 0f..markers.lastIndex.toFloat(),
                    (markers.size - 2).coerceAtLeast(0))
                setProgress { value ->
                    if (!value.isFinite()) false else {
                        val target = latestMarkers.getOrNull(value.toDouble().coerceIn(0.0, latestMarkers.lastIndex.toDouble()).roundToInt())
                        cancel()
                        seekId(target?.messageId)
                    }
                }
                onClick(label = seekLabel) {
                    if (selection != null) confirm()
                    else seekId(latestMarkers.getOrNull(latestCurrent)?.messageId, allowCurrent = true)
                }
                customActions = listOf(
                    CustomAccessibilityAction(previousLabel) {
                        val target = latestMarkers.getOrNull(displayedIndex - 1)
                        cancel()
                        seekId(target?.messageId)
                    },
                    CustomAccessibilityAction(nextLabel) {
                        val target = latestMarkers.getOrNull(displayedIndex + 1)
                        cancel()
                        seekId(target?.messageId)
                    },
                )
            }
            .focusable()) {}
        val session = selection
        val marker = session?.selectedId?.let(byId::get)
        if (wheelOpen && session != null && marker != null) {
            ChatNavigatorWheel(session, marker, markers[current].messageId, selectionGeometry ?: geometry,
                openProgress, title, currentLabel, emptyLabel)
        }
    }
}

private val LeftSemicircleShape = GenericShape { size, _ ->
    arcTo(Rect(0f, 0f, size.width * 2f, size.height), 270f, -180f, true)
    close()
}

@Composable
private fun ChatNavigatorWheel(
    selection: ChatNavigatorSelection,
    marker: ChatNavigationMarker,
    currentId: String,
    geometry: ChatNavigatorGeometry,
    openProgress: Float,
    title: String,
    currentLabel: String,
    emptyLabel: String,
) {
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val semantic = MaterialTheme.semanticColors
    val radius = geometry.radius
    if (radius <= 0f || geometry.preview.width <= 0f || geometry.preview.height <= 0f) return
    Surface(Modifier.testTag("chat_navigator_wheel")
        .absoluteOffset { IntOffset(geometry.wheel.left.roundToInt(), geometry.wheel.top.roundToInt()) }
        .size(with(density) { geometry.wheel.width.toDp() }, with(density) { geometry.wheel.height.toDp() })
        .graphicsLayer { alpha = openProgress },
        shape = LeftSemicircleShape, color = colors.surface, shadowElevation = Spacing.xs) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width, size.height / 2f)
            val outer = radius * 0.9f
            val inner = radius * 0.62f
            val lineWidth = minOf(ChatStyle.hairline.toPx(), radius * 0.025f)
            drawArc(semantic.mutedSurface, 270f, -180f, false,
                Offset(center.x - (inner + outer) / 2f, center.y - (inner + outer) / 2f),
                Size(inner + outer, inner + outer), style = Stroke(outer - inner))
            drawCircle(semantic.capsuleSurface, radius * 0.28f, center)
            repeat(CHAT_NAVIGATOR_WHEEL_TICKS) { index ->
                val angle = wheelAngleRadians(index.toFloat(), CHAT_NAVIGATOR_WHEEL_TICKS)
                val direction = Offset(cos(angle), sin(angle))
                val major = index % 4 == 0
                drawLine(colors.onSurfaceVariant.copy(alpha = if (major) 0.68f else 0.38f),
                    center + direction * (inner + radius * if (major) 0.04f else 0.07f),
                    center + direction * (outer - radius * 0.04f), lineWidth * if (major) 1.5f else 1f,
                    cap = StrokeCap.Round)
            }
            val originIndex = selection.indexOf(currentId)
            if (originIndex != null && originIndex != selection.index) {
                val angle = wheelAngleRadians(originIndex.toFloat(), selection.ids.size)
                drawCircle(colors.onSurfaceVariant, radius * 0.025f,
                    center + Offset(cos(angle), sin(angle)) * (inner - radius * 0.06f))
            }
            val angle = wheelAngleRadians(selection.index.toFloat(), selection.ids.size)
            val direction = Offset(cos(angle), sin(angle))
            drawLine(colors.primary.copy(alpha = 0.35f), center + direction * (radius * 0.3f),
                center + direction * inner, lineWidth, cap = StrokeCap.Round)
            drawLine(colors.primary, center + direction * inner, center + direction * outer,
                lineWidth * 3f, cap = StrokeCap.Round)
            drawCircle(colors.primary, radius * 0.04f, center + direction * (outer + radius * 0.025f))
            drawArc(colors.outlineVariant, 270f, -180f, false,
                Offset(lineWidth / 2f, lineWidth / 2f), Size(radius * 2f - lineWidth, radius * 2f - lineWidth),
                style = Stroke(lineWidth))
        }
    }
    val preview = geometry.previewAt(selection.index, selection.ids.size)
    val turn = stringResource(R.string.chat_navigator_turn, selection.index + 1, selection.ids.size)
    Surface(Modifier.absoluteOffset { IntOffset(preview.left.roundToInt(), preview.top.roundToInt()) }
        .size(with(density) { preview.width.toDp() }, with(density) { preview.height.toDp() })
        .clipToBounds().graphicsLayer { alpha = openProgress }
        .semantics { paneTitle = title },
        shape = RoundedCornerShape(Radius.mdLarge), color = colors.surface, contentColor = colors.onSurface,
        border = BorderStroke(ChatStyle.hairline, colors.outlineVariant)) {
        Column(Modifier.padding(
            horizontal = minOf(Spacing.md, with(density) { (preview.width / 10f).toDp() }),
            vertical = minOf(Spacing.sm, with(density) { (preview.height / 10f).toDp() })),
            verticalArrangement = Arrangement.spacedBy(minOf(Spacing.xs, with(density) { (preview.height / 20f).toDp() }))) {
            Text(listOfNotNull(turn, formatClockTime(marker.timestamp), currentLabel.takeIf { marker.messageId == currentId })
                .joinToString(" · "), style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(boundedNavigatorPreview(marker.preview).ifBlank { emptyLabel }, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
