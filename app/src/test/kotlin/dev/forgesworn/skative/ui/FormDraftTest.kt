package dev.forgesworn.skative.ui

import androidx.lifecycle.SavedStateHandle
import dev.forgesworn.skative.ui.events.AddEventUiState
import dev.forgesworn.skative.ui.events.rememberIn
import dev.forgesworn.skative.ui.events.restoredFrom
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A half-filled form and the process death in the middle of it (U18).
 *
 * The [SavedStateHandle] is the only thing that crosses that line, so the test
 * is written the way the crash happens: one view model writes its draft into a
 * handle, that view model is gone, and the next one is built from the same
 * handle and has to come back with the form as the rider left it.
 *
 * Robolectric because a handle validates what it is given against what a
 * Bundle can carry, which is a platform answer.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application, for [dev.forgesworn.skative.data.db.RoomTest]'s reason:
// `SkativeApplication.onCreate` builds the whole container, which mints an
// identity in the Android keystore, and a JVM sandbox has no keystore.
@Config(sdk = [34], application = android.app.Application::class)
class FormDraftTest {

    private val typed = AddEventUiState(
        loading = false,
        title = "Saturday scooter jam",
        type = "comp",
        sports = setOf("scooter", "bmx"),
        date = "2026-06-13",
        lastDate = "2026-06-14",
        timed = true,
        startTime = "10:00",
        endTime = "16:30",
        audiences = setOf("beginners", "women"),
        priceLabel = "On the door",
        priceAmount = "5",
        url = "https://example.com/jam",
        description = "Bring a spare deck.",
    )

    @Test
    fun `a form the rider had half filled in comes back into the next view model`() {
        val handle = SavedStateHandle()

        typed.rememberIn(FormDraft(handle))
        // The view model that wrote it is gone; this is the one Android
        // rebuilds when the rider comes back to the screen.
        val restored = AddEventUiState().restoredFrom(FormDraft(handle))

        assertEquals(typed.title, restored.title)
        assertEquals(typed.type, restored.type)
        assertEquals(typed.sports, restored.sports, "a chip row is stored as a list and has to come back a set")
        assertEquals(typed.audiences, restored.audiences)
        assertEquals(typed.date, restored.date)
        assertEquals(typed.lastDate, restored.lastDate)
        assertEquals(typed.timed, restored.timed)
        assertEquals(typed.startTime, restored.startTime)
        assertEquals(typed.endTime, restored.endTime)
        assertEquals(typed.priceLabel, restored.priceLabel)
        assertEquals(typed.priceAmount, restored.priceAmount)
        assertEquals(typed.url, restored.url)
        assertEquals(typed.description, restored.description)
    }

    @Test
    fun `a draft that has never been written changes nothing`() {
        val draft = FormDraft(SavedStateHandle())
        assertTrue(draft.isEmpty(), "a form on its first visit has no draft behind it")

        // Not a reset to blank: the suggestions the screen's own load makes --
        // the spot's sports, the next Saturday -- have to survive an overlay
        // that has nothing to say about them.
        val suggested = AddEventUiState(date = "2026-06-13", sports = setOf("skate"))
        assertEquals(suggested, suggested.restoredFrom(draft))
    }

    @Test
    fun `what the rider cleared stays cleared`() {
        val handle = SavedStateHandle()
        typed.rememberIn(FormDraft(handle))
        typed.copy(endTime = "", sports = emptySet(), audiences = emptySet()).rememberIn(FormDraft(handle))

        val restored = typed.restoredFrom(FormDraft(handle))

        assertEquals("", restored.endTime, "an empty draft value is an answer, not a missing one")
        assertEquals(emptySet(), restored.sports)
        assertEquals(emptySet(), restored.audiences, "unticking every audience is a rider saying \"anyone\"")
    }
}
