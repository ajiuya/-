package com.aicode.feature.filepreview.presentation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.filepreview.data.PreviewSource
import com.aicode.feature.filepreview.data.PreviewWebAssets
import com.aicode.feature.filepreview.data.PreviewWebRoute
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val HTML_TAG = "HtmlPreview"
private val previewIds = AtomicLong()

internal class HtmlPreviewLog(inline: Boolean) {
    private val prefix = "id=${previewIds.incrementAndGet()} mode=${if (inline) "inline" else "fullscreen"}"
    private val startedAt = SystemClock.elapsedRealtime()
    private val stages = mutableSetOf<String>()

    // 主文档响应来自拦截线程，页面回调来自主线程；每个阶段只记首次，关闭后忽略迟到事件。
    @Synchronized
    fun record(stage: String, fields: String = "") {
        if ("closed" in stages || ("failed" in stages && stage != "closed") || !stages.add(stage)) return
        val message = "$prefix stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - startedAt}$fields"
        if (stage == "failed" || stage == "consoleError") FileLogger.w(HTML_TAG, message)
        else FileLogger.i(HTML_TAG, message)
    }
}

@Composable
internal fun PreviewWebView(
    source: PreviewSource,
    path: String,
    markdown: Boolean,
    modifier: Modifier = Modifier,
    onLocalLink: (String) -> Unit,
    onExternalLink: (String) -> Unit,
    onError: () -> Unit,
    mimeType: String = "",
    inline: Boolean = false,
) {
    val context = LocalContext.current
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val localLink by rememberUpdatedState(onLocalLink)
    val externalLink by rememberUpdatedState(onExternalLink)
    val error by rememberUpdatedState(onError)
    val session = remember(source, path, markdown, mimeType, inline) {
        val log = if (markdown) null else HtmlPreviewLog(inline)
        try {
            PreviewWebSession(
                context, source, path, markdown, dark,
                onLocalLink = { localLink(it) },
                onExternalLink = { externalLink(it) },
                onError = { error() },
                mimeType = mimeType,
                inline = inline,
                log = log,
            )
        } catch (_: RuntimeException) {
            log?.record("failed", " reason=create")
            null
        }
    }
    if (session == null) {
        LaunchedEffect(source, path) { error() }
        return
    }

    DisposableEffect(session) {
        session.start()
        onDispose { session.close() }
    }
    LaunchedEffect(session) {
        source.valid.collect { valid -> if (!valid) session.fail() }
    }
    key(session) {
        AndroidView(factory = { session.webView }, modifier = modifier, update = {})
    }
}

