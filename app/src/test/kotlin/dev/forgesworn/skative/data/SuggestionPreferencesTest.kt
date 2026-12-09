package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.HiddenSuggestions
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * "Not for me" on the Bag's suggestions: per sport, undoable, cleared in
 * Settings. One test rather than several, for [RollPreferencesTest]'s reason:
 * the DataStore delegate is a process-wide singleton keyed by file name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SuggestionPreferencesTest {

    @Test
    fun `hiding is per sport, can be undone and cleared`() = runTest {
        val preferences = SuggestionPreferences(RuntimeEnvironment.getApplication())

        assertEquals(HiddenSuggestions(), preferences.hidden("skate").first())
        assertEquals(0, preferences.hiddenCount.first())

        preferences.hideTrick("skate", "kickflip")
        preferences.hideTrick("skate", "heelflip")
        preferences.hideContext("skate", "ledge")
        preferences.hideTrick("scooter", "tailwhip")

        assertEquals(
            HiddenSuggestions(setOf("kickflip", "heelflip"), setOf("ledge")),
            preferences.hidden("skate").first(),
        )
        assertEquals(HiddenSuggestions(setOf("tailwhip")), preferences.hidden("scooter").first(), "sports are separate")
        assertEquals(4, preferences.hiddenCount.first(), "the count runs across sports")

        // Hiding twice is one entry; undo takes only that one back.
        preferences.hideTrick("skate", "kickflip")
        preferences.unhideTrick("skate", "kickflip")
        preferences.unhideContext("skate", "ledge")
        assertEquals(HiddenSuggestions(setOf("heelflip")), preferences.hidden("skate").first())
        assertEquals(2, preferences.hiddenCount.first())

        // Clearing one sport leaves the others alone.
        preferences.clear("skate")
        assertEquals(HiddenSuggestions(), preferences.hidden("skate").first())
        assertEquals(HiddenSuggestions(setOf("tailwhip")), preferences.hidden("scooter").first())

        // Friends muted for suggestions (§36b): per rider, and a reset of
        // hidden tricks does not unmute anybody.
        val ada = "a".repeat(64)
        val bo = "b".repeat(64)
        assertEquals(emptySet(), preferences.mutedSuggesters(ada).first())
        preferences.muteSuggester(ada, bo.uppercase())
        preferences.muteSuggester(ada, bo)
        assertEquals(setOf(bo), preferences.mutedSuggesters(ada).first(), "one entry, lower-cased")
        assertEquals(emptySet(), preferences.mutedSuggesters(bo).first(), "another login has its own list")
        assertEquals(1, preferences.hiddenCount.first(), "a muted friend is not a hidden trick")

        preferences.clearAll()
        assertEquals(HiddenSuggestions(), preferences.hidden("scooter").first())
        assertEquals(0, preferences.hiddenCount.first())
        assertEquals(setOf(bo), preferences.mutedSuggesters(ada).first(), "clearing tricks leaves the mutes")

        preferences.unmuteSuggester(ada, bo)
        assertEquals(emptySet(), preferences.mutedSuggesters(ada).first())
    }
}
