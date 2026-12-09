package dev.forgesworn.skative.ui.events

import androidx.lifecycle.SavedStateHandle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Edit mode leaves the add-event form's process-death draft alone (loose-ends
 * plan, part B).
 *
 * The draft is one half-typed *new* event. An edit that read it would open on
 * somebody else's words; one that wrote it would leave the edit behind for the
 * next "Add an event". The view model gets its draft from [eventDraftFor], so
 * what is pinned here is that in edit mode no `event.*` key is read or written.
 */
class EventDraftModeTest {

    private val halfTyped = AddEventUiState(loading = false, title = "Half typed jam", date = "2026-06-13")

    @Test
    fun `an edit neither reads nor writes the event keys`() {
        val handle = SavedStateHandle()
        halfTyped.rememberIn(eventDraftFor(handle, editing = false))
        val before = handle.keys().associateWith { handle.get<Any>(it) }
        assertTrue(before.keys.any { it.startsWith("event.") }, "the new-event draft is written")

        val editDraft = eventDraftFor(handle, editing = true)
        val opened = AddEventUiState(loading = false, title = "The event being edited").restoredFrom(editDraft)
        opened.copy(title = "Typed during the edit", url = "https://example.org").rememberIn(editDraft)

        assertEquals("The event being edited", opened.title, "it did not open on the half-typed draft")
        assertEquals(before, handle.keys().associateWith { handle.get<Any>(it) }, "and left every key as it was")
    }

    @Test
    fun `a new event still uses its draft`() {
        val handle = SavedStateHandle()
        halfTyped.rememberIn(eventDraftFor(handle, editing = false))

        val restored = AddEventUiState().restoredFrom(eventDraftFor(handle, editing = false))

        assertEquals("Half typed jam", restored.title)
    }

    @Test
    fun `an edit on a fresh handle writes nothing to it`() {
        val handle = SavedStateHandle()

        AddEventUiState(title = "x").rememberIn(eventDraftFor(handle, editing = true))

        assertTrue(handle.keys().isEmpty(), "${handle.keys()}")
    }
}
