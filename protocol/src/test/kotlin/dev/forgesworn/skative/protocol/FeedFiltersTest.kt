package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FeedFiltersTest {

    private val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
    private val friend = "a".repeat(64)
    private val clipHash = "c".repeat(64)

    private fun sign(unsigned: UnsignedEvent) = signer.signBlocking(unsigned, ByteArray(32))

    @Test
    fun `a kind 1 tagged skative never appears in the app feed`() {
        val note = sign(UnsignedEvent(kind = SkativeKinds.TEXT_NOTE, createdAt = 100,
            tags = listOf(listOf("t", "skative")), content = "A clip"))
        assertFalse(FeedFilters.isFeedEvent(note))
    }

    private fun videoEvent(sport: String = "skate", outcome: ClaimOutcome = ClaimOutcome.LANDED) = sign(
        Nip71Video.fromClaim(
            sport = sport,
            label = "Kickflip",
            videoUrl = "https://blossom.primal.net/$clipHash.mp4",
            width = 1080,
            height = 1920,
            durationSeconds = 12.0,
            outcome = outcome,
            createdAt = 1_757_030_400,
        ).toUnsigned(createdAt = 1_757_030_400),
    )

    private fun claimEvent() = sign(
        SkativeClaim(id = "c1", sport = "skate", trick = "kickflip", visibility = Visibility.PUBLIC)
            .toUnsigned(createdAt = 1_757_030_400),
    )

    @Test
    fun `the feed reads the two video kinds and the claim kind`() {
        assertEquals(listOf(21, 22, 30580), FeedFilters.KINDS)
        assertEquals(listOf("skative", "skateboarding", "scooter", "bmx"), FeedFilters.HASHTAGS)
        assertEquals("bail", FeedFilters.BAIL_HASHTAG)
    }

    @Test
    fun `the Everyone feed asks for tagged videos and for claims`() {
        assertEquals(
            listOf(
                Filter(
                    kinds = listOf(21, 22),
                    tags = mapOf("t" to listOf("skative", "skateboarding", "scooter", "bmx")),
                    since = 1_757_000_000,
                    limit = 200,
                ),
                Filter(kinds = listOf(30580), since = 1_757_000_000, limit = 200),
            ),
            FeedFilters.everyone(since = 1_757_000_000, limit = 200),
        )
    }

    @Test
    fun `since and limit are omitted when the caller gives none`() {
        val filters = FeedFilters.everyone()
        assertTrue(filters.all { it.since == null && it.limit == null })
        assertEquals("""{"kinds":[30580]}""", filters.last().toJson().toString())
    }

    @Test
    fun `a Skative video event matches the Everyone feed`() {
        val filters = FeedFilters.everyone()
        assertTrue(filters.any { it.matches(videoEvent()) })
        assertTrue(filters.any { it.matches(videoEvent(sport = "scooter")) })
        assertTrue(filters.any { it.matches(videoEvent(sport = "bmx")) })
    }

    @Test
    fun `a claim matches the Everyone feed on its kind alone`() {
        // Kind 30580 is Skative's own kind and carries no `t` tags, so the
        // kind is what identifies it -- asking for a hashtag as well would
        // match no claim ever published.
        val claim = claimEvent()
        assertTrue(claim.tags.none { it[0] == "t" })
        assertTrue(FeedFilters.everyone().any { it.matches(claim) })
    }

    @Test
    fun `somebody else's video does not match the Everyone feed`() {
        val cats = sign(
            UnsignedEvent(kind = 22, createdAt = 1, tags = listOf(listOf("t", "cats"), listOf("title", "Cat"))),
        )
        assertFalse(FeedFilters.everyone().any { it.matches(cats) })

        val note = sign(UnsignedEvent(kind = 1, createdAt = 1, tags = listOf(listOf("t", "skative"))))
        assertFalse(FeedFilters.everyone().any { it.matches(note) })
    }

    @Test
    fun `the Bails variant asks for both not-landed hashtags across every feed kind`() {
        assertEquals(
            listOf(
                Filter(
                    kinds = listOf(21, 22, 30580),
                    tags = mapOf("t" to listOf("bail", "fail")),
                    since = 1_757_000_000,
                    limit = 50,
                ),
            ),
            FeedFilters.bails(since = 1_757_000_000, limit = 50),
        )
    }

    @Test
    fun `a bail clip matches the Bails variant and a landed one does not`() {
        assertTrue(FeedFilters.bails().any { it.matches(videoEvent(outcome = ClaimOutcome.BAIL)) })
        assertFalse(FeedFilters.bails().any { it.matches(videoEvent(outcome = ClaimOutcome.LANDED)) })
    }

    @Test
    fun `the per-author filter does not constrain hashtags`() {
        // The Friends and own-claims feeds are unaffected by the Everyone
        // switch (decisions v0.2 s14), and a friend's claim carries no `t`.
        assertEquals(
            listOf(
                Filter(
                    kinds = listOf(21, 22, 30580),
                    authors = listOf(friend),
                    since = 1_757_000_000,
                    limit = 100,
                ),
            ),
            FeedFilters.byAuthors(listOf(friend), since = 1_757_000_000, limit = 100),
        )
    }

    @Test
    fun `the per-author filter normalises hex and drops empties`() {
        val filter = FeedFilters.byAuthors(listOf(friend.uppercase(), "", "  ")).single()
        assertEquals(listOf(friend), filter.authors)
    }

    @Test
    fun `an empty author list asks for nothing rather than for everything`() {
        // A filter with no `authors` at all would be the whole relay, which is
        // exactly the feed the caller was trying not to open.
        assertEquals(emptyList(), FeedFilters.byAuthors(emptyList()))
        assertEquals(emptyList(), FeedFilters.bailsByAuthors(emptyList()))
    }

    @Test
    fun `the per-author Bails filter narrows to bails`() {
        assertEquals(
            listOf(
                Filter(
                    kinds = listOf(21, 22, 30580),
                    authors = listOf(friend),
                    tags = mapOf("t" to listOf("bail", "fail")),
                ),
            ),
            FeedFilters.bailsByAuthors(listOf(friend)),
        )
    }

    @Test
    fun `a feed event is recognised locally, which the bail filter needs`() {
        // A relay cannot be asked for "#t bail AND #t skative" -- one `#t` key
        // ORs its values -- so the Bails feed intersects in memory.
        assertTrue(FeedFilters.isFeedEvent(videoEvent(outcome = ClaimOutcome.BAIL)))
        assertTrue(FeedFilters.isFeedEvent(claimEvent()))

        val someoneElsesBail = sign(
            UnsignedEvent(kind = 22, createdAt = 1, tags = listOf(listOf("t", "bail"), listOf("t", "climbing"))),
        )
        assertTrue(FeedFilters.bails().any { it.matches(someoneElsesBail) })
        assertFalse(FeedFilters.isFeedEvent(someoneElsesBail))
    }

    @Test
    fun `a fail matches the same chip as a bail`() {
        // §20a: one chip, two outcomes, one filter -- a relay ORs the values
        // under a single `#t` key, which is exactly the question being asked.
        assertTrue(FeedFilters.bails().any { it.matches(videoEvent(outcome = ClaimOutcome.FAIL)) })
        assertEquals(ClaimOutcome.FAIL, FeedFilters.outcomeOf(videoEvent(outcome = ClaimOutcome.FAIL)))
        assertEquals(listOf("bail", "fail"), FeedFilters.NOT_LANDED_HASHTAGS)
    }

    @Test
    fun `a bail is recognised locally`() {
        assertTrue(FeedFilters.isBail(videoEvent(outcome = ClaimOutcome.BAIL)))
        assertFalse(FeedFilters.isBail(videoEvent(outcome = ClaimOutcome.LANDED)))
    }

    @Test
    fun `the Sketchy variant asks for its own tag, not the Bails ones`() {
        // §30: its own filter row, beside "Fails & Bails" rather than inside it.
        assertEquals(
            listOf(
                Filter(
                    kinds = listOf(21, 22, 30580),
                    tags = mapOf("t" to listOf("sketchy")),
                    since = 1_757_000_000,
                    limit = 50,
                ),
            ),
            FeedFilters.sketchy(since = 1_757_000_000, limit = 50),
        )
        assertEquals(listOf("bail", "fail"), FeedFilters.NOT_LANDED_HASHTAGS)
    }

    @Test
    fun `a sketchy clip matches the Sketchy variant and not the Bails one`() {
        assertTrue(FeedFilters.sketchy().any { it.matches(videoEvent(outcome = ClaimOutcome.SKETCHY)) })
        assertFalse(FeedFilters.bails().any { it.matches(videoEvent(outcome = ClaimOutcome.SKETCHY)) })
        assertFalse(FeedFilters.sketchy().any { it.matches(videoEvent(outcome = ClaimOutcome.BAIL)) })
    }

    @Test
    fun `a sketchy is recognised locally, and is not a bail`() {
        assertTrue(FeedFilters.isSketchy(videoEvent(outcome = ClaimOutcome.SKETCHY)))
        assertFalse(FeedFilters.isBail(videoEvent(outcome = ClaimOutcome.SKETCHY)))
    }

    @Test
    fun `the per-author Sketchy filter narrows to sketchy`() {
        assertEquals(
            listOf(
                Filter(
                    kinds = listOf(21, 22, 30580),
                    authors = listOf(friend),
                    tags = mapOf("t" to listOf("sketchy")),
                ),
            ),
            FeedFilters.sketchyByAuthors(listOf(friend)),
        )
        assertEquals(emptyList(), FeedFilters.sketchyByAuthors(emptyList()))
    }
}

