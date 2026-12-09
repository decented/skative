package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.CoachedBy
import dev.forgesworn.skative.protocol.NipVa
import dev.forgesworn.skative.protocol.NostrEvent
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A "coached me" revocation, in the order the relays send it (§21d).
 *
 * Kind 31000 is addressable, and `ingest` used to delete the slot whatever the
 * revocation's own `created_at` said. A relay replaying an old "I take that
 * back" after a rider had re-issued the attestation quietly erased the fresh
 * one, exactly the bug `EventsRepository.ingestCancellation` was already fixed
 * for (`EventCancellationIngestTest`) -- the same guard belongs here.
 */
class CoachAttestationRevocationTest : RoomTest() {

    private val rider = "b".repeat(64)
    private val coach = "c".repeat(64)
    private val spot = "osm:way:1"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun repository(): CoachesRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = loggedInSigners(identity)
        val pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() })
        val friends = FriendsRepository(db, identity)
        val publisher = Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = friends,
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("coach-revocation-test"),
        )
        return CoachesRepository(
            db = db,
            publisher = publisher,
            signers = signers,
            spots = SpotsRepository(
                db = db,
                assets = context.assets,
                signers = signers,
                friends = friends,
                publisher = publisher,
            ),
        )
    }

    /** A rider's "coached me" statement, as it comes off a relay. */
    private fun statement(at: Long, revoked: Boolean): NostrEvent {
        val record = CoachedBy(coachPubkey = coach, spotId = spot, revoked = revoked)
        val unsigned = record.toUnsigned(createdAt = at)
        return NostrEvent(
            kind = NipVa.KIND,
            createdAt = unsigned.createdAt,
            tags = unsigned.tags,
            content = unsigned.content,
            pubkey = rider,
            id = "e".repeat(64),
            sig = "f".repeat(128),
        )
    }

    private suspend fun stored() = db.coachAttestationDao().all()
        .firstOrNull { it.slot == CoachesRepository.slotOf(rider, "dev.skative:coached-by", coach, spot) }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `a stale revocation does not delete a newer re-issued attestation`() = runTest {
        val coaches = repository()
        coaches.ingest(statement(at = 1_788_000_000, revoked = false))

        // An old "I take that back", replayed by a relay that had been
        // holding it. Older than the re-issue, so it says nothing about now.
        coaches.ingest(statement(at = 1_787_000_000, revoked = true))

        assertNotNull(stored(), "the attestation was deleted by a stale revocation")
    }

    @Test
    fun `a revocation newer than the attestation still revokes it`() = runTest {
        val coaches = repository()
        coaches.ingest(statement(at = 1_788_000_000, revoked = false))

        coaches.ingest(statement(at = 1_788_500_000, revoked = true))

        assertNull(stored(), "the rider took it back and the row should be gone")
    }

    @Test
    fun `an older attestation replayed after the revocation does not bring it back`() = runTest {
        val coaches = repository()
        coaches.ingest(statement(at = 1_788_000_000, revoked = false))
        coaches.ingest(statement(at = 1_788_500_000, revoked = true))

        // A relay that missed the revocation hands the original back.
        coaches.ingest(statement(at = 1_788_000_000, revoked = false))

        assertNull(stored(), "a revoked attestation came back from a stale relay")
    }

    @Test
    fun `a revocation that arrives first still stops the older attestation`() = runTest {
        val coaches = repository()
        coaches.ingest(statement(at = 1_788_500_000, revoked = true))
        coaches.ingest(statement(at = 1_788_000_000, revoked = false))

        assertNull(stored())

        // A genuine re-issue, newer than the revocation, stands.
        coaches.ingest(statement(at = 1_789_000_000, revoked = false))
        assertNotNull(stored())
    }
}
