package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A remote claim's `d` tag is a string a stranger chose. It reaches the feed,
 * the database and -- until this was fixed -- the name of a file in the cache
 * directory.
 */
class RemoteClaimIngestTest {

    private fun claim(id: String, address: String = "30580:${"a".repeat(64)}:$id") = RemoteClaim(
        address = address,
        authorPubkey = "a".repeat(64),
        claimId = id,
        label = null,
        trickId = "kickflip",
        sport = "skate",
        performed = null,
        caption = "",
        visibility = WireVisibility.PUBLIC,
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "b".repeat(64),
        contentKeyHex = null,
        createdAt = 1,
    )

    @Test
    fun `a claim id with path separators is not ingested`() {
        assertFalse(FeedSync.isSafeClaimId("../../../../data/data/dev.forgesworn.skative/files/x"))
        assertFalse(FeedSync.isSafeClaimId("clips/evil"))
        assertFalse(FeedSync.isSafeClaimId("..\\windows"))
        assertFalse(FeedSync.isSafeClaimId(".."))
        assertFalse(FeedSync.isSafeClaimId(""))
        assertFalse(FeedSync.isSafeClaimId("a".repeat(65)))
        assertFalse(FeedSync.isSafeClaimId("has space"))
        assertFalse(FeedSync.isSafeClaimId("dot.dot"))
    }

    @Test
    fun `an ordinary uuid claim id is ingested`() {
        assertTrue(FeedSync.isSafeClaimId("3f0b7d2e-6a11-4f2f-9d1c-0a7a2b3c4d5e"))
        assertTrue(FeedSync.isSafeClaimId("claim_1"))
        assertTrue(FeedSync.isSafeClaimId("a"))
        assertTrue(FeedSync.isSafeClaimId("a".repeat(64)))
    }

    @Test
    fun `the cache key is a digest of the address, not the id a stranger chose`() {
        val key = claim("3f0b7d2e").cacheKey
        assertEquals(64, key.length)
        assertTrue(key.all { it in "0123456789abcdef" })
    }

    @Test
    fun `two claims with the same id from different authors get different cache keys`() {
        val mine = claim("same-id", address = "30580:${"a".repeat(64)}:same-id")
        val theirs = claim("same-id", address = "30580:${"b".repeat(64)}:same-id")
        assertNotEquals(mine.cacheKey, theirs.cacheKey)
    }

    @Test
    fun `the cache key is stable for the same address`() {
        assertEquals(claim("x").cacheKey, claim("x").cacheKey)
    }

    // ---- how many vouches one claim may leave on the phone (§14) ---------

    private val me = "c".repeat(64)

    private fun vouchStamps(count: Int, from: Int = 0, pubkey: String = "d".repeat(64)) =
        (from until from + count).map {
            FeedRetention.VouchStamp(id = "vouch-$it", createdAt = it.toLong(), voucherPubkey = pubkey)
        }

    /**
     * A relay is not obliged to honour a filter's `limit` for live events, and
     * anybody may sign a vouch naming anybody's claim address -- so one
     * hostile or broken relay in the pool could grow this table on a rider's
     * phone without bound. `public_feed` was bounded in review round 2 for
     * exactly this reason; `vouches` was missed.
     */
    @Test
    fun `five hundred vouches for one claim leave at most the cap, newest kept`() {
        val doomed = FeedRetention.overflowingVouches(vouchStamps(500), keepPubkey = me)

        assertEquals(500 - FeedRetention.MAX_VOUCHES_PER_CLAIM, doomed.size)
        val kept = (0 until 500).map { "vouch-$it" }.toSet() - doomed.toSet()
        assertTrue(kept.contains("vouch-499"), "the newest vouch is kept")
        assertFalse(kept.contains("vouch-0"), "and the oldest is the one that goes")
    }

    /** A claim really does have a handful of vouches, and nothing is dropped. */
    @Test
    fun `a claim inside the cap loses nothing`() {
        assertTrue(FeedRetention.overflowingVouches(vouchStamps(12), keepPubkey = me).isEmpty())
    }

    /**
     * The rider's own vouch is the one row on the device that this device
     * wrote. Evicting it would make the app forget it had vouched at all and
     * offer the button again.
     */
    @Test
    fun `the rider's own vouch is never evicted`() {
        val mine = FeedRetention.VouchStamp(id = "mine", createdAt = -1, voucherPubkey = me.uppercase())
        val doomed = FeedRetention.overflowingVouches(vouchStamps(500) + mine, keepPubkey = me)

        assertFalse(doomed.contains("mine"), "the oldest by far, and still kept")
    }
}
