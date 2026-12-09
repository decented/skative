package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.SpotEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.NipVa
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.OwnershipClaim
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.Publisher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An ownership revocation, in the order the relays send it (§12).
 *
 * Kind 31000 is addressable and NIP-VA revokes by replacement, so a claim and
 * its revocation are two versions of one record and the newest wins in
 * whichever direction it points. `revokeOwnership` compared nothing at all --
 * the third instance of a rule review round 5 fixed twice, for coach
 * attestations and for event cancellations, and the one that was missed.
 *
 * An owner who gave a park up in January and re-verified in March lost it
 * again the next time any relay replayed the January event: a subscription
 * re-open or a pull-to-refresh would do it. With the ownership went their
 * record's place in the merge, the trust their venue lends coach attestations,
 * and their §18i cancellations.
 */
class SpotOwnershipRevocationTest : RoomTest() {

    private val owner = "d".repeat(64)
    private val spotId = "osm:way:4242"

    private val january = 1_767_000_000L
    private val march = 1_772_000_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun repository(): SpotsRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = loggedInSigners(identity)
        val pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() })
        val friends = FriendsRepository(db, identity)
        return SpotsRepository(
            db = db,
            assets = context.assets,
            signers = signers,
            friends = friends,
            publisher = Publisher(
                db = db,
                scrapbook = ScrapbookRepository(db),
                friends = friends,
                signers = signers,
                pool = pool,
                blossom = BlossomClient(),
                media = MediaStorage(context),
                settings = NetworkSettings(context),
                cacheDir = context.cacheDir.resolve("ownership-revocation-test"),
            ),
        )
    }

    /** "I give this one up", as it comes off a relay. */
    private fun revocation(at: Long): NostrEvent {
        val tags = listOf(
            listOf("d", "${OwnershipClaim.TYPE}:$spotId"),
            listOf("type", OwnershipClaim.TYPE),
            listOf("spot", spotId),
            listOf("status", NipVa.STATUS_REVOKED),
            listOf("L", NipVa.LABEL_NAMESPACE),
            listOf("l", OwnershipClaim.TYPE, NipVa.LABEL_NAMESPACE),
            listOf("client", SkativeClaim.CLIENT),
        )
        return NostrEvent(
            kind = NipVa.KIND,
            createdAt = at,
            tags = tags,
            content = "",
            pubkey = owner,
            id = "e".repeat(64),
            sig = "f".repeat(128),
        )
    }

    private suspend fun seedSpot() {
        db.spotDao().upsert(
            SpotEntity(
                id = spotId,
                name = "Rampworx",
                geohash = "gcw2j",
                precision = 5,
                latitude = 53.45,
                longitude = -2.98,
                website = "https://rampworx.co.uk",
            ),
        )
    }

    private suspend fun owners() = db.spotOwnerDao().forSpot(spotId).map { it.pubkey }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `a replayed old revocation does not unseat a newer verified owner`() = runTest {
        val spots = repository()
        seedSpot()
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = january)

        // January: they give it up. That one is newer than the claim, so it
        // stands, exactly as it always did.
        spots.ingestOwnership(revocation(at = january + 1))
        assertEquals(emptyList(), owners(), "an owner may still give up their park")

        // March: they re-verify.
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = march)
        // ...and a relay re-delivers January's revocation.
        spots.ingestOwnership(revocation(at = january + 1))

        assertEquals(
            listOf(owner),
            owners(),
            "a revocation older than the claim it answers says nothing about now",
        )
    }

    @Test
    fun `a revocation newer than the claim still takes the owner off`() = runTest {
        val spots = repository()
        seedSpot()
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = january)

        spots.ingestOwnership(revocation(at = march))

        assertTrue(owners().isEmpty())
    }

    /**
     * A row written before the column existed reads as "we do not know when
     * they claimed it", which lets any revocation through -- exactly what the
     * code did then, and the only honest answer for a row with no answer.
     */
    @Test
    fun `an owner from before the column was added can still be revoked`() = runTest {
        val spots = repository()
        seedSpot()
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = 0)

        spots.ingestOwnership(revocation(at = january))

        assertTrue(owners().isEmpty())
    }

    @Test
    fun `the claim a revocation answered cannot seat the owner again`() = runTest {
        val spots = repository()
        seedSpot()
        val claimId = "a".repeat(64)
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = january, eventId = claimId)
        spots.ingestOwnership(revocation(at = march))
        assertTrue(owners().isEmpty())

        // A relay that missed the revocation re-delivers January's claim.
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = january, eventId = claimId)

        assertTrue(owners().isEmpty(), "a stale claim undid the owner giving the park up")

        // A fresh claim after the revocation does count.
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = march + 1)
        assertEquals(listOf(owner), owners())
    }

    @Test
    fun `an older claim does not overwrite the newer one held`() = runTest {
        val spots = repository()
        seedSpot()
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = march)
        spots.recordOwner(spotId, owner, OwnershipClaim.METHOD_DOMAIN, "rampworx.co.uk", claimedAt = january)

        assertEquals(march, db.spotOwnerDao().owner(spotId, owner)?.claimedAt)
    }
}
