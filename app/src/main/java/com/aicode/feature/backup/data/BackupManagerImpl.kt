package com.aicode.feature.backup.data

import android.content.Context
import androidx.room.withTransaction
import com.aicode.core.security.KeystoreCipher
import com.aicode.core.util.FileLogger
import com.aicode.core.util.GitIgnoreMatcher
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.RecoverySessionGate
import com.aicode.feature.agent.data.local.dao.SubAgentInteractionDao
import com.aicode.feature.agent.data.local.dao.TodoItemDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import com.aicode.feature.agent.data.local.entity.TodoItemEntity
import com.aicode.feature.agent.domain.mcp.McpConfigRepository
import com.aicode.feature.agent.domain.mcp.McpManager
import com.aicode.feature.agent.domain.memory.ProjectMemoryJournal
import com.aicode.feature.agent.domain.permission.PermissionRulesRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.backup.domain.AgentMessageDto
import com.aicode.feature.backup.domain.BackupCrypto
import com.aicode.feature.backup.domain.BackupDecryptionException
import com.aicode.feature.backup.domain.BackupManager
import com.aicode.feature.backup.domain.BackupMetadata
import com.aicode.feature.backup.domain.BackupOptions
import com.aicode.feature.backup.domain.BackupContentKind
import com.aicode.feature.backup.domain.BackupContentRestoreSelection
import com.aicode.feature.backup.domain.PluginBackupSectionResult
import com.aicode.feature.backup.domain.PluginBackupSectionStatus
import com.aicode.feature.backup.domain.BackupSnapshot
import com.aicode.feature.backup.domain.ChatSessionDto
import com.aicode.feature.backup.domain.ImportPreview
import com.aicode.feature.backup.domain.ProviderDto
import com.aicode.feature.backup.domain.RemoteConnectionDto
import com.aicode.feature.backup.domain.RemoteMountDto
import com.aicode.feature.backup.domain.RestoreStats
import com.aicode.feature.backup.domain.SubAgentInteractionDto
import com.aicode.feature.backup.domain.TodoItemDto
import com.aicode.feature.backup.domain.WorkspaceBackupMeta
import com.aicode.feature.backup.domain.PluginBackupSectionMeta
import com.aicode.feature.plugin.runtime.PluginBackupArchiveService
import com.aicode.feature.plugin.runtime.PluginBackupArchiveException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.aicode.feature.backup.domain.toMetadata
import com.aicode.feature.settings.data.local.dao.AIProviderDao
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.aicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.aicode.feature.settings.data.repository.ChatBubbleSettingsRepository
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.aicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.aicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.aicode.feature.settings.data.repository.LogSettingsRepository
import com.aicode.feature.settings.data.repository.SyncSettingsRepository
import com.aicode.feature.settings.data.repository.ThemeSettingsRepository
import com.aicode.feature.settings.data.repository.VisionModelSettingsRepository
import com.aicode.feature.settings.domain.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.aicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.aicode.feature.workspace.data.local.entity.RemoteMountEntity
import com.aicode.feature.workspace.data.repository.PluginLaunchDirectory
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.RemoteProtocol
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BackupManagerImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val aiProviderDao: AIProviderDao,
    private val remoteConnectionDao: RemoteConnectionDao,
    private val chatSessionDao: ChatSessionDao,
    private val agentMessageDao: AgentMessageDao,
    private val todoItemDao: TodoItemDao,
    private val mcpConfigRepository: McpConfigRepository,
    private val mcpManager: McpManager,
    private val permissionRulesRepository: PermissionRulesRepository,
    private val themeSettingsRepository: ThemeSettingsRepository,
    private val keepaliveSettingsRepository: KeepaliveSettingsRepository,
    private val liveNotificationSettingsRepository: LiveNotificationSettingsRepository,
    private val approvalNotificationSettingsRepository: ApprovalNotificationSettingsRepository,
    private val screenOnSettingsRepository: ScreenOnSettingsRepository,
    private val agentSoundSettingsRepository: AgentSoundSettingsRepository,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val logSettingsRepository: LogSettingsRepository,
    private val visionModelSettingsRepository: VisionModelSettingsRepository,
    private val compactionModelSettingsRepository: CompactionModelSettingsRepository,
    private val syncSettingsRepository: SyncSettingsRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val backgroundSettingsRepository: BackgroundSettingsRepository,
    private val chatBubbleSettingsRepository: ChatBubbleSettingsRepository,
    private val subAgentInteractionDao: SubAgentInteractionDao,
    private val projectMemoryJournal: ProjectMemoryJournal,
    private val recoveryRepository: RecoveryRepository,
    private val agentDatabase: AgentDatabase,
    private val pluginArchives: PluginBackupArchiveService,
    private val backupContent: BackupContentService
) : BackupManager {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private fun currentSchemaVersion(): Int = AgentDatabase.SCHEMA_VERSION

    private fun appVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    override suspend fun export(password: CharArray?, options: BackupOptions, output: OutputStream) {
        withContext(Dispatchers.IO) {
            val pw = password?.takeIf { it.isNotEmpty() }
            if (pw == null) {
                writeTarGz(output, options)
                return@withContext
            }
            val temp = createTempFile()
            try {
                FileOutputStream(temp).buffered().use { writeTarGz(it, options) }
                FileInputStream(temp).buffered().use { input ->
                    BackupCrypto.encryptStream(input, output, pw)
                }
            } finally {
                temp.delete()
            }
        }
    }

    override suspend fun prepareImport(input: InputStream, password: CharArray?): File = withContext(Dispatchers.IO) {
        val temp = createTempFile()
        try {
            FileOutputStream(temp).buffered().use { output ->
                val source = input.buffered()
                val pw = password?.takeIf { it.isNotEmpty() }
                if (pw == null) source.copyTo(output) else BackupCrypto.decryptStream(source, output, pw)
            }
            temp
        } catch (e: Throwable) {
            temp.delete()
            throw e
        }
    }

    override suspend fun exportSession(sessionId: String, output: OutputStream) {
        withContext(Dispatchers.IO) {
            val session = chatSessionDao.getById(sessionId) ?: error("Session not found: $sessionId")
            val sessions = listOf(session) + chatSessionDao.getSubSessionsByParentOnce(sessionId)
            check(sessions.all { it.backendInstanceId == session.backendInstanceId && it.workspaceId == session.workspaceId }) {
                "Session backup subtree contains a different workspace identity"
            }
            val temp = createTempFile()
            try {
                FileOutputStream(temp).use { fos ->
                    GzipCompressorOutputStream(fos).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                            writeMetadataEntry(tar, BackupMetadata(
                                schemaVersion = currentSchemaVersion(),
                                appVersion = appVersionName(),
                                createdAt = System.currentTimeMillis()
                            ))
                            writeJsonlFileEntry(tar, FILE_SESSIONS) { writer ->
                                sessions.forEach { writer.writeLine(json.encodeToString(ChatSessionDto.serializer(), it.toDto())) }
                            }
                            writeJsonlFileEntry(tar, FILE_MESSAGES) { writer ->
                                sessions.forEach { included ->
                                    var lastTs = 0L
                                    var lastId = ""
                                    while (true) {
                                        val batch = agentMessageDao.getPageBySessionAfter(included.id, lastTs, lastId, PAGE_SIZE)
                                        if (batch.isEmpty()) break
                                        batch.forEach { writer.writeLine(json.encodeToString(AgentMessageDto.serializer(), it.toDto())) }
                                        lastTs = batch.last().timestamp
                                        lastId = batch.last().id
                                    }
                                }
                            }
                            writeJsonlFileEntry(tar, FILE_TODOS) { writer ->
                                sessions.forEach { included ->
                                    var lastTs = 0L
                                    var lastId = ""
                                    while (true) {
                                        val batch = todoItemDao.getBySessionPageAfter(included.id, lastTs, lastId, PAGE_SIZE)
                                        if (batch.isEmpty()) break
                                        batch.forEach { writer.writeLine(json.encodeToString(TodoItemDto.serializer(), it.toDto())) }
                                        lastTs = batch.last().createdAt
                                        lastId = batch.last().id
                                    }
                                }
                            }
                            writeJsonlFileEntry(tar, FILE_INTERACTIONS) { writer ->
                                var lastTs = 0L
                                var lastId = ""
                                while (true) {
                                    val batch = subAgentInteractionDao.getPageByParentAfter(sessionId, lastTs, lastId, PAGE_SIZE)
                                    if (batch.isEmpty()) break
                                    batch.forEach { writer.writeLine(json.encodeToString(SubAgentInteractionDto.serializer(), it.toDto())) }
                                    lastTs = batch.last().timestamp
                                    lastId = batch.last().id
                                }
                            }
                        }
                    }
                }
                FileInputStream(temp).use { it.copyTo(output) }
            } finally {
                temp.delete()
            }
        }
    }

    override suspend fun availablePluginSections(): List<PluginBackupSectionMeta> = pluginArchives.available()

    override suspend fun import(
        input: InputStream,
        password: CharArray?,
        selectedWorkspaces: Set<String>?,
        selectedPluginIds: Set<String>,
        contentSelection: BackupContentRestoreSelection
    ): Result<RestoreStats> {
        val pw = password?.takeIf { it.isNotEmpty() }
        return withContext(Dispatchers.IO) {
            FileLogger.i(TAG, "导入备份开始（${if (pw != null) "加密" else "明文"}${if (selectedWorkspaces != null) "，勾选工作区=${selectedWorkspaces.size}个" else "，全量"}）")
            runCatching {
                val prepared = prepareImport(input, pw)
                var checkedContent: ContentPreflight? = null
                try {
                    val validatedContent = preflightContent(prepared, contentSelection)
                    checkedContent = validatedContent
                    FileInputStream(prepared).buffered().use { verified ->
                        openTar(verified, null).use { source ->
                            restoreFromTar(source.tar, selectedWorkspaces, selectedPluginIds, contentSelection, validatedContent)
                        }
                    }
                } finally {
                    backupContent.cleanupImport(checkedContent?.sections)
                    prepared.delete()
                }
            }
            .onSuccess { FileLogger.i(TAG, "导入备份完成：$it") }
            .onFailure { FileLogger.e(TAG, "导入备份失败", it) }
            .recoverCatching { e -> mapImportError(e, pw) }
        }
    }

    override suspend fun previewImport(input: InputStream, password: CharArray?): Result<ImportPreview> {
        val pw = password?.takeIf { it.isNotEmpty() }
        return withContext(Dispatchers.IO) {
            FileLogger.i(TAG, "导入预览开始（${if (pw != null) "加密" else "明文"}）")
            runCatching {
                openTar(input, pw).use { source ->
                    val tar = source.tar
                    var workspaces: List<WorkspaceBackupMeta> = emptyList()
                    var pluginSections: List<PluginBackupSectionMeta> = emptyList()
                    var legacy = false
                    var entries = 0
                    var entry = tar.nextEntry
                    while (entry != null) {
                        if (entry.name == FILE_METADATA) {
                            require(!legacy)
                            val plain = readMetadata(tar, entry)
                            val metadata = json.decodeFromString(BackupMetadata.serializer(), String(plain, Charsets.UTF_8))
                            checkVersion(metadata.schemaVersion)
                            backupContent.validateMetadata(metadata.contentFormatVersion, metadata.contentSections)
                            val hasRemote = metadata.contentSections.any {
                                it.location == com.aicode.feature.backup.domain.BackupContentLocation.SSH_GLOBAL ||
                                    it.location == com.aicode.feature.backup.domain.BackupContentLocation.SSH_PROJECT
                            }
                            return@use ImportPreview(metadata.workspaces, metadata.pluginSections, metadata.contentSections,
                                if (hasRemote) backupContent.currentRemoteTarget() else null)
                        }
                        if (entry.name == FILE_LEGACY_SNAPSHOT) {
                            require(entries == 0 && !legacy)
                            readLegacySnapshot(tar, entry)
                            legacy = true
                        } else if (legacy) {
                            throw IllegalArgumentException("Legacy snapshots cannot contain other entries")
                        }
                        entries++
                        entry = tar.nextEntry
                    }
                    require(legacy) { "Backup metadata is missing" }
                    ImportPreview(workspaces, pluginSections)
                }
            }
            .onSuccess { FileLogger.i(TAG, "导入预览完成：${it.workspaces.size} 个工作区") }
            .onFailure { FileLogger.e(TAG, "导入预览失败", it) }
            .recoverCatching { e -> mapImportError(e, pw) }
        }
    }

    /** 把导入异常映射为用户可读的 IllegalArgumentException（解密异常原样抛出）。 */
    private fun mapImportError(e: Throwable, pw: CharArray?): Nothing {
        when (e) {
            is CancellationException -> throw e
            is PluginBackupArchiveException -> throw e
            is BackupDecryptionException -> throw e
            is IllegalStateException -> throw e
            else -> throw IllegalArgumentException(
                if (pw != null) {
                    "备份文件已损坏，或口令与备份文件不匹配"
                } else {
                    "不是有效的 AiCode 备份文件；如果这是加密备份，请输入导出口令"
                },
                e
            )
        }
    }

    /** 打开 tar 流：先按需解密到临时文件，再解压；调用方负责 [TarSource.close]。 */
    private fun openTar(input: InputStream, pw: CharArray?): TarSource {
        if (pw == null) {
            FileLogger.i(TAG, "明文备份：直接解压 tar.gz")
            val p = BufferedInputStream(input)
            val gz = GzipCompressorInputStream(p)
            return TarSource(TarArchiveInputStream(gz), null)
        }
        FileLogger.i(TAG, "加密备份：先解密到临时文件")
        val temp = createTempFile()
        try {
            BufferedInputStream(input).use { src ->
                FileOutputStream(temp).buffered().use { dst -> BackupCrypto.decryptStream(src, dst, pw) }
            }
            val p = FileInputStream(temp).buffered()
            val gz = GzipCompressorInputStream(p)
            return TarSource(TarArchiveInputStream(gz), temp)
        } catch (e: Throwable) {
            temp.delete()
            throw e
        }
    }

    // ── 导出辅助 ──────────────────────────────────────────────

    private suspend fun writeTarGz(output: OutputStream, options: BackupOptions) {
        val pluginSections = pluginArchives.prepareExport(options.pluginIds)
        var contentExport: BackupContentService.Export? = null
        try {
        val preparedContent = if (options.memories || options.skills || options.prompts || options.plugins) {
            backupContent.prepareExport(options)
        } else null
        contentExport = preparedContent
        val stream = object : FilterOutputStream(output) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                out.write(bytes, offset, length)
            }

            override fun close() {
                flush()
            }
        }
        stream.buffered().use { fos ->
            GzipCompressorOutputStream(fos).use { gz ->
                TarArchiveOutputStream(gz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                    writeMetadataEntry(tar, buildMetadata(options).copy(
                        pluginSections = pluginSections.map { it.metadata },
                        contentSections = preparedContent?.sections?.map { it.metadata }.orEmpty()
                    ))
                    pluginSections.forEach { pluginArchives.writeExport(tar, it) }
                    preparedContent?.let { backupContent.writeExport(tar, it) }
                    if (options.workspaceFiles) {
                        writeWorkspaceEntries(tar)
                    }
                    if (options.chatHistory) {
                        writeJsonlFileEntry(tar, FILE_SESSIONS) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = chatSessionDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(ChatSessionDto.serializer(), it.toDto())) }
                                lastTs = batch.last().updatedAt
                                lastId = batch.last().id
                            }
                        }
                        writeJsonlFileEntry(tar, FILE_MESSAGES) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = agentMessageDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(AgentMessageDto.serializer(), it.toDto())) }
                                lastTs = batch.last().timestamp
                                lastId = batch.last().id
                            }
                        }
                        writeJsonlFileEntry(tar, FILE_TODOS) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = todoItemDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(TodoItemDto.serializer(), it.toDto())) }
                                lastTs = batch.last().createdAt
                                lastId = batch.last().id
                            }
                        }
                        writeJsonlFileEntry(tar, FILE_INTERACTIONS) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = subAgentInteractionDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(SubAgentInteractionDto.serializer(), it.toDto())) }
                                lastTs = batch.last().timestamp
                                lastId = batch.last().id
                            }
                        }
                        writeTarEntry(tar, FILE_PROJECT_JOURNAL_HISTORY, projectMemoryJournal.exportHistory().toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
        } finally {
            backupContent.cleanupExport(contentExport)
            pluginArchives.cleanup(pluginSections)
        }
    }

    private suspend fun buildMetadata(options: BackupOptions): BackupMetadata = BackupMetadata(
        schemaVersion = currentSchemaVersion(),
        appVersion = appVersionName(),
        createdAt = System.currentTimeMillis(),
        providers = if (options.providers) aiProviderDao.getAllProvidersOnce().map { it.toDto() } else emptyList(),
        remoteConnections = if (options.remoteConnections) remoteConnectionDao.getAllConnectionsOnce().map { it.toDto() } else emptyList(),
        remoteMounts = if (options.remoteConnections) remoteConnectionDao.getAllMountsOnce().map { it.toDto() } else emptyList(),
        mcpServers = if (options.mcpServers) mcpConfigRepository.getGlobalServers() else emptyList(),
        globalPermissionRules = if (options.permissionRules) permissionRulesRepository.getGlobalRulesOnce() else emptyList(),
        themeMode = if (options.appSettings) themeSettingsRepository.snapshot() else null,
        themePresetId = if (options.appSettings) themeSettingsRepository.presetSnapshot() else null,
        dynamicColorEnabled = if (options.appSettings) themeSettingsRepository.dynamicColorSnapshot() else false,
        keepaliveEnabled = if (options.appSettings) keepaliveSettingsRepository.snapshot() else false,
        liveNotificationEnabled = if (options.appSettings) liveNotificationSettingsRepository.snapshot() else false,
        approvalNotificationEnabled = if (options.appSettings) approvalNotificationSettingsRepository.snapshot() else false,
        screenOnEnabled = if (options.appSettings) screenOnSettingsRepository.snapshot() else false,
        agentSoundEnabled = if (options.appSettings) agentSoundSettingsRepository.snapshot() else false,
        autoRemoveStaleModels = if (options.appSettings) generalSettingsRepository.autoRemoveStaleModelsSnapshot() else true,
        startupSessionMode = if (options.appSettings) generalSettingsRepository.startupSessionModeSnapshot() else null,
        firstByteTimeoutSec = if (options.appSettings) generalSettingsRepository.firstByteTimeoutSecSnapshot() else 300,
        streamIdleTimeoutSec = if (options.appSettings) generalSettingsRepository.streamIdleTimeoutSecSnapshot() else 0,
        maxNetworkRetries = if (options.appSettings) generalSettingsRepository.maxNetworkRetriesSnapshot() else 6,
        enterToSend = if (options.appSettings) generalSettingsRepository.enterToSendSnapshot() else false,
        compactionThresholdPercent = if (options.appSettings) generalSettingsRepository.compactionThresholdPercentSnapshot() else 90,
        compactionReasoningEffort = if (options.appSettings) generalSettingsRepository.compactionReasoningEffortSnapshot() else null,
        sendFileMaxSizeMb = if (options.appSettings) generalSettingsRepository.sendFileMaxSizeMbSnapshot() else 100,
        deleteExternalWorkspaceSessions = if (options.appSettings) generalSettingsRepository.deleteExternalWorkspaceSessionsSnapshot() else false,
        logLevel = if (options.appSettings) logSettingsRepository.snapshot() else null,
        visionProviderId = if (options.appSettings) visionModelSettingsRepository.getVisionProviderId() else "",
        visionModel = if (options.appSettings) visionModelSettingsRepository.getVisionModel() else "",
        compactionProviderId = if (options.appSettings) compactionModelSettingsRepository.getCompactionProviderId() else "",
        compactionModel = if (options.appSettings) compactionModelSettingsRepository.getCompactionModel() else "",
        syncSettings = if (options.appSettings) syncSettingsRepository.snapshot() else null,
        workspaces = if (options.workspaceFiles) collectWorkspaceMetas() else emptyList(),
        includesAppSettings = options.appSettings,
        chatTextScale = if (options.appSettings) themeSettingsRepository.chatTextScaleSnapshot() else null,
        chatBackgroundAlpha = if (options.appSettings) backgroundSettingsRepository.chatAlphaSnapshot() else null,
        typewriterCharsPerSecond = if (options.appSettings) generalSettingsRepository.typewriterCharsPerSecond() else null,
        autoExpandReasoning = if (options.appSettings) generalSettingsRepository.autoExpandReasoning() else null,
        userChatBubbleStyleId = if (options.appSettings) chatBubbleSettingsRepository.userStyleSnapshot().id else null,
        assistantChatBubbleStyleId = if (options.appSettings) chatBubbleSettingsRepository.assistantStyleSnapshot().id else null
    )

    private data class WorkspaceIdentity(val backendInstanceId: String?, val workspaceId: String?) {
        fun matches(session: ChatSessionEntity): Boolean =
            backendInstanceId == session.backendInstanceId && workspaceId == session.workspaceId
    }

    private data class ContentPreflight(
        val metadata: BackupMetadata?,
        val sections: BackupContentService.Import?,
        val sessionIdentities: Map<String, WorkspaceIdentity>
    )

    private suspend fun validateSessionSources(
        dtos: List<ChatSessionDto>,
        identities: MutableMap<String, WorkspaceIdentity>,
        parents: MutableMap<String, String?>
    ) {
        dtos.forEach { dto ->
            dto.validateWorkspaceIdentity()
            val identity = WorkspaceIdentity(dto.backendInstanceId, dto.workspaceId)
            val previous = identities.putIfAbsent(dto.id, identity)
            check(previous == null || previous == identity) { "Backup contains conflicting session workspace identities" }
            check(!parents.containsKey(dto.id) || parents[dto.id] == dto.parentId) { "Backup contains conflicting session parents" }
            parents[dto.id] = dto.parentId
            val existing = chatSessionDao.getById(dto.id)
            check(existing == null || identity.matches(existing)) { "Backup session workspace identity does not match existing session" }
        }
    }

    private suspend fun validateSessionSourceTree(
        identities: Map<String, WorkspaceIdentity>,
        parents: Map<String, String?>
    ) {
        for ((id, identity) in identities) {
            val existing = chatSessionDao.getById(id)
            check(existing == null || identity.matches(existing)) { "Backup session workspace identity changed during validation" }
            for (parentId in listOfNotNull(parents[id], existing?.parentId).distinct()) {
                val archivedParent = identities[parentId]
                check(archivedParent == null || archivedParent == identity) { "Backup child workspace identity does not match archived parent" }
                val parent = chatSessionDao.getById(parentId)
                check(parent == null || identity.matches(parent)) { "Backup child workspace identity does not match existing parent" }
            }
            check(chatSessionDao.getSubSessionsByParentOnce(id).all { identity.matches(it) }) {
                "Backup parent workspace identity does not match existing children"
            }
        }
    }

    private fun readMetadata(tar: TarArchiveInputStream, entry: TarArchiveEntry): ByteArray {
        require(regularTarFile(entry) && entry.size in 1L..16L * 1024 * 1024)
        return tar.readBytes().also { require(it.size.toLong() == entry.size) }
    }

    private suspend fun preflightContent(prepared: File, selection: BackupContentRestoreSelection): ContentPreflight {
        val sessionIdentities = linkedMapOf<String, WorkspaceIdentity>()
        val sessionParents = linkedMapOf<String, String?>()
        var metadata: BackupMetadata? = null
        var sections: BackupContentService.Import? = null
        var legacy = false
        var entries = 0
        try {
            FileInputStream(prepared).buffered().use { input ->
                openTar(input, null).use { source ->
                    var entry = source.tar.nextEntry
                    while (entry != null) {
                        require(!legacy) { "Legacy snapshots cannot contain other entries" }
                        if (entry.name == FILE_METADATA) {
                            require(metadata == null && !legacy)
                            val parsed = json.decodeFromString(BackupMetadata.serializer(), String(readMetadata(source.tar, entry), Charsets.UTF_8))
                            metadata = parsed
                            checkVersion(parsed.schemaVersion)
                            backupContent.validateMetadata(parsed.contentFormatVersion, parsed.contentSections)
                            if (parsed.contentSections.isNotEmpty()) {
                                sections = backupContent.prepareImport(parsed.contentSections, selection)
                            } else {
                                require(selection.sectionIds.isEmpty())
                            }
                        } else if (entry.name == FILE_LEGACY_SNAPSHOT) {
                            require(entries == 0 && metadata == null && selection.sectionIds.isEmpty())
                            validateSessionSources(readLegacySnapshot(source.tar, entry).chatSessions, sessionIdentities, sessionParents)
                            legacy = true
                        } else if (entry.name == FILE_SESSIONS) {
                            require(regularTarFile(entry))
                            restoreJsonl(source.tar, ChatSessionDto.serializer()) { dtos ->
                                validateSessionSources(dtos, sessionIdentities, sessionParents)
                            }
                        } else if (entry.name.startsWith(BackupContentArchive.PREFIX)) {
                            backupContent.readImport(source.tar, entry, sections ?: throw java.io.IOException("Content section is not declared"))
                        } else if (entry.name.startsWith(WORKSPACE_PREFIX)) {
                            val parts = entry.name.removePrefix(WORKSPACE_PREFIX).split('/', limit = 2)
                            require(regularTarFile(entry) && parts.size == 2 && BackupContentArchive.validPart(parts[0]) && BackupContentArchive.validRelative(parts[1]))
                        }
                        entries++
                        entry = source.tar.nextEntry
                    }
                }
            }
            require(metadata != null || legacy) { "Backup metadata is missing" }
            validateSessionSourceTree(sessionIdentities, sessionParents)
            sections?.let(backupContent::validateImport)
            return ContentPreflight(metadata, sections, sessionIdentities)
        } catch (failure: Throwable) {
            backupContent.cleanupImport(sections)
            throw failure
        }
    }

    private fun regularTarFile(entry: TarArchiveEntry): Boolean = !entry.isSparse && !entry.isLink && !entry.isSymbolicLink &&
        (entry.linkFlag == TarConstants.LF_NORMAL || entry.linkFlag == TarConstants.LF_OLDNORM)

    private fun readLegacySnapshot(tar: TarArchiveInputStream, entry: TarArchiveEntry): BackupSnapshot {
        require(regularTarFile(entry) && entry.size in 1L..128L * 1024 * 1024)
        val document = json.parseToJsonElement(String(tar.readBytes(), Charsets.UTF_8)).jsonObject
        val snapshot = json.decodeFromJsonElement(BackupSnapshot.serializer(), JsonObject(document - "subAgentInteractions"))
        checkVersion(snapshot.schemaVersion)
        snapshot.chatSessions.forEach { it.validateWorkspaceIdentity() }
        val interactions = (document["subAgentInteractions"] as? JsonArray)?.mapNotNull { item ->
            try { json.decodeFromJsonElement(SubAgentInteractionDto.serializer(), item) }
            catch (_: SerializationException) { null }
        }.orEmpty()
        return snapshot.copy(subAgentInteractions = interactions)
    }

    private fun writeMetadataEntry(tar: TarArchiveOutputStream, metadata: BackupMetadata) {
        val content = json.encodeToString(BackupMetadata.serializer(), metadata).toByteArray(Charsets.UTF_8)
        writeTarEntry(tar, FILE_METADATA, content)
    }

    private fun writeTarEntry(tar: TarArchiveOutputStream, name: String, content: ByteArray) {
        val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
        tar.putArchiveEntry(entry)
        tar.write(content)
        tar.closeArchiveEntry()
    }

    /**
     * 先将 jsonl 写入一个临时文件，获取确切的 [File.length] 设置 TarArchiveEntry.size，
     * 然后流式拷入 TarArchiveOutputStream，避免在 Header 中 size 设为 0 导致写入越界异常。
     */
    private suspend fun writeJsonlFileEntry(
        tar: TarArchiveOutputStream,
        entryName: String,
        block: suspend (JsonlWriter) -> Unit
    ) {
        val tmp = createTempFile()
        try {
            FileOutputStream(tmp).use { fos ->
                val writer = JsonlWriter(fos)
                block(writer)
                writer.flush()
            }
            val entry = TarArchiveEntry(entryName).apply { size = tmp.length() }
            tar.putArchiveEntry(entry)
            FileInputStream(tmp).use { fis -> fis.copyTo(tar) }
            tar.closeArchiveEntry()
        } finally {
            tmp.delete()
        }
    }

    // ── 工作区文件备份 ──────────────────────────────────────────

    /** 仅备份内部本地工作区；外部本地工作区是用户设备上的目录，不属于 App 私有数据，不纳入备份。 */
    private fun backupLocalWorkspaces(): List<Workspace> =
        workspaceRepository.workspaces.value.filter {
            it.type != WorkspaceType.EXTERNAL_LOCAL &&
                (it.type != WorkspaceType.INTERNAL || !PluginLaunchDirectory.isReserved(File(context.filesDir, "projects"), it.name))
        }

    /** 第一遍：统计每个本地工作区将备份的文件数（写 metadata 用）。 */
    private fun collectWorkspaceMetas(): List<WorkspaceBackupMeta> =
        backupLocalWorkspaces().mapNotNull { ws ->
            var count = 0
            walkWorkspaceFiles(ws) { _, _ -> count++ }
            if (count > 0) WorkspaceBackupMeta(ws.name, count) else null
        }

    /** 第二遍：把各本地工作区文件写入 tar（`workspaces/<name>/<相对路径>`）。 */
    private fun writeWorkspaceEntries(tar: TarArchiveOutputStream) {
        backupLocalWorkspaces().forEach { ws ->
            walkWorkspaceFiles(ws) { file, parts ->
                writeTarFileEntry(tar, "workspaces/${ws.name}/${parts.joinToString("/")}", file)
            }
        }
    }

    /**
     * 递归遍历本地工作区，按「.gitignore（锚定）+ 同步忽略清单」排除文件；
     * `.git` 目录强制包含（其内部不参与忽略判断）；符号链接跳过（防循环）。
     */
    private fun walkWorkspaceFiles(
        workspace: Workspace,
        onFile: (File, List<String>) -> Unit
    ) {
        val root = File(workspace.path)
        if (!root.isDirectory) return  // 远程工作区或不存在：本地无文件可备份
        val customIgnores = syncSettingsRepository.ignoredPatterns.value
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val gitignorePatterns = parseGitIgnore(File(root, ".gitignore"))

        fun walk(dir: File, relParts: List<String>) {
            dir.listFiles()?.forEach { f ->
                val parts = relParts + f.name
                if (java.nio.file.Files.isSymbolicLink(f.toPath())) return@forEach
                if (parts.first() != ".git" &&
                    (customIgnores.any { it in parts } ||
                        GitIgnoreMatcher.isIgnored(gitignorePatterns, parts, anchored = true))
                ) {
                    return@forEach
                }
                if (f.isDirectory) walk(f, parts) else onFile(f, parts)
            }
        }
        walk(root, emptyList())
    }

    /** 解析工作区根 .gitignore：去空行/注释/结尾斜杠。 */
    private fun parseGitIgnore(file: File): List<String> =
        if (!file.isFile) emptyList()
        else file.readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.trim().removeSuffix("/") }

    private fun writeTarFileEntry(tar: TarArchiveOutputStream, name: String, file: File) {
        val entry = TarArchiveEntry(name).apply { size = file.length() }
        tar.putArchiveEntry(entry)
        FileInputStream(file).use { it.copyTo(tar) }
        tar.closeArchiveEntry()
    }

    // ── 导入辅助 ──────────────────────────────────────────────

    private suspend fun restoreFromTar(
        tar: TarArchiveInputStream,
        selectedWorkspaces: Set<String>?,
        selectedPluginIds: Set<String>,
        contentSelection: BackupContentRestoreSelection,
        checkedContent: ContentPreflight
    ): RestoreStats {
        val restoreMapping = mutableMapOf<String, Workspace>()
        var metadata: BackupMetadata? = null
        var pluginImport: PluginBackupArchiveService.ImportSections? = null
        val contentImport = checkedContent.sections
        val blockedPluginExtensions = arrayListOf<PluginBackupSectionResult>()
        var stats = RestoreStats()
        val restoredSessionIds = mutableSetOf<String>()
        val restoredSessionGates = mutableMapOf<String, RecoverySessionGate>()
        val sessionIdentities = checkedContent.sessionIdentities
        var interactionsFile: File? = null
        var projectHistory: Pair<String, String>? = null
        try {
            var entry = tar.nextEntry
            while (entry != null) {
                when (entry.name) {
                    FILE_LEGACY_SNAPSHOT -> {
                        return restoreLegacy(readLegacySnapshot(tar, entry), sessionIdentities)
                    }
                    FILE_METADATA -> {
                        require(metadata == null)
                        val plain = readMetadata(tar, entry)
                        metadata = json.decodeFromString(BackupMetadata.serializer(), String(plain, Charsets.UTF_8))
                        checkVersion(metadata.schemaVersion)
                        check(metadata == checkedContent.metadata) { "Backup metadata changed after validation" }
                        val fullPluginIds = metadata.contentSections.filter {
                            it.kind == BackupContentKind.PLUGIN && it.id in contentSelection.sectionIds
                        }.mapNotNull { it.pluginId }.toSet()
                        val blocked = selectedPluginIds.intersect(fullPluginIds)
                        blockedPluginExtensions += blocked.map {
                            PluginBackupSectionResult(it, PluginBackupSectionStatus.UNAVAILABLE, "FULL_PLUGIN_RESTORE_SELECTED")
                        }
                        pluginImport = pluginArchives.prepareImport(metadata.pluginSections, selectedPluginIds - blocked)
                    }
                    FILE_SESSIONS -> {
                        val count = restoreJsonl(tar, ChatSessionDto.serializer()) { dtos ->
                            restoreSessions(dtos, restoreMapping, restoredSessionIds, restoredSessionGates, sessionIdentities)
                        }
                        FileLogger.i(TAG, "恢复会话 $count 条")
                        stats += RestoreStats(chatSessions = count)
                    }
                    FILE_MESSAGES -> {
                        val count = restoreJsonl(tar, AgentMessageDto.serializer()) { dtos ->
                            agentDatabase.withTransaction {
                                dtos.map { it.sessionId }.distinct().forEach { fenceSessionForRestore(it, restoredSessionGates, sessionIdentities) }
                                agentMessageDao.insertAll(dtos.map { it.toEntity() })
                            }
                        }
                        FileLogger.i(TAG, "恢复消息 $count 条")
                        stats += RestoreStats(agentMessages = count)
                    }
                    FILE_TODOS -> {
                        val count = restoreJsonl(tar, TodoItemDto.serializer()) { dtos ->
                            agentDatabase.withTransaction {
                                dtos.map { it.sessionId }.distinct().forEach { fenceSessionForRestore(it, restoredSessionGates, sessionIdentities) }
                                todoItemDao.upsertAll(dtos.map { it.toEntity() })
                            }
                        }
                        FileLogger.i(TAG, "恢复待办 $count 条")
                        stats += RestoreStats(todoItems = count)
                    }
                    FILE_PROJECT_JOURNAL_HISTORY -> {
                        require(projectHistory == null && entry.isFile && !entry.isSymbolicLink && !entry.isLink)
                        require(entry.size in 0L..MAX_PROJECT_HISTORY_BYTES)
                        val text = String(tar.readBytes(), Charsets.UTF_8)
                        projectHistory = text to validateProjectHistoryImport(text)
                    }
                    FILE_INTERACTIONS -> {
                        // tar 条目可乱序；先落临时文件，待所有会话恢复后再校验父归属。
                        val pending = interactionsFile ?: createTempFile().also { interactionsFile = it }
                        FileOutputStream(pending, true).use { output ->
                            tar.copyTo(output)
                            output.write('\n'.code)
                        }
                    }
                    else -> {
                        if (entry.name.startsWith(BackupContentArchive.PREFIX)) {
                            require(contentImport != null) { "Content sections require metadata before entries" }
                        } else if (entry.name.startsWith(PluginBackupArchiveService.PREFIX)) {
                            pluginArchives.readImport(tar, entry, pluginImport ?: throw java.io.IOException("Plugin sections require metadata before entries"))
                        } else if (entry.name.startsWith(WORKSPACE_PREFIX)) {
                            stats += restoreWorkspaceEntry(tar, entry.name, selectedWorkspaces, restoreMapping)
                        }
                    }
                }
                entry = tar.nextEntry
            }
            val meta = metadata ?: run {
                FileLogger.e(TAG, "导入失败：tar 中缺少 metadata.json")
                error("不是有效的 AiCode 备份文件：缺少 metadata.json")
            }
            interactionsFile?.let { pending ->
                val childOwners = mutableMapOf<String, Set<String>>()
                for (instructionReferencesOnly in listOf(false, true)) {
                    FileInputStream(pending).buffered().use { input ->
                        restoreJsonl(input, SubAgentInteractionDto.serializer(), skipInvalidLines = true) { dtos ->
                            restoreInteractions(dtos.filter { (it.kind in INSTRUCTION_REFERENCE_KINDS) == instructionReferencesOnly }, restoredSessionIds, childOwners)
                        }
                    }
                }
            }
            projectHistory?.let { (text, version) -> projectMemoryJournal.importHistory(text, version) }
            FileLogger.i(TAG, "tar 解析完成，开始还原元数据段")
            val restored = stats + restoreMeta(meta)
            val pluginResults = pluginImport?.let { batch -> pluginArchives.finishImport(batch, buildJsonObject {
                put("chatSessions", restored.chatSessions); put("agentMessages", restored.agentMessages); put("workspaceFiles", restored.workspaceFiles)
            }) }.orEmpty()
            val contentResults = contentImport?.let { backupContent.finishImport(it) }.orEmpty()
            val extensionResults = pluginResults.filterNot { result -> blockedPluginExtensions.any { it.pluginId == result.pluginId } } + blockedPluginExtensions
            return restored + RestoreStats(pluginSections = extensionResults, contentSections = contentResults)
        } finally {
            pluginArchives.cleanupImport(pluginImport)
            interactionsFile?.delete()
        }
    }

    /** 逐行解析 jsonl 条目，每 [PAGE_SIZE] 条回调一次批量插入；返回该文件的总条数。 */
    private suspend fun <T> restoreJsonl(
        input: InputStream,
        serializer: KSerializer<T>,
        skipInvalidLines: Boolean = false,
        insert: suspend (List<T>) -> Unit
    ): Int {
        val buffer = ByteArray(64 * 1024)
        val line = ByteArrayOutputStream(16 * 1024)
        val batch = ArrayList<T>(PAGE_SIZE)
        var count = 0
        fun decodeLine(): T? = try {
            json.decodeFromString(serializer, String(line.toByteArray(), Charsets.UTF_8))
        } catch (e: SerializationException) {
            if (!skipInvalidLines) throw e
            null
        }
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            var start = 0
            for (i in 0 until n) {
                if (buffer[i] == '\n'.code.toByte()) {
                    line.write(buffer, start, i - start)
                    start = i + 1
                    if (line.size() > 0) {
                        // 注意：ByteArrayOutputStream.toString(Charset) 是 API 33 才有的方法，
                        // 在 Android 13 以下会抛 NoSuchMethodError，必须用 String(byte[], Charset) 构造器。
                        decodeLine()?.let { batch.add(it) }
                        line.reset()
                        if (batch.size >= PAGE_SIZE) {
                            count += batch.size
                            insert(batch.toList())
                            batch.clear()
                        }
                    } else {
                        line.reset()
                    }
                }
            }
            line.write(buffer, start, n - start)
        }
        if (line.size() > 0) {
            decodeLine()?.let { batch.add(it) }
        }
        if (batch.isNotEmpty()) {
            count += batch.size
            insert(batch.toList())
        }
        return count
    }

    private fun checkVersion(schemaVersion: Int) {
        if (schemaVersion > currentSchemaVersion()) {
            error("备份的数据库版本 v$schemaVersion 高于本应用 v${currentSchemaVersion()}，请升级应用")
        }
    }

    /** 旧格式（单文件 snapshot.json 完整快照）还原。 */
    private suspend fun restoreLegacy(snapshot: BackupSnapshot, sessionIdentities: Map<String, WorkspaceIdentity>): RestoreStats {
        val projectHistoryVersion = snapshot.projectJournalHistoryJson?.let(::validateProjectHistoryImport)
        val stats = restoreMeta(snapshot.toMetadata())
        val restoredSessionIds = mutableSetOf<String>()
        val restoredSessionGates = mutableMapOf<String, RecoverySessionGate>()
        if (snapshot.chatSessions.isNotEmpty()) {
            // 按备份中的工作区路径逐个解析到目标工作区（不存在则自动创建空工作区），不再全部塞进当前工作区。
            val restoreMapping = mutableMapOf<String, Workspace>()
            snapshot.chatSessions.chunked(PAGE_SIZE).forEach { dtos ->
                restoreSessions(dtos, restoreMapping, restoredSessionIds, restoredSessionGates, sessionIdentities)
            }
        }
        snapshot.agentMessages.chunked(PAGE_SIZE).forEach { dtos ->
            agentDatabase.withTransaction {
                dtos.map { it.sessionId }.distinct().forEach { fenceSessionForRestore(it, restoredSessionGates, sessionIdentities) }
                agentMessageDao.insertAll(dtos.map { it.toEntity() })
            }
        }
        snapshot.todoItems.chunked(PAGE_SIZE).forEach { dtos ->
            agentDatabase.withTransaction {
                dtos.map { it.sessionId }.distinct().forEach { fenceSessionForRestore(it, restoredSessionGates, sessionIdentities) }
                todoItemDao.upsertAll(dtos.map { it.toEntity() })
            }
        }
        val childOwners = mutableMapOf<String, Set<String>>()
        for (instructionReferencesOnly in listOf(false, true)) {
            snapshot.subAgentInteractions.chunked(PAGE_SIZE).forEach { dtos ->
                restoreInteractions(dtos.filter { (it.kind in INSTRUCTION_REFERENCE_KINDS) == instructionReferencesOnly }, restoredSessionIds, childOwners)
            }
        }
        snapshot.projectJournalHistoryJson?.let { projectMemoryJournal.importHistory(it, projectHistoryVersion) }
        return stats + RestoreStats(
            chatSessions = snapshot.chatSessions.size,
            agentMessages = snapshot.agentMessages.size,
            todoItems = snapshot.todoItems.size
        )
    }

    private suspend fun restoreSessions(
        dtos: List<ChatSessionDto>,
        restoreMapping: MutableMap<String, Workspace>,
        restoredSessionIds: MutableSet<String>,
        restoredSessionGates: MutableMap<String, RecoverySessionGate>,
        sessionIdentities: Map<String, WorkspaceIdentity>
    ) {
        dtos.forEach { it.validateWorkspaceIdentity() }
        val resolved = dtos.distinctBy { it.id }.map { dto ->
            if (dto.backendInstanceId != null) dto
            else dto.copy(workspacePath = resolveSessionWorkspace(dto.workspacePath, restoreMapping))
        }
        agentDatabase.withTransaction {
            val batch = resolved.associateBy { it.id }
            val entities = resolved.mapNotNull { dto ->
                val existing = chatSessionDao.getById(dto.id)
                if (existing != null && existing.parentId != dto.parentId) return@mapNotNull null
                check(existing == null || (existing.backendInstanceId == dto.backendInstanceId && existing.workspaceId == dto.workspaceId)) {
                    "Backup session workspace identity does not match existing session"
                }
                val parentDto = dto.parentId?.let { batch[it] }
                val parent = dto.parentId?.let { chatSessionDao.getById(it) }
                check(if (parentDto != null) {
                    parentDto.backendInstanceId == dto.backendInstanceId && parentDto.workspaceId == dto.workspaceId
                } else parent == null || (parent.backendInstanceId == dto.backendInstanceId && parent.workspaceId == dto.workspaceId)) {
                    "Backup child workspace identity does not match parent"
                }
                check(chatSessionDao.getSubSessionsByParentOnce(dto.id).all { child ->
                    val childDto = batch[child.id]
                    (if (childDto != null) childDto.backendInstanceId else child.backendInstanceId) == dto.backendInstanceId &&
                        (if (childDto != null) childDto.workspaceId else child.workspaceId) == dto.workspaceId
                }) { "Backup parent workspace identity does not match children" }
                val fenced = fenceSessionForRestore(dto.id, restoredSessionGates, sessionIdentities)
                dto.toEntity().copy(
                    executionGeneration = fenced?.executionGeneration ?: 0,
                    autoDispatchBlockedReason = fenced?.autoDispatchBlockedReason
                )
            }
            if (entities.isNotEmpty()) {
                chatSessionDao.upsertAll(entities)
                restoredSessionIds.addAll(entities.map { it.id })
                entities.forEach {
                    restoredSessionGates[it.id] = RecoverySessionGate(it.id, it.executionGeneration, it.autoDispatchBlockedReason)
                }
            }
        }
    }

    private suspend fun fenceSessionForRestore(
        sessionId: String,
        restoredSessionGates: MutableMap<String, RecoverySessionGate>,
        sessionIdentities: Map<String, WorkspaceIdentity>
    ): ChatSessionEntity? {
        val current = chatSessionDao.getById(sessionId)
        val identity = sessionIdentities[sessionId] ?: WorkspaceIdentity(null, null)
        check(current == null || identity.matches(current)) { "Session workspace identity changed during backup restore" }
        restoredSessionGates[sessionId]?.let { gate ->
            check(current != null && current.executionGeneration == gate.executionGeneration &&
                current.autoDispatchBlockedReason == gate.autoDispatchBlockedReason && !chatSessionDao.hasPendingRecovery(sessionId)
            ) { "Session changed during backup restore" }
            return current
        }
        if (current == null) return null
        check(recoveryRepository.invalidateSession(sessionId, "backup_restore", generationBump = true)) {
            "Session deleted during backup restore"
        }
        return checkNotNull(chatSessionDao.getById(sessionId)) { "Session deleted during backup restore" }.also {
            check(identity.matches(it)) { "Session workspace identity changed during backup restore" }
            restoredSessionGates[sessionId] = RecoverySessionGate(it.id, it.executionGeneration, it.autoDispatchBlockedReason)
        }
    }

    private fun validateProjectHistoryImport(text: String): String {
        projectMemoryJournal.validateHistory(text)
        return projectMemoryJournal.historyVersion().also { version ->
            projectMemoryJournal.validateImportHistory(text, version)
        }
    }

    private suspend fun restoreInteractions(
        dtos: List<SubAgentInteractionDto>,
        restoredSessionIds: Set<String>,
        childOwners: MutableMap<String, Set<String>>
    ) {
        for (dto in dtos) {
            if (dto.id.isBlank() || dto.parentSessionId.isBlank() || dto.subSessionId.isBlank() ||
                dto.parentSessionId == dto.subSessionId || dto.timestamp < 0 ||
                dto.kind !in INTERACTION_KINDS || dto.origin !in INTERACTION_ORIGINS ||
                dto.sourceMessageId?.isBlank() == true || dto.instructionId?.isBlank() == true ||
                (dto.instructionId != null && dto.kind !in INSTRUCTION_REFERENCE_KINDS) ||
                (dto.kind == "INSTRUCTION_CANCELLED" && dto.instructionId == null) ||
                (dto.kind in INSTRUCTION_REFERENCE_KINDS && dto.sourceMessageId != null) ||
                dto.parentSessionId !in restoredSessionIds
            ) continue
            if (subAgentInteractionDao.getById(dto.id) != null) continue
            val parent = chatSessionDao.getById(dto.parentSessionId) ?: continue
            val child = chatSessionDao.getById(dto.subSessionId)
            if (child != null && (child.parentId != parent.id || child.backendInstanceId != parent.backendInstanceId ||
                    child.workspaceId != parent.workspaceId)) continue
            val knownOwners = childOwners[dto.subSessionId]
                ?: subAgentInteractionDao.getParentIdsByChildOnce(dto.subSessionId).toSet().also {
                    childOwners[dto.subSessionId] = it
                }
            if (knownOwners.any { it != parent.id }) continue
            val source = dto.sourceMessageId?.let { agentMessageDao.getMessageById(it) }
            if (source != null && source.sessionId != dto.subSessionId) continue
            if (dto.instructionId != null) {
                val instruction = subAgentInteractionDao.getById(dto.instructionId) ?: continue
                if (instruction.parentSessionId != parent.id || instruction.subSessionId != dto.subSessionId ||
                    instruction.kind != "MESSAGE_FROM_PARENT" || instruction.origin != "USER"
                ) continue
            }
            subAgentInteractionDao.insertIgnore(dto.toEntity())
            childOwners[dto.subSessionId] = setOf(parent.id)
        }
    }

    /** 元数据段还原（小表 + 应用设置），新旧格式共用。 */
    private suspend fun restoreMeta(meta: BackupMetadata): RestoreStats {
        FileLogger.i(
            TAG,
            "还原元数据：providers=${meta.providers.size} remoteConnections=${meta.remoteConnections.size} remoteMounts=${meta.remoteMounts.size} " +
                "mcpServers=${meta.mcpServers.size} permissionRules=${meta.globalPermissionRules.size} syncSettings=${meta.syncSettings != null}"
        )
        if (meta.providers.isNotEmpty()) {
            aiProviderDao.insertAllProviders(meta.providers.map { it.toEntity() })
        }
        if (meta.remoteConnections.isNotEmpty()) {
            remoteConnectionDao.insertAllConnections(meta.remoteConnections.mapNotNull { it.toEntity() })
        }
        if (meta.remoteMounts.isNotEmpty()) {
            // 指向已移除协议（旧版本的本地通道）的挂载一并跳过，避免外键约束失败。
            val connectionIds = remoteConnectionDao.getAllConnectionsOnce().map { it.id }.toSet()
            remoteConnectionDao.insertAllMounts(
                meta.remoteMounts.map { it.toEntity() }.filter { it.connectionId in connectionIds }
            )
        }
        if (meta.mcpServers.isNotEmpty()) {
            mcpConfigRepository.setGlobalServers(meta.mcpServers)
            mcpManager.reload()
        }
        if (meta.globalPermissionRules.isNotEmpty()) {
            permissionRulesRepository.setGlobalRules(meta.globalPermissionRules)
        }
        if (meta.includesAppSettings) {
            meta.themeMode?.let { themeSettingsRepository.restore(it) }
            themeSettingsRepository.restoreColors(meta.themePresetId, meta.dynamicColorEnabled)
            meta.chatTextScale?.let { themeSettingsRepository.setChatTextScale(it) }
            meta.chatBackgroundAlpha?.let { backgroundSettingsRepository.setChatBackgroundAlpha(it) }
            meta.typewriterCharsPerSecond?.let { generalSettingsRepository.setTypewriterCharsPerSecond(it) }
            meta.autoExpandReasoning?.let { generalSettingsRepository.setAutoExpandReasoning(it) }
            if (meta.userChatBubbleStyleId != null || meta.assistantChatBubbleStyleId != null) {
                chatBubbleSettingsRepository.restore(meta.userChatBubbleStyleId, meta.assistantChatBubbleStyleId)
            }
            keepaliveSettingsRepository.restore(meta.keepaliveEnabled)
            liveNotificationSettingsRepository.restore(meta.liveNotificationEnabled)
            approvalNotificationSettingsRepository.restore(meta.approvalNotificationEnabled)
            screenOnSettingsRepository.restore(meta.screenOnEnabled)
            agentSoundSettingsRepository.restore(meta.agentSoundEnabled)
            generalSettingsRepository.restoreAutoRemoveStaleModels(meta.autoRemoveStaleModels)
            generalSettingsRepository.restoreStartupSessionMode(meta.startupSessionMode)
            generalSettingsRepository.restoreFirstByteTimeoutSec(meta.firstByteTimeoutSec)
            generalSettingsRepository.restoreStreamIdleTimeoutSec(meta.streamIdleTimeoutSec)
            generalSettingsRepository.restoreMaxNetworkRetries(meta.maxNetworkRetries)
            generalSettingsRepository.restoreEnterToSend(meta.enterToSend)
            generalSettingsRepository.restoreCompactionThresholdPercent(meta.compactionThresholdPercent)
            meta.compactionReasoningEffort?.let { generalSettingsRepository.restoreCompactionReasoningEffort(it) }
            generalSettingsRepository.restoreSendFileMaxSizeMb(meta.sendFileMaxSizeMb)
            generalSettingsRepository.restoreDeleteExternalWorkspaceSessions(meta.deleteExternalWorkspaceSessions)
            logSettingsRepository.restore(meta.logLevel)
            if (meta.visionProviderId.isNotBlank() || meta.visionModel.isNotBlank()) {
                visionModelSettingsRepository.setVisionModel(meta.visionProviderId, meta.visionModel)
            }
            if (meta.compactionProviderId.isNotBlank() || meta.compactionModel.isNotBlank()) {
                compactionModelSettingsRepository.setCompactionModel(meta.compactionProviderId, meta.compactionModel)
            }
            meta.syncSettings?.let { syncSettingsRepository.restore(it) }
        }

        return RestoreStats(
            providers = meta.providers.size,
            remoteConnections = meta.remoteConnections.size,
            remoteMounts = meta.remoteMounts.size,
            mcpServers = meta.mcpServers.size,
            globalPermissionRules = meta.globalPermissionRules.size
        )
    }

    /**
     * 还原单个工作区文件条目：`workspaces/<name>/<相对路径>`。
     * 仅处理勾选的工作区（[selectedWorkspaces] 非 null 时），且只允许写入内部工作区；本地无同名工作区时自动创建，
     * 避免新设备/重装后导入的工作区文件因找不到目标而丢失。
     */
    private suspend fun restoreWorkspaceEntry(
        tar: TarArchiveInputStream,
        entryName: String,
        selectedWorkspaces: Set<String>?,
        restoreMapping: MutableMap<String, Workspace>
    ): RestoreStats {
        val segments = entryName.split("/", limit = 3)
        if (segments.size != 3) return RestoreStats()
        val wsName = segments[1]
        if (selectedWorkspaces != null && wsName !in selectedWorkspaces) return RestoreStats()

        val ws = resolveWorkspaceForRestore(wsName, restoreMapping) ?: return RestoreStats()

        val wsDir = File(ws.path)
        if (!isPathInsideWorkspace(wsDir, segments[2])) return RestoreStats()
        val target = BackupContentArchive.safeFile(wsDir, segments[2])
        target.parentFile?.let { parent ->
            if (!parent.isDirectory) check(parent.mkdirs())
            BackupContentArchive.checkDirectory(parent)
        }
        java.nio.file.Files.newOutputStream(target.toPath(), java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE,
            java.nio.file.LinkOption.NOFOLLOW_LINKS).use { out -> tar.copyTo(out) }
        FileLogger.i(TAG, "恢复工作区文件：${ws.name}/${segments[2]}")
        return RestoreStats(workspaceFiles = 1)
    }

    /**
     * 按备份中的工作区名解析到目标工作区：优先复用本轮导入已解析的映射，其次复用本地同名内部工作区，
     * 都不存在则自动创建一个空内部工作区。工作区文件条目与会话共用同一映射，保证两者落到同一个工作区。
     */
    private suspend fun resolveWorkspaceForRestore(
        wsName: String,
        restoreMapping: MutableMap<String, Workspace>
    ): Workspace? {
        require(BackupContentArchive.validPart(wsName))
        restoreMapping[wsName]?.let { return it }
        val reservedNames = restoreMapping.values.map { it.name }.toSet()
        val locals = workspaceRepository.captureBackupLocalWorkspaces()
        val existing = locals.firstOrNull {
            it.workspace.name == wsName && it.workspace.type == WorkspaceType.INTERNAL && it.workspace.name !in reservedNames
        }
        val resolved = existing?.let {
            it.checkCurrent()
            it.workspace
        } ?: run {
            val root = File(context.filesDir.canonicalFile, "projects")
            BackupContentArchive.checkDirectory(root.parentFile)
            if (!java.nio.file.Files.exists(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) check(root.mkdir())
            BackupContentArchive.checkDirectory(root)
            val children = root.listFiles() ?: throw java.io.IOException("Local workspace list unavailable")
            val occupied = locals.map { it.workspace.name }.toSet() + children.map { it.name } + reservedNames
            val targetName = WorkspaceRepository.uniqueName(wsName, occupied)
            require(BackupContentArchive.validPart(targetName))
            val target = File(root, targetName)
            java.nio.file.Files.createDirectory(target.toPath())
            Workspace(targetName, target.path, WorkspaceType.INTERNAL)
        }
        restoreMapping[wsName] = resolved
        FileLogger.i(TAG, "导入会话目标工作区：${resolved.name} -> ${resolved.path}")
        return resolved
    }

    /**
     * 解析某会话在备份中的原始工作区路径到目标设备的工作区：
     * 1. 现有工作区路径与备份一致（同设备重装场景，内部/外部本地都能对上）直接复用；
     * 2. 否则按路径末段当作工作区名，经 [resolveWorkspaceForRestore] 复用同名内部工作区或自动创建空工作区；
     * 3. 路径为空或解析失败（如无法创建）时兜底回当前工作区。
     */
    private suspend fun resolveSessionWorkspace(
        backupWorkspacePath: String,
        restoreMapping: MutableMap<String, Workspace>
    ): String {
        if (backupWorkspacePath.isBlank()) return workspaceRepository.currentPath()
        workspaceRepository.workspaces.value
            .firstOrNull { it.path == backupWorkspacePath && it.name !in restoreMapping.keys }
            ?.let { return it.path }
        val name = backupWorkspacePath.trimEnd('/').substringAfterLast('/')
        if (name.isEmpty()) return workspaceRepository.currentPath()
        return resolveWorkspaceForRestore(name, restoreMapping)?.path ?: workspaceRepository.currentPath()
    }

    /** 防路径穿越：工作区必须是本地目录，且相对路径规范化后仍位于其内。 */
    private fun isPathInsideWorkspace(wsDir: File, relPath: String): Boolean {
        if (!wsDir.isDirectory) return false
        val root = wsDir.canonicalPath
        val target = File(wsDir, relPath).canonicalPath
        return target == root || target.startsWith(root + File.separator)
    }

    private fun createTempFile(): File = File.createTempFile("backup", ".tmp", context.cacheDir)

    // ── Entity ↔ DTO 转换 ──────────────────────────────────────

    private fun AIProviderEntity.toDto() = ProviderDto(
        id = id,
        name = name,
        type = type,
        apiKey = KeystoreCipher.decryptString(apiKey),
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        models = models,
        selectedModel = selectedModel,
        isEnabled = isEnabled,
        useFullUrl = useFullUrl,
        useResponseApi = useResponseApi,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints,
        openaiChatCacheKey = openaiChatCacheKey,
        dashboardScriptPath = dashboardScriptPath,
        dashboardRefreshInterval = dashboardRefreshInterval,
        sortOrder = sortOrder,
        multiKeyEnabled = multiKeyEnabled,
        apiKeys = KeystoreCipher.decryptString(apiKeys),
        keyRotationStrategy = keyRotationStrategy,
        keyFailoverThreshold = keyFailoverThreshold,
        keyCooldownMinutes = keyCooldownMinutes,
        scriptParams = KeystoreCipher.decryptString(scriptParams),
        keySwitchStatusCodes = keySwitchStatusCodes,
        maxConcurrentRequests = maxConcurrentRequests,
        useResponseWebSocket = useResponseWebSocket
    )

    private fun ProviderDto.toEntity() = AIProviderEntity(
        id = id,
        name = name,
        type = type,
        apiKey = KeystoreCipher.encryptString(apiKey),
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        models = models,
        selectedModel = selectedModel,
        isEnabled = isEnabled,
        useFullUrl = useFullUrl,
        useResponseApi = useResponseApi,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints ?: true,
        openaiChatCacheKey = openaiChatCacheKey ?: false,
        dashboardScriptPath = dashboardScriptPath ?: "",
        dashboardRefreshInterval = dashboardRefreshInterval ?: 5,
        sortOrder = sortOrder ?: 0,
        multiKeyEnabled = multiKeyEnabled ?: false,
        apiKeys = KeystoreCipher.encryptString(apiKeys ?: ""),
        keyRotationStrategy = keyRotationStrategy ?: "SEQUENTIAL",
        keyFailoverThreshold = keyFailoverThreshold ?: 2,
        keyCooldownMinutes = keyCooldownMinutes ?: 5,
        scriptParams = KeystoreCipher.encryptString(scriptParams ?: ""),
        keySwitchStatusCodes = keySwitchStatusCodes ?: "",
        maxConcurrentRequests = (maxConcurrentRequests ?: DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS)
            .coerceAtLeast(DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS),
        useResponseWebSocket = useResponseWebSocket
    )

    private fun RemoteConnectionEntity.toDto() = RemoteConnectionDto(
        id, name, protocol.name, host, port, username, authType,
        KeystoreCipher.decryptString(authData), passphrase?.let { KeystoreCipher.decryptString(it) },
        sortOrder
    )

    /** 旧备份可能含已移除的协议（本地通道），此类记录跳过不恢复。 */
    private fun RemoteConnectionDto.toEntity(): RemoteConnectionEntity? {
        val parsed = runCatching { RemoteProtocol.valueOf(protocol) }.getOrNull() ?: return null
        return RemoteConnectionEntity(
            id, name, parsed, host, port, username, authType,
            if (authType.equals("PASSWORD", ignoreCase = true)) KeystoreCipher.encryptString(authData) else authData,
            passphrase?.let { KeystoreCipher.encryptString(it) },
            sortOrder = sortOrder ?: 0
        )
    }

    private fun RemoteMountEntity.toDto() = RemoteMountDto(id, connectionId, remotePath, localMountPath, isActive, autoConnect)
    private fun RemoteMountDto.toEntity() = RemoteMountEntity(id, connectionId, remotePath, localMountPath, isActive, autoConnect)

    private fun ChatSessionDto.validateWorkspaceIdentity() {
        require((backendInstanceId == null && workspaceId == null) ||
            (backendInstanceId?.isNotBlank() == true && workspaceId?.isNotBlank() == true)) {
            "Backup session workspace identity must contain both nonblank IDs or neither"
        }
        if (backendInstanceId != null && workspaceId != null) WorkspaceRef(backendInstanceId, workspaceId)
    }

    private fun ChatSessionEntity.toDto() = ChatSessionDto(
        id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
        reasoningEffort = reasoningEffort, providerId = providerId,
        model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
        workflowId = workflowId, workflowState = workflowState, backendInstanceId = backendInstanceId, workspaceId = workspaceId
    )

    private fun ChatSessionDto.toEntity() = ChatSessionEntity(
        id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
        reasoningEffort = reasoningEffort, providerId = providerId,
        model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
        workflowId = workflowId, workflowState = workflowState, backendInstanceId = backendInstanceId, workspaceId = workspaceId
    )

    private fun AgentMessageEntity.toDto() = AgentMessageDto(
        id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
        isError, reasoning, signature, attachmentsJson, isCompacted, isContextSummary, isCompactionMarker,
        thinkingBlocksJson, isContextExcluded, compactedBySummaryId,
        contextInputTokens, contextInputBudget, contextEstimated, contextBreakdownJson, toolActionTitle,
        toolStartedAtMs, toolDurationMs, turnDurationMs, modelInputSnapshotJson, continuationOfMessageId, continuationDraft,
        ttfbMillis = ttfbMillis,
        generationWindowMillis = generationWindowMillis,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cachedInputTokens = cachedInputTokens
    )

    private fun AgentMessageDto.toEntity(): AgentMessageEntity {
        val interrupted = role == "TOOL" && (
            content.startsWith(SessionUseCase.PENDING_TOOL_MARKER) || content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
        )
        val summary = isContextSummary || (role == "ASSISTANT" && content.startsWith(
            com.aicode.feature.agent.domain.model.CONTEXT_SUMMARY_LEGACY_PREFIX
        ))
        val excluded = isContextExcluded || (
            isCompacted && !summary && !isCompactionMarker && role == "ASSISTANT" &&
                toolCallsJson == null && compactedBySummaryId == null && isLegacyUsageTable(content)
        )
        return AgentMessageEntity(
            id, sessionId, role, if (interrupted) SessionUseCase.INTERRUPTED_TOOL_TEXT else content,
            timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
            isError || interrupted, reasoning, signature, attachmentsJson, isCompacted && !excluded, summary, isCompactionMarker,
            thinkingBlocksJson = thinkingBlocksJson,
            isContextExcluded = excluded,
            compactedBySummaryId = if (excluded) null else compactedBySummaryId,
            contextInputTokens = contextInputTokens,
            contextInputBudget = contextInputBudget,
            contextEstimated = contextEstimated,
            contextBreakdownJson = contextBreakdownJson,
            toolActionTitle = toolActionTitle,
            toolStartedAtMs = toolStartedAtMs,
            toolDurationMs = toolDurationMs,
            turnDurationMs = turnDurationMs,
            modelInputSnapshotJson = modelInputSnapshotJson,
            continuationOfMessageId = continuationOfMessageId,
            continuationDraft = continuationDraft,
            ttfbMillis = ttfbMillis,
            generationWindowMillis = generationWindowMillis,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens
        )
    }

    private fun isLegacyUsageTable(content: String): Boolean {
        val lines = content.split('\n')
        if (lines.size != 7 || lines[0] != "| 项目 | 今日 | 累计 |" || lines[1] != "|---|---|---|") {
            return false
        }
        val labels = listOf("调用次数", "输入 tokens", "输出 tokens", "缓存命中 tokens", "预估费用")
        return labels.indices.all { index ->
            val line = lines[index + 2]
            line.startsWith("| ${labels[index]} | ") && line.endsWith(" |") &&
                line.count { it == '|' } == 4 && line.split('|').let { columns ->
                    columns[2].startsWith(" ") && columns[2].endsWith(" ") &&
                        columns[3].startsWith(" ") && columns[3].endsWith(" ")
                }
        }
    }

    private fun SubAgentInteractionEntity.toDto() = SubAgentInteractionDto(
        id = id, parentSessionId = parentSessionId, subSessionId = subSessionId,
        kind = kind, content = content, timestamp = timestamp, origin = origin,
        sourceMessageId = sourceMessageId, title = title, model = model, instructionId = instructionId,
        agentName = agentName
    )

    private fun SubAgentInteractionDto.toEntity() = SubAgentInteractionEntity(
        id = id, parentSessionId = parentSessionId, subSessionId = subSessionId,
        kind = kind, content = content, timestamp = timestamp, origin = origin,
        sourceMessageId = sourceMessageId, title = title, model = model, instructionId = instructionId,
        agentName = agentName
    )

    private fun TodoItemEntity.toDto() = TodoItemDto(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)
    private fun TodoItemDto.toEntity() = TodoItemEntity(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)

    private companion object {
        const val TAG = "BackupManager"
        val INTERACTION_KINDS = setOf("SPAWNED", "STARTED", "INSTRUCTION_CANCELLED", "MESSAGE_FROM_PARENT", "MESSAGE_FROM_SUB", "COMPLETED", "FAILED", "STOPPED", "INTERRUPTED", "DELETED")
        val INSTRUCTION_REFERENCE_KINDS = setOf("STARTED", "INSTRUCTION_CANCELLED")
        val INTERACTION_ORIGINS = setOf("PARENT", "SUB", "USER", "SYSTEM")
        const val PAGE_SIZE = 500
        const val FILE_METADATA = "metadata.json"
        const val FILE_SESSIONS = "chatSessions.jsonl"
        const val FILE_MESSAGES = "messages.jsonl"
        const val FILE_TODOS = "todoItems.jsonl"
        const val FILE_INTERACTIONS = "subAgentInteractions.jsonl"
        const val FILE_PROJECT_JOURNAL_HISTORY = "project_journal_history.json"
        const val MAX_PROJECT_HISTORY_BYTES = 16L * 1024 * 1024
        const val FILE_LEGACY_SNAPSHOT = "snapshot.json"
        const val WORKSPACE_PREFIX = "workspaces/"
    }
}

/** 带内部缓冲的 jsonl 写入器：行缓冲满 64KB 时刷入 tar 流，避免逐行写系统调用。 */
private class JsonlWriter(private val out: OutputStream) {
    private val buffer = ByteArrayOutputStream(64 * 1024)

    fun writeLine(line: String) {
        buffer.write(line.toByteArray(Charsets.UTF_8))
        buffer.write('\n'.code)
        if (buffer.size() >= 64 * 1024) flush()
    }

    fun flush() {
        buffer.writeTo(out)
        buffer.reset()
    }
}

/** 打开的 tar 流封装：加密导入时附带解密用的临时文件，关闭时一并清理。 */
private class TarSource(
    val tar: TarArchiveInputStream,
    private val temp: File?
) : AutoCloseable {
    override fun close() {
        runCatching { tar.close() }
        temp?.delete()
    }
}
