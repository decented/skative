package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.data.SponsorshipRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What §17 keeps on disk, and how much of it (§17).
 *
 * Two claims, both about a table a relay fills. The **cap** must actually be
 * reached: the delete is chunked, because SQLite binds one host variable per
 * element of an `IN` list, and a loop that dropped only its first chunk would
 * leave the table however large the flood made it while looking like it had
 * pruned. The **resolve** must still say the same thing now that the two
 * whole-table reads it needs are made once for a batch of riders instead of
 * once per rider.
 */
class SponsorshipStoreTest : RoomTest() {

    private val sponsorships: SponsorshipRepository get() = SponsorshipRepository(db) { NOW }

    @Test
    fun `pruning past the cap clears more than one chunk of it`() = runTest {
        repeat(1_000) { db.sponsorAttestationDao().upsert(attestation(it)) }

        sponsorships.pruneAttestations(keep = 10)

        assertEquals(
            10,
            db.sponsorAttestationDao().all().size,
            "a delete that stopped after its first chunk would leave hundreds behind",
        )
    }

    @Test
    fun `the newest attestations are the ones that survive the cap`() = runTest {
        repeat(20) { db.sponsorAttestationDao().upsert(attestation(it)) }

        sponsorships.pruneAttestations(keep = 3)

        val slots = db.sponsorAttestationDao().all().map { it.slot }.toSet()
        assertEquals(setOf(slot(19), slot(18), slot(17)), slots)
    }

    @Test
    fun `a rider named by their brand's own file still resolves to a row`() = runTest {
        db.brandWellKnownDao().upsert(
            BrandWellKnownEntity(
                brandId = BRAND,
                fetchedAt = NOW,
                json = """{"sponsored":[{"pubkey":"$RIDER","level":"am"}]}""",
            ),
        )

        sponsorships.resolve(RIDER)

        val rows = db.sponsorshipDao().all()
        assertEquals(listOf(BRAND), rows.map { it.brandId })
        assertEquals(listOf(RIDER), rows.map { it.riderPubkey })
    }

    @Test
    fun `resolving everybody at once gives every one of them their rows`() = runTest {
        val others = List(3) { it.toString(16).padStart(64, 'b') }
        db.brandWellKnownDao().upsert(
            BrandWellKnownEntity(
                brandId = BRAND,
                fetchedAt = NOW,
                json = """{"sponsored":[${others.joinToString(",") { """{"pubkey":"$it"}""" }}]}""",
            ),
        )
        // A row apiece, so `resolveAll` has a reason to name them: it re-runs
        // the rule for everybody this device already holds a row about.
        others.forEach { sponsorships.resolve(it) }

        sponsorships.resolveAll()

        assertEquals(others.toSet(), db.sponsorshipDao().all().map { it.riderPubkey }.toSet())
    }

    private fun slot(n: Int) = "issuer|$BRAND|${n.toString(16).padStart(64, '0')}"

    private fun attestation(n: Int) = SponsorAttestationEntity(
        slot = slot(n),
        eventId = null,
        issuerPubkey = "e".repeat(64),
        riderPubkey = n.toString(16).padStart(64, '0'),
        brandId = BRAND,
        // Ascending, so "the newest kept" is a statement with an answer.
        createdAt = 1_700_000_000L + n,
        tagsJson = "[]",
    )

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val BRAND = "brand:isle"
        val RIDER = "a".repeat(64)
    }
}
