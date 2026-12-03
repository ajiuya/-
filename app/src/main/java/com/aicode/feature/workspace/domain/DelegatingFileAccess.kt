package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import dagger.Lazy
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [FileAccessProvider] 的委托层：同时持有本地与远程两套实现，每次方法调用时按
 * [ExecutionModeHolder.currentMode] 转发到对应实现。
 *
 * 这样 Hilt 注入时机不再影响最终行为——无论 [FileAccessProvider] 在何时被首次注入，
 * 真正读写文件时才读取当前模式。
 */
@Singleton
class DelegatingFileAccess @Inject constructor(
    private val modeHolder: ExecutionModeHolder,
    private val localFileAccess: LocalFileAccess,
    private val remoteSftpFileAccess: RemoteSftpFileAccess,
    private val localFolders: LocalFolderGrantRepository,
    private val backendRegistry: ExecutionBackendRegistry? = null,
    private val workspaces: Lazy<WorkspaceRepository>? = null
) : FileAccessProvider {

    private fun delegate(): FileAccessProvider {
        WorkspaceExecutionContext.current()?.let {
            it.checkCurrent()
            if (it.executionBackend?.capabilities?.filesystem == false) {
                throw UnsupportedOperationException("This execution backend does not support files")
            }
            return it.fileAccess
        }
        if (backendRegistry?.activeBackend?.value?.let { WorkspaceRef.kindOf(it.instanceId) == WorkspaceRef.BackendKind.PLUGIN } == true ||
            workspaces?.get()?.selection?.value?.workspace?.type == WorkspaceType.PLUGIN) {
            throw java.util.concurrent.CancellationException("A captured plugin file backend is required")
        }
        return if (modeHolder.currentMode() == ExecutionMode.REMOTE_SSH) remoteSftpFileAccess else localFileAccess
    }

    private fun baseIdentity(base: FileAccessProvider, localFolder: Boolean = false): String = try {
        base.cacheIdentity()
    } catch (required: LocalRuntimeAuthorizationRequired) {
        if (!localFolder || WorkspaceExecutionContext.current() != null || modeHolder.currentMode() != ExecutionMode.LOCAL_PROOT) {
            throw required
        }
        "local-folder-only:local-chroot"
    }

    private fun pathDelegate(path: String): FileAccessProvider {
        if (!isLocalFolderPath(path)) return delegate()
        val execution = WorkspaceExecutionContext.current()
        if (execution?.workspaceRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN) {
            throw java.io.IOException("Plugin and device files require an explicit captured file transfer")
        }
        val roots = execution?.localFolderSnapshot ?: localFolders.snapshot()
        roots.rootFor(path)
        val base = delegate()
        val identity = baseIdentity(base, localFolder = true)
        val modeRevision = modeHolder.modeSelectionRevision
        return InternalLocalFolderAccess(roots, execution) {
            execution?.checkCurrent()
            if (modeHolder.modeSelectionRevision != modeRevision ||
                delegate() !== base || baseIdentity(base, localFolder = true) != identity) {
                throw java.util.concurrent.CancellationException("File execution source changed")
            }
        }
    }

    private fun pairDelegate(path: String, newPath: String): FileAccessProvider {
        if (!isLocalFolderPath(path) && !isLocalFolderPath(newPath)) return delegate()
        if (isLocalFolderPath(path) != isLocalFolderPath(newPath)) {
            throw java.io.IOException("Cross-backend operations require a captured file transfer")
        }
        val source = pathDelegate(path)
        (WorkspaceExecutionContext.current()?.localFolderSnapshot ?: localFolders.snapshot()).rootFor(newPath)
        return source
    }

    internal fun capturePathSource(path: String): FilePathSource {
        val execution = WorkspaceExecutionContext.current()
        val base = delegate()
        val expected = baseIdentity(base, isLocalFolderPath(path))
        val modeRevision = modeHolder.modeSelectionRevision
        val roots = if (isLocalFolderPath(path)) execution?.localFolderSnapshot ?: localFolders.snapshot() else null
        val grant = roots?.rootFor(path)?.grant
        val identity = grant?.let { "$expected:local-folder:${it.id}:${it.epoch}:${roots.revision}" } ?: expected
        fun checkBase() {
            execution?.checkCurrent()
            if (modeHolder.modeSelectionRevision != modeRevision ||
                delegate() !== base || baseIdentity(base, isLocalFolderPath(path)) != expected) {
                throw java.util.concurrent.CancellationException("File execution source changed")
            }
        }
        return FilePathSource(identity, expected, verifyAuthorization = {
            checkBase()
            roots?.rootFor(path)
        }) {
            checkBase()
            roots?.rootFor(path, verifyAuthorization = false)
        }.also { it.checkCurrent() }
    }

    override fun cacheIdentity(): String = delegate().cacheIdentity()

    override fun agentConfigSourceIdentity(): String = delegate().agentConfigSourceIdentity()

    override fun agentConfigSnapshot(root: String, kind: AgentConfigKind, forceRefresh: Boolean): AgentConfigSnapshot? =
        use(root) { it.agentConfigSnapshot(root, kind, forceRefresh) }

    override fun invalidateAgentConfig(path: String) = use(path) { it.invalidateAgentConfig(path) }

    override fun openRead(path: String): InputStream = openRead(path, baseIdentity(delegate(), isLocalFolderPath(path)))

    override fun openRead(path: String, expectedCacheIdentity: String): InputStream {
        val execution = WorkspaceExecutionContext.current()
        val base = delegate()
        val source = pathDelegate(path)
        val modeRevision = modeHolder.modeSelectionRevision
        fun checkSource() {
            execution?.checkCurrent()
            if (modeHolder.modeSelectionRevision != modeRevision ||
                delegate() !== base || baseIdentity(base, isLocalFolderPath(path)) != expectedCacheIdentity) {
                throw java.util.concurrent.CancellationException("File execution mode changed")
            }
        }
        checkSource()
        val sourceIdentity = if (source is InternalLocalFolderAccess) source.cacheIdentity() else expectedCacheIdentity
        val input = source.openRead(path, sourceIdentity)
        return try {
            checkSource()
            val checked = identityCheckedRead(input, ::checkSource)
            execution?.protectRead(checked) ?: checked
        } catch (failure: Throwable) {
            runCatching { input.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun <T> use(path: String, block: (FileAccessProvider) -> T): T {
        val execution = WorkspaceExecutionContext.current()
        val backend = pathDelegate(path)
        execution?.checkCurrent()
        return block(backend).also { execution?.checkCurrent() }
    }

    private fun <T> usePair(path: String, newPath: String, block: (FileAccessProvider) -> T): T {
        val execution = WorkspaceExecutionContext.current()
        val backend = pairDelegate(path, newPath)
        execution?.checkCurrent()
        return block(backend).also { execution?.checkCurrent() }
    }

    override fun readFile(path: String): String = use(path) { it.readFile(path) }

    override fun readLines(path: String): Sequence<String> {
        val execution = WorkspaceExecutionContext.current()
        val source = use(path) { it.readLines(path) }
        fun <T> checked(block: () -> T): T = if (execution != null) execution.useCaptured(block) else block()
        return Sequence {
            val iterator = checked { source.iterator() }
            object : Iterator<String> {
                override fun hasNext(): Boolean = checked { iterator.hasNext() }
                override fun next(): String = checked { iterator.next() }
            }
        }
    }

    override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) =
        use(path) { it.writeFile(path, content, overwrite, encoding) }

    override fun exists(path: String): Boolean = use(path) { it.exists(path) }

    override fun isDirectory(path: String): Boolean = use(path) { it.isDirectory(path) }

    override fun isFile(path: String): Boolean = use(path) { it.isFile(path) }

    override fun fileSize(path: String): Long = use(path) { it.fileSize(path) }

    override fun lastModified(path: String): Long = use(path) { it.lastModified(path) }

    override fun fingerprint(path: String): String? = use(path) { it.fingerprint(path) }

    override fun permissions(path: String): String = use(path) { it.permissions(path) }

    override fun listFiles(path: String): List<FileEntry> = use(path) { it.listFiles(path) }

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> =
        use(path) { it.listFilesRecursive(path, maxDepth) }

    override fun readBytes(path: String): ByteArray = use(path) { it.readBytes(path) }

    override fun readBytes(path: String, maxBytes: Long): ByteArray {
        require(maxBytes in 0..Int.MAX_VALUE.toLong())
        val execution = WorkspaceExecutionContext.current()
        val base = delegate()
        val source = pathDelegate(path)
        val identity = baseIdentity(base, isLocalFolderPath(path))
        val modeRevision = modeHolder.modeSelectionRevision
        fun checkSource() {
            execution?.checkCurrent()
            if (modeHolder.modeSelectionRevision != modeRevision ||
                delegate() !== base || baseIdentity(base, isLocalFolderPath(path)) != identity) {
                throw java.util.concurrent.CancellationException("File execution source changed")
            }
        }
        checkSource()
        return source.readBytes(path, maxBytes).also { checkSource() }
    }

    override fun resolvePath(path: String, followFinalLink: Boolean): String =
        use(path) { it.resolvePath(path, followFinalLink) }

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) =
        use(path) { it.writeBytes(path, bytes, overwrite) }

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long =
        use(path) { backend ->
            val execution = WorkspaceExecutionContext.current()
            backend.writeStream(path, identityCheckedRead(input) { execution?.checkCurrent() }, overwrite)
        }

    override fun copyToLocal(path: String): File = use(path) { it.copyToLocal(path) }

    override fun delete(path: String) = use(path) { it.delete(path) }

    override fun deleteRecursively(path: String) = use(path) { it.deleteRecursively(path) }

    override fun rename(path: String, newPath: String) = usePair(path, newPath) { it.rename(path, newPath) }

    override fun copy(path: String, newPath: String, overwrite: Boolean) = usePair(path, newPath) { it.copy(path, newPath, overwrite) }

    override fun move(path: String, newPath: String, overwrite: Boolean) = usePair(path, newPath) { it.move(path, newPath, overwrite) }

    override fun mkdirs(path: String) = use(path) { it.mkdirs(path) }

    override fun parentPath(path: String): String? = use(path) { it.parentPath(path) }

    override fun toDisplayPath(path: String): String = use(path) { it.toDisplayPath(path) }
}
