package com.aicode.feature.plugin.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppTextField
import com.aicode.feature.agent.presentation.component.MarkdownContent
import com.aicode.feature.plugin.domain.session.PluginMessageBlock
import com.aicode.feature.plugin.domain.session.PluginSessionGroup
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.plugin.domain.session.pluginSessionToolMessageId
import compose.icons.FeatherIcons
import compose.icons.feathericons.MoreHorizontal
import com.aicode.feature.settings.presentation.component.SettingsGroup
import com.aicode.feature.settings.presentation.component.SettingsRow

@Composable
internal fun PluginSessionGroups(
    groups: List<PluginSessionGroup>,
    onSelect: (PluginSessionSummary) -> Unit,
    onRefresh: () -> Unit,
    actions: Map<String, Set<String>> = emptyMap(),
    creationSources: List<PluginSessionCreationSource> = emptyList(),
    busy: Boolean = false,
    problem: PluginProblem? = null,
    onCreate: (PluginSessionCreationSource, String) -> Unit = { _, _ -> },
    onDelete: (PluginSessionSummary) -> Unit = {},
    onRename: (PluginSessionSummary, String) -> Unit = { _, _ -> },
    onPin: (PluginSessionSummary) -> Unit = {}
) {
    if (groups.isEmpty() && creationSources.isEmpty() && problem == null) return
    var creating by remember { mutableStateOf<PluginSessionCreationSource?>(null) }
    var showSources by remember { mutableStateOf(false) }
    creating?.let { source ->
        PluginSessionTitleDialog(source.sourceKey, source.title, "", busy,
            { title -> onCreate(source, title); creating = null }, { creating = null })
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
        item("refresh") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onRefresh, enabled = !busy) { Text(stringResource(R.string.plugin_external_sessions)) }
                if (creationSources.isNotEmpty()) Box {
                    TextButton(onClick = { showSources = true }, enabled = !busy) { Text(stringResource(R.string.plugin_session_create)) }
                    DropdownMenu(expanded = showSources, onDismissRequest = { showSources = false }) {
                        creationSources.forEach { source -> DropdownMenuItem(text = { Text(source.title) }, onClick = { showSources = false; creating = source }) }
                    }
                }
            }
            PluginProblems(listOfNotNull(problem), Modifier.padding(horizontal = Spacing.lg))
        }
        groups.forEach { group ->
            item("group:${group.pluginId}") {
                Text(group.pluginName, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = Spacing.lg))
                if (group.loading) CircularProgressIndicator()
                group.error?.let { PluginProblems(listOf(PluginProblem(it, R.string.plugin_session_operation_failed)), Modifier.padding(horizontal = Spacing.lg)) }
            }
            items(group.sessions, key = { it.id }) { session ->
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.weight(1f)) { SettingsRow(title = session.title, subtitle = "${session.group} · ${session.status}", onClick = { onSelect(session) }) }
                    PluginSessionMenu(session, actions[session.id].orEmpty(), busy, onDelete, onRename, onPin)
                }
            }
        }
    }
}

@Composable
fun PluginConversationPanel(viewModel: PluginConversationViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val thinking by viewModel.thinking.collectAsStateWithLifecycle()
    val runs by viewModel.runStates.collectAsStateWithLifecycle()
    val actions by viewModel.menuActions.collectAsStateWithLifecycle()
    val selected = state.selected ?: return
    val run = runs[selected.id]
    val workflows by viewModel.availableWorkflows.collectAsStateWithLifecycle()
    val workflow = workflows.firstOrNull { it.id == selected.workflowId }
    val persistedIds = state.page?.messages.orEmpty().mapTo(hashSetOf()) { it.id }
    val settled = run?.settled.orEmpty().filterNot { it.id in persistedIds }
    val settledIds = settled.mapTo(hashSetOf()) { it.id }
    val liveTools = state.tools.filterKeys { it !in persistedIds && it !in settledIds }
    Column(modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(Spacing.md), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(selected.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            PluginSessionMenu(selected, actions[selected.id].orEmpty(), state.mutating, viewModel::deleteSession, viewModel::renameSession, viewModel::pinSession)
            TextButton(onClick = viewModel::close) { Text(stringResource(R.string.plugin_close)) }
        }
        PluginProblems(listOfNotNull(state.problem), Modifier.padding(horizontal = Spacing.lg))
        if (selected.workflowId != null) {
            Text(stringResource(R.string.chat_workflow_label, workflow?.displayName ?: selected.workflowId), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = Spacing.lg))
            if (workflow == null) Text(stringResource(R.string.chat_workflow_unavailable), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = Spacing.lg))
        }
        if (state.loading) CircularProgressIndicator()
        thinking[selected.id]?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(Spacing.lg)) }
        LazyColumn(Modifier.weight(1f).padding(horizontal = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            if (state.page?.hasMore == true) item { TextButton(onClick = viewModel::loadMore, enabled = !state.loadingMore) { Text(stringResource(R.string.plugin_session_load_more)) } }
            items(state.page?.messages.orEmpty(), key = { it.id }) { message ->
                SettingsGroup { Column(Modifier.padding(Spacing.md)) {
                    Text(message.role, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    message.blocks.forEach { PluginMessageContent(it) }
                } }
            }
            items(liveTools.values.toList(), key = { pluginSessionToolMessageId(it.callId ?: it.name) }) { PluginMessageContent(it) }
            items(run?.tools?.values.orEmpty().filterNot { it.messageId in persistedIds || it.messageId in settledIds || it.messageId in liveTools }, key = { it.messageId }) { tool ->
                PluginMessageContent(PluginMessageBlock.Tool(null, tool.toolName, "running", tool.toolArgs, tool.text))
            }
            items(settled, key = { it.id }) { message ->
                message.reasoning?.takeIf { it.isNotBlank() }?.let { MarkdownContent(text = it, color = MaterialTheme.colorScheme.onSurface) }
                if (message.role == com.aicode.feature.agent.presentation.MessageRole.TOOL) {
                    PluginMessageContent(PluginMessageBlock.Tool(message.id.removePrefix("tool_"), message.toolName.orEmpty(), if (message.isError) "error" else "done", message.toolArgs, message.content))
                } else MarkdownContent(text = message.content, color = MaterialTheme.colorScheme.onSurface)
            }
            run?.assistant?.let { assistant -> item {
                assistant.reasoning?.takeIf { it.isNotBlank() }?.let { MarkdownContent(text = it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (assistant.content.isNotBlank()) MarkdownContent(text = assistant.content, color = MaterialTheme.colorScheme.onSurface)
            } }
            run?.error?.let { error -> item { PluginProblems(listOf(PluginProblem(error, R.string.plugin_session_operation_failed))) } }
        }
        AppTextField(state.draft, viewModel::updateDraft, label = stringResource(R.string.plugin_session_message), singleLine = false, modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg))
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = viewModel::stop) { Text(stringResource(R.string.plugin_session_stop)) }
            TextButton(onClick = viewModel::send, enabled = state.draft.isNotBlank() && (selected.workflowId == null || workflow != null) && !state.loading && !state.mutating) { Text(stringResource(R.string.plugin_session_send)) }
        }
    }
}