private class InlinePreviewWebView(context: Context) : WebView(context) {
    private var lastX = 0f
    private var lastY = 0f

    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // LazyColumn 测量时移除持焦点的网页会触发系统重新寻焦，导致 Compose 同步重测。
        isFocusable = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        val dx = lastX - event.x
        val dy = lastY - event.y
        lastX = event.x
        lastY = event.y
        val retain = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> canScrollVertically(-1) || canScrollVertically(1) ||
                canScrollHorizontally(-1) || canScrollHorizontally(1)
            MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                canScrollHorizontally(dx.compareTo(0f))
            } else canScrollVertically(dy.compareTo(0f))
            else -> false
        }
        parent?.requestDisallowInterceptTouchEvent(handled && retain)
        return handled
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal class PreviewWebSession(
    context: Context,
    private val source: PreviewSource,
    path: String,
    markdown: Boolean,
    dark: Boolean,
    private val onLocalLink: (String) -> Unit,
    private val onExternalLink: (String) -> Unit,
    private val onError: () -> Unit,
    mimeType: String = "",
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    inline: Boolean = false,
    private val log: HtmlPreviewLog? = if (markdown) null else HtmlPreviewLog(inline),
) : AutoCloseable {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val navigationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val navigationGeneration = AtomicLong()
    private var started = false
    private var networkGuard: ScriptHandler? = null
    internal val assets = PreviewWebAssets(source, path, markdown, context.assets, dark, mimeType) { status ->
        fail("assets code=$status")
    }
    private val themedContext = ContextThemeWrapper(context, if (dark) R.style.Theme_AICode_WebView_Dark else R.style.Theme_AICode_WebView)
    internal val webView = (if (inline) InlinePreviewWebView(themedContext) else WebView(themedContext)).apply {
        if (!markdown) {
            // Chromium 会把 WRAP_CONTENT 的网页布局高度设为零，即使 Compose 已量出全屏尺寸，100vh 也会塌缩。
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        settings.apply {
            javaScriptEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = !inline
            loadWithOverviewMode = !inline
            builtInZoomControls = !inline
            displayZoomControls = false
            saveFormData = false
            loadsImagesAutomatically = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        removeJavascriptInterface("searchBoxJavaBridge_")
        removeJavascriptInterface("accessibility")
        removeJavascriptInterface("accessibilityTraversal")
        setBackgroundColor(if (dark) 0xFF0D1117.toInt() else 0xFFFFFFFF.toInt())
        setDownloadListener { _, _, _, _, _ -> }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (log == null) return super.onConsoleMessage(message)
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) log.record("consoleError")
                return true
            }
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean = false
            override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, false, false)
            }
            override fun onShowFileChooser(view: WebView?, callback: ValueCallback<Array<Uri>>, params: FileChooserParams?): Boolean {
                callback.onReceiveValue(null)
                return true
            }
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                result.cancel()
                return true
            }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                result.cancel()
                return true
            }
            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
                result.cancel()
                return true
            }
            override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                result.cancel()
                return true
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val mainFrame = request.isForMainFrame
                val response = assets.intercept(request.url.toString(), request.method, mainFrame)
                if (mainFrame) log?.record("response", " status=${response.statusCode}")
                return response
            }

            @Deprecated("Legacy WebView callback")
            override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse = assets.intercept(url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (closed.get() || errorReported.get() || !source.valid.value || !request.isForMainFrame || request.isRedirect) return true
                if (assets.isCurrentAnchor(url)) {
                    if (request.hasGesture()) navigationGeneration.incrementAndGet()
                    return false
                }
                if (!request.hasGesture()) return true
                val generation = navigationGeneration.incrementAndGet()
                when (assets.classify(url)) {
                    is PreviewWebRoute.Local -> navigationScope.launch {
                        val resolved = withContext(ioDispatcher) { assets.localLink(url) }
                        if (isActive && !closed.get() && !errorReported.get() && source.valid.value &&
                            navigationGeneration.get() == generation
                        ) resolved?.let(onLocalLink)
                    }
                    PreviewWebRoute.External -> onExternalLink(url)
                    else -> Unit
                }
                return true
            }

            @Deprecated("Legacy callback has no trusted gesture information")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = closed.get() || !assets.isCurrentAnchor(url)

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (url == null || assets.classify(url) !is PreviewWebRoute.Local) fail("unexpectedNavigation")
                else log?.record("pageStarted")
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                if (!closed.get()) log?.record("commitVisible",
                    " entry=${isEntry(url)} width=${view.width} height=${view.height} shown=${view.isShown}" +
                        " layoutHeight=${view.layoutParams?.height} contentHeight=${view.contentHeight}")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!closed.get()) log?.record("finished",
                    " entry=${isEntry(url)} width=${view.width} height=${view.height} contentHeight=${view.contentHeight}")
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail("web code=${error.errorCode}")
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame) fail("http code=${errorResponse.statusCode}")
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                fail("ssl code=${error.primaryError}")
            }

            override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) {
                handler.cancel()
            }

            override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) { request.cancel() }

            override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: android.webkit.SafeBrowsingResponse) {
                callback.backToSafety(false)
                fail("safeBrowsing code=$threatType")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail("rendererGone crashed=${detail.didCrash()}")
                return true
            }
        }
    }

    private fun isEntry(url: String?): Boolean = url?.substringBefore('#') == assets.entryUrl.substringBefore('#')

    internal fun start() {
        if (started || closed.get()) return
        started = true
        log?.record("start", " cached=${source.cachedPath != null}")
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                fail("guardUnsupported")
                return
            }
            networkGuard = WebViewCompat.addDocumentStartJavaScript(webView, NETWORK_GUARD, setOf(assets.origin))
            webView.settings.javaScriptEnabled = true
            webView.loadUrl(assets.entryUrl)
        } catch (_: Exception) {
            fail(if (networkGuard == null) "guardRegistration" else "load")
        }
    }

    internal fun fail() = fail("sourceInvalid")

    private fun fail(reason: String) {
        if (closed.get() || !errorReported.compareAndSet(false, true)) return
        log?.record("failed", " reason=$reason")
        assets.close()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            close()
            onError()
        } else {
            mainHandler.post {
                if (!closed.get()) {
                    close()
                    onError()
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        log?.record("closed")
        navigationGeneration.incrementAndGet()
        navigationScope.cancel()
        assets.close()
        webView.stopLoading()
        webView.setDownloadListener(null)
        webView.webChromeClient = null
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.removeAllViews()
        networkGuard?.let { runCatching { it.remove() } }
        networkGuard = null
        webView.destroy()
    }

    internal companion object {
        internal val NETWORK_GUARD = """
            (function () {
              'use strict';
              var deny = function () { throw new Error('Network API disabled in preview'); };
              ['RTCPeerConnection', 'webkitRTCPeerConnection', 'mozRTCPeerConnection',
               'RTCDataChannel', 'RTCIceTransport', 'RTCDtlsTransport', 'RTCSctpTransport',
               'RTCRtpSender', 'RTCRtpReceiver', 'RTCRtpTransceiver', 'WebTransport'].forEach(function (name) {
                Object.defineProperty(window, name, { value: deny, writable: false, configurable: false });
              });
            })();
        """.trimIndent()
    }
}
