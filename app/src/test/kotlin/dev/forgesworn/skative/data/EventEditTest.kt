package dev.forgesworn.skative.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.data.db.EventEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.encodeSpotPrices
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeCalendar
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.social.EventWire
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.Publisher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [EventsRepository.editEvent] (loose-ends plan, part B): the host changing
 * an event they announced.
 *
 * Gated on the author being this rider, in the repository and not only on the
 * button. What it must never do is lose what the form cannot show -- series,
 * source, extra links, a cancellation, the stored time zones -- or fail to
 * replace the older copy on the relays.
 */
class EventEditTest : RoomTest() {

    private val spotId = "osm:way:123456"
    private val stranger = "c".repeat(64)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class Fixture(val events: EventsRepository, val me: String)

    /** The clock is in milliseconds, like the repository's own. */
    private fun fixture(clockMillis: Long = 1_790_000_000_000L): Fixture {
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
                cacheDir = context.cacheDir.resolve("event-edit-test"),
            ),
            now = { clockMillis },
        )
        return Fixture(events, me)
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private val start = Instant(1_791_000_000L)

    private fun Instant(seconds: Long) = java.time.Instant.ofEpochSecond(seconds)

    /** A timed event with everything the form cannot show filled in. */
    private suspend fun seedTimed(address: String, author: String, createdAt: Long = 1_788_000_000): EventEntity {
        val row = EventEntity(
            address = address,
            eventId = "1".repeat(64),
            eventJson = "{}",
            authorPubkey = author,
            identifier = address.substringAfterLast(':'),
            kind = SkativeKinds.EVENT_TIME,
            title = "Tuesday jam",
            startText = start.epochSecond.toString(),
            endText = (start.epochSecond + 7200).toString(),
            startTzid = "Europe/London",
            endTzid = "Europe/London",
            startsAt = start.epochSecond,
            type = "jam",
            spotId = spotId,
            spotAddress = "30580:$stranger:$spotId",
            geohash = "gcpvj0du",
            urls = "https://example.org/a\nhttps://example.org/b",
            prices = encodeSpotPrices(listOf(SpotPrice("Entry", "5", "EUR"), SpotPrice("Spectator", "0", "GBP"))),
            audiences = "beginners,made-up-audience",
            source = "https://example.org/listing",
            series = "tuesday-jam",
            status = SpotEvent.STATUS_CANCELLED,
            cancelReason = "rain",
            image = "https://blossom.example/abc",
            createdAt = createdAt,
            receivedAt = createdAt,
        )
        db.eventDao().upsert(row)
        return row
    }

    /** What the form hands over: only the fields it has, the rest left blank. */
    private fun formEvent(title: String, whenIs: EventWhen): SpotEvent = SpotEvent(
        address = "",
        id = "",
        authorPubkey = "",
        title = title,
        whenIs = whenIs,
        type = "jam",
        spotId = spotId,
        geohash = "gcpvj0du",
        urls = listOf("https://example.org/a"),
        description = "bring a helmet",
    )

    private fun timedWhen(zone: String = "Europe/London") = EventWhen.AtTimes(
        start = start.plusSeconds(3600),
        end = start.plusSeconds(10_800),
        startZone = zone,
        endZone = zone,
    )

    @Test
    fun `another author's event is refused, and nothing is written`() = runTest {
        val fixture = fixture()
        val address = "31923:$stranger:other-jam"
        val before = seedTimed(address, author = stranger)

        val refused = assertFailsWith<IllegalStateException> {
            fixture.events.editEvent(address, formEvent("Mine now", timedWhen()))
        }

        assertTrue(refused.message.orEmpty().isNotBlank(), "the rider is told why")
        assertEquals(before, db.eventDao().byAddress(address), "the row is untouched")
        assertEquals(emptyList(), db.outboxDao().runnable(), "and nothing is queued")
    }

    @Test
    fun `the calendar's event is refused`() = runTest {
        val fixture = fixture()
        val address = "31923:${SkativeCalendar.CALENDAR_PUBKEY_HEX}:crawled"
        val before = seedTimed(address, author = SkativeCalendar.CALENDAR_PUBKEY_HEX)

        assertFailsWith<IllegalStateException> {
            fixture.events.editEvent(address, formEvent("Mine now", timedWhen()))
        }

        assertEquals(before, db.eventDao().byAddress(address))
    }

    @Test
    fun `an event this device has never heard of is refused`() = runTest {
        assertFailsWith<IllegalStateException> {
            fixture().events.editEvent("31923:${"a".repeat(64)}:nope", formEvent("x", timedWhen()))
        }
    }

    @Test
    fun `an edit that would change the kind is refused, because the kind is the address`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        seedTimed(address, author = fixture.me)

        assertFailsWith<IllegalStateException> {
            fixture.events.editEvent(address, formEvent("Now all day", EventWhen.OnDates(LocalDate.of(2026, 10, 6), null)))
        }

        assertEquals("Tuesday jam", db.eventDao().byAddress(address)?.title)
    }

    @Test
    fun `an edit changes the form's fields and keeps what the form cannot show`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        val before = seedTimed(address, author = fixture.me)

        fixture.events.editEvent(address, formEvent("Tuesday jam, new time", timedWhen()))

        val row = assertNotNull(db.eventDao().byAddress(address))
        assertEquals("Tuesday jam, new time", row.title)
        assertEquals("bring a helmet", row.description)
        assertEquals((start.epochSecond + 3600).toString(), row.startText)
        // Everything below is what a copy-from-the-form would have dropped.
        assertEquals("tuesday-jam", row.series)
        assertEquals("https://example.org/listing", row.source)
        assertEquals(SpotEvent.STATUS_CANCELLED, row.status, "a cancelled event stays cancelled")
        assertEquals("rain", row.cancelReason)
        assertEquals("Europe/London", row.startTzid)
        assertEquals("Europe/London", row.endTzid)
        assertEquals(before.spotAddress, row.spotAddress)
        assertEquals(before.identifier, row.identifier)
        assertEquals(before.kind, row.kind)
        assertEquals(address, row.address)
        assertEquals(fixture.me, row.authorPubkey)
        assertTrue(row.pending, "queued, like every publish here")
        assertEquals(1, db.outboxDao().runnable().size, "one publish job")
    }

    @Test
    fun `the links and prices the form does not show are kept when it hands them back`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        val before = seedTimed(address, author = fixture.me)
        val existing = assertNotNull(fixture.events.event(address))

        // What the view model builds: the existing event with the form's fields on it.
        fixture.events.editEvent(address, existing.copy(title = "Renamed"))

        val row = assertNotNull(db.eventDao().byAddress(address))
        assertEquals(before.urls, row.urls)
        assertEquals(before.prices, row.prices)
        assertEquals(before.audiences, row.audiences)
        assertEquals(before.image, row.image)
    }

    @Test
    fun `an edit is strictly newer than what it replaces, even in the same second`() = runTest {
        val clock = 1_790_000_000_000L
        val fixture = fixture(clock)
        val address = "31923:${fixture.me}:tuesday"
        seedTimed(address, author = fixture.me, createdAt = clock / 1000)

        fixture.events.editEvent(address, formEvent("First", timedWhen()))
        val first = db.eventDao().byAddress(address)!!.createdAt
        fixture.events.editEvent(address, formEvent("Second", timedWhen()))
        val second = db.eventDao().byAddress(address)!!.createdAt

        assertEquals(clock / 1000 + 1, first)
        assertEquals(first + 1, second)
    }

    @Test
    fun `a clock that is behind the stored copy still gives a newer one`() = runTest {
        val fixture = fixture(1_790_000_000_000L)
        val address = "31923:${fixture.me}:tuesday"
        seedTimed(address, author = fixture.me, createdAt = 1_795_000_000)

        fixture.events.editEvent(address, formEvent("Edited", timedWhen()))

        assertEquals(1_795_000_001, db.eventDao().byAddress(address)!!.createdAt)
    }

    @Test
    fun `a replayed older relay copy does not overwrite the pending edit`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        seedTimed(address, author = fixture.me, createdAt = 1_788_000_000)
        val old = fixture.events.event(address)!!
        fixture.events.editEvent(address, formEvent("Edited", timedWhen()))

        val unsigned = EventWire.toRecord(old.copy(title = "Tuesday jam")).toUnsigned(1_788_000_000)
        fixture.events.ingestEvent(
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

        val row = db.eventDao().byAddress(address)!!
        assertEquals("Edited", row.title)
        assertTrue(row.pending)
    }

    /**
     * An edit (or the picture's republish) can leave the row a second or two
     * ahead of the clock. A cancellation stamped at the clock would then tie
     * with, or sit behind, the copy it is meant to replace.
     */
    @Test
    fun `calling an event off is strictly newer than a row that is ahead of the clock`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        val ahead = 1_790_000_000L + 5
        db.eventDao().upsert(seedTimed(address, author = fixture.me, createdAt = ahead).copy(status = null, cancelReason = null))

        fixture.events.cancelEvent(address, "rain")

        val row = db.eventDao().byAddress(address)!!
        assertEquals(SpotEvent.STATUS_CANCELLED, row.status)
        assertEquals(ahead + 1, row.createdAt)
    }

    @Test
    fun `putting an event back on is strictly newer than a row that is ahead of the clock`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        val ahead = 1_790_000_000L + 5
        seedTimed(address, author = fixture.me, createdAt = ahead)

        fixture.events.uncancelEvent(address)

        val row = db.eventDao().byAddress(address)!!
        assertEquals(null, row.status)
        assertEquals(ahead + 1, row.createdAt)
    }

    /**
     * The form opened on an event with no picture because its upload was still
     * running. The upload lands, then the rider taps Save: the picture the row
     * has now must not be blanked by the picture the form opened on.
     */
    @Test
    fun `a picture that landed while the form was open is kept on Save`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        val seeded = seedTimed(address, author = fixture.me).copy(image = null)
        db.eventDao().upsert(seeded)
        val opened = assertNotNull(fixture.events.event(address))
        db.eventDao().upsert(seeded.copy(image = "https://blossom.example/landed"))

        fixture.events.editEvent(address, opened.copy(title = "Fixed typo"))

        val row = assertNotNull(db.eventDao().byAddress(address))
        assertEquals("Fixed typo", row.title)
        assertEquals("https://blossom.example/landed", row.image)
    }

    @Test
    fun `an explicit Remove clears the picture`() = runTest {
        val fixture = fixture()
        val address = "31923:${fixture.me}:tuesday"
        seedTimed(address, author = fixture.me)
        val opened = assertNotNull(fixture.events.event(address))

        fixture.events.editEvent(address, opened, removeImage = true)

        assertEquals(null, db.eventDao().byAddress(address)?.image)
    }
}
