package dev.forgesworn.skative.ui.roll

import android.Manifest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the roll screen asks for (decisions-v0.2 §16).
 *
 * The screen used to read both grants once, when it entered composition, and
 * never again: a rider who denied the camera, went to Settings to turn it on
 * and came back found a black screen and a Grant button that did nothing,
 * because the trip only stopped the activity. The re-read on ON_START is the
 * fix; this is the other half of it -- what a re-read is allowed to ask for.
 *
 * [cameraAsked]/[micAsked] used to be one shared "asked once in this screen's
 * life" flag, so a rider who had already refused either permission still saw
 * its dialog attempted (for nothing -- Android had already stopped showing
 * it) on every later visit. They are now backed by
 * [dev.forgesworn.skative.data.RollPreferences.cameraAsked]/`.micAsked`,
 * persisted across visits, one per permission (bug sweep 2026-09-15, review
 * round 6 and its follow-up): a single shared flag would have let a mic-only
 * ask mark the camera "asked" too, and a camera revoked afterwards in
 * Settings would then never be re-asked for.
 */
class RollPermissionsTest {

    private val camera = Manifest.permission.CAMERA
    private val mic = Manifest.permission.RECORD_AUDIO

    @Test
    fun `a rider with both grants is asked for nothing`() {
        assertEquals(
            emptyList(),
            RollPermissions.toAsk(cameraGranted = true, audioGranted = true, cameraAsked = false, micAsked = false),
        )
    }

    @Test
    fun `a missing camera is asked for, and the mic comes with it`() {
        assertEquals(
            listOf(camera, mic),
            RollPermissions.toAsk(cameraGranted = false, audioGranted = false, cameraAsked = false, micAsked = false),
        )
    }

    @Test
    fun `a missing camera is not re-attempted once already asked`() {
        // Ask once ever, not once per screen entry: a rider who has already
        // refused the camera gets the "grant it in Settings" affordance on
        // the next visit, not another system dialog that Android would not
        // even show.
        assertEquals(
            emptyList(),
            RollPermissions.toAsk(cameraGranted = false, audioGranted = true, cameraAsked = true, micAsked = false),
        )
    }

    @Test
    fun `a granted camera and a missing mic asks only for the mic`() {
        // Re-asking for a permission that is already granted is a dialog with
        // one row the rider has already answered.
        assertEquals(
            listOf(mic),
            RollPermissions.toAsk(cameraGranted = true, audioGranted = false, cameraAsked = false, micAsked = false),
        )
    }

    @Test
    fun `the mic is not re-attempted once already asked`() {
        // §16: a denied mic is a silent roll, not a broken screen. Android
        // stops showing the dialog at all after two refusals, so re-asking
        // on a later visit -- which is what the ON_START re-read would
        // otherwise trigger -- is spent for nothing.
        assertEquals(
            emptyList(),
            RollPermissions.toAsk(cameraGranted = true, audioGranted = false, cameraAsked = false, micAsked = true),
        )
    }

    @Test
    fun `a camera revoked after a mic-only ask is still asked for`() {
        // review round 6 follow-up: the camera was granted from the start,
        // so only the mic was ever shown a dialog (and refused) -- that must
        // not read as the camera having been asked too. Once the rider
        // revokes the camera in Settings, it is missing and has never had
        // its own dialog, so it belongs back in the list; the mic, already
        // asked and refused, does not.
        assertEquals(
            listOf(camera),
            RollPermissions.toAsk(cameraGranted = false, audioGranted = false, cameraAsked = false, micAsked = true),
        )
    }
}
