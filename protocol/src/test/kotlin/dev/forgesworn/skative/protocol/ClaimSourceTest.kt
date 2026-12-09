package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `source` tag (decisions v0.2 §42): a cut of a whole train names the train by hash. */
class ClaimSourceTest {

    private val train = "a".repeat(64)
    private val cut = "c".repeat(64)
    private val rider = "b".repeat(64)
    private val claim = SkativeClaim(
        id = "claim-1",
        sport = "skate",
        trick = "kickflip",
        context = "flat",
        performed = "2026-09-24",
        clipHash = cut,
        source = train,
    )

    @Test
    fun `source round-trips and stays out of the content hash`() {
        val parsed = SkativeClaim.parse(claim.toUnsigned(1))!!
        assertEquals(train, parsed.source)
        assertEquals(claim.copy(source = null).contentHash(), claim.contentHash())
    }

    @Test
    fun `a malformed source is dropped, not fatal`() {
        val tags = claim.copy(source = null).toTags() + listOf(listOf("source", "not-a-hash"))
        val parsed = SkativeClaim.parse(UnsignedEvent(kind = SkativeClaim.KIND, createdAt = 1, tags = tags, content = ""))!!
        assertNull(parsed.source)
        assertNull(parsed.sourceContentHash())
    }

    @Test
    fun `a vouch on the claim as accepted stands on the cut, on this claim's address only`() {
        val asAccepted = claim.copy(clipHash = train, source = null).contentHash()
        val vouch = Vouch(claim.address(rider), rider, asAccepted, VouchMethod.WATCHED_VIDEO)
        assertTrue(claim.acceptsVouchHash(asAccepted))
        assertTrue(vouch.standsFor(claim, rider))
        assertFalse(vouch.standsFor(claim.copy(id = "claim-2"), rider), "not lent to another claim")
        assertFalse(vouch.standsFor(claim.copy(source = null), rider), "not without the declared source")
        assertFalse(vouch.standsFor(claim.copy(performed = "2026-09-25"), rider), "an edit still orphans it")
    }
}
