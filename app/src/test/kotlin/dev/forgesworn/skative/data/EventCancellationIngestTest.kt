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
import dev.forgesworn.skative.protocol.EventCancellation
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
 * A cancellation and its taking-back, in the order the relays send them
 * (§18i.2).
 *
 * A kind 31000 is addressable: one slot per attester per event, and only a
 * newer copy of that slot is news. The `status` = `revoked` path did not obey
 * that -- it deleted the row whatever its own `created_at` said -- so a relay
 * replaying last week's "it is back on" *after* this morning's "it is off"
 * quietly removed the cancellation, and the app told riders to turn up to a
 * session the park had just called off.
 */
class EventCancellationIngestTest : RoomTest() {

    private val park = "b".repeat(64)
    private val address = "31922:${"a".repeat(64)}:unit23:womens:2026-09-13"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun repository(): EventsRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = loggedInSigners(identity)
        val pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() })
        return EventsRepository(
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
                cacheDir = context.cacheDir.resolve("cancellation-test"),
            ),
        )
    }

    /** A park's kind 31000 about somebody else's listing, as it comes off a relay. */
    private fun statement(at: Long, revoked: Boolean, reason: String? = null): NostrEvent {
        val record = EventCancellation(eventAddress = address, reason = reason, revoked = revoked)
        val unsigned = record.toUnsigned(createdAt = at)
        return NostrEvent(
            kind = unsigned.kind,
            createdAt = unsigned.createdAt,
            tags = unsigned.tags,
            content = unsigned.content,
            pubkey = park,
            id = "e".repeat(64),
            sig = "f".repeat(128),
        )
    }

    private suspend fun stored() = db.eventCancellationDao().byAttester(address, park)

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `a stale revocation does not delete a newer cancellation`() = runTest {
        val events = repository()
        events.ingestCancellation(statement(at = 1_788_000_000, revoked = false, reason = "the park has flooded"))

        // Last week's "it is back on", replayed by a relay that had been
        // holding it. Older than the flood, so it says nothing about today.
        events.ingestCancellation(statement(at = 1_787_000_000, revoked = true))

        val row = assertNotNull(stored(), "the cancellation was deleted by an older revocation")
        assertEquals("the park has flooded", row.reason)
    }

    @Test
    fun `a revocation newer than the cancellation still takes it back`() = runTest {
        val events = repository()
        events.ingestCancellation(statement(at = 1_788_000_000, revoked = false, reason = "the park has flooded"))

        events.ingestCancellation(statement(at = 1_788_500_000, revoked = true))

        assertNull(stored(), "the park put the session back on and the row should be gone")
    }

    @Test
    fun `a stale cancellation does not overwrite a newer one`() = runTest {
        val events = repository()
        events.ingestCancellation(statement(at = 1_788_000_000, revoked = false, reason = "the park has flooded"))

        events.ingestCancellation(statement(at = 1_787_000_000, revoked = false, reason = "coach off sick"))

        assertEquals("the park has flooded", assertNotNull(stored()).reason)
    }

    @Test
    fun `the cancellation a revocation answered does not come back from a stale relay`() = runTest {
        val events = repository()
        events.ingestCancellation(statement(at = 1_788_000_000, revoked = false, reason = "the park has flooded"))
        events.ingestCancellation(statement(at = 1_788_500_000, revoked = true))

        events.ingestCancellation(statement(at = 1_788_000_000, revoked = false, reason = "the park has flooded"))

        assertNull(stored(), "the park put it back on, and an old copy called it off again")
    }
}
