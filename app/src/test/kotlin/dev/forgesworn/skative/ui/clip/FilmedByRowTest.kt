package dev.forgesworn.skative.ui.clip

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the clip sheet's "Filmed by" row says, and why the three readings are
 * different things (decisions-v0.2 §3).
 *
 * A credit is one rider's word about somebody who was never asked -- the
 * import flow's picker writes it, and nothing corroborates it. A confirmation
 * is that somebody's own word that they were behind the camera, which is the
 * layer of proof the owner asked for: a clip a person filmed and said so is a
 * clip a machine did not make. The row must not let the first pass for the
 * second, and when the clip has never left the phone it says the one thing
 * that would change that.
 *
 * Pure, against [ClipUiState] alone: the rule is the whole of what matters
 * here, and it should be readable without a database or a screen.
 */
class FilmedByRowTest {

    private val filmer = "c".repeat(64)

    private val claim = Claim(
        id = "claim-1",
        sport = Sport.SKATE,
        trickId = "kickflip",
        contextId = "flat",
        label = "Kickflip on flat",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_788_696_000_000,
        claimedAt = 1_788_700_000_000,
        visibility = Visibility.PRIVATE,
        filmedByPubkey = filmer,
    )

    private fun state(
        visibility: Visibility = Visibility.PRIVATE,
        filmedByName: String? = "Alex",
        confirmations: Set<String> = emptySet(),
    ) = ClipUiState(
        claim = claim.copy(visibility = visibility),
        filmedByName = filmedByName,
        filmerConfirmations = confirmations,
    )

    @Test
    fun `a filmer who has vouched as the filmer reads as confirmed`() {
        val row = state(confirmations = setOf(filmer)).filmedBy
        assertEquals("Alex", row!!.name)
        assertTrue(row.confirmed)
        // Nothing to ask for: they have already answered.
        assertFalse(row.askToShare)
    }

    @Test
    fun `a private clip nobody has confirmed asks to be shared`() {
        val row = state().filmedBy!!
        assertFalse(row.confirmed)
        assertTrue(row.askToShare, "the Friends delivery is the whole of the asking (§15)")
    }

    @Test
    fun `a clip already shared says nothing more`() {
        listOf(Visibility.FRIENDS, Visibility.PUBLIC).forEach { visibility ->
            val row = state(visibility = visibility).filmedBy!!
            assertFalse(row.confirmed)
            assertFalse(row.askToShare, "$visibility has already reached them")
        }
    }

    @Test
    fun `somebody else's confirmation is not this filmer's`() {
        val row = state(confirmations = setOf("d".repeat(64))).filmedBy!!
        assertFalse(row.confirmed)
        assertTrue(row.askToShare)
    }

    @Test
    fun `a re-credited clip does not inherit the old filmer's word`() {
        val recredited = ClipUiState(
            claim = claim.copy(filmedByPubkey = "d".repeat(64)),
            filmedByName = "Bo",
            filmerConfirmations = setOf(filmer),
        )
        assertFalse(recredited.filmedBy!!.confirmed)
    }

    @Test
    fun `a clip crediting nobody has no row at all`() {
        assertNull(state(filmedByName = null).filmedBy)
    }

    /**
     * §15: a train's clip arrives with its filmer already credited and their
     * automatic vouch already given, so the row reads "confirmed" with no tap
     * from anybody -- the same state as the manual confirmation reaches, by a
     * different road.
     */
    @Test
    fun `a train's clip is confirmed on arrival`() {
        val fromTrain = ClipUiState(
            claim = claim.copy(trainId = "train-1", offerId = "offer-1"),
            filmedByName = "Alex",
            filmerConfirmations = setOf(filmer),
        )
        val row = fromTrain.filmedBy!!
        assertTrue(row.confirmed)
        assertFalse(row.askToShare)
    }
}
