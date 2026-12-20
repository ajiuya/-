package com.aicode.feature.agent.presentation.component

import androidx.compose.ui.geometry.Rect
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.MessageRole
import org.junit.Assert.*
import org.junit.Test

class InlineHtmlPolicyTest {
    @Test fun onlyFinishedSuccessfulSendFileCanSupplyAnInlineMessageId() {
        val sent = AgentUIMessage("tool_send", MessageRole.TOOL, "ok", toolName = "sendFile")
        assertEquals(sent.id, sent.inlineHtmlMessageId())
        assertNull(sent.inlineHtmlMessageId(running = true))
        assertNull(sent.copy(isError = true).inlineHtmlMessageId())
        assertNull(sent.copy(content = SessionUseCase.PENDING_TOOL_MARKER).inlineHtmlMessageId())
        assertNull(sent.copy(content = SessionUseCase.LEGACY_PENDING_TOOL_MARKER).inlineHtmlMessageId())
        assertNull(sent.copy(role = MessageRole.USER).inlineHtmlMessageId())
        assertNull(sent.copy(role = MessageRole.ASSISTANT).inlineHtmlMessageId())
        for (name in listOf(null, "generateImage", "browser", "plugin__x__sendFile")) {
            assertNull(sent.copy(toolName = name).inlineHtmlMessageId())
        }
    }

    @Test fun visibleAreaExcludesBottomOverlayAndOffscreenPartsOfSameListItem() {
        val host = InlineHtmlHost {}
        val first = Rect(20f, 30f, 395f, 270f)
        assertFalse(host.visible(first, 0))
        host.viewport = Rect(0f, 50f, 400f, 700f)
        assertTrue(host.visible(first, 120))
        assertTrue(host.visible(Rect(20f, 579f, 395f, 850f), 120))
        assertFalse(host.visible(Rect(20f, 580f, 395f, 850f), 120))
        assertFalse(host.visible(Rect(20f, 0f, 395f, 50f), 120))
        assertFalse(host.visible(Rect(400f, 80f, 480f, 250f), 120))
        assertFalse(host.visible(first, 660))
        assertFalse(host.visible(Rect.Zero, 120))
    }

    @Test fun onlyTwoActiveWebViewsWithHandoffOnSelectionAndDisposal() {
        val host = InlineHtmlHost {}
        val pages = List(4) { Any() }
        pages.forEach(host::enter)
        assertEquals(pages.take(2), pages.filter(host::active))
        host.activate(pages[3])
        assertEquals(listOf(pages[0], pages[3]), pages.filter(host::active))
        host.leave(pages[0])
        assertEquals(listOf(pages[1], pages[3]), pages.filter(host::active))
        pages.forEach(host::leave)
        assertTrue(pages.none(host::active))
    }
}
