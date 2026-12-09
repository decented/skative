package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.RsvpAnswer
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
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.RsvpStatus
import dev.forgesworn.skative.protocol.SkativeRsvp
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.Publisher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A dependant's answer to an event (decisions-v0.2 §21c).
 *
 * §21c is one flat sentence -- "a child's RSVP is never published" -- and it
 * was not implemented at all: every answer went into the outbox and out to the
 * relays, which is a signed public statement that a named child intends to be
 * at a named park at a named time. That is the single worst thing in the app
 * to put on a relay.
 *
 * What it is not is a refusal. The row is written either way: their diary is
 * theirs, the Events screen shows what they answered, and the screen tells
 * them plainly that it stays on the phone.
 */
class DependantRsvpTest : RoomTest() {

    private val address = "31922:${"a".repeat(64)}:unit23:womens:2026-09-13"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** One identity for the whole test: the rider whose answer this is. */
    private val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
    private val signers = loggedInSigners(identity)
    private val me get() = signers.requirePubkey().lowercase()

    private fun repository(mayPublish: Flow<Boolean>): EventsRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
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
                cacheDir = context.cacheDir.resolve("dependant-rsvp-test"),
            ),
            rsvpPublishing = mayPublish,
        )
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `a rider whose answers may go out has one queued`() = runTest {
        val events = repository(flowOf(true))

        assertEquals(RsvpOutcome.QUEUED, events.rsvp(address, RsvpAnswer.GOING))

        assertTrue(db.outboxDao().runnable().isNotEmpty(), "the answer is on its way to the relays")
        assertTrue(assertNotNull(db.rsvpDao().mine(address, me)).pending)
    }

    @Test
    fun `a dependant's answer is kept and nothing is queued`() = runTest {
        val events = repository(flowOf(false))

        assertEquals(RsvpOutcome.KEPT_ON_THIS_PHONE, events.rsvp(address, RsvpAnswer.GOING))

        val row = assertNotNull(db.rsvpDao().mine(address, me), "the answer is still theirs to have made")
        assertEquals(RsvpAnswer.GOING.tagValue, row.status)
        // Nothing is "pending": pending means on its way out, and this is not
        // going anywhere.
        assertTrue(!row.pending)
        assertTrue(db.outboxDao().runnable().isEmpty(), "§21c: a child's RSVP is never published")
    }

    @Test
    fun `changing a dependant's answer still publishes nothing`() = runTest {
        val events = repository(flowOf(false))

        events.rsvp(address, RsvpAnswer.GOING)
        assertEquals(RsvpOutcome.KEPT_ON_THIS_PHONE, events.rsvp(address, RsvpAnswer.NOT_GOING))

        assertEquals(RsvpAnswer.NOT_GOING.tagValue, assertNotNull(db.rsvpDao().mine(address, me)).status)
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    /**
     * H7: a withdrawn answer used to leave nothing behind, so a relay that
     * had not had the deletion handed the old answer straight back.
     */
    @Test
    fun `a withdrawn answer does not come back from a stale relay`() = runTest {
        val events = repository(flowOf(true))
        val answeredAt = System.currentTimeMillis() / 1000 - 60
        val unsigned = SkativeRsvp(eventAddress = address, status = RsvpStatus.ACCEPTED).toUnsigned(createdAt = answeredAt)
        val old = NostrEvent(
            kind = unsigned.kind,
            createdAt = unsigned.createdAt,
            tags = unsigned.tags,
            content = unsigned.content,
            pubkey = me,
            id = "e".repeat(64),
            sig = "f".repeat(128),
        )
        events.ingestRsvp(old)
        assertNotNull(db.rsvpDao().mine(address, me))

        events.withdrawRsvp(address)
        events.ingestRsvp(old)

        assertNull(db.rsvpDao().mine(address, me), "the rider took the answer back")

        // Answering again is their own word, and stands.
        events.rsvp(address, RsvpAnswer.GOING)
        assertNotNull(db.rsvpDao().mine(address, me))
    }
}
