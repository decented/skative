package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.protocol.SpotFlagReason
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.Publisher
import dev.forgesworn.skative.social.toJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A dependant's public posts other than clips and RSVPs (§4, §21c).
 *
 * An event, a spot record and a spot flag are each a signed public statement
 * that places a named rider at a named park, and only the RSVP was gated. They
 * are refused at the tap and dropped at the send, exactly as an RSVP is.
 */
class DependantPublicPostingTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
    private val signers = loggedInSigners(identity)

    /** A relay that never answers: an ungated send fails, a gated one is a no-op. */
    private val pool = RelayPool(scope = scope, initialRelays = listOf("wss://nowhere.example"), transportFactory = { DeadTransport() })

    private fun publisher(open: Boolean): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, identity),
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("dependant-public-test"),
            publicSharing = flowOf(open),
        )
    }

    private fun events(open: Boolean) = EventsRepository(
        db = db,
        signers = signers,
        publisher = publisher(open),
        publicPublishing = flowOf(open),
    )

    private fun spots(open: Boolean) = SpotsRepository(
        db = db,
        assets = ApplicationProvider.getApplicationContext<Application>().assets,
        signers = signers,
        friends = FriendsRepository(db, identity),
        publisher = publisher(open),
        scope = scope,
        publicPublishing = flowOf(open),
    )

    private fun jam() = SpotEvent(
        address = "",
        id = "jam-1",
        authorPubkey = "",
        title = "Saturday jam",
        whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 12)),
        spotId = "osm:way:1",
        geohash = "gcpvj",
        createdAt = 0,
    )

    private fun spot() = Spot(
        id = "bank-behind-tesco",
        name = "Bank behind Tesco",
        geohash = "gcpuvz0",
        kind = "street",
        latitude = 51.5,
        longitude = -0.12,
        source = "user",
        status = "open",
    )

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `a dependant cannot announce an event and nothing is written or queued`() = runTest {
        val outcome = runCatching { events(open = false).createEvent(jam()) }

        assertTrue(outcome.isFailure)
        assertEquals(EventsRepository.GUARDIAN_CLOSED_MESSAGE, outcome.exceptionOrNull()?.message)
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test
    fun `an adult's event is queued`() = runTest {
        events(open = true).createEvent(jam())

        assertTrue(db.outboxDao().runnable().isNotEmpty())
    }

    @Test
    fun `a dependant cannot call an event off`() = runTest {
        val address = events(open = true).createEvent(jam())
        db.outboxDao().runnable().forEach { db.outboxDao().delete(it.id) }

        assertTrue(runCatching { events(open = false).cancelEvent(address) }.isFailure)
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test
    fun `an event queued before the guardian closed the gate is not sent`() = runTest {
        val address = events(open = true).createEvent(jam())
        val job = db.outboxDao().runnable().single().toJob()

        // An open gate on a dead relay fails; a closed one completes as a no-op.
        assertTrue(runCatching { publisher(open = true).run(job) {} }.isFailure)
        publisher(open = false).run(job) {}

        assertFalse(assertNotNull(db.eventDao().byAddress(address)).pending)
    }

    @Test
    fun `a dependant cannot publish a spot or flag one`() = runTest {
        assertTrue(runCatching { spots(open = false).saveEdit(spot()) }.isFailure)
        assertTrue(runCatching { spots(open = false).flag(spot().id, SpotFlagReason.entries.first(), "") }.isFailure)

        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test
    fun `a spot queued before the guardian closed the gate is not sent`() = runTest {
        spots(open = true).saveEdit(spot())
        val job = db.outboxDao().runnable().single().toJob()

        assertTrue(runCatching { publisher(open = true).run(job) {} }.isFailure)
        publisher(open = false).run(job) {}
    }

    @Test
    fun `a dependant cannot claim a spot and nothing is recorded or queued`() = runTest {
        val outcome = runCatching { spots(open = false).claimOwnership(spot().id) }

        assertEquals(EventsRepository.GUARDIAN_CLOSED_MESSAGE, outcome.exceptionOrNull()?.message)
        assertTrue(db.spotOwnerDao().forSpot(spot().id).isEmpty())
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test
    fun `an ownership claim queued before the guardian closed the gate is not sent`() = runTest {
        publisher(open = true).publishSpotOwnership(spot().id, "example.org")
        val job = db.outboxDao().runnable().single().toJob()

        assertTrue(runCatching { publisher(open = true).run(job) {} }.isFailure)
        publisher(open = false).run(job) {}
    }
}