class FeedGateTest {

    private fun decide(
        identity: IdentityKind,
        toggle: Boolean,
        stage: SignetDependantStatus.Stage? = null,
    ) = FeedGate.decide(identity, toggle, stage)

    @Test
    fun `a local identity is governed by its own toggle`() {
        assertEquals(FeedAccess.Enabled, decide(IdentityKind.LOCAL, true))
        assertEquals(FeedAccess.DisabledByUser, decide(IdentityKind.LOCAL, false))
    }

    @Test
    fun `a stage on a non-Signet identity is not a guardian and is ignored`() {
        // Only a Signet pairing can carry a guardian. A stage cached against
        // some other identity must not gate it.
        assertEquals(
            FeedAccess.Enabled,
            decide(IdentityKind.LOCAL, true, SignetDependantStatus.Stage.FULL_CONTROL),
        )
    }

    @Test
    fun `a Signet identity with no stage is managed, never open`() {
        // §14 wants an affirmative full-autonomy before a Signet identity sees
        // the open feed. Absence of a record is not that: a guardian's relay
        // being unreachable, or their record being dropped, must not read as
        // permission the way "no guardian is known" used to.
        val absent = decide(IdentityKind.SIGNET, true)
        assertEquals(FeedAccess.ManagedBySignet(SignetDependantStatus.Stage.UNKNOWN), absent)
        assertFalse(absent.isOpen)
        assertEquals(
            FeedAccess.ManagedBySignet(SignetDependantStatus.Stage.UNKNOWN),
            decide(IdentityKind.SIGNET, false),
        )
    }

