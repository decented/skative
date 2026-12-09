package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaimRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A brand page's "clips tagged with this brand", for a friend's clip (§17).
 *
 * `remote_claims.brandIds` says of itself that it is denormalised out of
 * `eventJson`, and nothing wrote it: every mirrored claim took the empty
 * default, so `observeTaggedWithBrand`'s `',' || brandIds || ','` could never
 * match and the friends half of the brand page was permanently empty. It did
 * not look like a bug, because the open feed's half of the same list filled
 * up as usual -- it looked like no friend had ever tagged the brand.
 */
class BrandTaggedClaimsTest : RoomTest() {

    private val friend = "b".repeat(64)

    private fun row(id: String, brands: List<String>) = RemoteClaimRow.of(
        claim = SkativeClaim(
            id = id,
            sport = "skate",
            trick = "kickflip",
            context = "ledge",
            visibility = WireVisibility.FRIENDS,
            brandIds = brands,
        ),
        author = friend,
        eventId = "e".repeat(64),
        eventJson = "{}",
        createdAt = 1,
        contentKeyHex = null,
        chunkSize = null,
        receivedAt = 2,
    )

    @Test
    fun `a friend's claim tagged with a brand comes back from observeTaggedWithBrand`() = runTest {
        db.remoteClaimDao().upsert(row("claim-1", listOf("isle", "lovenskate")))

        val tagged = db.remoteClaimDao().observeTaggedWithBrand("isle").first()

        assertEquals(listOf("claim-1"), tagged.map { it.claimId })
        assertEquals("isle,lovenskate", tagged.single().brandIds)
    }

    @Test
    fun `one brand's page does not show another brand's clips`() = runTest {
        db.remoteClaimDao().upsert(row("claim-1", listOf("isle")))

        assertTrue(db.remoteClaimDao().observeTaggedWithBrand("isle-supply").first().isEmpty())
        assertTrue(db.remoteClaimDao().observeTaggedWithBrand("sle").first().isEmpty())
    }

    @Test
    fun `a claim that tagged nothing is on no brand's page`() = runTest {
        db.remoteClaimDao().upsert(row("claim-1", emptyList()))

        assertTrue(db.remoteClaimDao().observeTaggedWithBrand("isle").first().isEmpty())
    }
}
