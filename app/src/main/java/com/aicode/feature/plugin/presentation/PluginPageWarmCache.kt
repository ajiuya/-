package com.aicode.feature.plugin.presentation

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.MainThread
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aicode.R
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginLoadState
import com.aicode.feature.plugin.domain.PluginPage
import com.aicode.feature.plugin.domain.PluginSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal val LocalPluginPageWarmCache = staticCompositionLocalOf<PluginPageWarmCache?> { null }

@Composable
internal fun rememberPluginPageWarmCache(): PluginPageWarmCache? {
    val host = LocalPluginSlotHost.current ?: return null
    val context = LocalContext.current
    val cache = remember(context, host) { PluginPageWarmCache(context, host.manager.snapshot) }
    val scope = rememberCoroutineScope()
    val dark = PluginThemeTokens.isDark(MaterialTheme.colorScheme)
    DisposableEffect(cache) {
        val app = context.applicationContext
        app.registerComponentCallbacks(cache)
        onDispose {
            app.unregisterComponentCallbacks(cache)
            cache.close()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val theme = rememberUpdatedState(dark)
    DisposableEffect(cache, lifecycle) {
        val observer = cache.observe(lifecycle, scope) { theme.value }
        onDispose { observer.close() }
    }
    DisposableEffect(cache, dark) { onDispose { cache.pause() } }
    return cache
}

internal data class PluginPageWarmKey(
    val pluginId: String,
    val localId: String,
    val slot: String?,
    val file: String,
    val installRevision: String,
    val contentHash: String,
    val activationEpoch: Long,
    val dark: Boolean
) {
    fun matches(snapshot: PluginSnapshot): Boolean {
        if (snapshot.loadState != PluginLoadState.LOADED) return false
        val plugin = snapshot.plugins.firstOrNull { it.record.id == pluginId } ?: return false
        val record = plugin.record
        return plugin.isActive && record.installRevision == installRevision && record.contentHash == contentHash &&
            record.activationEpoch == activationEpoch && file in record.fileHashes && plugin.content.pages.any {
                it.pluginId == pluginId && it.localId == localId && it.slot == slot && it.pageFile == file
            }
    }
}

@MainThread
internal class PluginPageWarmCache(context: Context, private val snapshots: StateFlow<PluginSnapshot>) : ComponentCallbacks2, AutoCloseable {
    private val shells = PluginPageShells(context)
    private var warming: Job? = null
    private var invalidation: Job? = null
    private var viewers = 0
    private var closed = false

    fun observe(lifecycle: Lifecycle, scope: CoroutineScope, dark: () -> Boolean): AutoCloseable {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> resume(scope, dark(), lifecycle)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> pause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        return AutoCloseable {
            lifecycle.removeObserver(observer)
            pause()
        }
    }

    fun resume(scope: CoroutineScope, dark: Boolean, lifecycle: Lifecycle) {
        val target = recent ?: return
        if (closed || viewers != 0 || target.dark != dark || !shells.isEmpty || warming != null) return
        warming = scope.launch {
            snapshots.first { it.loadState != PluginLoadState.INITIAL }
            if (!canWarm(target)) return@launch
            withFrameNanos { }
            delay(200)
            // 导航动画期间可能只有 STARTED；首帧延时与过渡并行，真正恢复后才创建视图。
            lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
            if (canWarm(target) && lifecycle.currentState == Lifecycle.State.RESUMED) shells.prepare(target)
        }
        invalidation = scope.launch {
            snapshots.first { it.loadState != PluginLoadState.INITIAL && !target.matches(it) }
            if (recent == target) recent = null
            warming?.cancel()
            shells.clear()
        }
    }

    private fun canWarm(target: PluginPageWarmKey) = !closed && viewers == 0 && shells.isEmpty &&
        recent == target && target.matches(snapshots.value)

    fun viewerEntered() {
        viewers++
        warming?.cancel()
    }

    fun viewerLeft() {
        if (viewers > 0) viewers--
    }

    fun take(capture: PluginCapture, page: PluginPage, dark: Boolean): WebView? {
        warming?.cancel()
        val key = currentKey(capture, page, dark) ?: return null
        return shells.take(key)
    }

    fun opened(capture: PluginCapture, page: PluginPage, dark: Boolean) {
        warming?.cancel()
        recent = currentKey(capture, page, dark) ?: return
    }

    private fun currentKey(capture: PluginCapture, page: PluginPage, dark: Boolean): PluginPageWarmKey? {
        if (closed || capture.cleanup || page.pluginId != capture.id || page.installDir != capture.installDir ||
            page !in capture.content.pages) return null
        return PluginPageWarmKey(capture.id, page.localId, page.slot, page.pageFile, capture.installRevision,
            capture.contentHash, capture.activationEpoch, dark).takeIf { it.matches(snapshots.value) }
    }

    fun pause() {
        warming?.cancel()
        warming = null
        invalidation?.cancel()
        invalidation = null
        shells.clear()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) pause()
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() = pause()

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    override fun close() {
        closed = true
        pause()
    }

    private companion object {
        var recent: PluginPageWarmKey? = null
    }
}

@MainThread
internal class PluginPageShells(private val context: Context) {
    private class Shell(val view: WebView, var evict: ((WebView) -> Unit)?) : WebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            evict?.invoke(view)
            return true
        }
    }

    private val entries = LinkedHashMap<PluginPageWarmKey, Shell>(4, 0.75f, true)
    val isEmpty get() = entries.isEmpty()

    fun prepare(key: PluginPageWarmKey) {
        if (entries[key] != null) return
        val theme = if (key.dark) R.style.Theme_AICode_WebView_Dark else R.style.Theme_AICode_WebView
        val view = runCatching { WebView(ContextThemeWrapper(context, theme)) }.getOrNull() ?: return
        val shell = Shell(view, ::evict)
        try {
            view.webViewClient = shell
            view.settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                setGeolocationEnabled(false)
            }
        } catch (_: Exception) {
            shell.evict = null
            runCatching { view.destroy() }
            return
        }
        entries[key] = shell
        if (entries.size > 2) discard(entries.keys.first())
    }

    fun take(key: PluginPageWarmKey): WebView? {
        val shell = entries.remove(key) ?: return null
        shell.evict = null
        return shell.view.takeIf { it.parent == null && !it.isAttachedToWindow }
    }

    private fun evict(view: WebView) {
        val key = entries.entries.firstOrNull { it.value.view === view }?.key ?: return
        discard(key)
    }

    private fun discard(key: PluginPageWarmKey) {
        val view = take(key) ?: return
        runCatching { view.destroy() }
    }

    fun clear() {
        entries.keys.toList().forEach(::discard)
    }
}
