package dev.forgesworn.skative.social

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * An id is only "opened" in memory once the write that keeps it has landed
 * (re-review R-P2-1): a failed or cancelled write must not leave the process
 * believing a wrap was dealt with when nothing durable says so.
 */
class OpenedWrapsFailedWriteTest {

    private class FlakyStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        @Volatile var failing = false
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failing) throw IOException("disk full")
            return transform(state.value).also { state.value = it }
        }
    }

    @Test
    fun `an id whose write failed is not remembered, and is when the write is retried`() = runTest {
        val flaky = FlakyStore()
        val opened = DataStoreOpenedWraps(flaky)
        val owner = "a".repeat(64)

        flaky.failing = true
        assertFailsWith<IOException> { opened.add(owner, "w1") }
        assertEquals(false, opened.has(owner, "w1"), "not opened as far as this process is concerned")

        flaky.failing = false
        opened.add(owner, "w1")
        assertEquals(true, opened.has(owner, "w1"))
        assertEquals(true, DataStoreOpenedWraps(flaky).has(owner, "w1"), "and it is in the store")
    }

    @Test
    fun `a failed write does not push the oldest id out`() = runTest {
        val flaky = FlakyStore()
        val opened = DataStoreOpenedWraps(flaky)
        val owner = "a".repeat(64)
        repeat(DataStoreOpenedWraps.MAX_IDS) { opened.add(owner, "n$it") }

        flaky.failing = true
        assertFailsWith<IOException> { opened.add(owner, "extra") }
        assertEquals(true, opened.has(owner, "n0"), "the oldest is still remembered")
        assertEquals(false, opened.has(owner, "extra"))
    }
}
