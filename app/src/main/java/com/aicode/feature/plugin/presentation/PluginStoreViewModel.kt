package com.aicode.feature.plugin.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.plugin.data.PluginStoreSettingsRepository
import com.aicode.feature.plugin.data.index.NoMatchingReleaseException
import com.aicode.feature.plugin.data.index.PluginIndexClient
import com.aicode.feature.plugin.data.index.PluginIndexPlugin
import com.aicode.feature.plugin.data.index.PluginIndexSource
import com.aicode.feature.plugin.data.index.PluginIndexSourceRepository
import com.aicode.feature.plugin.data.index.PluginLogoCacheEntry
import com.aicode.feature.plugin.data.index.isPluginIndexCacheFresh
import com.aicode.feature.plugin.domain.PluginInstallOrigin
import com.aicode.feature.plugin.domain.PluginInstallOriginKind
import com.aicode.feature.plugin.domain.PluginInstallResult
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginPackageExpectation
import com.aicode.feature.plugin.domain.PluginPreview
import com.aicode.feature.plugin.domain.PluginPreviewResult
import com.aicode.feature.plugin.domain.SemVer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.net.URI
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


data class PluginStoreItem(val plugin: PluginIndexPlugin, val source: PluginIndexSource, val installedVersion: String?, val updateAvailable: Boolean, val compatible: Boolean, val stale: Boolean = false) {
    val key: String get() = "${source.id}:${plugin.id}"
}
data class PluginStorePreview(val preview: PluginPreview, val downloadUrl: String)

internal fun isPluginRepositoryConfirmed(input: String, expected: String): Boolean {
    fun repository(value: String): Pair<String, String>? {
        if (value.any { it.isISOControl() }) return null
        val text = value.trim()
        if (text.any { it <= ' ' || it == '\\' }) return null
        val uri = runCatching { URI(if ("://" in text) text else "https://github.com/$text") }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || !uri.host.equals("github.com", ignoreCase = true) ||
            uri.port !in setOf(-1, 443) || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val segments = uri.rawPath.orEmpty().removePrefix("/").trimEnd('/').split('/')
        val allowed = Regex("[A-Za-z0-9_.-]+")
        if (segments.size != 2 || segments.any { !allowed.matches(it) || it in setOf(".", "..") }) return null
        val name = segments[1].lowercase().removeSuffix(".git")
        return if (name.isBlank()) null else segments[0].lowercase() to name
    }
    val actual = repository(input) ?: return false
    return actual == repository(expected)
}
internal data class PluginStoreUiState(
    val loading: Boolean = true,
    val sources: List<PluginIndexSource> = emptyList(),
    val items: List<PluginStoreItem> = emptyList(),
    val downloading: String? = null,
    val downloadProgress: Float? = null,
    val logoRefreshVersion: Long = 0,
    val preview: PluginStorePreview? = null,
    val problem: PluginProblem? = null,
    val itemProblems: Map<String, PluginProblem> = emptyMap(),
    val previewKey: String? = null,
    val sourceProblem: PluginProblem? = null,
    val sourceSaved: Boolean = false,
    val installedId: String? = null,
    val notice: Int? = null,
    val mirror: String = ""
)

