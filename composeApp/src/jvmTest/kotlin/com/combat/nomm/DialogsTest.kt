package com.combat.nomm

import androidx.compose.ui.text.AnnotatedString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DialogsTest {
    @Test
    fun `dismissCriticalEntry removes entry and invokes callback once`() {
        val entry = Triple<AnnotatedString, AnnotatedString, String?>(AnnotatedString("Title"), AnnotatedString("Body"), "token")
        val entries = mutableListOf(entry)
        val removed = mutableListOf<String>()

        val result = dismissCriticalEntry(entries, entry) { removed.add(it) }

        assertTrue(result)
        assertTrue(entries.isEmpty())
        assertEquals(listOf("token"), removed)
    }

    @Test
    fun `dismissCriticalEntry returns false on second dismiss without throwing`() {
        val entry = Triple<AnnotatedString, AnnotatedString, String?>(AnnotatedString("Title"), AnnotatedString("Body"), "token")
        val entries = mutableListOf(entry)
        val removed = mutableListOf<String>()

        assertTrue(dismissCriticalEntry(entries, entry) { removed.add(it) })
        assertFalse(dismissCriticalEntry(entries, entry) { removed.add(it) })
        assertTrue(entries.isEmpty())
        assertEquals(listOf("token"), removed)
    }

    @Test
    fun `dismissCriticalEntry removes only matching entry by reference`() {
        val older = Triple<AnnotatedString, AnnotatedString, String?>(AnnotatedString("Same"), AnnotatedString("Body"), "older")
        val newer = Triple<AnnotatedString, AnnotatedString, String?>(AnnotatedString("Same"), AnnotatedString("Body"), "newer")
        val entries = mutableListOf(older, newer)
        val removed = mutableListOf<String>()

        assertTrue(dismissCriticalEntry(entries, older) { removed.add(it) })
        assertEquals(1, entries.size)
        assertSame(newer, entries.single())
        assertEquals(listOf("older"), removed)
    }
}
