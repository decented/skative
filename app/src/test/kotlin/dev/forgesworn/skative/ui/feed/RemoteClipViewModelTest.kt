package dev.forgesworn.skative.ui.feed

import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Two vouch calls in flight must publish once (review round 6, P3):
 * [VouchDialog] used to leave both buttons live until `onSuccess`, so a
 * rider who tapped "I saw this in person" and then, before the dialog
 * closed, "I watched this — it counts" queued two kind 31000s for the same
 * claim with two different `method`s. [canStartVouch] is the gate
 * [RemoteClipViewModel.vouch] checks synchronously, against
 * [RemoteClipUiState.vouchBusy], before it ever reaches the coroutine that
 * signs and queues -- so a second call made back to back with the first,
 * before either coroutine has run, cannot both pass it.
 */
class RemoteClipViewModelTest {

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
    fun `a fresh dialog with a claim to vouch for may start`() {
        assertTrue(canStartVouch(RemoteClipUiState(claim = claim)))
    }

    @Test
    fun `a vouch already in flight refuses a second one`() {
        assertFalse(canStartVouch(RemoteClipUiState(claim = claim, vouchBusy = true)))
    }

    @Test fun `a part cannot receive a whole-part vouch`() {
        assertFalse(canStartVouch(RemoteClipUiState(claim = claim.copy(isPart = true))))
    }

    @Test
    fun `nothing to vouch for refuses too`() {
        assertFalse(canStartVouch(RemoteClipUiState(claim = null)))
    }

    /** §15: a friend's train has no coordinate, so there is nothing a vouch could bind to. */
    @Test
    fun `a friend's train cannot be vouched for`() {
        assertFalse(canStartVouch(RemoteClipUiState(claim = claim.copy(isTrain = true))))
    }

    /**
     * §3: "I filmed this" is offered to the one rider the claim names as its
     * filmer. It is a statement nobody else can honestly make -- the whole
     * point of it is that somebody was behind the camera -- so the option is
     * not merely disabled for everybody else, it is absent.
     */
    @Test
    fun `the rider the claim names as filmer is offered the confirmation`() {
        val me = "b".repeat(64)
        assertTrue(canConfirmFilmed(RemoteClipUiState(claim = claim.copy(filmerPubkey = me), myPubkey = me)))
    }

    @Test
    fun `hex case is not a different filmer`() {
        val me = "b".repeat(64)
        assertTrue(
            canConfirmFilmed(
                RemoteClipUiState(claim = claim.copy(filmerPubkey = me.uppercase()), myPubkey = me),
            ),
        )
    }

    @Test
    fun `anybody else is not offered it`() {
        assertFalse(
            canConfirmFilmed(
                RemoteClipUiState(claim = claim.copy(filmerPubkey = "b".repeat(64)), myPubkey = "c".repeat(64)),
            ),
        )
    }

    @Test
    fun `a claim naming no filmer offers it to nobody`() {
        assertFalse(canConfirmFilmed(RemoteClipUiState(claim = claim, myPubkey = "b".repeat(64))))
    }

    @Test
    fun `an unknown signer is not the filmer`() {
        assertFalse(canConfirmFilmed(RemoteClipUiState(claim = claim.copy(filmerPubkey = "b".repeat(64)))))
    }

    @Test
    fun `once the first vouch settles, a second one is allowed again`() {
        // onSuccess and onFailure both reset vouchBusy to false: this is the
        // state RemoteClipViewModel.vouch leaves behind either way.
        assertTrue(canStartVouch(RemoteClipUiState(claim = claim, vouchBusy = false)))
    }
}