@Composable
internal fun PluginSessionMenu(
    session: PluginSessionSummary,
    actions: Set<String>,
    busy: Boolean,
    onDelete: (PluginSessionSummary) -> Unit,
    onRename: (PluginSessionSummary, String) -> Unit,
    onPin: (PluginSessionSummary) -> Unit
) {
    var expanded by remember(session.id) { mutableStateOf(false) }
    var rename by remember(session.id) { mutableStateOf(false) }
    var delete by remember(session.id) { mutableStateOf(false) }
    if (actions.isEmpty()) return
    Box {
        IconButton(onClick = { expanded = true }, enabled = !busy, modifier = Modifier.testTag("external-session-manage-${session.id}")) {
            Icon(FeatherIcons.MoreHorizontal, contentDescription = stringResource(R.string.plugin_session_manage))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if ("rename" in actions) DropdownMenuItem(text = { Text(stringResource(R.string.plugin_session_rename)) }, onClick = { expanded = false; rename = true })
            if ("pin" in actions) DropdownMenuItem(text = { Text(stringResource(if (session.isPinned) R.string.plugin_session_unpin else R.string.plugin_session_pin)) }, onClick = { expanded = false; onPin(session) })
            if ("delete" in actions) DropdownMenuItem(text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }, onClick = { expanded = false; delete = true })
        }
    }
    if (rename) PluginSessionTitleDialog(session.id, stringResource(R.string.plugin_session_rename), session.title, busy,
        { title -> rename = false; onRename(session, title) }, { rename = false })
    if (delete) AlertDialog(
        onDismissRequest = { delete = false },
        title = { Text(stringResource(R.string.common_delete)) },
        text = { Text(stringResource(R.string.plugin_session_delete_confirm, session.title)) },
        confirmButton = { TextButton(enabled = !busy, onClick = { delete = false; onDelete(session) }) { Text(stringResource(R.string.common_delete)) } },
        dismissButton = { TextButton(onClick = { delete = false }) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun PluginSessionTitleDialog(key: String, title: String, initial: String, busy: Boolean, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember(key, initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { AppTextField(text, { text = it.take(200) }, label = stringResource(R.string.plugin_session_title)) },
        confirmButton = { TextButton(enabled = !busy && text.isNotBlank(), onClick = { onConfirm(text.trim()) }) { Text(stringResource(R.string.workspace_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun PluginMessageContent(block: PluginMessageBlock) {
    when (block) {
        is PluginMessageBlock.Text -> MarkdownContent(text = block.text, color = MaterialTheme.colorScheme.onSurface)
        is PluginMessageBlock.Reasoning -> MarkdownContent(text = block.text, color = MaterialTheme.colorScheme.onSurface)
        is PluginMessageBlock.Notice -> Text(block.text, style = MaterialTheme.typography.bodySmall)
        is PluginMessageBlock.Attachment -> Text(block.name ?: block.path.orEmpty(), style = MaterialTheme.typography.bodyMedium)
        is PluginMessageBlock.Tool -> SettingsGroup { Column(Modifier.padding(Spacing.md)) {
            Text("${block.name} · ${block.status}", style = MaterialTheme.typography.labelLarge)
            block.input?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            block.output?.let { MarkdownContent(text = it, color = MaterialTheme.colorScheme.onSurface) }
        } }
    }
}
