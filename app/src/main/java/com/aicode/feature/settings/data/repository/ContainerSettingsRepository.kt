package com.aicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.chroot.ChrootHostDirectories
import com.aicode.feature.agent.domain.container.chroot.PinnedChrootEntry
import com.aicode.feature.agent.domain.container.chroot.openChrootEntry
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.versionFromDownloadFileName
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

private val Context.containerDataStore by preferencesDataStore(
    name = "container_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/** 下载镜像页里已下载/已安装的镜像记录，跨重启保留。 */
@Serializable
data class DownloadedImageRecord(
    val entryId: String,
    val fileUri: String,
    /**
     * 下载当时的版本号（如 `3.21.8` / `12.15`）。
     * 目录版本会随上游刷新，而磁盘上的文件不会跟着变，靠它才能判断「已下载的是不是旧补丁」。
     * 空串表示升级前留下的旧记录，此时由 [effectiveVersion] 退回文件名解析。
     */
    val version: String = "",
    val installed: Boolean = false
)

/**
 * 磁盘上这份下载文件的版本号：记录字段优先；升级前的旧记录没有该字段，
 * 退回从下载文件名解析（文件名一直带版本号），这样旧记录也能正确提示「有新版」，不必做数据迁移。
 * 两者都拿不到时返回空串，调用方按「不知道版本」处理，不误报。
 */
fun DownloadedImageRecord.effectiveVersion(): String =
    version.takeIf { it.isNotBlank() } ?: versionFromDownloadFileName(entryId, fileUri)

private val ContainerProfile.isNativeLocal: Boolean
    get() = mode == ExecutionMode.LOCAL_PROOT && rootfsSource !is RootfsSource.RemoteSsh

private fun ContainerProfile.frozenProfile(): ContainerProfile = copy(
    extraBindings = Collections.unmodifiableList(extraBindings.toList()),
    extraArgs = Collections.unmodifiableList(extraArgs.toList()),
    chrootHostDirectories = Collections.unmodifiableList(chrootHostDirectories.toList()),
    env = Collections.unmodifiableMap(env.toMap())
)

private fun List<ContainerProfile>.preferredLocal(defaultId: String): ContainerProfile? =
    firstOrNull { it.id == defaultId && it.isNativeLocal } ?: firstOrNull { it.isNativeLocal }

private fun List<ContainerProfile>.defaultRuntimeProfile(defaultId: String): ContainerProfile =
    preferredLocal(defaultId) ?: ContainerProfile.BUILTIN_ALPINE.frozenProfile()

private fun List<ContainerProfile>.afterChrootRemoval(defaultId: String): ContainerProfile? =
    preferredLocal(defaultId) ?: firstOrNull { it.mode == ExecutionMode.REMOTE_SSH && it.rootfsSource is RootfsSource.RemoteSsh }
        ?: ContainerProfile.BUILTIN_ALPINE.takeIf { isEmpty() }

class ContainerProfileSnapshot internal constructor(
    val selectedProfileId: String,
    val defaultContainerId: String,
    profiles: List<ContainerProfile>,
    val selectionRevision: Long,
    val configurationRevision: Long,
    internal val repositoryIdentity: Any
) {
    val profiles: List<ContainerProfile> = Collections.unmodifiableList(profiles.map { it.frozenProfile() })
    val activeProfile: ContainerProfile = this.profiles.firstOrNull { it.id == selectedProfileId }
        ?: this.profiles.firstOrNull()
        ?: ContainerProfile.BUILTIN_ALPINE

    internal fun chrootRemovalFallback(removed: ContainerProfile): ContainerProfile? =
        if (selectedProfileId == removed.id && removed.isChroot) {
            profiles.filterNot { it.id == removed.id }.afterChrootRemoval(defaultContainerId)
        } else null

    fun resolveRuntimeProfile(useDefault: Boolean): ContainerProfile =
        profiles.firstOrNull { !useDefault && it.id == selectedProfileId && it.isNativeLocal }
            ?: profiles.defaultRuntimeProfile(defaultContainerId)
}

class ContainerRuntimeProfileSnapshot internal constructor(
    val containerSnapshot: ContainerProfileSnapshot,
    val backend: ExecutionBackend,
    val backendSelectionRevision: Long,
    val useDefault: Boolean,
    private val checkSource: () -> Unit
) {
    val profile: ContainerProfile = containerSnapshot.resolveRuntimeProfile(useDefault)

    fun checkCurrent() = checkSource()
}

/**
 * 持久化当前选中的容器 profile 与用户自定义 profile 列表。
 *
 * DataStore 用法与 [ThemeSettingsRepository] 一致（构造注入即可，无需 DI module）。
 * 无 [ACTIVE_PROFILE_ID_KEY] 时返回 [ContainerProfile.BUILTIN_ID]，等同改动前——默认内置 Alpine。
 */
@Singleton
class ContainerSettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val filesDir: File? = null,
    private val openImportDirectory: (File) -> PinnedChrootEntry = { openChrootEntry(it, true) },
    private val verifyDirectories: (List<ChrootHostDirectory>) -> Unit = { require(it.isEmpty()) }
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.containerDataStore, context.filesDir,
        verifyDirectories = { ChrootHostDirectories.verifyAll(context, it) })

    private companion object {
        val ACTIVE_PROFILE_ID_KEY = stringPreferencesKey("active_profile_id")
        val CUSTOM_PROFILES_KEY = stringPreferencesKey("custom_profiles_json")
        /** 远程工作区模式下本地 MCP stdio 等服务的运行容器；无值时默认内置 Alpine。 */
        val DEFAULT_CONTAINER_ID_KEY = stringPreferencesKey("default_container_profile_id")
        /** 首次启动是否已写入内置 Alpine 默认项；置位后用户删光列表不再自动补回。 */
        val INITIALIZED_KEY = booleanPreferencesKey("initialized")
        /** 列表顺序是否已归一为「新建在前」的显示序；见 [ensureProfileDisplayOrder]。 */
        val ORDER_MIGRATED_KEY = booleanPreferencesKey("profile_order_migrated")
        /** 「容器与镜像」页使用说明公告已展示内容的哈希；无值或与当前内容哈希不一致时重新弹出。 */
        val ANNOUNCEMENT_SHOWN_HASH_KEY = stringPreferencesKey("container_announcement_shown_hash")
        /** 下载镜像页已下载/已安装的记录（JSON 列表）。 */
        val DOWNLOADED_IMAGES_KEY = stringPreferencesKey("downloaded_images_json")
        val downloadedImageSerializer = ListSerializer(DownloadedImageRecord.serializer())
        val profileSerializer = ListSerializer(ContainerProfile.serializer())
        val json = Json { ignoreUnknownKeys = true }
    }

    private val profileMutation = Mutex()
    private val profileChangePending = AtomicBoolean()
    private val snapshotIdentity = Any()

    private suspend fun mutateProfiles(block: suspend () -> Unit) = profileMutation.withLock {
        try { block() } finally { profileChangePending.set(false) }
    }
    private val configurationRevocations = CopyOnWriteArrayList<() -> Unit>()

    fun registerConfigurationRevocation(onRevoke: () -> Unit): AutoCloseable {
        configurationRevocations.add(onRevoke)
        return AutoCloseable { configurationRevocations.remove(onRevoke) }
    }

    private fun revokeConfiguration() {
        configurationRevocations.forEach { runCatching(it) }
    }
    private val profileSelectionRevision = AtomicLong()
    private val _profileSelectionRevisions = MutableStateFlow(0L)
    val activeProfileSelectionRevisions = _profileSelectionRevisions.asStateFlow()
    val activeProfileSelectionRevision: Long get() = profileSelectionRevision.get()

    private val configurationRevision = AtomicLong()
    private val _profileConfigurationRevisions = MutableStateFlow(0L)
    val profileConfigurationRevisions: StateFlow<Long> = _profileConfigurationRevisions.asStateFlow()
    val profileConfigurationRevision: Long get() = configurationRevision.get()

    private fun publishProfileConfigurationChange() {
        val revision = configurationRevision.incrementAndGet()
        _profileConfigurationRevisions.update { maxOf(it, revision) }
        revokeConfiguration()
    }

    suspend fun captureProfileSnapshot(): ContainerProfileSnapshot = profileMutation.withLock {
        val prefs = dataStore.data.first()
        ContainerProfileSnapshot(
            prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID,
            prefs[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID,
            prefs.profilesOrEmpty(),
            activeProfileSelectionRevision,
            profileConfigurationRevision,
            snapshotIdentity
        )
    }

    suspend fun captureRuntimeProfileSnapshot(backends: ExecutionBackendRegistry): ContainerRuntimeProfileSnapshot {
        val backendRevision = backends.selectionRevision
        val backend = backends.currentBackend()
        val backendId = backend.id
        val backendInstanceId = backend.instanceId
        val capabilities = backend.capabilities
        val publication = backends.publication(backendId)
            ?: throw CancellationException("Local service execution backend is unavailable")
        fun checkBackend() {
            publication.checkCurrent()
            if (publication.backend !== backend || backends.selectionRevision != backendRevision ||
                backends.activeBackend.value !== backend || backend.id != backendId ||
                backend.instanceId != backendInstanceId || backend.capabilities != capabilities) {
                throw CancellationException("Local service execution backend changed")
            }
        }
        checkBackend()
        val snapshot = captureProfileSnapshot()
        val useDefault = backendId == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID || capabilities.isRemoteEnvironment
        return ContainerRuntimeProfileSnapshot(snapshot, backend, backendRevision, useDefault) {
            checkBackend()
            checkProfileSnapshot(snapshot)
            checkBackend()
        }.also { it.checkCurrent() }
    }

    fun checkProfileSnapshot(snapshot: ContainerProfileSnapshot) {
        if (profileChangePending.get()) throw CancellationException("Container profile update is pending")
        checkProfileSnapshotRevision(snapshot)
        if (profileChangePending.get()) throw CancellationException("Container profile update is pending")
    }

    private fun checkProfileSnapshotRevision(snapshot: ContainerProfileSnapshot) {
        if (snapshot.repositoryIdentity !== snapshotIdentity ||
            snapshot.selectionRevision != activeProfileSelectionRevision ||
            snapshot.configurationRevision != profileConfigurationRevision) {
            throw CancellationException("Container profile configuration changed")
        }
    }

    internal suspend fun withMobileBuildProfiles(action: (List<ContainerProfile>) -> Unit) = profileMutation.withLock {
        action(customProfilesFlow.first())
    }

    /** SAF permissions are app-wide. Serialize workspace release with profile verification/publication. */
    internal suspend fun releaseIfUnusedByChroot(tree: String, release: () -> Unit) = profileMutation.withLock {
        val raw = dataStore.data.first()[CUSTOM_PROFILES_KEY]
        // An unreadable profile list is not proof that nobody needs this grant.
        val profiles = raw?.let { json.decodeFromString(profileSerializer, it) }.orEmpty()
        if (profiles.none { p -> p.isChroot && p.chrootHostDirectories.any { it.treeUri == tree } }) release()
    }

    /** 当前选中的 profile id；无值时默认内置 Alpine。 */
    val activeProfileIdFlow: Flow<String> = dataStore.data.map { prefs ->
        prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
    }

    /** 远程模式下的默认容器 id；无值时默认内置 Alpine。 */
    val defaultContainerIdFlow: Flow<String> = dataStore.data.map { prefs ->
        prefs[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
    }

    private fun Preferences.profilesOrEmpty(): List<ContainerProfile> =
        this[CUSTOM_PROFILES_KEY]?.let { raw ->
            runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
        } ?: emptyList()

    /** 用户自定义 profile 列表（不含内置）。解析失败回退空列表。 */
    val customProfilesFlow: Flow<List<ContainerProfile>> = dataStore.data.map { it.profilesOrEmpty() }

    /**
     * 当前选中的 profile。id 在列表中已不存在（被删除）时回退列表首项，列表为空回退内置 Alpine，
     * 保证调用方总能拿到一个可用 profile。
     */
    val activeProfileFlow: Flow<ContainerProfile> = dataStore.data.map { prefs ->
        val id = prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
        val profiles = prefs.profilesOrEmpty()
        profiles.firstOrNull { it.id == id }
            ?: profiles.firstOrNull()
            ?: ContainerProfile.BUILTIN_ALPINE
    }

    suspend fun setActiveProfile(id: String): Unit = mutateProfiles {
        var changed = false
        dataStore.edit { prefs ->
            val previous = prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            val next = id.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            changed = previous != next
            if (changed) profileChangePending.set(true)
            prefs[ACTIVE_PROFILE_ID_KEY] = id
        }
        if (changed) profileSelectionRevision.incrementAndGet()
        _profileSelectionRevisions.update { maxOf(it, profileSelectionRevision.get()) }
        if (changed) revokeConfiguration()
    }

    suspend fun setDefaultContainerId(id: String): Unit = mutateProfiles {
        var changed = false
        dataStore.edit { prefs ->
            val previous = prefs[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            val next = id.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            changed = previous != next
            if (changed) profileChangePending.set(true)
            prefs[DEFAULT_CONTAINER_ID_KEY] = id
        }
        if (changed) publishProfileConfigurationChange()
    }

    /**
     * 首次启动（或旧版本升级）兜底：把内置 Alpine 补入列表（若缺），保证列表始终有内置项。
     * 置位初始化标记后不再自动补回——用户后续删光列表由空态手动恢复。
     * 存量设备已配自定义镜像时同样补入（旧版列表始终含内置项，升级不能让它消失）。
     */
    suspend fun ensureBuiltinDefault(): Unit = mutateProfiles {
        var changed = false
        dataStore.edit { prefs ->
            if (prefs[INITIALIZED_KEY] == true) return@edit
            prefs[INITIALIZED_KEY] = true
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
            } ?: emptyList()
            if (current.none { it.id == ContainerProfile.BUILTIN_ID }) {
                profileChangePending.set(true)
                prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(
                    profileSerializer, listOf(ContainerProfile.BUILTIN_ALPINE) + current
                )
                changed = true
            }
        }
        if (changed) publishProfileConfigurationChange()
    }

    /**
     * 存量用户顺序归一：列表历史上「新建在前」是靠读取时按 createdAt 倒序排出来的，
     * 存储顺序其实是插入序（旧在前）。改用显式拖拽顺序后不再实时排序，
     * 故首次升级把存储顺序按 createdAt 倒序重写一次，保证升级前后用户看到的一致。
     */
    suspend fun ensureProfileDisplayOrder(): Unit = mutateProfiles {
        var sourceChanged = false
        dataStore.edit { prefs ->
            if (prefs[ORDER_MIGRATED_KEY] == true) return@edit
            prefs[ORDER_MIGRATED_KEY] = true
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
            } ?: emptyList()
            val ordered = current.sortedByDescending { it.createdAt }
            val selectedId = prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            val previous = current.firstOrNull { it.id == selectedId } ?: current.firstOrNull() ?: ContainerProfile.BUILTIN_ALPINE
            val next = ordered.firstOrNull { it.id == selectedId } ?: ordered.firstOrNull() ?: ContainerProfile.BUILTIN_ALPINE
            val defaultId = prefs[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            sourceChanged = previous != next || current.defaultRuntimeProfile(defaultId) != ordered.defaultRuntimeProfile(defaultId)
            if (sourceChanged) profileChangePending.set(true)
            prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, ordered)
        }
        if (sourceChanged) publishProfileConfigurationChange()
    }

    /**
     * 按传入 id 顺序重排列表（只改顺序，不碰内容）。
     * 未出现在 [orderedIds] 里的项（并发新增）按原相对顺序追加到末尾，不会丢配置。
     */
    suspend fun reorderCustomProfiles(orderedIds: List<String>): Unit = mutateProfiles {
        var sourceChanged = false
        dataStore.edit { prefs ->
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
            } ?: emptyList()
            val byId = current.associateBy { it.id }
            val ordered = orderedIds.mapNotNull { byId[it] } + current.filterNot { it.id in orderedIds }
            val selectedId = prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            val previous = current.firstOrNull { it.id == selectedId } ?: current.firstOrNull() ?: ContainerProfile.BUILTIN_ALPINE
            val next = ordered.firstOrNull { it.id == selectedId } ?: ordered.firstOrNull() ?: ContainerProfile.BUILTIN_ALPINE
            // 选中项已删除时，首项回退也是实际执行来源。
            val defaultId = prefs[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
            sourceChanged = previous != next || current.defaultRuntimeProfile(defaultId) != ordered.defaultRuntimeProfile(defaultId)
            if (sourceChanged) profileChangePending.set(true)
            prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, ordered)
        }
        if (sourceChanged) publishProfileConfigurationChange()
    }

    /** 已展示公告内容的哈希；无值表示从未展示过。 */
    val announcementShownHashFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[ANNOUNCEMENT_SHOWN_HASH_KEY]
    }

    suspend fun markAnnouncementShown(hash: String) {
        dataStore.edit { it[ANNOUNCEMENT_SHOWN_HASH_KEY] = hash }
    }

    /** 已下载镜像记录列表（按 entryId 去重，最新覆盖旧的）。 */
    val downloadedImagesFlow: Flow<List<DownloadedImageRecord>> = dataStore.data.map { prefs ->
        prefs[DOWNLOADED_IMAGES_KEY]?.let { raw ->
            runCatching { json.decodeFromString(downloadedImageSerializer, raw) }.getOrNull()
        } ?: emptyList()
    }

    suspend fun upsertDownloadedImage(record: DownloadedImageRecord): Unit = profileMutation.withLock {
        dataStore.edit { prefs ->
            val current = prefs[DOWNLOADED_IMAGES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(downloadedImageSerializer, raw) }.getOrNull()
            } ?: emptyList()
            val merged = current.filterNot { it.entryId == record.entryId } + record
            prefs[DOWNLOADED_IMAGES_KEY] = json.encodeToString(downloadedImageSerializer, merged)
        }
    }

    suspend fun removeDownloadedImage(entryId: String): Unit = profileMutation.withLock {
        dataStore.edit { prefs ->
            val current = prefs[DOWNLOADED_IMAGES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(downloadedImageSerializer, raw) }.getOrNull()
            } ?: emptyList()
            prefs[DOWNLOADED_IMAGES_KEY] =
                json.encodeToString(downloadedImageSerializer, current.filterNot { it.entryId == entryId })
        }
    }

    /**
     * 新增或覆盖同名 id 的自定义 profile。
     * createdAt 规则：传入非 0 则用传入值；为 0 时若原记录存在（编辑场景，表单重建丢了时间）保留原时间。
     * 位置规则：列表顺序由用户拖拽决定（存储顺序即显示顺序），故新增插到最前（沿用旧的「新建在前」观感），
     * 编辑原地替换、不动位置。
     */
    suspend fun upsertCustomProfile(
        profile: ContainerProfile,
        expectedSnapshot: ContainerProfileSnapshot? = null
    ) = upsertFrozenProfile(profile.frozenProfile(), expectedSnapshot)

    private suspend fun upsertFrozenProfile(profile: ContainerProfile, expectedSnapshot: ContainerProfileSnapshot?): Unit = mutateProfiles {
        expectedSnapshot?.let(::checkProfileSnapshotRevision)
        if (profile.chrootHostDirectories.isNotEmpty()) {
            require(profile.isChroot && !profile.isBuiltin && profile.rootfsSource !is RootfsSource.RemoteSsh &&
                profile.extraArgs.isEmpty() && profile.extraBindings.isEmpty())
            withContext(Dispatchers.IO) { verifyDirectories(profile.chrootHostDirectories) }
        }
        var changed = false
        dataStore.edit { prefs ->
            expectedSnapshot?.let(::checkProfileSnapshotRevision)
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
            } ?: emptyList()
            if (expectedSnapshot != null &&
                current.singleOrNull { it.id == profile.id } != expectedSnapshot.profiles.singleOrNull { it.id == profile.id }) {
                throw CancellationException("Container profile publication source changed")
            }
            val existing = current.firstOrNull { it.id == profile.id }
            if (existing == profile) return@edit
            val final = when {
                profile.createdAt != 0L -> profile
                existing != null && existing.createdAt != 0L -> profile.copy(createdAt = existing.createdAt)
                else -> profile.copy(createdAt = System.currentTimeMillis())
            }
            val merged = if (existing != null) {
                current.map { if (it.id == final.id) final else it }
            } else {
                listOf(final) + current
            }
            if (current != merged) {
                profileChangePending.set(true)
                prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, merged)
                changed = true
            }
        }
        if (changed) publishProfileConfigurationChange()
    }

    private fun MutablePreferences.updateChrootRemovalReferences(
        snapshot: ContainerProfileSnapshot,
        profile: ContainerProfile,
        next: List<ContainerProfile>
    ): Boolean {
        val selected = this[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
        val default = this[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
        if (selected != snapshot.selectedProfileId || default != snapshot.defaultContainerId) {
            throw CancellationException("CHROOT selection changed before removal")
        }
        if (selected == profile.id) {
            val fallback = next.afterChrootRemoval(default)
            if (fallback == null || fallback != snapshot.chrootRemovalFallback(profile)) {
                throw CancellationException("CHROOT removal fallback changed")
            }
            this[ACTIVE_PROFILE_ID_KEY] = fallback.id
        }
        if (default == profile.id) this[DEFAULT_CONTAINER_ID_KEY] = next.defaultRuntimeProfile(default).id
        return selected == profile.id
    }

    internal suspend fun publishRestoredChroot(
        snapshot: ContainerProfileSnapshot, profile: ContainerProfile, instance: ChrootInstance, checkCurrent: () -> Unit
    ): Unit = mutateProfiles {
        require(profile.isChroot && !profile.isBuiltin && profile.chrootInstance == null && instance.hasValidIdentity())
        require(!profile.shareHostRoot && profile.chrootHostDirectories.isEmpty() && profile.env.isEmpty() &&
            profile.extraArgs.isEmpty() && profile.extraBindings.isEmpty())
        checkProfileSnapshotRevision(snapshot)
        checkCurrent()
        dataStore.edit { prefs ->
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { json.decodeFromString(profileSerializer, it) }.orEmpty()
            if (current != snapshot.profiles || profile.id == snapshot.selectedProfileId || profile.id == snapshot.defaultContainerId ||
                current.any { it.id == profile.id || it.chrootInstance?.id == instance.id }) {
                throw CancellationException("Restored CHROOT needs a fresh profile and instance")
            }
            checkProfileSnapshotRevision(snapshot)
            checkCurrent()
            val next = listOf(profile.copy(chrootInstance = instance).frozenProfile()) + current
            profileChangePending.set(true)
            prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, next)
        }
        publishProfileConfigurationChange()
    }

    suspend fun publishChrootInstance(
        snapshot: ContainerProfileSnapshot,
        profile: ContainerProfile,
        instance: ChrootInstance?,
        checkCurrent: () -> Unit = {}
    ): Unit = mutateProfiles {
        checkCurrent()
        checkProfileSnapshotRevision(snapshot)
        if (!profile.isChroot || profile.isBuiltin ||
            snapshot.profiles.singleOrNull { it.id == profile.id } != profile ||
            (instance != null && profile.chrootInstance != null) ||
            (instance == null && profile.chrootInstance == null)) {
            throw CancellationException("CHROOT profile publication source changed")
        }
        var selectionChanged = false
        dataStore.edit { prefs ->
            checkCurrent()
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
            } ?: emptyList()
            if (current.singleOrNull { it.id == profile.id } != profile) {
                throw CancellationException("CHROOT profile publication source changed")
            }
            val next = if (instance != null) {
                current.map { if (it.id == profile.id) it.copy(chrootInstance = instance) else it }
            } else {
                current.filterNot { it.id == profile.id }
            }
            profileChangePending.set(true)
            prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, next)
            if (instance == null) selectionChanged = prefs.updateChrootRemovalReferences(snapshot, profile, next)
        }
        if (selectionChanged) {
            val revision = profileSelectionRevision.incrementAndGet()
            _profileSelectionRevisions.update { maxOf(it, revision) }
        }
        publishProfileConfigurationChange()
    }

    suspend fun removeUninstalledChrootProfile(
        snapshot: ContainerProfileSnapshot,
        profile: ContainerProfile,
        checkCurrent: () -> Unit
    ): Unit = mutateProfiles {
        checkProfileSnapshotRevision(snapshot)
        require(profile.isChroot && !profile.isBuiltin && profile.chrootInstance == null)
        if (snapshot.profiles.singleOrNull { it.id == profile.id } != profile) {
            throw CancellationException("CHROOT configuration removal source changed")
        }
        var selectionChanged = false
        dataStore.edit { prefs ->
            checkCurrent()
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { json.decodeFromString(profileSerializer, it) }.orEmpty()
            if (current.singleOrNull { it.id == profile.id } != profile) {
                throw CancellationException("CHROOT configuration removal source changed")
            }
            val next = current.filterNot { it.id == profile.id }
            profileChangePending.set(true)
            prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, next)
            selectionChanged = prefs.updateChrootRemovalReferences(snapshot, profile, next)
        }
        if (selectionChanged) {
            val revision = profileSelectionRevision.incrementAndGet()
            _profileSelectionRevisions.update { maxOf(it, revision) }
        }
        publishProfileConfigurationChange()
    }

    internal suspend fun reviewChrootImportCopy(
        snapshot: ContainerProfileSnapshot,
        profile: ContainerProfile
    ): ChrootImportCopy? {
        val base = filesDir ?: return null
        if (profile.rootfsSource !is RootfsSource.LocalFile) return null
        checkProfileSnapshot(snapshot)
        return withContext(Dispatchers.IO) {
            val prefs = dataStore.data.first()
            currentCoroutineContext().ensureActive()
            captureChrootImport(base, prefs, snapshot, profile)
        }
    }

    private fun captureChrootImport(
        base: File,
        prefs: Preferences,
        snapshot: ContainerProfileSnapshot,
        profile: ContainerProfile
    ): ChrootImportCopy? = try {
        val profiles = prefs[CUSTOM_PROFILES_KEY]?.let { json.decodeFromString(profileSerializer, it) }
        val downloads = prefs[DOWNLOADED_IMAGES_KEY]?.let { json.decodeFromString(downloadedImageSerializer, it) }.orEmpty()
        if (profiles == null || profiles != snapshot.profiles || profiles.singleOrNull { it.id == profile.id } != profile) null
        else ChrootImportCopy.capture(base, profile, profiles.filterNot { it.id == profile.id }, downloads)
    } catch (_: Exception) { null }

    internal suspend fun finishChrootRemoval(
        reviewed: ContainerProfileSnapshot,
        removed: ContainerProfile,
        importCopy: ChrootImportCopy?,
        applyMode: suspend (ExecutionMode) -> Unit
    ) = profileMutation.withLock {
        if (reviewed.repositoryIdentity !== snapshotIdentity || !removed.isChroot || removed.isBuiltin ||
            reviewed.profiles.singleOrNull { it.id == removed.id } != removed ||
            profileConfigurationRevision != reviewed.configurationRevision + 1) return@withLock
        val prefs = dataStore.data.first()
        val profiles = prefs[CUSTOM_PROFILES_KEY]?.let { json.decodeFromString(profileSerializer, it) } ?: return@withLock
        if (profiles.any { it.id == removed.id }) return@withLock
        val target = reviewed.chrootRemovalFallback(removed)
        if (target != null && activeProfileSelectionRevision == reviewed.selectionRevision + 1 &&
            prefs[ACTIVE_PROFILE_ID_KEY] == target.id && (profiles.singleOrNull { it.id == target.id } == target ||
                (profiles.isEmpty() && target == ContainerProfile.BUILTIN_ALPINE))) {
            currentCoroutineContext().ensureActive()
            applyMode(target.mode)
        }
        if (importCopy != null && filesDir != null) withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            try {
                val downloads = prefs[DOWNLOADED_IMAGES_KEY]?.let { json.decodeFromString(downloadedImageSerializer, it) }.orEmpty()
                importCopy.deleteIfUnchanged(filesDir, removed, profiles, downloads, openImportDirectory)
            } catch (_: Exception) { }
        }
    }

    suspend fun deleteCustomProfile(id: String): Unit = mutateProfiles {
        var changed = false
        var selectionChanged = false
        dataStore.edit { prefs ->
            val current = prefs[CUSTOM_PROFILES_KEY]?.let { raw ->
                runCatching { json.decodeFromString(profileSerializer, raw) }.getOrNull()
            } ?: emptyList()
            val remaining = current.filterNot { it.id == id }
            if (current != remaining) {
                profileChangePending.set(true)
                prefs[CUSTOM_PROFILES_KEY] = json.encodeToString(profileSerializer, remaining)
                val selectedId = prefs[ACTIVE_PROFILE_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
                if (selectedId == id) {
                    val fallback = remaining.firstOrNull()?.id ?: ContainerProfile.BUILTIN_ID
                    prefs[ACTIVE_PROFILE_ID_KEY] = fallback
                    selectionChanged = fallback != selectedId
                }
                val defaultId = prefs[DEFAULT_CONTAINER_ID_KEY]?.takeIf { it.isNotBlank() } ?: ContainerProfile.BUILTIN_ID
                if (defaultId == id) {
                    prefs[DEFAULT_CONTAINER_ID_KEY] = remaining.defaultRuntimeProfile(id).id
                }
                changed = true
            }
        }
        if (selectionChanged) {
            val revision = profileSelectionRevision.incrementAndGet()
            _profileSelectionRevisions.update { maxOf(it, revision) }
        }
        if (changed) publishProfileConfigurationChange()
    }
}
