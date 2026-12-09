package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SpotRecordEntity
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.Publisher
import dev.forgesworn.skative.social.SpotWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Withdrawing the rider's own record of a spot (decisions-v0.2 §12).
 *
 * Withdrawing used to revert the `spots` row and leave the `spot_records` row
 * alone until a relay accepted the kind 5 -- which is a car park away, or
 * never. In between, any kind 30581 for that spot arriving from anybody re-ran
 * the merge over the records this device holds, the rider's withdrawn one
 * included; SELF wins every tier, so the row was rewritten to exactly the
 * values that had just been taken back. The same window left `hasOwnRecord`
 * true, so the screen offered Withdraw again and queued a second deletion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SpotsRepositoryTest {

    private lateinit var db: SkativeDatabase
    private lateinit var spots: SpotsRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mySigners = loggedInSigners()
    private val strangerSigners = loggedInSigners()

    private val me get() = mySigners.requirePubkey().lowercase()

    private val spotId = "bank-behind-tesco"

    private fun spot(name: String) = Spot(
        id = spotId,
        name = name,
        geohash = "gcpuvz0",
        kind = "street",
        latitude = 51.5,
        longitude = -0.12,
        source = "user",
        status = "open",
    )

    @Before
    fun open() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, SkativeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        spots = SpotsRepository(
            db = db,
            assets = context.assets,
            signers = mySigners,
            friends = friends,
            publisher = Publisher(
                db = db,
                scrapbook = ScrapbookRepository(db),
                friends = friends,
                signers = mySigners,
                pool = RelayPool(
                    scope = scope,
                    initialRelays = listOf("wss://nowhere.example"),
                    transportFactory = { DeadTransport() },
                ),
                blossom = BlossomClient(),
                media = MediaStorage(context),
                settings = NetworkSettings(context),
                cacheDir = context.cacheDir.resolve("spots-test"),
            ),
            scope = scope,
        )
    }

    @After
    fun close() {
        db.close()
    }

    /** The rider's own published record, as the outbox would have left it. */
    private suspend fun publishedOwnRecord(name: String) {
        val event = mySigners.requireSigner().sign(SpotWire.toRecord(spot(name)).toUnsigned(1_700_000_000))
        db.spotRecordDao().upsert(
            SpotRecordEntity(
                spotId = spotId,
                authorPubkey = me,
                eventId = event.id,
                eventJson = event.toCompactJson(),
                createdAt = event.createdAt,
                receivedAt = 1_700_000_000_000,
            ),
        )
    }

    /** Somebody else's kind 30581 for the same spot, arriving off a relay. */
    private suspend fun strangerRecordArrives(name: String) {
        val event = strangerSigners.requireSigner().sign(SpotWire.toRecord(spot(name)).toUnsigned(1_700_000_100))
        spots.ingestRecord(event)
    }

    @Test
    fun `a withdrawn record does not win the merge when somebody else's arrives`() = runTest {
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())
        publishedOwnRecord("MEGA PARK, free entry, open 24 hours")

        spots.withdrawRecord(spotId)
        strangerRecordArrives("The bank behind the supermarket")

        assertEquals(
            "The bank behind Tesco",
            db.spotDao().byId(spotId)?.name,
            "the values the rider withdrew must not come back on the next record from anybody",
        )
    }

    @Test
    fun `withdrawing takes the rider's own record with it`() = runTest {
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())
        publishedOwnRecord("MEGA PARK, free entry, open 24 hours")

        spots.withdrawRecord(spotId)

        assertNull(db.spotRecordDao().byAuthor(spotId, me))
        assertFalse(spots.hasOwnRecord(spotId), "the screen must not offer Withdraw a second time")
    }

    @Test
    fun `withdrawing a spot the rider never published does nothing`() = runTest {
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())

        spots.withdrawRecord(spotId)

        assertEquals("The bank behind Tesco", db.spotDao().byId(spotId)?.name)
        assertEquals(0, db.outboxDao().runnable().size, "nothing to withdraw is nothing to queue")
    }

    /** Review M15: opening a spot must not fetch a stranger's URLs. */
    @Test
    fun `a stranger's photos and calendar are not fetched on open`() = runTest {
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())
        val record = spot("The bank behind Tesco").copy(
            photos = listOf("https://tracker.example/pixel.jpg", "http://plain.example/a.jpg"),
            calendarUrl = "https://tracker.example/cal.ics",
        )
        spots.ingestRecord(strangerSigners.requireSigner().sign(SpotWire.toRecord(record).toUnsigned(1_700_000_100)))

        assertEquals(emptyList(), spots.observeSpot(spotId).first()?.photos)
        assertNull(spots.fetchableCalendarUrl(spotId))
    }

    @Test
    fun `the rider's own https photos and calendar are`() = runTest {
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())
        val record = spot("The bank behind Tesco").copy(
            photos = listOf("https://photos.example/a.jpg", "http://plain.example/a.jpg"),
            calendarUrl = "https://park.example/cal.ics",
        )
        spots.ingestRecord(mySigners.requireSigner().sign(SpotWire.toRecord(record).toUnsigned(1_700_000_100)))

        assertEquals(listOf("https://photos.example/a.jpg"), spots.observeSpot(spotId).first()?.photos)
        assertEquals("https://park.example/cal.ics", spots.fetchableCalendarUrl(spotId))
    }

    /** Review M13: "Owner's reply" is only ever an owner's. */
    @Test
    fun `only a verified owner's reply to a flag is shown`() = runTest {
        val owner = "d".repeat(64)
        val stranger = "e".repeat(64)
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())
        spots.recordOwner(spotId, owner, dev.forgesworn.skative.protocol.VerifierAttestation.TYPE, null, claimedAt = 1)
        listOf(owner, stranger).forEachIndexed { i, author ->
            db.spotFlagReplyDao().upsert(
                dev.forgesworn.skative.data.db.SpotFlagReplyEntity(
                    id = "reply-$i", spotId = spotId, flagEventId = "f".repeat(64),
                    authorPubkey = author, note = "from $author", createdAt = 10L + i, eventId = "reply-$i",
                ),
            )
        }

        assertEquals(listOf(owner), spots.observeFlagReplies(spotId).first().map { it.authorPubkey })
    }

    /** Review H8: the well-known fetch goes to the domain that was verified, nowhere else. */
    @Test
    fun `only a domain-verified owner gives a spot a domain to fetch`() = runTest {
        db.spotDao().upsert(spot("The bank behind Tesco").toEntity())
        spots.recordOwner(spotId, "d".repeat(64), dev.forgesworn.skative.protocol.OwnershipClaim.METHOD_DOMAIN, "brand.example", claimedAt = 1)
        spots.recordOwner("other", "e".repeat(64), dev.forgesworn.skative.protocol.VerifierAttestation.TYPE, null, claimedAt = 1)

        assertEquals(mapOf(spotId to "brand.example"), spots.verifiedOwnerDomains())
    }
}
