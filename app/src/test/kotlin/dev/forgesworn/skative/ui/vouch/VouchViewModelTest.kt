package dev.forgesworn.skative.ui.vouch

import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The witness picker's half of the double-vouch gate (review round 6, P3).
 * [dev.forgesworn.skative.ui.feed.RemoteClipViewModelTest]'s shape, for
 * [VouchViewModel.submit] and [WitnessPickerUiState.busy].
 */
class VouchViewModelTest {

    private val claim = RemoteClaim(
        address = "30580:${"a".repeat(64)}:unit23",
        authorPubkey = "a".repeat(64),
        claimId = "claim-1",
        label = "Kickflip",
        trickId = "kickflip",
        sport = "skate",
        performed = "2026-09-10",
        caption = "",
        visibility = WireVisibility.PUBLIC,
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "hash",
        contentKeyHex = null,
        createdAt = 1_000L,
    )

    @Test
    fun `a claim picked with nothing in flight may start`() {
        assertTrue(canStartVouch(WitnessPickerUiState(selected = claim)))
    }

    @Test
    fun `a vouch already in flight refuses a second one`() {
        assertFalse(canStartVouch(WitnessPickerUiState(selected = claim, busy = true)))
    }

    @Test
    fun `no claim picked refuses too`() {
        assertFalse(canStartVouch(WitnessPickerUiState(selected = null)))
    }

    /**
     * §3: the same offer as the clip sheet's, to the same one person.
     * [dev.forgesworn.skative.ui.feed.RemoteClipViewModelTest]'s shape.
     */
    @Test
    fun `the rider the claim names as filmer is offered the confirmation`() {
        val me = "b".repeat(64)
        assertTrue(
            canConfirmFilmed(WitnessPickerUiState(selected = claim.copy(filmerPubkey = me), myPubkey = me)),
        )
    }

    @Test
    fun `anybody else is not offered it`() {
        assertFalse(
            canConfirmFilmed(
                WitnessPickerUiState(selected = claim.copy(filmerPubkey = "b".repeat(64)), myPubkey = "c".repeat(64)),
            ),
        )
    }

    @Test
    fun `a claim naming no filmer offers it to nobody`() {
        assertFalse(canConfirmFilmed(WitnessPickerUiState(selected = claim, myPubkey = "b".repeat(64))))
    }
}
