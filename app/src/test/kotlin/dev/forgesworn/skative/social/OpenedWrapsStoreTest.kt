package dev.forgesworn.skative.social

import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** One test: the DataStore delegate is a process-wide singleton keyed by file name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OpenedWrapsStoreTest {

    @Test
    fun `remembered per rider, survives a new instance, and keeps the newest 2000`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val store = DataStoreOpenedWraps(context)
        val owner = "A".repeat(64)

        assertEquals(false, store.has(owner, "w1"))
        store.add(owner, "w1")
        assertEquals(true, store.has(owner.lowercase(), "w1"), "case of the owner is not part of who they are")
        assertEquals(false, store.has("b".repeat(64), "w1"), "per rider")
        assertEquals(true, DataStoreOpenedWraps(context).has(owner, "w1"), "written through to the DataStore")

        repeat(DataStoreOpenedWraps.MAX_IDS) { store.add(owner, "n$it") }
        assertEquals(false, store.has(owner, "w1"), "the oldest went")
        assertEquals(true, store.has(owner, "n${DataStoreOpenedWraps.MAX_IDS - 1}"))
        assertEquals(true, store.has(owner, "n0"))
    }
}
