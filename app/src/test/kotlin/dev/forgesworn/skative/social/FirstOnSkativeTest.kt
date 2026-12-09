package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Who landed each trick first at a spot (decisions-v0.2 §25e), as a pure
 * function over the claims the app already holds -- own and remote Public,
 * both already scoped by the caller to one spot's exact id. Pure so the
 * ordering rule can be checked without a database or a spot, the same reason
 * [FriendsAtSpotTest] is.
 */
class FirstOnSkativeTest {

    /** The viewer's own pubkey, distinct from every test's remote author default. */
    private val me = "m".repeat(64)

    private fun own(
        id: String = "own-1",
        trickId: String = "kickflip",
        sport: Sport = Sport.SKATE,
        label: String = trickId,
        performedAt: Long,
        claimedAt: Long = performedAt,
        outcome: Outcome = Outcome.LANDED,
    ) = Claim(
        id = id,
        sport = sport,
        trickId = trickId,
        contextId = "street",
        label = label,
        clipId = "clip-$id",
        sessionId = "session-$id",
        performedAt = performedAt,
        claimedAt = claimedAt,
        outcome = outcome,
    )

    private fun remote(
        address: String = "remote-1",
        authorPubkey: String = "a".repeat(64),
        trickId: String = "kickflip",
        sport: String = "skate",
        label: String = trickId,
        performed: String? = "2026-09-06",
        createdAt: Long,
        visibility: WireVisibility = WireVisibility.PUBLIC,
        outcome: ClaimOutcome = ClaimOutcome.LANDED,
    ) = RemoteClaim(
        address = address,
        authorPubkey = authorPubkey,
        claimId = address,
        label = label,
        trickId = trickId,
        sport = sport,
        performed = performed,
        caption = "",
        visibility = visibility,
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "h".repeat(64),
        contentKeyHex = null,
        outcome = outcome,
        createdAt = createdAt,
    )

    @Test
    fun `the earliest landed claim per trick id wins`() {
        val earlier = own(id = "own-early", performedAt = SessionGrouperDay.of("2026-09-01"))
        val later = own(id = "own-late", trickId = "kickflip", performedAt = SessionGrouperDay.of("2026-09-10"))

        val result = FirstOnSkative.choose(ownClaims = listOf(later, earlier), remoteClaims = emptyList(), me = me)

        assertEquals(1, result.size)
        assertEquals("own-early", result.single().ownClaimId)
    }

    @Test
    fun `same performed day ties are broken by claim created time`() {
        val day = SessionGrouperDay.of("2026-09-06")
        val createdFirst = own(id = "own-first", performedAt = day, claimedAt = 1_000L)
        val createdSecond = own(id = "own-second", performedAt = day, claimedAt = 2_000L)

        val result = FirstOnSkative.choose(ownClaims = listOf(createdSecond, createdFirst), remoteClaims = emptyList(), me = me)

        assertEquals("own-first", result.single().ownClaimId)
    }

    @Test
    fun `own claim beats a later remote Public claim`() {
        val mine = own(performedAt = SessionGrouperDay.of("2026-09-01"))
        val theirs = remote(performed = "2026-09-10", createdAt = 2_000_000L)

        val result = FirstOnSkative.choose(ownClaims = listOf(mine), remoteClaims = listOf(theirs), me = me)

        val entry = result.single()
        assertEquals(mine.id, entry.ownClaimId)
        assertNull(entry.riderPubkey)
    }

    @Test
    fun `a remote Public claim beats a later own claim`() {
        val mine = own(performedAt = SessionGrouperDay.of("2026-09-10"))
        val theirs = remote(performed = "2026-09-01", createdAt = 1_000L, authorPubkey = "b".repeat(64))

        val result = FirstOnSkative.choose(ownClaims = listOf(mine), remoteClaims = listOf(theirs), me = me)

        val entry = result.single()
        assertNull(entry.ownClaimId)
        assertEquals("b".repeat(64), entry.riderPubkey)
    }

