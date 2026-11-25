package com.github.gotify.personal

import com.github.gotify.messages.Extras
import com.zgotify.app.InboxMessage
import com.zgotify.app.InboxRow
import com.zgotify.app.PendingState
import com.zgotify.app.PersonalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalMessagePresentationTest {
    private val message = InboxMessage(42, 7, "Alert", "**High load**", 9,
        "2026-11-12T04:00:00Z", PersonalState())

    @Test
    fun markdownUsesUpstreamExtrasAndKeepsMessageIdentity() {
        val row = InboxRow(message.copy(contentType = "text/markdown"), null).presentation()
        assertTrue(Extras.useMarkdown(row.message))
        assertEquals(42L, row.message.id)
        assertEquals(7L, row.message.appid)
        assertEquals(message.body, row.message.message)
        assertEquals(null, row.personalStatus)
        assertEquals(9L, row.message.priority)
        assertTrue(row.unread)
    }

    @Test
    fun plainTextKeepsLiteralFormattingCharacters() {
        val row = InboxRow(message, null).presentation()
        assertFalse(Extras.useMarkdown(row.message))
        assertEquals("**High load**", row.message.message)
    }

    @Test
    fun personalFlagsAndPendingConflictAreVisible() {
        val state = message.copy(state = PersonalState(read = true, hidden = true, favorite = true))
        val pending = PendingState("synthetic", 42, 0, read = true)
        assertFalse(InboxRow(state, pending).presentation().unread)
        assertEquals("收藏 · 已隐藏 · 待同步",
            InboxRow(state, pending).presentation().personalStatus)
        assertEquals("收藏 · 已隐藏 · 待处理",
            InboxRow(state, pending.copy(conflict = true)).presentation().personalStatus)
    }
}
