package dev.forgesworn.skative.ui.import

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.FriendSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [yourTrickIds]: the tag step's "Yours" group (dogfood report: "there are
 * only twelve tricks -- loads of tricks aren't listed").
 *
 * The rest of that fix is Compose (TagStep's family grouping and the raised
 * search limit) with no logic of its own to unit test; this is the one piece
 * that is.
 */
class AddClipViewModelTest {

    private fun claim(
        trickId: String,
        sport: Sport = Sport.SKATE,
        outcome: Outcome = Outcome.LANDED,
    ) = ClaimDetail(
        claim = Claim(
            id = "claim-$trickId-${sport.id}-$outcome",
            sport = sport,
            trickId = trickId,
            contextId = "flat",
            label = trickId,
            clipId = "clip-$trickId",
            sessionId = "session-1",
            performedAt = 1_000L,
            claimedAt = 1_000L,
            outcome = outcome,
        ),
        clip = null,
        source = null,
        session = null,
    )

    @Test
    fun `a landed claim puts its trick in the yours set`() {
        val claims = listOf(claim("ollie"))

        assertEquals(setOf("ollie"), yourTrickIds(claims, Sport.SKATE))
    }

    @Test
    fun `a bail counts as attempting, same as a landing`() {
        val claims = listOf(claim("kickflip", outcome = Outcome.BAIL))

        assertEquals(setOf("kickflip"), yourTrickIds(claims, Sport.SKATE))
    }

    @Test
    fun `a claim from another sport is not yours here`() {
        val claims = listOf(claim("tailwhip", sport = Sport.SCOOTER))

        assertEquals(emptySet(), yourTrickIds(claims, Sport.SKATE))
    }

    @Test
    fun `repeated claims of the same trick collapse to one id`() {
        val claims = listOf(claim("ollie"), claim("ollie", outcome = Outcome.BAIL))

        assertEquals(setOf("ollie"), yourTrickIds(claims, Sport.SKATE))
    }

    @Test
    fun `no claims means an empty yours group`() {
        assertEquals(emptySet(), yourTrickIds(emptyList(), Sport.SKATE))
    }

    // --- leaving while a save runs ------------------------------------------

    @Test
    fun `a save that committed keeps its files when the screen goes`() = runTest {
        // The window: `withContext` throws CancellationException when the job
        // is cancelled *after* its block has finished, so a rider tapping back
        // in the tail of one Room transaction reported a cancelled save for a
        // claim that was already in their Bag -- and the cleanup deleted the
        // video, the thumbnail and the sticker of it, for good.
        val deleted = mutableListOf<String>()

        discardPartialSave(
            clipId = "clip-1",
            committed = { true },
            delete = { deleted += it },
        )

        assertEquals(emptyList(), deleted, "the row is there, so the files are not partial")
    }

    @Test
    fun `a save that never committed still takes its files with it`() {
        val deleted = mutableListOf<String>()

        runTest { discardPartialSave(clipId = "clip-2", committed = { false }, delete = { deleted += it }) }

        assertEquals(listOf("clip-2"), deleted)
    }

    @Test
    fun `a row that cannot be read is treated as no row`() = runTest {
        // The caller reads a failed lookup as "not committed", which is the
        // state it was already acting on: three orphaned files are recoverable
        // storage, and leaving them is the smaller of the two mistakes only if
        // the row really is there.
        val deleted = mutableListOf<String>()

        discardPartialSave(clipId = "clip-3", committed = { false }, delete = { deleted += it })

        assertEquals(listOf("clip-3"), deleted)
    }

    // --- "filmed by": a credit, and nothing else (GOAL Phase 1) -------------

    private fun friend(pubkey: String, name: String) =
        Friend(pubkey = pubkey, name = name, addedAt = 0L, source = FriendSource.QR)

    private val withFriends = AddClipUiState(
        sport = Sport.SKATE,
        friends = listOf(friend("a".repeat(64), "Jonesy"), friend("b".repeat(64), "Mia")),
    )

    @Test
    fun `nobody filmed it until the rider says so`() {
        assertNull(withFriends.filmedByPubkey)
        assertNull(withFriends.filmedByFriend)
    }

    @Test
    fun `a credited friend is resolved to a name for the clip sheet`() {
        val state = withFriends.copy(filmedByPubkey = "b".repeat(64))

        assertEquals("Mia", state.filmedByFriend?.displayName)
    }

    @Test
    fun `a credit for somebody this device no longer knows resolves to nobody`() {
        val state = withFriends.copy(filmedByPubkey = "c".repeat(64))

        assertNull(state.filmedByFriend)
    }
}
