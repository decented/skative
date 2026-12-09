package dev.forgesworn.skative.protocol

import dev.forgesworn.skative.protocol.release.ReleaseTrust
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SkativeKinds] against the builders that re-export it.
 *
 * The table exists to be the one place a kind number is decided, and its whole
 * value is that a builder cannot quietly drift from it. Each file declaring
 * its own literal was how 31922 and 31925 arrived; this is the check that says
 * they have been folded back in.
 */
class SkativeKindsTest {

    @Test
    fun `every builder re-exports the number the table decides`() {
        assertEquals(SkativeKinds.CLAIM, SkativeClaim.KIND)
        assertEquals(SkativeKinds.PART, SkativePart.KIND)
        assertEquals(SkativeKinds.SPOT, SkativeSpot.KIND)
        assertEquals(SkativeKinds.SPOT_FLAG, SpotFlag.KIND)
        assertEquals(SkativeKinds.VOUCH, Vouch.KIND)
        assertEquals(SkativeKinds.ATTESTATION, NipVa.KIND)
        assertEquals(SkativeKinds.SUPPORTER, SupporterAttestation.KIND)
        assertEquals(SkativeKinds.EVENT_DATE, SkativeEvent.KIND_DATE_BASED)
        assertEquals(SkativeKinds.EVENT_TIME, SkativeEvent.KIND_TIME_BASED)
        assertEquals(SkativeKinds.RSVP, SkativeRsvp.KIND)
        assertEquals(SkativeKinds.CLIP_OFFER, ClipOffer.KIND)
        assertEquals(SkativeKinds.OFFER_ACCEPTED, OfferAccepted.KIND)
        assertEquals(SkativeKinds.ZAP_REQUEST, ZapRequest.KIND)
        assertEquals(SkativeKinds.ZAP_RECEIPT, ZapReceipt.KIND)
        assertEquals(SkativeKinds.RELEASE, ReleaseTrust.RELEASE_KIND)
        assertEquals(SkativeKinds.SPONSOR_REQUEST, SponsorRequest.KIND)
        assertEquals(SkativeKinds.SPONSOR, SponsorAttestation.KIND)
        assertEquals(SkativeKinds.RIDES_FOR, RidesForClaim.KIND)
        assertEquals(SkativeKinds.SKATE_GAME, SkateGame.KIND)
        assertEquals(SkativeKinds.SKATE_ANGLE_REQUEST, AngleRequest.KIND)
        assertEquals(SkativeKinds.SKATE_GAME_LEFT, GameLeft.KIND)
        assertEquals(SkativeKinds.TRICK_SUGGESTION, TrickSuggestion.KIND)
        assertEquals(SkativeKinds.SUGGESTION_LANDED, SuggestionLanded.KIND)
        assertEquals(SkativeKinds.GAME_BAG, GameBag.KIND)
        assertEquals(SkativeKinds.TUTORIAL_LINK, TutorialLink.KIND)
        assertEquals(SkativeKinds.PRIVATE_REPORT, PrivateReport.KIND)
        assertEquals(SkativeKinds.SECOND_LOOK, SecondLook.KIND)
        assertEquals(SkativeKinds.TUTORIAL_VIDEO, TutorialVideo.KIND)
        assertEquals(SkativeKinds.TUTORIAL_WORKED, TutorialWorked.KIND)
    }

    @Test
    fun `the three NIP-VA uses are deliberately one kind and everything else is distinct`() {
        // NIP-VA is one kind carrying several attestation types; the `type`
        // tag tells them apart, not the number. Every other pair must differ.
        val aliases = setOf(
            SkativeKinds.VOUCH,
            SkativeKinds.ATTESTATION,
            SkativeKinds.SUPPORTER,
            SkativeKinds.SPONSOR,
            SkativeKinds.RIDES_FOR,
        )
        assertEquals(1, aliases.size, "the NIP-VA aliases are one number: $aliases")

        // ...and the two sponsorship types are told apart by their `type`
        // tag, which is the whole reason they may share a kind (§17).
        assertTrue(
            SponsorAttestation.TYPE != RidesForClaim.TYPE,
            "a brand's word and a rider's own must not be the same attestation type",
        )

        val distinct = listOf(
            "claim" to SkativeKinds.CLAIM,
            "part" to SkativeKinds.PART,
            "spot" to SkativeKinds.SPOT,
            "spot flag" to SkativeKinds.SPOT_FLAG,
            "attestation" to SkativeKinds.ATTESTATION,
            "release" to SkativeKinds.RELEASE,
            "nip46" to SkativeKinds.NIP46,
            "blossom" to SkativeKinds.BLOSSOM_AUTH,
            "seal" to SkativeKinds.SEAL,
            "gift wrap" to SkativeKinds.GIFT_WRAP,
            "event (date)" to SkativeKinds.EVENT_DATE,
            "event (time)" to SkativeKinds.EVENT_TIME,
            "rsvp" to SkativeKinds.RSVP,
            "clip offer" to SkativeKinds.CLIP_OFFER,
            "offer accepted" to SkativeKinds.OFFER_ACCEPTED,
            "sponsor request" to SkativeKinds.SPONSOR_REQUEST,
            "zap request" to SkativeKinds.ZAP_REQUEST,
            "zap receipt" to SkativeKinds.ZAP_RECEIPT,
            "deletion" to SkativeKinds.DELETION,
            "skate game" to SkativeKinds.SKATE_GAME,
            "angle request" to SkativeKinds.SKATE_ANGLE_REQUEST,
            "left the game" to SkativeKinds.SKATE_GAME_LEFT,
            "trick suggestion" to SkativeKinds.TRICK_SUGGESTION,
            "suggestion landed" to SkativeKinds.SUGGESTION_LANDED,
            "game bag" to SkativeKinds.GAME_BAG,
            "tutorial link" to SkativeKinds.TUTORIAL_LINK,
            "private report" to SkativeKinds.PRIVATE_REPORT,
            "second look" to SkativeKinds.SECOND_LOOK,
            "tutorial video" to SkativeKinds.TUTORIAL_VIDEO,
            "tutorial worked" to SkativeKinds.TUTORIAL_WORKED,
        )
        val collisions = distinct.groupBy { it.second }.filterValues { it.size > 1 }
        assertTrue(collisions.isEmpty(), "two kinds share a number: $collisions")
    }
}
