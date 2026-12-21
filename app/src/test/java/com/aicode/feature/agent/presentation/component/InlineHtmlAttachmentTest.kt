package com.aicode.feature.agent.presentation.component

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.workflow.ToolHtmlPreviewCache
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.filepreview.domain.PreviewRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class)
class InlineHtmlAttachmentTest {
    @Test fun originalCardRemainsClickableAboveThePreviewAcrossEveryDisplayMode() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val original = File(activity.filesDir, "page.html").apply { writeText("<b>sent</b>") }
        val files = runBlocking {
            requireNotNull(ToolHtmlPreviewCache.stage(activity.cacheDir, "chat", "tool_1", listOf(
                AgentAttachment("Page", "~/page.html", original.path, "text/plain", original.length(), false),
                AgentAttachment("note.txt", "~/note.txt", "", "text/plain", 4, false),
            ))).use { it.publish() }
        }
        assertNotNull(files.first().inlineHtmlId)
        val cache = File(activity.cacheDir.canonicalFile, ToolHtmlPreviewCache.DIRECTORY)
        val snapshot = File(cache, "${files.first().inlineHtmlId}.copy")
        original.writeText("changed")
        val opened = mutableListOf<AgentAttachment>()
        val fullscreen = mutableListOf<PreviewRequest>()
        val pages = mutableListOf<WebView>()
        val active = mutableStateOf(true)
        val session = mutableStateOf("chat")
        val host = InlineHtmlHost { fullscreen.add(it) }
        val viewport = Rect(0f, 0f, 360f, 620f)
        val preview = activity.getString(R.string.chat_html_preview)
        val source = activity.getString(R.string.chat_html_source)
        val maximize = activity.getString(R.string.chat_html_fullscreen, "Page")
        val looper = shadowOf(Looper.getMainLooper())
        fun nodes() = (view.getChildAt(0) as? ViewRootForTest)?.semanticsOwner
            ?.getAllSemanticsNodes(mergingEnabled = true).orEmpty()
        fun SemanticsNode.hasText(text: String) = config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        fun node(text: String) = nodes().single { it.hasText(text) }
        fun fullscreenButton() = nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(maximize) == true
        }
        fun click(target: SemanticsNode) = assertTrue(requireNotNull(target.config[SemanticsActions.OnClick].action).invoke())
        fun await(condition: () -> Boolean) {
            repeat(180) {
                Snapshot.sendApplyNotifications()
                looper.idleFor(Duration.ofMillis(32))
                view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(620, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 360, 620)
                (view.getChildAt(0) as? ViewRootForTest)?.measureAndLayoutForTest()
                if (condition()) return
                Thread.sleep(1)
            }
            fail("UI did not settle: ${pages.size} pages, ${nodes().map { it.config }}")
        }
        fun clickAndAwaitOpen(target: SemanticsNode) {
            assertTrue(opened.isEmpty() && fullscreen.isEmpty())
            click(target)
            await { opened.isNotEmpty() || fullscreen.isNotEmpty() }
        }
        fun assertFullscreen() {
            assertTrue(opened.isEmpty())
            val request = fullscreen.single()
            assertEquals("~/page.html", request.path)
            assertEquals("Page", request.title)
            assertEquals("text/plain", request.mimeType)
            assertEquals("", request.recordedLocalPath)
            assertEquals(snapshot.path, request.cachedPath)
            assertTrue(request.literalPath)
            val html = requireNotNull(request.cachedHtml)
            assertEquals("<b>sent</b>", html.openRead().bufferedReader().use { it.readText() })
            fullscreen.clear()
        }
        fun checkCard(paused: Boolean = false) {
            val card = node("Page")
            assertTrue(card.config[SemanticsProperties.Text].any { it.text.contains("~/page.html") })
            assertTrue(card.boundsInRoot.bottom <= node(preview).boundsInRoot.top)
            assertTrue(node(source).boundsInRoot.bottom < node("note.txt").boundsInRoot.top)
            assertNotNull(card.config[SemanticsActions.OnClick].action)
            assertNull(card.config.getOrNull(SemanticsProperties.Disabled))
            if (!paused) {
                clickAndAwaitOpen(card)
                assertFullscreen()
            }
        }
        val guard = mockk<ScriptHandler>(relaxed = true)
        mockkStatic(WebViewFeature::class, WebViewCompat::class)
        try {
            every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns true
            every { WebViewCompat.addDocumentStartJavaScript(any(), any(), any()) } answers {
                pages.add(firstArg<WebView>())
                guard
            }
            view.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f), LocalInlineHtmlHost provides host,
                    LocalInlineHtmlSession provides session.value, LocalInlineHtmlActive provides active.value,
                    LocalAttachmentOpener provides AttachmentOpener { opened.add(it) },
                ) {
                    AIEditorTheme(darkTheme = false) {
                        val opener = LocalAttachmentOpener.current
                        MessageAttachmentList(files, inlineMessageId = "tool_1", onClick = { opener.open(it) })
                    }
                }
            }
            activity.setContentView(view)
            await { nodes().any { it.hasText("Page") } }
            assertNull(fullscreenButton().config.getOrNull(SemanticsProperties.Disabled))
            click(fullscreenButton())
            active.value = false
            await { fullscreenButton().config.getOrNull(SemanticsProperties.Disabled) != null }
            host.viewport = viewport.copy(bottom = fullscreenButton().boundsInWindow.bottom)
            active.value = true
            await { fullscreenButton().config.getOrNull(SemanticsProperties.Disabled) == null }
            assertTrue(fullscreen.isEmpty() && opened.isEmpty() && pages.isEmpty())
            val button = fullscreenButton()
            click(button)
            click(button)
            await { fullscreen.isNotEmpty() || opened.isNotEmpty() }
            assertFullscreen()
            assertTrue(pages.isEmpty())
            await { fullscreenButton().config.getOrNull(SemanticsProperties.Disabled) == null }
            clickAndAwaitOpen(node("Page"))
            assertFullscreen()
            assertTrue(pages.isEmpty())
            session.value = "fork"
            await { fullscreenButton().config.getOrNull(SemanticsProperties.Disabled) == null }
            clickAndAwaitOpen(fullscreenButton())
            assertEquals(files.first(), opened.single())
            assertTrue(fullscreen.isEmpty() && pages.isEmpty())
            opened.clear()
            await { nodes().none { it.hasText(source) } }
            session.value = "chat"
            host.viewport = viewport
            await { pages.size == 1 && pages.single().isLaidOut }
            val page = pages.single()
            assertEquals(MATCH_PARENT, page.layoutParams.height)
            assertEquals(403, page.measuredHeight)
            assertEquals(403, (page.parent as View).height)
            host.viewport = viewport.copy(bottom = 400f)
            await { page.measuredHeight == 260 }
            host.viewport = viewport
            await { page.measuredHeight == 403 }
            checkCard()
            clickAndAwaitOpen(node("note.txt"))
            assertEquals(files[1], opened.single())
            assertTrue(fullscreen.isEmpty())
            opened.clear()
            click(node(source))
            await { nodes().any { it.hasText("<b>sent</b>") } }
            assertTrue(shadowOf(pages.first()).wasDestroyCalled())
            assertTrue(node(source).config[SemanticsProperties.Selected])
            checkCard()
            click(node(preview))
            await { pages.size == 2 }
            clickAndAwaitOpen(fullscreenButton())
            active.value = false
            await { shadowOf(pages[1]).wasDestroyCalled() }
            assertFullscreen()
            active.value = true
            await { pages.size == 3 }
            checkCard()
            controller.pause()
            await { shadowOf(pages[2]).wasDestroyCalled() }
            assertNotNull(fullscreenButton().config.getOrNull(SemanticsProperties.Disabled))
            checkCard(paused = true)
            controller.resume()
            await { pages.size == 4 }
            checkCard()
            host.viewport = Rect.Zero
            await { shadowOf(pages[3]).wasDestroyCalled() }
            every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns false
            host.viewport = viewport
            await { nodes().any { it.hasText(activity.getString(R.string.file_preview_error)) } }
            checkCard()
            assertTrue(snapshot.delete())
            active.value = false
            await { nodes().none { it.hasText(activity.getString(R.string.file_preview_error)) } }
            active.value = true
            await { nodes().none { it.hasText(source) } }
            clickAndAwaitOpen(node("Page"))
            assertEquals(files.first(), opened.single())
            assertTrue(fullscreen.isEmpty())
            assertEquals("changed", original.readText())
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
            unmockkStatic(WebViewFeature::class, WebViewCompat::class)
        }
    }
}
