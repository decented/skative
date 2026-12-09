package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.EventEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.SpotOwnerEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.EventCancellation
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeKinds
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [EventsRepository.uncancelEvent] (decisions-v0.2 §35 review): the
 * organiser's missing other half of `cancelEvent`. Two paths in, same as
 * cancelling, run in reverse; a rider with no standing cancellation to their
 * name is refused, same as §18i.3 refuses cancelling somebody else's event.
 */
class EventUncancelTest : RoomTest() {

    private val stranger = "c".repeat(64)
    private val spotId = "osm:way:123456"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class Fixture(val events: EventsRepository, val me: String)

    private fun fixture(): Fixture {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = loggedInSigners(identity)
        val me = signers.requirePubkey().lowercase()
        val pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() })
        val events = EventsRepository(
            db = db,
            signers = signers,
            publisher = Publisher(
                db = db,
                scrapbook = ScrapbookRepository(db),
                friends = FriendsRepository(db, identity),
                signers = signers,
                pool = pool,
                blossom = BlossomClient(),
                media = MediaStorage(context),
                settings = NetworkSettings(context),
                cacheDir = context.cacheDir.resolve("uncancel-test"),
            ),
        )
        return Fixture(events, me)
    }

    private suspend fun seedEvent(address: String, author: String, spot: String? = spotId) {
        db.eventDao().upsert(
            EventEntity(
                address = address,
                eventId = null,
                eventJson = "{}",
                authorPubkey = author,
                identifier = "demo-jam",
                kind = SkativeKinds.EVENT_DATE,
                title = "Demo jam",
                startText = "2026-09-20",
                spotId = spot,
                startsAt = 1_789_000_000,
                createdAt = 1_788_000_000,
                receivedAt = 1_788_000_000,
            ),
        )
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `the host's own cancellation is cleared, and the event stops being cancelled`() = runTest {
        val fixture = fixture()
        val address = "31922:${fixture.me}:demo-jam"
        seedEvent(address, author = fixture.me)
        fixture.events.cancelEvent(address, "the coach is off sick")
        assertEquals("cancelled", db.eventDao().byAddress(address)?.status)

        fixture.events.uncancelEvent(address)

        val row = db.eventDao().byAddress(address)
        assertNull(row?.status, "the host's status tag should be cleared")
        assertNull(row?.cancelReason)
    }

    @Test
    fun `a verified owner's attestation is revoked and the row is removed`() = runTest {
        val fixture = fixture()
        val host = "d".repeat(64)
        val address = "31922:$host:demo-jam"
        seedEvent(address, author = host)
        db.spotOwnerDao().upsert(
            SpotOwnerEntity(spotId = spotId, pubkey = fixture.me, method = "verifier", verifiedAt = 1_788_000_000),
        )
        fixture.events.cancelEvent(address, "the park has flooded")
        assertEquals(fixture.me, db.eventCancellationDao().byAttester(address, fixture.me)?.attesterPubkey)

        fixture.events.uncancelEvent(address)

        assertNull(db.eventCancellationDao().byAttester(address, fixture.me), "the owner's own attestation should be gone")
    }

    @Test
    fun `a relay's stale copy of the withdrawn attestation does not cancel the event again`() = runTest {
        val fixture = fixture()
        val host = "d".repeat(64)
        val address = "31922:$host:demo-jam"
        seedEvent(address, author = host)
        db.spotOwnerDao().upsert(
            SpotOwnerEntity(spotId = spotId, pubkey = fixture.me, method = "verifier", verifiedAt = 1_788_000_000),
        )
        fixture.events.cancelEvent(address, "the park has flooded")
        val cancelledAt = assertNotNull(db.eventCancellationDao().byAttester(address, fixture.me)).createdAt

        fixture.events.uncancelEvent(address)
        // A relay that never had the revocation replays the cancellation.
        val unsigned = EventCancellation(eventAddress = address, reason = "the park has flooded", revoked = false)
            .toUnsigned(createdAt = cancelledAt)
        fixture.events.ingestCancellation(
            NostrEvent(
                kind = unsigned.kind,
                createdAt = unsigned.createdAt,
                tags = unsigned.tags,
                content = unsigned.content,
                pubkey = fixture.me,
                id = "e".repeat(64),
                sig = "f".repeat(128),
            ),
        )

        assertNull(db.eventCancellationDao().byAttester(address, fixture.me), "the withdrawn cancellation came back")
    }

    @Test
    fun `a rider with no standing cancellation of their own is refused`() = runTest {
        val fixture = fixture()
        val host = "d".repeat(64)
        val address = "31922:$host:demo-jam"
        seedEvent(address, author = host)
        // Somebody else (a co-owner) cancelled it; this rider is also a
        // verified owner (so mayCancel is true) but undid nothing of their
        // own, and §18i.3's "not somebody else's word to take back" holds.
        db.spotOwnerDao().upsert(
            SpotOwnerEntity(spotId = spotId, pubkey = fixture.me, method = "verifier", verifiedAt = 1_788_000_000),
        )
        db.spotOwnerDao().upsert(
            SpotOwnerEntity(spotId = spotId, pubkey = stranger, method = "verifier", verifiedAt = 1_788_000_000),
        )
        db.eventCancellationDao().upsert(
            dev.forgesworn.skative.data.db.EventCancellationEntity(
                eventAddress = address,
                attesterPubkey = stranger,
                reason = "flooded",
                createdAt = 1_788_500_000,
            ),
        )

        assertFailsWith<IllegalStateException> { fixture.events.uncancelEvent(address) }
    }

    @Test
    fun `a rider who is neither the host nor a verified owner is refused outright`() = runTest {
        val fixture = fixture()
        val host = "d".repeat(64)
        val address = "31922:$host:demo-jam"
        seedEvent(address, author = host)

        assertFailsWith<IllegalStateException> { fixture.events.uncancelEvent(address) }
    }
}
