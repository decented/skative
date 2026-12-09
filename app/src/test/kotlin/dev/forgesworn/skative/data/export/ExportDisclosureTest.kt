package dev.forgesworn.skative.data.export

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/**
 * What the export row promises, against what the zip actually contains (§5).
 *
 * The zip carries every friend's shared secret and the content key for every
 * Friends clip they ever sent, unconditionally -- while the rider's *own* key
 * needs a deliberate tick and a red warning. The asymmetry was backwards: the
 * material that needs informed consent most was the material nobody was told
 * about, under a line that said "clips, stickers and claims".
 *
 * A rider who drops that file in a shared Drive folder has published other
 * people's secrets. Unencrypted but declared is a defensible place to be;
 * silent is not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ExportDisclosureTest {

    private val summary: String
        get() = ApplicationProvider.getApplicationContext<Application>()
            .getString(R.string.export_scrapbook_summary)

    @Test
    fun `the export summary says the zip carries the friends door`() {
        assertTrue(summary.contains("friends", ignoreCase = true), summary)
        assertTrue(summary.contains("keys", ignoreCase = true), summary)
        assertTrue(summary.contains("in-person", ignoreCase = true), summary)
    }
}