    @Test
    fun `bails, fails and sketchies never count, own or remote`() {
        val bail = own(id = "own-bail", performedAt = SessionGrouperDay.of("2026-09-01"), outcome = Outcome.BAIL)
        val fail = remote(address = "r-fail", performed = "2026-09-01", createdAt = 1L, outcome = ClaimOutcome.FAIL)
        val sketchy = remote(
            address = "r-sketchy",
            trickId = "boardslide",
            performed = "2026-09-01",
            createdAt = 1L,
            outcome = ClaimOutcome.SKETCHY,
        )
        val landed = own(id = "own-landed", trickId = "boardslide", performedAt = SessionGrouperDay.of("2026-09-05"))

        val result = FirstOnSkative.choose(ownClaims = listOf(bail, landed), remoteClaims = listOf(fail, sketchy), me = me)

        assertEquals(1, result.size)
        assertEquals("boardslide", result.single().trickId)
        assertEquals("own-landed", result.single().ownClaimId)
    }

    @Test
    fun `a Friends-tier remote claim does not count -- only Public does`() {
        val friendsOnly = remote(performed = "2026-09-01", createdAt = 1L, visibility = WireVisibility.FRIENDS)
        val laterOwn = own(performedAt = SessionGrouperDay.of("2026-09-10"))

        val result = FirstOnSkative.choose(ownClaims = listOf(laterOwn), remoteClaims = listOf(friendsOnly), me = me)

        assertEquals("own-1", result.single().ownClaimId)
    }

    @Test
    fun `trick ids are compared within a sport, never across them`() {
        val skateOllie = own(id = "skate-ollie", sport = Sport.SKATE, trickId = "ollie", performedAt = SessionGrouperDay.of("2026-09-10"))
        val scooterOllie = remote(
            address = "scooter-ollie",
            sport = "scooter",
            trickId = "ollie",
            performed = "2026-09-01",
            createdAt = 1L,
        )

        val result = FirstOnSkative.choose(ownClaims = listOf(skateOllie), remoteClaims = listOf(scooterOllie), me = me)

        assertEquals(listOf("scooter", "skate"), result.map { it.sportId })
        assertTrue(result.any { it.ownClaimId == "skate-ollie" })
        assertTrue(result.any { it.riderPubkey != null })
    }

    @Test
    fun `an own claim beats its own remote mirror -- a self-mirror is not a second rider`() {
        // RemoteClaimDao.observeAtSpot's allow-list is "me or a friend", so a
        // rider's own Public claim can echo back into remoteClaims as if a
        // stranger had made it -- with an *earlier* created time than the
        // local row, since it round-tripped through a relay. Without the
        // [me] guard this would win as a remote claim and render "by
        // <shortkey>" instead of "you".
        val mine = own(id = "own-mirrored", performedAt = SessionGrouperDay.of("2026-09-01"), claimedAt = 5_000L)
        val mirror = remote(
            address = "mirror-of-own",
            authorPubkey = me,
            performed = "2026-09-01",
            createdAt = 1L,
        )

        val result = FirstOnSkative.choose(ownClaims = listOf(mine), remoteClaims = listOf(mirror), me = me)

        val entry = result.single()
        assertEquals("own-mirrored", entry.ownClaimId)
        assertNull(entry.riderPubkey)
    }

    @Test
    fun `there is no geohash logic here -- only what the caller included counts`() {
        // FirstOnSkative reads no geohash at all: exactness is the caller's
        // job (observeAtSpot's exact match, never FriendsAtSpot's 5 km
        // fallback). Two remote claims with nothing in common but both being
        // handed in are treated identically.
        val one = remote(address = "one", authorPubkey = "c".repeat(64), performed = "2026-09-01", createdAt = 1L)
        val two = remote(address = "two", authorPubkey = "d".repeat(64), performed = "2026-09-02", createdAt = 2L)

        val result = FirstOnSkative.choose(ownClaims = emptyList(), remoteClaims = listOf(one, two), me = me)

        assertEquals(1, result.size)
        assertEquals("c".repeat(64), result.single().riderPubkey)
    }
}

/** A day, as the millis [FirstOnSkative] would read off an own claim's `performedAt`. */
private object SessionGrouperDay {
    fun of(isoDate: String): Long =
        java.time.LocalDate.parse(isoDate).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
}
