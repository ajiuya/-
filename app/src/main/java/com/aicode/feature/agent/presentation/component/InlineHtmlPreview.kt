package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.feature.agent.domain.workflow.ToolHtmlPreviewCache
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.filepreview.data.PreviewSource
import com.aicode.feature.filepreview.domain.PreviewKind
import com.aicode.feature.filepreview.domain.PreviewRequest
import com.aicode.feature.filepreview.presentation.PreviewDocument
import com.aicode.feature.filepreview.presentation.PreviewFailure
import com.aicode.feature.filepreview.presentation.PreviewLoading
import com.aicode.feature.filepreview.presentation.PreviewWebView
import compose.icons.FeatherIcons
import compose.icons.feathericons.Maximize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal val LocalInlineHtmlHost = compositionLocalOf<InlineHtmlHost?> { null }
internal val LocalInlineHtmlSession = compositionLocalOf<String?> { null }
internal val LocalInlineHtmlActive = compositionLocalOf { false }
internal val LocalInlineHtmlBottomInset = compositionLocalOf { 0 }

internal fun AgentUIMessage.inlineHtmlMessageId(running: Boolean = false): String? = id.takeIf {
    role == MessageRole.TOOL && toolName == "sendFile" && !isError && !running && !isToolRunning(null)
}

internal class InlineHtmlHost(val fullscreen: (PreviewRequest) -> Unit) {
    var viewport by mutableStateOf(Rect.Zero)
    private val pages = mutableStateListOf<Any>()

    fun visible(bounds: Rect, inset: Int): Boolean = !bounds.isEmpty && !viewport.isEmpty &&
        viewport.height > inset && bounds.overlaps(viewport.copy(bottom = viewport.bottom - inset))

    fun enter(page: Any) { pages.add(page) }
    fun leave(page: Any) { pages.remove(page) }
    fun active(page: Any): Boolean = pages.indexOf(page) in 0 until 2
    fun activate(page: Any) {
        if (pages.remove(page)) pages.add(0, page)
    }
}

@Composable
internal fun InlineHtmlAttachment(
    messageId: String,
    index: Int,
    attachment: AgentAttachment,
    onClick: ((AgentAttachment) -> Unit)?,
) {
    val host = LocalInlineHtmlHost.current
    val sessionId = LocalInlineHtmlSession.current
    if (host == null || sessionId == null || !ToolHtmlPreviewCache.eligible(attachment)) {
        MessageAttachmentRow(attachment, onClick)
        return
    }
    key(sessionId, messageId, index, attachment) {
        var showSource by rememberSaveable(attachment.inlineHtmlId) { mutableStateOf(false) }
        key(host) {
            InlineHtmlContent(host, sessionId, messageId, index, attachment, onClick, showSource) { showSource = it }
        }
    }
}

@Composable
private fun InlineHtmlContent(
    host: InlineHtmlHost,
    sessionId: String,
    messageId: String,
    index: Int,
    attachment: AgentAttachment,
    onClick: ((AgentAttachment) -> Unit)?,
    showSource: Boolean,
    selectSource: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val openOriginal = onClick ?: LocalAttachmentOpener.current::open
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = LocalInlineHtmlActive.current && lifecycle == Lifecycle.State.RESUMED
    var unavailable by remember { mutableStateOf(false) }
    var openRequested by remember(active) { mutableStateOf(false) }
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val inset = LocalInlineHtmlBottomInset.current
    val inViewport by remember(inset) { derivedStateOf { host.visible(bounds, inset) } }
    val visible = active && inViewport
    // 卡片和全屏按钮可能先于网页进入视口；点击只需校验副本，不要启动屏外网页。
    val load = !unavailable && (visible || openRequested)
    var source by remember(load) { mutableStateOf<PreviewSource?>(null) }
    if (load) LaunchedEffect(Unit) {
        var opened: PreviewSource? = null
        try {
            val snapshot = withContext(Dispatchers.IO) {
                ToolHtmlPreviewCache.open(context.cacheDir, sessionId, messageId, index, attachment).also { opened = it }
            }
            if (snapshot != null) {
                snapshot.startMonitoring()
                source = snapshot
                snapshot.valid.first { !it }
            }
            unavailable = true
        } finally {
            opened?.close()
        }
    }
    val current = source
    fun requestFullscreen() {
        if (active) openRequested = true
    }
    MessageAttachmentRow(attachment) { requestFullscreen() }
    if (openRequested && (current != null || unavailable)) LaunchedEffect(Unit) {
        openRequested = false
        if (current == null || !current.valid.value) {
            openOriginal(attachment)
        } else {
            host.fullscreen(PreviewRequest(
                attachment.containerPath, attachment.fileName, attachment.mimeType,
                cachedPath = requireNotNull(current.cachedPath), cachedHtml = current.cachedHtml, literalPath = true,
            ))
        }
    }
    if (unavailable) return
    val density = LocalDensity.current
    val maxHeight = with(density) { ((host.viewport.height - inset) * 0.65f).toDp().coerceIn(160.dp, 420.dp) }
    var height by remember { mutableStateOf(200.dp) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.md)).background(chatMutedSurfaceColor())) {
        Row(Modifier.fillMaxWidth().padding(start = Spacing.sm).selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            HtmlTab(R.string.chat_html_preview, !showSource) { selectSource(false) }
            HtmlTab(R.string.chat_html_source, showSource) { selectSource(true) }
            Spacer(Modifier.weight(1f))
            IconButton(enabled = active && !openRequested, onClick = ::requestFullscreen) {
                Icon(FeatherIcons.Maximize, stringResource(R.string.chat_html_fullscreen, attachment.fileName),
                    modifier = Modifier.size(Spacing.lg))
            }
        }
        Box(Modifier.fillMaxWidth().onGloballyPositioned { bounds = it.boundsInWindow() }, contentAlignment = Alignment.Center) {
            val fixed = Modifier.fillMaxWidth().height(height.coerceAtMost(maxHeight))
            when {
                !visible -> Spacer(fixed)
                current == null -> PreviewLoading(fixed)
                showSource -> PreviewDocument(current, current.entryPath, PreviewKind.TEXT, fixed,
                    onInstall = {}, onError = {})
                else -> InlinePage(host, current, fixed, Modifier.fillMaxWidth().heightIn(160.dp, maxHeight)
                    .onSizeChanged { height = with(density) { it.height.toDp() } })
            }
        }
    }
}

@Composable
private fun HtmlTab(label: Int, selected: Boolean, onClick: () -> Unit) {
    Text(stringResource(label), style = MaterialTheme.typography.labelLarge,
        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(Radius.sm))
            .then(if (selected) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm))
}

@Composable
private fun InlinePage(host: InlineHtmlHost, source: PreviewSource, placeholder: Modifier, web: Modifier) {
    val page = remember { Any() }
    var failed by remember { mutableStateOf(false) }
    if (failed) {
        PreviewFailure(placeholder)
        return
    }
    DisposableEffect(host, page) {
        host.enter(page)
        onDispose { host.leave(page) }
    }
    if (host.active(page)) {
        PreviewWebView(source, source.entryPath, markdown = false, modifier = web,
            onLocalLink = {}, onExternalLink = {}, onError = { failed = true }, inline = true)
    } else {
        Box(placeholder, contentAlignment = Alignment.Center) {
            TextButton(onClick = { host.activate(page) }) { Text(stringResource(R.string.chat_html_activate)) }
        }
    }
}
