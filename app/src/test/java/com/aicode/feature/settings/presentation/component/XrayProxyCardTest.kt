package com.aicode.feature.settings.presentation.component

import com.aicode.feature.settings.domain.XrayError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayProxyCardTest {
    @Test
    fun addKeepsOriginalLineNumbersAndOnlySubmitsOnce() {
        val draft = XrayLinkDraft(replacing = false)
        val mixed = "\r\n vless://one \n\nvmess://two\rtrojan://three\r\n"
        draft.edit(mixed)
        assertTrue(draft.canSave)
        assertEquals(mixed, draft.takeForSave())
        assertEquals("", draft.text)
        assertNull(draft.takeForSave())
    }

    @Test
    fun oversizedPasteCannotSubmitTruncatedOrPreviousInput() {
        val draft = XrayLinkDraft(replacing = false)
        val limit = ("x".repeat(8191) + "\n").repeat(32)
        draft.edit(limit)
        assertTrue(draft.canSave)
        assertEquals(262_144, draft.text.length)
        draft.edit(limit + "x")
        assertEquals(XrayLinkDraft.Problem(XrayError.LIMIT), draft.problem)
        assertEquals("", draft.text)
        assertFalse(draft.canSave)
        assertNull(draft.takeForSave())
    }

    @Test
    fun linkLimitReportsThePhysicalLineAndCanBeCorrected() {
        val draft = XrayLinkDraft(replacing = false)
        val prefix = "\r\nvless://one\n  \r"
        val limit = "x".repeat(8192)
        draft.edit(prefix + limit + "x")
        assertEquals(XrayLinkDraft.Problem(XrayError.LIMIT, 4), draft.problem)
        assertNull(draft.takeForSave())
        draft.edit(prefix + limit)
        assertNull(draft.problem)
        assertEquals(prefix + limit, draft.takeForSave())
    }

    @Test
    fun replaceOnlyAcceptsOneNonBlankBoundedLink() {
        val draft = XrayLinkDraft(replacing = true)
        draft.edit(" \r\n\t")
        assertFalse(draft.canSave)
        draft.edit("one\r\n\ntwo")
        assertEquals(XrayLinkDraft.Problem(XrayError.INVALID_LINK, 3), draft.problem)
        assertNull(draft.takeForSave())
        draft.edit("x".repeat(8193))
        assertEquals(XrayLinkDraft.Problem(XrayError.LIMIT, 1), draft.problem)
        assertNull(draft.takeForSave())
        draft.edit(" \r\n one \n")
        assertEquals("one", draft.takeForSave())
    }
}
