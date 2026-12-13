package com.aicode.feature.plugin.presentation

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginError
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginJson
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginPage
import com.aicode.feature.plugin.domain.SemVer
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.plugin.runtime.PluginProcessException
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PluginPageSecurityTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test fun originsArePluginAndInstallRevisionSpecificNotVersionSpecific(): Unit {
        val first = fixture("revision-one")
        val reinstall = fixture("revision-two")
        val other = fixture("revision-one", "sample.other")
        assertNotEquals(first.assets.origin, reinstall.assets.origin)
        assertNotEquals(first.assets.origin, other.assets.origin)
        assertTrue(first.assets.entryUrl.contains("installRevision=revision-one"))
        assertTrue(first.assets.isEntry(first.assets.entryUrl))
        assertFalse(first.assets.isEntry(first.assets.entryUrl.replace("revision-one", "revision-two")))
    }

    @Test fun onlyPackagedAssetsAndTheMinimalHostSdkCanBeServed(): Unit {
        val fixture = fixture()
        val html = fixture.assets.intercept(Uri.parse(fixture.assets.entryUrl), mainFrame = true)
        assertEquals(200, html.statusCode)
        assertEquals("text/html", html.mimeType)
        assertEquals("<html><body>Package</body></html>", html.data.bufferedReader().readText())
        assertEquals(PluginPageAssets.CSP, html.responseHeaders["Content-Security-Policy"])
        val script = fixture.assets.intercept(Uri.parse(fixture.assets.origin + "/plugin/script.js"))
        assertEquals(200, script.statusCode)
        assertEquals("window.packageLoaded=true;", script.data.bufferedReader().readText())
        val sdk = fixture.assets.intercept(Uri.parse(fixture.assets.origin + "/__aicode/aicode.js"))
        assertEquals(200, sdk.statusCode)
        assertEquals(PluginPageSdk.SCRIPT, sdk.data.bufferedReader().readText())
        assertEquals(403, fixture.assets.intercept(Uri.parse(fixture.assets.origin + "/__aicode/vue.js")).statusCode)
    }

    @Test fun externalFileContentWrongRevisionAndTraversalRequestsNeverFallBackToNetwork(): Unit {
        val fixture = fixture()
        val urls = listOf(
            "https://example.invalid/remote.js", "http://example.invalid/script.js", "file:///etc/passwd",
            "content://storage/item", "data:text/html,hello", "https://appassets.androidplatform.net/plugin/page.html",
            fixture.assets.origin + "/plugin/missing.js", fixture.assets.origin + "/plugin/%2e%2e/plugin.json",
            fixture.assets.origin + "/plugin/%252e%252e/secret", fixture.assets.origin + "/plugin/a%2fb%2f..%2fscript.js",
            fixture.assets.origin + "/__aicode/eruda.js", fixture.assets.origin + "/other/script.js"
        )
        urls.forEach { assertEquals(it, 403, fixture.assets.intercept(Uri.parse(it)).statusCode) }
        assertEquals(403, fixture.assets.intercept(Uri.parse(fixture.assets.entryUrl), method = "POST", mainFrame = true).statusCode)
        assertEquals(403, fixture.assets.intercept(Uri.parse(fixture.assets.entryUrl), mainFrame = false).statusCode)
        assertEquals(403, fixture.assets.intercept(Uri.parse(fixture.assets.entryUrl.replace("revision-one", "revision-two")), mainFrame = true).statusCode)
    }

    @Test fun packageChangesAndClosedSourcesRejectEverySubsequentResource(): Unit {
        val fixture = fixture()
        File(fixture.capture.installDir, "script.js").writeText("changed")
        assertEquals(403, fixture.assets.intercept(Uri.parse(fixture.assets.origin + "/plugin/script.js")).statusCode)
        assertTrue(fixture.invalidations > 0)
        fixture.assets.close()
        assertEquals(403, fixture.assets.intercept(Uri.parse(fixture.assets.entryUrl), mainFrame = true).statusCode)
    }

    @Test fun bridgeRequiresMainFrameExactOriginAndExactWebViewReference(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        val other = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        other.loadUrl(fixture.assets.entryUrl)
        var calls = 0
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> calls++; JsonPrimitive("ok") }, { fixture.invalidations++ }, dispatcher)
        try {
            val valid = Uri.parse(fixture.assets.origin)
            val hostile = listOf(
                "https://${fixture.assets.host}.evil.invalid", "http://${fixture.assets.host}", "https://${fixture.assets.host}:444",
                "https://other.invalid", "file://${fixture.assets.host}", "https://user@${fixture.assets.host}", "null"
            )
            hostile.forEach { bridge.onMessage(view, Uri.parse(it), true, message()) }
            bridge.onMessage(view, valid, false, message())
            bridge.onMessage(other, valid, true, message())
            runCurrent()
            assertEquals(0, calls)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
            bridge.onMessage(view, valid, true, message())
            runCurrent()
            assertEquals(1, calls)
            assertTrue(shadowOf(view).lastEvaluatedJavascript.startsWith("window.__aicodeResolve"))
        } finally { bridge.close(); owner.cancel(); view.destroy(); other.destroy() }
    }

    @Test fun bridgeParsesJsonOffTheWebViewCallbackThread(): Unit = runTest {
        val fixture = fixture()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val view = WebView(context).apply { loadUrl(fixture.assets.entryUrl) }
        val caller = Thread.currentThread()
        val thread = CompletableDeferred<Thread>()
        val request = message()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> JsonPrimitive("ok") }, { fixture.invalidations++ })
        mockkObject(PluginJson)
        try {
            every { PluginJson.parse(request, 32) } answers {
                thread.complete(Thread.currentThread())
                callOriginal()
            }
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, request)
            runCurrent()
            assertNotEquals(caller, withContext(Dispatchers.IO) { withTimeout(5000) { thread.await() } })
        } finally {
            bridge.close(); owner.coroutineContext.job.cancelAndJoin(); view.destroy()
            unmockkObject(PluginJson)
        }
    }

    @Test fun slowFirstIntegrityCheckCannotLetALaterHostCallStartFirst(): Unit = runTest {
        val fixture = fixture()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val view = WebView(context).apply { loadUrl(fixture.assets.entryUrl) }
        val first = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val completion = CompletableDeferred<Unit>()
        val starts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, {
            if (first.getAndSet(false)) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
        }, { name, _ ->
            starts.add(name)
            if (name == "second") completion.complete(Unit)
            completion.await()
            JsonPrimitive("ok")
        }, { fixture.invalidations++ })
        try {
            val origin = Uri.parse(fixture.assets.origin)
            bridge.onMessage(view, origin, true, message("first"))
            withContext(Dispatchers.Default) { withTimeout(5000) { entered.await() } }
            bridge.onMessage(view, origin, true, message("second").replace("request-one", "request-two"))
            runCurrent()
            withContext(Dispatchers.IO) {
                assertNull(kotlinx.coroutines.withTimeoutOrNull(150) { completion.await() })
                release.countDown()
                withTimeout(5000) { completion.await() }
            }
            assertEquals(listOf("first", "second"), starts.toList())
        } finally {
            release.countDown()
            bridge.close(); owner.coroutineContext.job.cancelAndJoin(); view.destroy()
        }
    }

    @Test fun pendingParseChecksTheEntryAgainAndMalformedInputReleasesItsSlot(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context).apply { loadUrl(fixture.assets.entryUrl) }
        val calls = mutableListOf<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { name, _ -> calls += name; JsonPrimitive("ok") }, { fixture.invalidations++ }, dispatcher)
        val origin = Uri.parse(fixture.assets.origin)
        try {
            bridge.onMessage(view, origin, true, message("old-entry"))
            view.loadUrl("about:blank")
            runCurrent()
            assertTrue(calls.isEmpty())
            view.loadUrl(fixture.assets.entryUrl)
            repeat(32) { bridge.onMessage(view, origin, true, "{") }
            runCurrent()
            bridge.onMessage(view, origin, true, message("current-entry"))
            runCurrent()
            assertEquals(listOf("current-entry"), calls)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun admittedMessagesKeepOrderWithoutSerializingSuspendedCallsAndRejectDuplicateIds(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context).apply { loadUrl(fixture.assets.entryUrl) }
        val calls = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent, { name, _ ->
            calls += name
            release.await()
            JsonPrimitive("ok")
        }, { fixture.invalidations++ }, dispatcher)
        fun send(id: Int, method: String) = bridge.onMessage(view, Uri.parse(fixture.assets.origin), true,
            message(method).replace("request-one", "request-$id"))
        try {
            send(0, "first")
            send(0, "duplicate")
            runCurrent()
            repeat(32) { send(it + 1, "call-$it") }
            runCurrent()
            assertEquals(listOf("first") + List(31) { "call-$it" }, calls)
            release.complete(Unit)
            runCurrent()
            send(0, "after-release")
            runCurrent()
            assertEquals("after-release", calls.last())
            assertEquals(33, calls.size)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun workBuddyFourActionBurstWaitsForCompletionWithoutBlockingOtherMethodsOrPages(): Unit = runTest {
        val handlers = listOf("readSettings", "listTasks", "loadProfile", "getStatus")
        val releases = handlers.associateWith { CompletableDeferred<Unit>() }
        val ui = StandardTestDispatcher(testScheduler)
        ActionPage(this) { name ->
            withContext(ui) { releases[name]?.await() }
            JsonPrimitive(name)
        }.use { page ->
            handlers.forEach { page.send(it) }
            page.send("duplicate", id = handlers[1])
            val methods = listOf("app.info", "host.plugin.invoke", "ui.close")
            methods.forEach { page.send(it, method = it) }
            runCurrent()
            assertEquals(listOf(handlers.first()) + methods, page.calls)
            assertEquals(methods.size, page.replies.size)
            ActionPage(this) { JsonPrimitive("other") }.use { other ->
                other.send(handlers.first())
                runCurrent()
                assertEquals(listOf(handlers.first()), other.calls)
                assertTrue(other.replies.single().contains("other"))
            }
            handlers.forEachIndexed { index, handler ->
                assertEquals(handlers.take(index + 1), page.calls.filterNot { it in methods })
                releases.getValue(handler).complete(Unit)
                runCurrent()
            }
            assertEquals(handlers.map { handler -> PluginPageBridge.replyScript(handler, buildJsonObject {
                put("ok", true); put("data", handler)
            }) }, page.replies.drop(methods.size))
            assertEquals(0, page.fixture.invalidations)
        }
    }

    @Test fun queuedActionsCountTowardTheLimitAndErrorsReleaseWithoutReplayingCalls(): Unit = runTest {
        val release = CompletableDeferred<Unit>()
        ActionPage(this) { name ->
            when (name) {
                "action0" -> { release.await(); throw PluginProcessException("PLUGIN_TIMEOUT", "private timeout") }
                "action1" -> throw PluginHostException("PLUGIN_BUSY", "private busy")
                "action2" -> throw IllegalStateException("private error")
                else -> JsonPrimitive(name)
            }
        }.use { page ->
            val handlers = List(32) { "action$it" }
            handlers.forEach { page.send(it) }
            runCurrent()
            page.send("overLimit", method = "app.info")
            runCurrent()
            assertEquals(listOf("action0"), page.calls)
            release.complete(Unit)
            runCurrent()
            assertEquals(handlers, page.calls)
            assertEquals(32, page.replies.size)
            assertTrue(page.replies[0].contains("PLUGIN_TIMEOUT"))
            assertFalse(page.replies[0].contains("PLUGIN_BUSY"))
            assertTrue(page.replies[1].contains("PLUGIN_BUSY"))
            assertTrue(page.replies[2].contains("INTERNAL"))
            page.send("fresh", id = "action0")
            runCurrent()
            assertEquals(handlers + "fresh", page.calls)
            assertEquals(0, page.fixture.invalidations)
        }
    }

    @Test fun actionWaitBudgetIncludesAdmissionButDoesNotTimeOutAnExecutingCall(): Unit = runTest {
        val release = CompletableDeferred<Unit>()
        ActionPage(this) { name -> release.await(); JsonPrimitive(name) }.use { page ->
            page.send("running")
            runCurrent()
            page.send("waiting")
            ShadowSystemClock.advanceBy(Duration.ofSeconds(90))
            runCurrent()
            testScheduler.advanceTimeBy(29_999)
            runCurrent()
            assertTrue(page.replies.isEmpty())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
            testScheduler.advanceTimeBy(1)
            runCurrent()
            val busy = PluginPageBridge.replyScript("waiting", buildJsonObject {
                put("ok", false)
                put("error", buildJsonObject {
                    put("code", "PLUGIN_BUSY"); put("message", page.view.context.getString(R.string.plugin_error_busy))
                })
            })
            assertEquals(listOf(busy), page.replies)
            testScheduler.advanceTimeBy(120_000)
            runCurrent()
            assertEquals(listOf(busy), page.replies)
            release.complete(Unit)
            runCurrent()
            assertEquals(PluginPageBridge.replyScript("running", buildJsonObject {
                put("ok", true); put("data", "running")
            }), page.replies[1])
            page.send("fresh")
            runCurrent()
            assertEquals(listOf("running", "fresh"), page.calls)
            assertEquals(3, page.replies.size)
            assertEquals(0, page.fixture.invalidations)
        }
    }

    @Test fun actionExpiringDuringIntegrityCheckDoesNotStartOrKeepTheLock(): Unit = runTest {
        var slow = true
        ActionPage(this, check = {
            if (slow) {
                slow = false
                ShadowSystemClock.advanceBy(Duration.ofSeconds(120))
            }
        }) { JsonPrimitive(it) }.use { page ->
            page.send("expired")
            runCurrent()
            assertTrue(page.calls.isEmpty())
            assertTrue(page.replies.single().contains("PLUGIN_BUSY"))
            page.send("fresh")
            runCurrent()
            assertEquals(listOf("fresh"), page.calls)
        }
    }

    @Test fun closingBridgeOrCancellingOwnerDropsQueuedActionsAndLateResults(): Unit = runTest {
        for (cancelOwner in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            ActionPage(this) { name -> release.await(); JsonPrimitive(name) }.use { page ->
                page.send("running"); page.send("waiting")
                runCurrent()
                if (cancelOwner) page.owner.cancel() else page.bridge.close()
                release.complete(Unit)
                runCurrent()
                assertEquals(!cancelOwner, page.owner.isActive)
                assertEquals(listOf("running"), page.calls)
                assertTrue(page.replies.isEmpty())
                assertEquals(0, page.fixture.invalidations)
            }
        }
    }

    @Test fun sourceChangeOrLeavingEntryPreventsTheNextActionFromStarting(): Unit = runTest {
        for (switchSource in listOf(false, true)) {
            var changed = false
            val release = CompletableDeferred<Unit>()
            ActionPage(this, check = {
                if (changed) {
                    changed = false
                    throw kotlinx.coroutines.CancellationException("Context changed")
                }
            }) { name -> release.await(); JsonPrimitive(name) }.use { page ->
                page.send("running"); page.send("waiting")
                runCurrent()
                if (switchSource) changed = true else page.view.loadUrl("about:blank")
                release.complete(Unit)
                runCurrent()
                assertTrue(page.owner.isActive)
                assertEquals(listOf("running"), page.calls)
                assertTrue(page.replies.isEmpty())
                assertEquals(if (switchSource) 1 else 0, page.fixture.invalidations)
            }
        }
    }

    @Test fun bridgeDiagnosticsOnlyLogFixedStagesAndAllowlistedCodes(): Unit = runTest {
        val codes = listOf("PLUGIN_RUNTIME_MISSING", "PLUGIN_RUNTIME_UNAVAILABLE", "PLUGIN_DEPENDENCY_TOOL", "PLUGIN_BUSY",
            "PLUGIN_START_FAILED", "PLUGIN_EXITED", "PLUGIN_CLEANUP_UNKNOWN", "PLUGIN_TIMEOUT")
        val failures = (codes + "PLUGIN_BUSY private-detail").iterator()
        mockkObject(FileLogger)
        try {
            every { FileLogger.w(any(), any(), any()) } returns Unit
            ActionPage(this) { throw PluginProcessException(failures.next(), "private message") }.use { page ->
                repeat(codes.size + 1) { page.send("privateHandler$it") }
                runCurrent()
                page.send("privateQueued")
                ShadowSystemClock.advanceBy(Duration.ofSeconds(120))
                runCurrent()
                assertEquals(codes.size + 1, page.calls.size)
                codes.forEach { code -> verify(exactly = 1) { FileLogger.w("PluginPageBridge", "stage=call code=$code", null) } }
                verify(exactly = 1) { FileLogger.w("PluginPageBridge", "stage=queue code=PLUGIN_BUSY", null) }
                verify(exactly = codes.size + 1) { FileLogger.w(any(), any(), any()) }
            }
        } finally { unmockkObject(FileLogger) }
    }

    @Test fun bridgePassesCapturedMethodAndJsonArgumentsAndEncodesUntrustedReplyData(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val id = "id\");window.evil=true;//\n"
        val result = buildJsonObject { put("value", "\");evil();\n\u2028\u2029</script>") }
        var received: Pair<String, JsonObject>? = null
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { method, args -> received = method to args; result }, { fixture.invalidations++ }, dispatcher)
        val args = buildJsonObject { put("path", "data://settings.json") }
        try {
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, buildJsonObject {
                put("id", id); put("method", "fs.read"); put("params", args)
            }.toString())
            runCurrent()
            assertEquals("fs.read" to args, received)
            val expected = PluginPageBridge.replyScript(id, buildJsonObject { put("ok", true); put("data", result) })
            assertEquals(expected, shadowOf(view).lastEvaluatedJavascript)
            assertFalse(expected.contains('\n'))
            assertFalse(expected.contains('\u2028'))
            assertFalse(expected.contains('\u2029'))
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun unsupportedApprovalAndOtherHostCallsReturnTypedFailureNotSuccess(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val received = mutableListOf<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent, { method, _ ->
            received += method
            throw PluginHostException("METHOD_NOT_SUPPORTED", "Unsupported host API")
        }, { fixture.invalidations++ }, dispatcher)
        try {
            for (method in listOf("tools.resolve", "chat.resolveToolApproval", "overlay.create", "providers.setApiKey", "unknown")) {
                bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message(method = method))
                runCurrent()
                val expected = PluginPageBridge.replyScript("request-one", buildJsonObject {
                    put("ok", false)
                    put("error", buildJsonObject { put("code", "METHOD_NOT_SUPPORTED"); put("message", view.context.getString(R.string.plugin_error_not_supported)) })
                })
                assertEquals(expected, shadowOf(view).lastEvaluatedJavascript)
            }
            assertEquals(5, received.size)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun closingOrCancellingThePageDropsQueuedAndLateReplies(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val result = CompletableDeferred<JsonElement>()
        var entered = false
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> entered = true; result.await() }, { fixture.invalidations++ }, dispatcher)
        try {
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message())
            runCurrent()
            assertTrue(entered)
            bridge.close()
            owner.cancel()
            result.complete(JsonPrimitive("late"))
            runCurrent()
            assertNull(shadowOf(view).lastEvaluatedJavascript)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun closingOnlyTheBridgeDropsQueuedCallsEvenWhileItsOwnerScopeIsActive(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        var calls = 0
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> calls++; JsonPrimitive("unexpected") }, { fixture.invalidations++ }, dispatcher)
        try {
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message())
            bridge.close()
            runCurrent()
            assertTrue(owner.isActive)
            assertEquals(0, calls)
            assertEquals(0, fixture.invalidations)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun closingOnlyTheBridgeDropsLateHostResultsWithoutInvalidatingAnotherPage(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val result = CompletableDeferred<JsonElement>()
        var calls = 0
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> calls++; result.await() }, { fixture.invalidations++ }, dispatcher)
        try {
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message())
            runCurrent()
            assertEquals(1, calls)
            bridge.close()
            result.complete(JsonPrimitive("late"))
            runCurrent()
            assertTrue(owner.isActive)
            assertEquals(0, fixture.invalidations)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun pagesFromTheSameInstallationCannotUseEachOthersOriginsOrViews(): Unit = runTest {
        val fixture = fixture()
        val otherAssets = PluginPageAssets(fixture.capture, requireNotNull(fixture.capture.content.configPage), fixture.capture::checkCurrent, {})
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        val otherView = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        otherView.loadUrl(otherAssets.entryUrl)
        var calls = 0
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> calls++; JsonPrimitive("first") }, { fixture.invalidations++ }, dispatcher)
        val otherBridge = PluginPageBridge(otherView, otherAssets, owner, fixture.capture::checkCurrent,
            { _, _ -> calls++; JsonPrimitive("second") }, { fixture.invalidations++ }, dispatcher)
        try {
            assertNotEquals(fixture.assets.origin, otherAssets.origin)
            bridge.onMessage(view, Uri.parse(otherAssets.origin), true, message())
            otherBridge.onMessage(otherView, Uri.parse(fixture.assets.origin), true, message())
            bridge.onMessage(otherView, Uri.parse(fixture.assets.origin), true, message())
            runCurrent()
            assertEquals(0, calls)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
            assertNull(shadowOf(otherView).lastEvaluatedJavascript)
            otherBridge.onMessage(otherView, Uri.parse(otherAssets.origin), true, message())
            runCurrent()
            assertEquals(1, calls)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
            assertTrue(shadowOf(otherView).lastEvaluatedJavascript.contains("second"))
        } finally { bridge.close(); otherBridge.close(); owner.cancel(); otherAssets.close(); view.destroy(); otherView.destroy() }
    }

    @Test fun pageBridgePreservesRawLocalAndPrefixedManagementMethodsForItsRouter(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val received = mutableListOf<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { method, _ -> received += method; JsonPrimitive(method) }, { fixture.invalidations++ }, dispatcher)
        val methods = listOf("plugin.invoke", "host.plugin.invoke", "ui.close", "host.ui.close", "ui.overlay",
            "fs.watch", "fs.unwatch", "host.fs.watch", "overlay.close", "host.overlay.close", "overlay.postMessage", "host.overlay.postMessage")
        try {
            for (method in methods) {
                bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message(method))
                runCurrent()
            }
            assertEquals(methods, received)
            assertEquals(0, fixture.invalidations)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun replacingOrDisablingContentWhileCallWaitsInvalidatesRatherThanDelivering(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val result = CompletableDeferred<JsonElement>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent,
            { _, _ -> result.await() }, { fixture.invalidations++ }, dispatcher)
        try {
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message())
            runCurrent()
            fixture.current = false
            result.complete(JsonPrimitive("stale"))
            runCurrent()
            assertNull(shadowOf(view).lastEvaluatedJavascript)
            assertTrue(fixture.invalidations > 0)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun switchingExecutionContextRefusesOldBridgeWithoutSelectingANewWorkspace(): Unit = runTest {
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        var stale = false
        var calls = 0
        val bridge = PluginPageBridge(view, fixture.assets, owner, {
            fixture.capture.checkCurrent()
            if (stale) throw kotlinx.coroutines.CancellationException("Context changed")
        }, { _, _ -> calls++; JsonPrimitive("ok") }, { fixture.invalidations++ }, dispatcher)
        try {
            stale = true
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message())
            runCurrent()
            assertEquals(0, calls)
            assertTrue(fixture.invalidations > 0)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    @Test fun everyPageInstanceUsesANewOriginEvenForTheSamePluginRevision(): Unit {
        val fixture = fixture()
        val page = fixture.capture.content.configPage!!
        val other = PluginPageAssets(fixture.capture, page, {}, {})
        assertNotEquals(fixture.assets.origin, other.origin)
    }

    @Test fun localVueRouterMarkdownAndUiAssetsAreServedWithoutRemoteFallback(): Unit {
        val fixture = fixture()
        val page = fixture.capture.content.configPage!!
        val assets = PluginPageAssets(fixture.capture, page, {}, {}, { path -> "host:$path".toByteArray() })
        for (path in PluginPageAssets.HOST_ASSETS) {
            val response = assets.intercept(Uri.parse(assets.origin + "/__aicode/" + path))
            assertEquals(path, 200, response.statusCode)
            assertEquals("host:$path", response.data.bufferedReader().readText())
        }
        assertEquals(403, assets.intercept(Uri.parse(assets.origin + "/__aicode/unknown.js")).statusCode)
    }

    @Test fun vueCompilerCspKeepsRemoteNetworkingFramesAndWorkersDisabled(): Unit {
        assertTrue(PluginPageAssets.CSP.contains("'unsafe-eval'"))
        for (directive in listOf("connect-src 'none'", "frame-src 'none'", "worker-src 'none'", "form-action 'none'")) assertTrue(directive, PluginPageAssets.CSP.contains(directive))
        assertFalse(PluginPageAssets.CSP.contains("https:"))
        assertFalse(PluginPageSdk.SCRIPT.contains("resolveToolApproval"))
        assertFalse(PluginPageSdk.SCRIPT.contains("resolvePlanApproval"))
        assertFalse(PluginPageSdk.SCRIPT.contains("tools.resolve"))
    }

    @Test
    @Config(qualifiers = "zh")
    fun overlayCapabilityFailureUsesChineseGuidanceAndPreservesCode(): Unit = runTest {
        val raw = "Grant this capability in native plugin settings"
        val script = assertBridgeFailure("zh", "overlay.create", PluginHostException("CAPABILITY_REQUIRED", raw),
            "CAPABILITY_REQUIRED", R.string.plugin_error_overlay_capability_required)
        assertTrue(script.contains("尚未授权系统浮层。"))
        assertFalse(script.contains(raw))
    }

    @Test
    @Config(qualifiers = "zh")
    fun prefixedCreateAndUpdateShareOverlayCapabilityGuidance(): Unit = runTest {
        for (method in listOf("host.overlay.create", "overlay.update", "host.overlay.update")) {
            val raw = "Grant this capability in native plugin settings"
            val script = assertBridgeFailure("zh", method, PluginHostException("CAPABILITY_REQUIRED", raw),
                "CAPABILITY_REQUIRED", R.string.plugin_error_overlay_capability_required)
            assertTrue(script.contains("尚未授权系统浮层。"))
            assertFalse(script.contains(raw))
        }
    }

    @Test
    @Config(qualifiers = "zh")
    fun systemOverlayPermissionFailureUsesDistinctSystemGuidance(): Unit = runTest {
        val raw = "System overlay permission is required"
        val script = assertBridgeFailure("zh", "overlay.create", PluginHostException("OVERLAY_SYSTEM_PERMISSION_MISSING", raw),
            "OVERLAY_SYSTEM_PERMISSION_MISSING", R.string.plugin_error_overlay_system_permission)
        val pageContext = localizedContext("zh")
        assertTrue(script.contains("系统悬浮窗权限未开启。"))
        assertFalse(script.contains(pageContext.getString(R.string.plugin_error_overlay_capability_required)))
        assertFalse(script.contains(pageContext.getString(R.string.plugin_error_capability_required)))
        assertFalse(script.contains(raw))
    }

    @Test
    @Config(qualifiers = "en")
    fun englishPageContextGetsEnglishOverlayGuidance(): Unit = runTest {
        val raw = "Grant this capability in native plugin settings"
        val script = assertBridgeFailure("en", "overlay.create", PluginHostException("CAPABILITY_REQUIRED", raw),
            "CAPABILITY_REQUIRED", R.string.plugin_error_overlay_capability_required)
        val chinese = localizedContext("zh").getString(R.string.plugin_error_overlay_capability_required)
        val english = localizedContext("en").getString(R.string.plugin_error_overlay_capability_required)
        assertNotEquals(chinese, english)
        assertTrue(script.contains("Overlay capability has not been granted."))
        assertFalse(script.contains(chinese))
        assertFalse(script.contains(raw))
    }

    @Test
    @Config(qualifiers = "zh")
    fun unknownHostFailurePreservesCodeWithoutLeakingRawDetail(): Unit = runTest {
        val raw = "Private host path /private/plugin/settings.json; secret=host-do-not-show"
        val script = assertBridgeFailure("zh", "overlay.create", PluginHostException("PRIVATE_HOST_FAILURE", raw),
            "PRIVATE_HOST_FAILURE", R.string.plugin_error_runtime)
        assertTrue(script.contains("插件进程或宿主调用失败（错误码：PRIVATE_HOST_FAILURE）。"))
        assertFalse(script.contains(raw))
        assertFalse(script.contains("host-do-not-show"))
        assertFalse(script.contains("/private/plugin/settings.json"))
    }

    @Test
    @Config(qualifiers = "zh")
    fun knownProcessFailureUsesLocalizedRuntimeMessage(): Unit = runTest {
        val raw = "Node runtime unavailable at /private/runtime/process; secret=process-do-not-show"
        for (language in listOf("zh", "en")) {
            val script = assertBridgeFailure(language, "app.info", PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", raw),
                "PLUGIN_RUNTIME_UNAVAILABLE", R.string.plugin_error_runtime_unavailable)
            val busy = assertBridgeFailure(language, "plugin.invoke", PluginProcessException("PLUGIN_BUSY", raw),
                "PLUGIN_BUSY", R.string.plugin_error_busy)
            assertFalse(busy.contains(raw))
            assertFalse(script.contains(raw))
            assertFalse(script.contains("process-do-not-show"))
            assertFalse(script.contains("/private/runtime/process"))
        }
    }

    @Test
    @Config(qualifiers = "zh")
    fun unexpectedBridgeFailureUsesGenericLocalizedMessage(): Unit = runTest {
        val raw = "Unexpected internal diagnostic; secret=internal-do-not-show"
        for (language in listOf("zh", "en")) {
            val script = assertBridgeFailure(language, "overlay.create", IllegalStateException(raw),
                "INTERNAL", R.string.plugin_error_runtime)
            assertFalse(script.contains(raw))
            assertFalse(script.contains("internal-do-not-show"))
            assertFalse(script.contains(IllegalStateException::class.java.simpleName))
        }
    }

    @Test
    @Config(qualifiers = "zh")
    fun missingContainerIsLocalizedWithoutLosingTypedHostOrProcessCodes(): Unit = runTest {
        val raw = "/private/container/rootfs is missing"
        val failures = listOf(
            ContainerNotInitializedException(raw),
            PluginHostException("CONTAINER_NOT_INITIALIZED", raw),
            PluginProcessException("CONTAINER_NOT_INITIALIZED", raw)
        )
        for (language in listOf("zh", "en")) {
            for (failure in failures) {
                val script = assertBridgeFailure(language, "host.terminal.start", failure,
                    "CONTAINER_NOT_INITIALIZED", R.string.common_container_not_initialized)
                assertFalse(script.contains(raw))
            }
            val localized = localizedContext(language).getString(R.string.common_container_not_initialized)
            assertTrue(localized.contains("PRoot"))
            assertTrue(localized.contains(if (language == "zh") "对应容器的终端" else "terminal for that container"))
        }
        assertNotEquals(localizedContext("zh").getString(R.string.common_container_not_initialized),
            localizedContext("en").getString(R.string.common_container_not_initialized))
    }

    @Test fun staleFileRequestIsRejectedWithoutInvalidatingThePageButRevocationStillWins() = runTest {
        val fixture = fixture()
        val source = PluginInvocationContext(fixture.capture, null, "", null, temporary.newFolder(),
            kotlinx.coroutines.flow.emptyFlow()) {}
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context).apply { loadUrl(fixture.assets.entryUrl) }
        var calls = 0
        val bridge = PluginPageBridge(view, fixture.assets, owner, source::checkCurrent, { _, params ->
            source.stripContextKey(params)
            calls++
            JsonPrimitive("read-ok")
        }, { fixture.invalidations++ }, dispatcher)
        fun read(key: String) {
            val request = buildJsonObject {
                put("id", "read")
                put("method", "fs.read")
                put("params", buildJsonObject { put("path", "data://x"); put("contextKey", key) })
            }
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, request.toString())
            runCurrent()
        }
        try {
            read("another-page")
            assertTrue(shadowOf(view).lastEvaluatedJavascript.contains("STALE_CONTEXT"))
            assertEquals(0, calls)
            read(source.contextKey)
            val reply = shadowOf(view).lastEvaluatedJavascript
            assertTrue(reply.contains("read-ok"))
            assertEquals(1, calls)
            assertEquals(0, fixture.invalidations)
            source.close()
            read(source.contextKey)
            assertEquals(1, fixture.invalidations)
            assertEquals(1, calls)
            assertEquals(reply, shadowOf(view).lastEvaluatedJavascript)
        } finally { bridge.close(); owner.cancel(); source.close(); view.destroy() }
    }

    @Test fun staleHostFailuresInvalidateWithoutRepliesOrEnablingPlugin(): Unit = runTest {
        for (code in listOf("STALE_CAPTURE", "CONTENT_CHANGED", "STALE_CONTEXT", "CONTEXT_CHANGED", "PLUGIN_DISABLED", "NOT_INSTALLED")) {
            assertStaleFailure(PluginHostException(code, "Private stale host diagnostic"))
        }
    }

    @Test fun staleProcessFailuresInvalidateWithoutRepliesOrEnablingPlugin(): Unit = runTest {
        for (code in listOf("STALE_CAPTURE", "CONTENT_CHANGED", "STALE_CONTEXT", "CONTEXT_CHANGED", "PLUGIN_DISABLED", "NOT_INSTALLED")) {
            assertStaleFailure(PluginProcessException(code, "Private stale process diagnostic"))
        }
    }

    private inner class ActionPage(
        scope: TestScope,
        check: () -> Unit = {},
        call: suspend (String) -> JsonElement
    ) : AutoCloseable {
        val fixture = this@PluginPageSecurityTest.fixture(id = "lcs.workbuddy")
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context).apply { loadUrl(fixture.assets.entryUrl) }
        val calls = mutableListOf<String>()
        val replies = mutableListOf<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, {
            fixture.capture.checkCurrent()
            check()
        }, { method, params ->
            val name = if (method == "plugin.invoke") (params.getValue("handler") as JsonPrimitive).content else method
            calls += name
            call(name)
        }, { fixture.invalidations++ }, dispatcher, { replies += it })

        fun send(handler: String, method: String = "plugin.invoke", id: String = handler) {
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, buildJsonObject {
                put("id", id); put("method", method)
                put("params", buildJsonObject { put("handler", handler); put("args", JsonObject(emptyMap())) })
            }.toString())
        }

        override fun close() {
            bridge.close(); owner.cancel(); fixture.assets.close(); view.destroy()
        }
    }

    private fun localizedContext(language: String): Context = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
    )

    private suspend fun TestScope.assertBridgeFailure(
        language: String,
        method: String,
        failure: Exception,
        expectedCode: String,
        expectedMessageRes: Int
    ): String {
        val originalLocales = context.resources.configuration.locales.toLanguageTags()
        val fixture = fixture()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(localizedContext(language))
        view.loadUrl(fixture.assets.entryUrl)
        val received = mutableListOf<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent, { calledMethod, _ ->
            received += calledMethod
            throw failure
        }, { fixture.invalidations++ }, dispatcher)
        try {
            assertEquals(language, view.context.resources.configuration.locales[0].language)
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message(method))
            runCurrent()
            val expected = PluginPageBridge.replyScript("request-one", buildJsonObject {
                put("ok", false)
                put("error", buildJsonObject {
                    put("code", expectedCode)
                    put("message", if (expectedMessageRes == R.string.plugin_error_runtime) {
                        view.context.getString(R.string.plugin_error_runtime_code, expectedCode)
                    } else {
                        view.context.getString(expectedMessageRes)
                    })
                })
            })
            val script = shadowOf(view).lastEvaluatedJavascript
            assertEquals(expected, script)
            assertEquals(listOf(method), received)
            assertEquals(0, fixture.invalidations)
            assertEquals(originalLocales, context.resources.configuration.locales.toLanguageTags())
            return script
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    private suspend fun TestScope.assertStaleFailure(failure: Exception): Unit {
        val fixture = fixture(enabled = false)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val view = WebView(context)
        view.loadUrl(fixture.assets.entryUrl)
        val received = mutableListOf<String>()
        val bridge = PluginPageBridge(view, fixture.assets, owner, fixture.capture::checkCurrent, { method, _ ->
            received += method
            throw failure
        }, { fixture.invalidations++; fixture.current = false }, dispatcher)
        try {
            assertFalse(fixture.capture.record.enabled)
            assertFalse(view.settings.javaScriptEnabled)
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message("overlay.create"))
            runCurrent()
            assertEquals(listOf("overlay.create"), received)
            assertEquals(1, fixture.invalidations)
            assertFalse(fixture.current)
            assertFalse(fixture.capture.record.enabled)
            assertFalse(view.settings.javaScriptEnabled)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
            bridge.onMessage(view, Uri.parse(fixture.assets.origin), true, message("overlay.create"))
            runCurrent()
            assertEquals(listOf("overlay.create"), received)
            assertEquals(2, fixture.invalidations)
            assertFalse(fixture.current)
            assertFalse(fixture.capture.record.enabled)
            assertFalse(view.settings.javaScriptEnabled)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
        } finally { bridge.close(); owner.cancel(); view.destroy() }
    }

    private class Fixture(val capture: PluginCapture, val assets: PluginPageAssets, var current: Boolean = true, var invalidations: Int = 0)
    private fun fixture(revision: String = "revision-one", id: String = "sample.plugin", enabled: Boolean = true): Fixture {
        val root = temporary.newFolder()
        File(root, "page.html").writeText("<html><body>Package</body></html>")
        File(root, "script.js").writeText("window.packageLoaded=true;")
        val hashes = PluginFiles.hashTree(root)
        val hash = PluginFiles.contentHash(hashes)
        val record = PluginRecord(id, "1.0.0", enabled, 1, archiveSha256 = hash, manifestSha256 = hash,
            installRevision = revision, contentHash = hash, fileHashes = hashes, trustHash = hash)
        val manifest = PluginManifest(1, id, LocalizedText.single("Sample"), SemVer(1, 0, 0), "test", "", LocalizedText.single(""), "MIT", "1.0.0")
        val page = PluginPage(id, "page", LocalizedText.single("Page"), null, "page.html", "book", root, "1.0.0")
        lateinit var result: Fixture
        fun check() {
            if (!result.current) throw PluginCaptureException(PluginError(PluginErrorCode.STALE_CAPTURE))
        }
        val capture = PluginCapture(record, manifest, PluginContent(configPage = page), root,
            { check(); if (!PluginFiles.verify(root, hashes)) throw PluginCaptureException(PluginError(PluginErrorCode.CONTENT_CHANGED)) }, { check() })
        val assets = PluginPageAssets(capture, page, { check() }, { result.invalidations++ })
        result = Fixture(capture, assets)
        return result
    }
    private fun message(method: String = "app.info"): String = buildJsonObject {
        put("id", "request-one"); put("method", method); put("params", JsonObject(emptyMap()))
    }.toString()
}
