package com.aicode.feature.agent.domain.tool.container

import android.content.Context
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryFiles
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.terminal.domain.TabFinishedEvent
import com.aicode.feature.terminal.domain.TabInfo
import com.aicode.feature.terminal.domain.TerminalCloseResult
import com.aicode.feature.terminal.domain.TerminalSessionProvider
import com.aicode.feature.terminal.domain.TerminalTaskRecord
import com.aicode.feature.terminal.domain.TerminalTaskScope
import com.aicode.feature.terminal.domain.TerminalTaskScopeResolver
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow

internal class TerminalIncrementalOutputFixture(context: Context, dispatcher: CoroutineDispatcher) {
    val provider = IncrementalTerminalProvider()
    val files = IncrementalHistoryFiles()
    val history = TerminalTaskHistoryRepository(files, dispatcher)
    val cursor = TerminalOutputCursor()
    var historyScope: TerminalTaskScope? = null
    var scopeCaptures = 0
    val resolver = mockk<TerminalTaskScopeResolver> {
        coEvery { capture() } coAnswers { scopeCaptures++; historyScope }
    }
    val tool = TerminalSessionTool(provider, history, resolver, cursor, context)
}

internal fun incrementalExecution(
    mode: ExecutionMode,
    identity: String,
    check: () -> Unit = {}
): WorkspaceExecutionContext = WorkspaceExecutionContext(
    mode = mode,
    fileCacheIdentity = identity,
    fileAccess = mockk(),
    localMapping = null,
    remoteSource = null,
    checkSource = check
)

internal class IncrementalTerminalProvider : TerminalSessionProvider {
    internal data class State(var tab: TabInfo, var output: String?)
    private data class Key(val owner: RuntimeOwner, val mode: ExecutionMode?, val source: String?, val id: String)

    private val states = linkedMapOf<Key, State>()
    val calls = mutableListOf<String>()
    var startOutput: String? = "started\n"
    var startRunning = false
    var startId = "term-1"
    var startFailure: Throwable? = null
    var sendSuffix = "sent\n"
    var sendAccepted = true
    var sendFailure: Throwable? = null
    var readFailure: Throwable? = null
    var closeFailure: Throwable? = null
    var closeResult: TerminalCloseResult? = TerminalCloseResult()
    var removeOnClose = true
    var onRead: ((String) -> Unit)? = null
    var onList: (() -> Unit)? = null
    var onSend: (() -> Unit)? = null
    override val tabFinishedEvents = MutableSharedFlow<TabFinishedEvent>()

    fun put(
        owner: RuntimeOwner,
        output: String?,
        id: String = "term-1",
        execution: WorkspaceExecutionContext? = null,
        task: TabInfo? = null
    ): State = State(
        task ?: TabInfo(id, id, true, true, "fake-command", runtimeOwner = owner),
        output
    ).also { states[key(owner, id, execution)] = it }

    fun remove(owner: RuntimeOwner, id: String = "term-1", execution: WorkspaceExecutionContext? = null): State? =
        states.remove(key(owner, id, execution))

    fun restore(owner: RuntimeOwner, state: State, execution: WorkspaceExecutionContext? = null) {
        states[key(owner, state.tab.id, execution)] = state
    }

    override suspend fun startOwnedBackgroundCommand(command: String, title: String?, notify: Boolean, owner: RuntimeOwner): String {
        calls += "start:$command"
        startFailure?.let { throw it }
        val execution = WorkspaceExecutionContext.current()
        put(owner, startOutput, startId, execution, TabInfo(
            startId, title ?: startId, true, startRunning, command, runtimeOwner = owner
        ))
        return startId
    }

    override fun listOwnedTabs(owner: RuntimeOwner): List<TabInfo> {
        calls += "list"
        val execution = WorkspaceExecutionContext.current()
        val list = states.filterKeys {
            it.owner == owner && it.mode == execution?.mode && it.source == execution?.fileCacheIdentity
        }.values.map { it.tab }
        onList?.invoke()
        return list
    }

    override fun getOwnedTabOutput(id: String, owner: RuntimeOwner): String? {
        calls += "read:$id"
        readFailure?.let { throw it }
        val output = states[key(owner, id, WorkspaceExecutionContext.current())]?.output
        onRead?.invoke(id)
        return output
    }

    override fun sendOwnedInput(id: String, owner: RuntimeOwner, input: String, appendNewline: Boolean): Boolean {
        calls += "send:$id:$input:$appendNewline"
        sendFailure?.let { throw it }
        if (!sendAccepted) return false
        val state = states[key(owner, id, WorkspaceExecutionContext.current())] ?: return false
        state.output = state.output?.plus(sendSuffix)
        onSend?.invoke()
        return true
    }

    override fun writeOwnedBytes(id: String, owner: RuntimeOwner, vararg bytes: Int): Boolean {
        calls += "key:$id"
        return states.containsKey(key(owner, id, WorkspaceExecutionContext.current()))
    }

    override suspend fun closeOwnedTab(id: String, owner: RuntimeOwner): TerminalCloseResult? {
        calls += "close:$id"
        closeFailure?.let { throw it }
        val key = key(owner, id, WorkspaceExecutionContext.current())
        if (key !in states) return null
        if (removeOnClose) states.remove(key)
        return closeResult
    }

    override suspend fun startBackgroundCommand(command: String, title: String?, notify: Boolean, sourceSessionId: String?): String =
        error("Unowned start must not be used")
    override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean = error("Unowned send must not be used")
    override fun writeToTab(id: String, text: String): Boolean = error("Unowned write must not be used")
    override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean = error("Unowned key must not be used")
    override fun getTabOutput(id: String): String? = error("Unowned read must not be used")
    override fun listTabs(): List<TabInfo> = error("Unowned list must not be used")
    override fun closeTab(id: String): Boolean = error("Unowned close must not be used")

    private fun key(owner: RuntimeOwner, id: String, execution: WorkspaceExecutionContext?) =
        Key(owner, execution?.mode, execution?.fileCacheIdentity, id)
}

internal class IncrementalHistoryFiles : TerminalTaskHistoryFiles {
    val records = linkedMapOf<String, TerminalTaskRecord>()
    val calls = mutableListOf<String>()
    override fun ids(): List<String> { calls += "ids"; return records.keys.toList() }
    override fun read(historyId: String): TerminalTaskRecord {
        calls += "read:$historyId"
        return records.getValue(historyId)
    }
    override fun write(record: TerminalTaskRecord) { calls += "write:${record.historyId}"; records[record.historyId] = record }
    override fun delete(historyId: String) { calls += "delete:$historyId"; records.remove(historyId) }
}