@HiltViewModel
class PluginStoreViewModel @Inject constructor(
    private val client: PluginIndexClient,
    private val sources: PluginIndexSourceRepository,
    private val settings: PluginStoreSettingsRepository,
    private val manager: PluginManager
) : ViewModel() {
    private val mutableState = MutableStateFlow(PluginStoreUiState())
    internal val state = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private val downloadJob = AtomicReference<Job?>()
    private val loadRevision = AtomicLong()
    private val downloadRevision = AtomicLong()
    private val fetchedAt = MutableStateFlow<Map<String, Long>>(emptyMap())

    init {
        viewModelScope.launch {
            sources.sources.collect { list ->
                val changed = mutableState.value.sources.map { it.indexUrl } != list.map { it.indexUrl }
                mutableState.update { it.copy(sources = list) }
                if (changed) {
                    cancelDownload()
                    dismissPreview()
                    load(false)
                }
            }
        }
        viewModelScope.launch { settings.downloadMirror.collect { mirror -> mutableState.update { it.copy(mirror = mirror) } } }
        viewModelScope.launch {
            manager.plugins.map { installed -> installed.associate { it.record.id to it.record.version } }.distinctUntilChanged().collect { versions ->
                mutableState.update { state -> state.copy(items = state.items.map { item ->
                    val version = versions[item.plugin.id]
                    item.copy(installedVersion = version, updateAvailable = isNewer(item.plugin.version, version))
                }) }
            }
        }
    }

    fun refresh() {
        mutableState.update { it.copy(logoRefreshVersion = it.logoRefreshVersion + 1) }
        load(true)
    }

    fun openStore() {
        if (state.value.loading) return
        val now = System.currentTimeMillis()
        if (state.value.sources.any { !isPluginIndexCacheFresh(fetchedAt.value[it.id] ?: 0, now) }) load(false)
    }

    suspend fun readPluginLogoCache(url: String): PluginLogoCacheEntry? = client.readPluginLogoCache(url)
    suspend fun refreshPluginLogo(url: String): PluginLogoCacheEntry? = client.refreshPluginLogo(url)

    private fun load(force: Boolean) {
        loadJob?.cancel()
        val revision = loadRevision.incrementAndGet()
        val list = state.value.sources
        val previous = state.value.items.groupBy { it.source.id }
        mutableState.update { it.copy(loading = true, items = it.items.filter { item ->
            list.any { source -> source.id == item.source.id && source.indexUrl == item.source.indexUrl }
        }, problem = null) }
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            manager.ensureLoaded()
            val cachedItems = mutableListOf<PluginStoreItem>()
            list.forEach { source ->
                currentCoroutineContext().ensureActive()
                val cached = client.readCachedIndex(source)
                if (revision != loadRevision.get()) return@launch
                val installed = manager.plugins.value.associate { it.record.id to it.record.version }
                cachedItems += cached?.index?.plugins?.map { plugin ->
                    val version = installed[plugin.id]
                    PluginStoreItem(plugin, source, version, isNewer(plugin.version, version), client.isCompatible(plugin), cached.stale)
                } ?: previous[source.id].orEmpty().filter { it.source.indexUrl == source.indexUrl }
                if (cached != null) fetchedAt.update { it + (source.id to cached.fetchedAt) }
            }
            mutableState.update { if (revision == loadRevision.get()) it.copy(items = cachedItems) else it }
            val items = mutableListOf<PluginStoreItem>()
            val fallback = cachedItems.groupBy { it.source.id }
            var failed = false
            list.forEach { source ->
                currentCoroutineContext().ensureActive()
                if (revision != loadRevision.get()) return@launch
                try {
                    val result = client.fetchIndex(source, force)
                    currentCoroutineContext().ensureActive()
                    if (revision != loadRevision.get()) return@launch
                    val installed = manager.plugins.value.associate { it.record.id to it.record.version }
                    items += result.index.plugins.map { plugin ->
                        val version = installed[plugin.id]
                        PluginStoreItem(plugin, source, version, isNewer(plugin.version, version), client.isCompatible(plugin), result.stale)
                    }
                    fetchedAt.update { it + (source.id to result.fetchedAt) }
                    if (!result.stale) sources.markFetched(source.id, result.fetchedAt)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true; items += fallback[source.id].orEmpty().map { it.copy(stale = true) } }
            }
            mutableState.update { if (revision == loadRevision.get()) it.copy(loading = false, items = items,
                problem = if (failed) PluginProblem("INDEX_FAILED", R.string.plugin_store_error) else null) else it }
        }
    }

    fun download(item: PluginStoreItem) {
        if (!item.compatible || state.value.downloading != null || state.value.preview != null ||
            state.value.sources.none { it.id == item.source.id && it.indexUrl == item.source.indexUrl }) return
        val revision = downloadRevision.incrementAndGet()
        mutableState.update { it.copy(downloading = item.key, downloadProgress = null,
            itemProblems = it.itemProblems - item.key, notice = null) }
        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var staged: String? = null
            fun current() = downloadRevision.get() == revision && state.value.downloading == item.key
            try {
                val asset = client.resolveRelease(item.plugin)
                currentCoroutineContext().ensureActive()
                if (!current()) return@launch
                client.download(asset) { downloaded, total ->
                    mutableState.update { state ->
                        if (current()) state.copy(downloadProgress = (downloaded.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 1f)) else state
                    }
                }.use { downloaded ->
                    currentCoroutineContext().ensureActive()
                    if (!current()) return@use
                    val origin = PluginInstallOrigin(PluginInstallOriginKind.INDEX, item.source.id, item.source.name,
                        item.source.indexUrl, item.plugin.repository, officialUpstream = false)
                    val expected = PluginPackageExpectation(item.plugin.id, asset.version, item.plugin.author, item.plugin.repository, downloaded.archiveSha256)
                    when (val result = downloaded.file.inputStream().use { manager.preview(it, origin, expected) }) {
                        is PluginPreviewResult.Success -> {
                            staged = result.preview.token
                            currentCoroutineContext().ensureActive()
                            mutableState.update { state -> if (current()) state.copy(
                                preview = PluginStorePreview(result.preview, downloaded.downloadUrl), previewKey = item.key) else state }
                            if (state.value.preview?.preview?.token == staged) staged = null
                        }
                        is PluginPreviewResult.Failure -> result.errors.firstOrNull()?.let { error ->
                            mutableState.update { state -> if (current()) state.copy(
                                itemProblems = state.itemProblems + (item.key to error.toProblem())) else state }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is NoMatchingReleaseException) {
                    FileLogger.w("PluginStore", "Release resolution failed for ${item.plugin.id}@${item.plugin.version.orEmpty()}", failure)
                } else {
                    FileLogger.w("PluginStore", "Package request failed for ${item.plugin.id}@${item.plugin.version.orEmpty()}: ${failure.javaClass.simpleName}")
                }
                mutableState.update { state -> if (current()) state.copy(
                    itemProblems = state.itemProblems + (item.key to downloadProblem(failure))) else state }
            }
            finally {
                withContext(NonCancellable) { staged?.let { manager.discardPreview(it) } }
                downloadJob.compareAndSet(currentCoroutineContext()[Job], null)
                mutableState.update { state -> if (current()) state.copy(downloading = null, downloadProgress = null) else state }
            }
        }
        downloadJob.set(job)
        job.start()
    }

    fun cancelDownload() {
        val job = downloadJob.getAndSet(null) ?: return
        downloadRevision.incrementAndGet()
        job.cancel()
        mutableState.update { it.copy(downloading = null, downloadProgress = null) }
    }
    fun dismissPreview() {
        val token = state.value.preview?.preview?.token ?: return
        mutableState.update { it.copy(preview = null, previewKey = null) }
        viewModelScope.launch(NonCancellable + Dispatchers.IO) { manager.discardPreview(token) }
    }
    fun install(token: String, repositoryConfirmation: String) {
        val preview = state.value.preview?.preview ?: return
        if (preview.token != token || state.value.downloading != null ||
            !isPluginRepositoryConfirmed(repositoryConfirmation, preview.manifest.repository)) return
        val key = state.value.previewKey
        mutableState.update { it.copy(preview = null, downloading = key ?: token, downloadProgress = null) }
        viewModelScope.launch {
            try {
                when (val result = withContext(NonCancellable) { try { manager.install(token) } finally { manager.discardPreview(token) } }) {
                    is PluginInstallResult.Success -> mutableState.update {
                        it.copy(installedId = result.plugin.record.id, notice = R.string.plugin_install_disabled)
                    }
                    is PluginInstallResult.Failure -> result.errors.firstOrNull()?.let { error ->
                        mutableState.update { state ->
                            if (key == null) state.copy(problem = error.toProblem())
                            else state.copy(itemProblems = state.itemProblems + (key to error.toProblem()))
                        }
                    }
                }
            } finally { mutableState.update { it.copy(downloading = null, previewKey = null) } }
        }
    }
    internal fun consumeInstalled() { mutableState.update { it.copy(installedId = null) } }
    fun saveSources(value: String, mirror: String) {
        viewModelScope.launch {
            val result = sources.setCustomSources(value.lines())
            val mirrorResult = settings.setDownloadMirror(mirror)
            mutableState.update { it.copy(sourceProblem = if (result.isFailure || mirrorResult.isFailure) PluginProblem("SOURCE_INVALID", R.string.plugin_source_invalid) else null,
                sourceSaved = result.isSuccess && mirrorResult.isSuccess) }
        }
    }
    override fun onCleared() {
        loadRevision.incrementAndGet()
        downloadRevision.incrementAndGet()
        loadJob?.cancel()
        downloadJob.getAndSet(null)?.cancel()
        state.value.preview?.preview?.token?.let { token -> kotlinx.coroutines.CoroutineScope(NonCancellable + Dispatchers.IO).launch { manager.discardPreview(token) } }
        super.onCleared()
    }
    companion object {
        internal fun downloadProblem(failure: Exception): PluginProblem = when (failure) {
            is NoMatchingReleaseException -> PluginProblem("RELEASE_NOT_FOUND", R.string.plugin_store_release_not_found)
            else -> PluginProblem("DOWNLOAD_FAILED", R.string.plugin_store_download_error, failure.javaClass.simpleName)
        }
        internal fun isNewer(candidate: String?, installed: String?): Boolean =
            candidate?.let(SemVer::parse)?.let { left -> installed?.let(SemVer::parse)?.let { left > it } } ?: false
    }
}