    @Test
    fun `a dependant at full autonomy is governed by its own toggle`() {
        val stage = SignetDependantStatus.Stage.FULL_AUTONOMY
        assertEquals(FeedAccess.Enabled, decide(IdentityKind.SIGNET, true, stage))
        assertEquals(FeedAccess.DisabledByUser, decide(IdentityKind.SIGNET, false, stage))
    }

    @Test
    fun `a dependant at any other stage is managed, whatever the toggle says`() {
        for (stage in listOf(
            SignetDependantStatus.Stage.FULL_CONTROL,
            SignetDependantStatus.Stage.REQUEST_APPROVE,
            SignetDependantStatus.Stage.AUTONOMOUS_ALERTS,
            SignetDependantStatus.Stage.AUTONOMOUS_LOGGING,
        )) {
            assertEquals(FeedAccess.ManagedBySignet(stage), decide(IdentityKind.SIGNET, true, stage))
            assertEquals(FeedAccess.ManagedBySignet(stage), decide(IdentityKind.SIGNET, false, stage))
        }
    }

    @Test
    fun `a stage this build cannot read is managed, not allowed`() {
        val stage = SignetDependantStatus.Stage.UNKNOWN
        assertEquals(FeedAccess.ManagedBySignet(stage), decide(IdentityKind.SIGNET, true, stage))
    }

    @Test
    fun `only Enabled actually opens the feed`() {
        assertTrue(FeedAccess.Enabled.isOpen)
        assertFalse(FeedAccess.DisabledByUser.isOpen)
        assertFalse(FeedAccess.ManagedBySignet(SignetDependantStatus.Stage.FULL_CONTROL).isOpen)
    }
}
